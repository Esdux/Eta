package io.github.mangi.eta.xiaoai

import android.content.Context
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * 超级小爱接管入口（运行在 com.miui.voiceassist 进程内）。
 * 由 Eta 的 ModuleMain 在 onPackageReady 时调用：
 *  - 在模型流入口 streamCompletion 上拦截，把对话交给 Eta 进程内 Agent，再翻译回小爱原生 Flow<fn.b>；
 *  - 在 StreamingTurnExecutor.dispatch 返回的 Flow<OsbotResponse> 上做 transform，注入专家模式工具卡片事件；
 *  - 任何一步不满足（开关关闭、未配模型、首事件超时、异常、系统指令）都直接放行小爱原生模型。
 */
object XiaoAiBridgeHooks {
    @Volatile
    private var targets: XiaoAiTargets? = null

    @Volatile
    private var enabledCheck: () -> Boolean = { false }

    @Volatile
    private var logSink: (String) -> Unit = {}

    @Volatile
    private var bridgeClient: EtaBridgeClient? = null

    @Volatile
    private var remotePrefs: android.content.SharedPreferences? = null

    private val routeQuery = ThreadLocal<String?>()

    @Volatile
    private var modeHolderClass: Class<*>? = null

    @Volatile
    private var modeFields: List<java.lang.reflect.Field>? = null

    @Volatile
    private var lastDispatchText: String? = null

    @Volatile
    private var lastDispatchAt: Long = 0L

    /** 失败回退开关（小爱侧读取同组 RemotePreferences；默认开）。 */
    internal fun fallbackEnabled(): Boolean =
        runCatching { remotePrefs?.getBoolean("xiaoai_fallback_on_error", true) ?: true }.getOrDefault(true)

    private fun cancelActiveRun(reason: String) {
        val active = XiaoAiActiveRun.runId ?: return
        val bridge = XiaoAiActiveRun.bridge ?: return
        XiaoAiActiveRun.cancelled = true
        logSink("XiaoAiBridge: $reason -> cancel active run $active")
        runCatching { bridge.cancelRun(active) }
    }

    fun install(
        module: XposedModule,
        log: (String) -> Unit,
        classLoader: ClassLoader,
        enabled: () -> Boolean,
    ) {
        enabledCheck = enabled
        logSink = log
        log("XiaoAiBridge: install start")
        val context = resolveContext(classLoader)
        if (context != null) {
            init(module, context, classLoader, log)
            return
        }
        log("XiaoAiBridge: context not ready, defer to Application.attach")
        try {
            val attach = android.app.Application::class.java.getDeclaredMethod(
                "attach",
                android.content.Context::class.java,
            )
            module.hook(attach)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId("eta.xiaoai.app.attach")
                .intercept { chain ->
                    val result = chain.proceed()
                    try {
                        val app = chain.getThisObject() as? Context
                        if (app != null && targets == null) init(module, app, classLoader, log)
                    } catch (t: Throwable) {
                        log("XiaoAiBridge: deferred init failed ${t.javaClass.simpleName}")
                    }
                    result
                }
        } catch (t: Throwable) {
            log("XiaoAiBridge: hook Application.attach failed ${t.javaClass.simpleName}")
        }
    }

    private fun init(module: XposedModule, context: Context, classLoader: ClassLoader, log: (String) -> Unit) {
        log("XiaoAiBridge: init with context ${context.javaClass.name}")
        bridgeClient = EtaBridgeClient(context.applicationContext ?: context)
        remotePrefs = try {
            module.getRemotePreferences("eta_prefs")
        } catch (_: Throwable) {
            null
        }
        val apkPath = context.applicationInfo?.sourceDir
        if (apkPath.isNullOrBlank()) {
            log("XiaoAiBridge: no apk path, skip")
            return
        }
        val found = try {
            XiaoAiTargets.discover(classLoader, apkPath, log)
        } catch (t: Throwable) {
            log("XiaoAiBridge: discover failed ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (found == null || found.streamTargets.isEmpty()) {
            log("XiaoAiBridge: no streamCompletion targets, skip")
            return
        }
        targets = found
        // 不修改小爱的 ToolCall 灰度开关（默认 true）：保持原生行为，工具调用作为思考面板里的步骤显示。
        // 8.3.50 前端不会渲染独立的 ToolCallItem placeholder，强行置 false 反而会让工具步骤消失。
        found.placeholderFlag?.let { flag ->
            val current = runCatching { flag.getBoolean(null) }.getOrNull()
            log("XiaoAiBridge: tool call placeholder flag left untouched (${flag.declaringClass.name}.${flag.name}=$current)")
        }
        log(
            "XiaoAiBridge: discovered stream=${found.streamTargets.map { it.clazz.name }} " +
                "dispatch=${found.dispatchTargets.map { it.clazz.name }} " +
                "text=${found.textCtor != null} thinking=${found.thinkingCtor != null} " +
                "finished=${found.finishedCtor != null} usage=${found.usageCtor != null} " +
                "flowKt=${found.flowKtClass?.name} flow=${found.flowMethod != null} " +
                "transform=${found.transformMethod != null} llmAgent=${found.llmAgentClassName}"
        )
        var streamIndex = 0
        for (target in found.streamTargets) {
            val id = "eta.xiaoai.stream.${streamIndex++}"
            try {
                module.hook(target.method)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(id)
                    .intercept { chain -> onStream(chain, target) }
                log("XiaoAiBridge: hooked ${target.clazz.name}.streamCompletion")
            } catch (t: Throwable) {
                log("XiaoAiBridge: hook stream failed ${target.clazz.name}: ${t.javaClass.simpleName}")
            }
        }
        var dispatchIndex = 0
        for (target in found.dispatchTargets) {
            val id = "eta.xiaoai.dispatch.${dispatchIndex++}"
            try {
                module.hook(target.method)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(id)
                    .intercept { chain ->
                        val original = chain.proceed()
                        if (!enabledCheck()) return@intercept original
                        try {
                            logSink("XiaoAiBridge: dispatch req=${chain.getArg(0)?.toString()?.take(800)}")
                            try {
                                val req = chain.getArg(0)
                                val text = req?.javaClass?.getMethod("getText")?.invoke(req) as? String
                                if (!text.isNullOrBlank()) {
                                    lastDispatchText = text
                                    lastDispatchAt = System.currentTimeMillis()
                                    logSink("XiaoAiBridge: dispatch text=${text.take(60)}")
                                } else {
                                    logSink("XiaoAiBridge: dispatch text missing ${req?.javaClass?.name}")
                                }
                            } catch (t: Throwable) {
                                logSink("XiaoAiBridge: dispatch text reflect failed ${t.javaClass.simpleName}")
                            }
                            XiaoAiToolCardFlow.wrap(original, found, logSink) ?: original
                        } catch (t: Throwable) {
                            logSink("XiaoAiBridge: dispatch wrap failed ${t.javaClass.simpleName}")
                            original
                        }
                    }
                log("XiaoAiBridge: hooked ${target.clazz.name}.dispatch")
            } catch (t: Throwable) {
                log("XiaoAiBridge: hook dispatch failed ${target.clazz.name}: ${t.javaClass.simpleName}")
            }
        }
        var routeIndex = 0
        for (target in found.routeTargets) {
            val submitId = "eta.xiaoai.route.submit.${routeIndex}"
            val decideId = "eta.xiaoai.route.decide.${routeIndex}"
            routeIndex++
            try {
                module.hook(target.submit)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(submitId)
                    .intercept { chain ->
                        val q = chain.getArg(0) as? String
                        routeQuery.set(q)
                        if (!q.isNullOrBlank()) {
                            logSink("XiaoAiBridge: route submit q=${q.take(30)} a1=${(chain.getArg(1) as? String)?.take(30)}")
                        }
                        try {
                            chain.proceed()
                        } finally {
                            routeQuery.remove()
                        }
                    }
                module.hook(target.route)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(decideId)
                    .intercept { chain ->
                        val original = chain.proceed()
                        if (!enabledCheck()) return@intercept original
                        try {
                            val mode = readModeName(found, classLoader)
                            val rules = remotePrefs?.getString("xiaoai_auto_mode_rules", "") ?: ""
                            val decision = XiaoAiRouteRules.decide(mode, routeQuery.get(), rules)
                            logSink("XiaoAiBridge: route probe mode=$mode q=${routeQuery.get()?.take(30)} rules=${rules.length} decision=$decision")
                            if (decision != null) {
                                logSink("XiaoAiBridge: route mode=$mode decision=$decision query=${routeQuery.get()?.take(40)}")
                                decision
                            } else {
                                original
                            }
                        } catch (t: Throwable) {
                            logSink("XiaoAiBridge: route decide error ${t.javaClass.simpleName}: ${t.message}")
                            original
                        }
                    }
                log("XiaoAiBridge: hooked route ${target.clazz.name}.${target.submit.name}/${target.route.name}")
            } catch (t: Throwable) {
                log("XiaoAiBridge: hook route failed ${target.clazz.name}: ${t.javaClass.simpleName}")
            }
        }
        // 打断/停止/退出会话时同步取消当前 Eta run（原生继续执行自己的停止逻辑）。
        found.engineForceStop?.let { method ->
            try {
                module.hook(method)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("eta.xiaoai.engine.forcestop")
                    .intercept { chain ->
                        cancelActiveRun("forceStop")
                        chain.proceed()
                    }
                log("XiaoAiBridge: hooked engine.forceStop ${method.declaringClass.name}")
            } catch (t: Throwable) {
                log("XiaoAiBridge: hook engine.forceStop failed ${t.javaClass.simpleName}")
            }
        }
        found.engineInterrupt?.let { method ->
            try {
                module.hook(method)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("eta.xiaoai.engine.interrupt")
                    .intercept { chain ->
                        cancelActiveRun("interruptOngoingRequest")
                        chain.proceed()
                    }
                log("XiaoAiBridge: hooked engine.interruptOngoingRequest ${method.declaringClass.name}")
            } catch (t: Throwable) {
                log("XiaoAiBridge: hook engine.interrupt failed ${t.javaClass.simpleName}")
            }
        }
    }

    /**
     * 读取小爱当前对话模式：AUTO / QUICK / EXPERT。
     * 宿主类按静态方法 isExpectMode()Z 发现，模式值来自其持有的 StateFlow 枚举（vp1.a）。
     */
    private fun readModeName(found: XiaoAiTargets, classLoader: ClassLoader): String? {
        val holder = modeHolderClass ?: (found.modeHolderClassName?.let {
            try {
                Class.forName(it, false, classLoader)
            } catch (_: Throwable) {
                null
            }
        } ?: return null).also { modeHolderClass = it }
        val expert = try {
            holder.getMethod("isExpectMode").invoke(null) as? Boolean
        } catch (_: Throwable) {
            null
        }
        if (expert == true) return "EXPERT"
        val fields = modeFields ?: holder.declaredFields.filter { f ->
            java.lang.reflect.Modifier.isStatic(f.modifiers) && !f.type.isPrimitive &&
                f.type != String::class.java &&
                f.type.methods.any { it.name == "getValue" && it.parameterCount == 0 }
        }.also { modeFields = it }
        for (f in fields) {
            try {
                f.isAccessible = true
                val flow = f.get(null) ?: continue
                val getter = f.type.methods.firstOrNull { it.name == "getValue" && it.parameterCount == 0 } ?: continue
                val v = getter.invoke(flow) ?: continue
                val name = (v as? Enum<*>)?.name
                if (name == "AUTO" || name == "QUICK" || name == "EXPERT") return name
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun onStream(chain: XposedInterface.Chain, target: StreamTarget): Any? {
        if (NativeFallbackGuard.active.get() == true) return chain.proceed()
        if (NativeFallbackGuard.suppressUntil > System.currentTimeMillis()) return chain.proceed()
        if (!enabledCheck()) return chain.proceed()
        val found = targets ?: return chain.proceed()
        try {
            logSink("XiaoAiBridge: onStream ${target.clazz.name} tools=${(chain.getArg(1) as? List<*>)?.size} cfg=${chain.getArg(2)?.toString()?.take(600)}")
        } catch (_: Throwable) {
        }
        return try {
            val session = prepare(chain, found, target)
            logSink("XiaoAiBridge: prepare session=${session != null}")
            if (session == null) {
                chain.proceed()
            } else {
                val flow = session.buildFlow()
                logSink("XiaoAiBridge: flow built=${flow != null} class=${flow?.javaClass?.name}")
                flow ?: chain.proceed()
            }
        } catch (t: Throwable) {
            logSink("XiaoAiBridge: onStream error ${t.javaClass.simpleName}: ${t.message}")
            chain.proceed()
        }
    }

    private fun prepare(chain: XposedInterface.Chain, found: XiaoAiTargets, target: StreamTarget): EtaStreamSession? {
        val messages = chain.getArg(0) as? List<*> ?: return null
        val tools = chain.getArg(1) as? List<*> ?: return null
        if (chain.getArg(2) == null) return null
        if (tools.isEmpty()) return null
        val rawQuery = extractLastUserText(messages) ?: ""
        val recent = if (System.currentTimeMillis() - lastDispatchAt < 60_000L) lastDispatchText else null
        val query = if (!recent.isNullOrBlank()) recent else rawQuery
        logSink("XiaoAiBridge: query raw=${rawQuery.take(40)} real=${query.take(60)}")
        if (query.isBlank()) return null
        val etaPrefix = XiaoAiRouteRules.hasEtaPrefix(query)
        val decision = if (etaPrefix) {
            TakeoverDecision(TakeoverTarget.ETA, "eta_prefix", "eta 前缀")
        } else {
            TakeoverResolver.resolve(query, TakeoverRules.defaults)
        }
        if (decision.target != TakeoverTarget.ETA) {
            logSink("XiaoAiBridge: rule ${decision.ruleId} -> native query=${query.take(80)}")
            return null
        }
        logSink("XiaoAiBridge: decision target=${decision.target} rule=${decision.ruleId}")
        val llmClass = found.llmAgentClassName
        if (llmClass != null) {
            val stack = Thread.currentThread().stackTrace
            val hit = stack.any {
                it.className == llmClass || it.className.startsWith(llmClass + "$") || it.className.startsWith(llmClass + ".")
            }
            if (!hit) {
                logSink("XiaoAiBridge: not from LlmAgent stack, pass")
                return null
            }
        }
        if (found.textCtor == null || found.finishedCtor == null || found.flowMethod == null) {
            logSink("XiaoAiBridge: event classes or flow helpers missing, pass")
            return null
        }
        val client = bridgeClient ?: run {
            logSink("XiaoAiBridge: bridgeClient null")
            return null
        }
        val bridge = client.get(2000L) ?: run {
            logSink("XiaoAiBridge: bridge not connected, pass")
            return null
        }
        logSink("XiaoAiBridge: isReady calling")
        val ready = try {
            bridge.isReady()
        } catch (t: Throwable) {
            logSink("XiaoAiBridge: isReady error ${t.javaClass.simpleName}")
            false
        }
        logSink("XiaoAiBridge: isReady=$ready")
        if (!ready) {
            logSink("XiaoAiBridge: eta model not ready, pass")
            return null
        }
        val args = arrayOf<Any?>(chain.getArg(0), chain.getArg(1), chain.getArg(2))
        val prompt = if (etaPrefix) XiaoAiRouteRules.stripEtaPrefix(query) else query
        return EtaStreamSession(found, target.method, chain.getThisObject(), args, bridge, prompt, logSink)
    }

    private fun extractLastUserText(messages: List<*>): String? {
        var placeholder: String? = null
        for (i in messages.indices.reversed()) {
            val m = messages[i] ?: continue
            val role = try {
                m.javaClass.getMethod("getRole").invoke(m)
            } catch (_: Throwable) {
                continue
            }
            val roleName = (role as? Enum<*>)?.name ?: role.toString()
            if (roleName != "USER") continue
            val content = try {
                m.javaClass.getMethod("getContent").invoke(m) as? String
            } catch (_: Throwable) {
                null
            }
            if (!content.isNullOrBlank()) {
                val c = content.trim()
                if (c.startsWith("<potentially_related")) {
                    if (placeholder == null) placeholder = c
                    continue
                }
                return c
            }
        }
        return placeholder
    }

    private fun resolveContext(classLoader: ClassLoader): Context? {
        try {
            val at = Class.forName("android.app.ActivityThread", false, classLoader)
            val app = at.getMethod("currentApplication").invoke(null) as? Context
            if (app != null) return app
        } catch (_: Throwable) {
        }
        try {
            val ag = Class.forName("android.app.AppGlobals", false, classLoader)
            return ag.getMethod("getInitialApplication").invoke(null) as? Context
        } catch (_: Throwable) {
        }
        return null
    }
}
