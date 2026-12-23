package io.github.mangi.eta.xiaoai

import org.json.JSONObject
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.jvm.functions.Function2
import kotlin.jvm.functions.Function3

/** Eta 原生工具事件 -> 专家模式工具卡片事件的进程内队列（由 streamCompletion 回调写入，dispatch 包装读取）。 */
internal data class ToolCardEvent(
    val kind: String,
    val toolName: String,
    val toolCallId: String,
    val argsPreview: String,
    val resultSummary: String,
    val success: Boolean,
)

internal object EtaTurnBus {
    private val queue = ConcurrentLinkedQueue<ToolCardEvent>()
    private val openTools = ConcurrentHashMap<String, String>()

    fun offer(event: ToolCardEvent) {
        if (event.kind == "tool_start") openTools[event.toolCallId] = event.toolName
        if (event.kind == "tool_done" || event.kind == "tool_failed") openTools.remove(event.toolCallId)
        queue.add(event)
    }

    fun drain(): List<ToolCardEvent> {
        if (queue.isEmpty()) return emptyList()
        val out = ArrayList<ToolCardEvent>()
        while (true) {
            val e = queue.poll() ?: break
            out += e
        }
        return out
    }

    /** 收尾时把没有收到 tool_finished 的卡片补成失败，避免 UI 永远转圈。 */
    fun closeOpenTools() {
        val ids = openTools.keys.toList()
        for (id in ids) {
            val name = openTools.remove(id) ?: continue
            queue.add(ToolCardEvent("tool_failed", name, id, "", "Eta 已结束本轮，但未返回该工具结果", false))
        }
    }

    fun clear() {
        queue.clear()
        openTools.clear()
    }
}

internal object NativeFallbackGuard {
    val active: ThreadLocal<Boolean> = ThreadLocal()
    /** 降级到原生后的一段时间内不再接管，让原生 Agent 的后续轮次（工具执行后的第二次请求）正常完成。 */
    @Volatile
    var suppressUntil: Long = 0L
}

/** 当前正在由 Eta 处理的 run：小爱停止/打断/退出会话时据此取消 Eta 侧的 run。 */
internal object XiaoAiActiveRun {
    @Volatile
    var runId: String? = null

    @Volatile
    var bridge: IXiaoAiBridge? = null

    /** 用户在小爱侧主动停止/打断：取消后直接结束，不再触发原生回退。 */
    @Volatile
    var cancelled: Boolean = false

    fun set(id: String, b: IXiaoAiBridge) {
        cancelled = false
        bridge = b
        runId = id
    }

    fun clear(id: String) {
        if (runId == id) {
            runId = null
            bridge = null
            cancelled = false
        }
    }
}

internal sealed class BridgeEvent {
    data class Delta(val thinking: Boolean, val text: String) : BridgeEvent()
    data class ToolStart(val id: String, val name: String, val args: String) : BridgeEvent()
    data class ToolDone(val id: String, val name: String, val result: String, val success: Boolean) : BridgeEvent()
    object Finished : BridgeEvent()
    data class Failed(val reason: String) : BridgeEvent()
    object Timeout : BridgeEvent()
}

internal class BridgeEventQueue {
    private val lock = Any()
    private val items = ArrayDeque<BridgeEvent>()
    private var waiter: Continuation<BridgeEvent>? = null

    fun offer(event: BridgeEvent) {
        var target: Continuation<BridgeEvent>? = null
        synchronized(lock) {
            val current = waiter
            if (current == null) {
                items.addLast(event)
                return
            }
            waiter = null
            target = current
        }
        target?.resume(event)
    }

    suspend fun next(timeoutMs: Long): BridgeEvent {
        synchronized(lock) {
            if (items.isNotEmpty()) return items.removeFirst()
        }
        return suspendCoroutine { cont ->
            synchronized(lock) {
                if (items.isNotEmpty()) {
                    cont.resume(items.removeFirst())
                    return@suspendCoroutine
                }
                waiter = cont
            }
            BridgeTimeouts.scheduler.schedule({
                var shouldResume = false
                synchronized(lock) {
                    if (waiter === cont) {
                        waiter = null
                        shouldResume = true
                    }
                }
                if (shouldResume) cont.resume(BridgeEvent.Timeout)
            }, timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        }
    }
}

internal object BridgeTimeouts {
    val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "eta-xiaoai-timeout").apply { isDaemon = true }
    }
}

/**
 * 跨 ClassLoader 桥：Eta 模块与宿主小爱各自打包了一套 kotlin-stdlib，同名类
 * （kotlin.jvm.functions.Function2/Function3、kotlin.coroutines.Continuation、kotlin.Result）
 * 由不同 ClassLoader 加载，互不兼容。凡是传给小爱方法的 kotlin 类型都必须用宿主
 * ClassLoader 的接口生成 Proxy，COROUTINE_SUSPENDED 也必须取宿主自己的单例。
 */
internal object HostBridge {
    fun suspended(targets: XiaoAiTargets): Any {
        val host = targets.classLoader
        runCatching {
            Class.forName("kotlin.coroutines.intrinsics.IntrinsicsKt", false, host)
                .getMethod("getCOROUTINE_SUSPENDED").invoke(null)
        }.getOrNull()?.let { return it }
        return Class.forName("kotlin.coroutines.intrinsics.CoroutineSingletons", false, host)
            .enumConstants.first { (it as Enum<*>).name == "COROUTINE_SUSPENDED" }
    }

    fun emptyContext(targets: XiaoAiTargets): Any? = runCatching {
        Class.forName("kotlin.coroutines.EmptyCoroutineContext", false, targets.classLoader)
            .getField("INSTANCE").get(null)
    }.getOrNull()

    fun contextOf(continuation: Any?): Any? {
        if (continuation == null) return null
        return runCatching {
            continuation.javaClass.methods.firstOrNull { it.name == "getContext" && it.parameterCount == 0 }
                ?.invoke(continuation)
        }.getOrNull()
    }

    fun continuationProxy(targets: XiaoAiTargets, context: Any?, onResume: (Any?) -> Unit): Any {
        val iface = Class.forName("kotlin.coroutines.Continuation", false, targets.classLoader)
        val ctx = context ?: emptyContext(targets)
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            when (method.name) {
                "resumeWith" -> {
                    onResume(args?.getOrNull(0))
                    null
                }
                "getContext" -> ctx
                "toString" -> "EtaHostContinuation"
                "hashCode" -> System.identityHashCode(iface)
                "equals" -> false
                else -> null
            }
        }
    }

    fun resumeHost(continuation: Any, error: Throwable?, targets: XiaoAiTargets) {
        try {
            val resultCls = Class.forName("kotlin.Result", false, targets.classLoader)
            val resultObj: Any? = if (error == null) {
                resultCls.declaredMethods.firstOrNull { it.name.startsWith("box-impl") }?.invoke(null, Unit)
            } else {
                runCatching {
                    Class.forName("kotlin.ResultKt", false, targets.classLoader)
                        .getMethod("createFailure", Throwable::class.java).invoke(null, error)
                }.getOrNull()
            }
            if (resultObj != null) {
                continuation.javaClass.methods.firstOrNull { it.name == "resumeWith" && it.parameterCount == 1 }
                    ?.invoke(continuation, resultObj)
            } else {
                val contIface = Class.forName("kotlin.coroutines.Continuation", false, targets.classLoader)
                Class.forName("kotlin.coroutines.ContinuationKt", false, targets.classLoader)
                    .getMethod("resume", contIface, Any::class.java).invoke(null, continuation, Unit)
            }
        } catch (_: Throwable) {
        }
    }

    fun resultValue(resultObj: Any?, targets: XiaoAiTargets): Any? {
        if (resultObj == null) return null
        return runCatching {
            val cls = Class.forName("kotlin.Result", false, targets.classLoader)
            cls.declaredMethods.firstOrNull { it.name.startsWith("getOrNull-impl") }?.invoke(null, resultObj)
        }.getOrNull()
    }

    fun function2(targets: XiaoAiTargets, onInvoke: (Any, Any) -> Any?): Any {
        val iface = Class.forName("kotlin.jvm.functions.Function2", false, targets.classLoader)
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, args ->
            when (method.name) {
                "invoke" -> onInvoke(args[0], args[1])
                "toString" -> "EtaHostFunction2"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }
    }

    fun function3(targets: XiaoAiTargets, onInvoke: (Any, Any, Any) -> Any?): Any {
        val iface = Class.forName("kotlin.jvm.functions.Function3", false, targets.classLoader)
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, args ->
            when (method.name) {
                "invoke" -> onInvoke(args[0], args[1], args[2])
                "toString" -> "EtaHostFunction3"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }
    }

    /** 包装宿主 FlowCollector：原生事件里的文本增量会回调 onText，事件本身原样转发给宿主收集器。 */
    fun countingCollector(targets: XiaoAiTargets, delegate: Any, onAny: () -> Unit): Any {
        val iface = targets.flowCollectorInterface ?: return delegate
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, args ->
            if (method.name == "emit" && args != null && args.size == 2) {
                val event = args[0]
                onAny()
                try {
                    method.invoke(delegate, event, args[1])
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.targetException
                }
            } else when (method.name) {
                "toString" -> "EtaHostCountingCollector"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }
    }

    /** 阻塞式向宿主 FlowCollector 发一个事件；宿主 emit 挂起时等待它的 Continuation 恢复。 */
    fun emitBlocking(collector: Any, event: Any, targets: XiaoAiTargets, context: Any? = null) {
        val method = targets.emitMethod ?: collector.javaClass.methods.firstOrNull {
            it.name == "emit" && it.parameterCount == 2
        }?.apply { isAccessible = true } ?: return
        val latch = CountDownLatch(1)
        val proxyCont = continuationProxy(targets, context) { latch.countDown() }
        val r = try {
            method.invoke(collector, event, proxyCont)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
        if (r === suspended(targets)) latch.await(30, TimeUnit.SECONDS)
    }
}

/**
 * 一次 Eta 接管会话：把 Eta 的进程内 Agent 事件翻译成小爱原生模型流事件 Flow<fn.b>。
 * 文本/思考增量直接回填给原生 LlmAgent（原生负责流式回填与 TTS）；
 * 工具事件写入 EtaTurnBus，由 XiaoAiToolCardFlow 在 OsbotResponse 边界注入专家模式卡片。
 */
internal class EtaStreamSession(
    private val targets: XiaoAiTargets,
    private val originalMethod: Method,
    private val receiver: Any,
    private val originalArgs: Array<Any?>,
    private val bridge: IXiaoAiBridge,
    private val prompt: String,
    private val log: (String) -> Unit,
) {
    /** 宿主收集协程的 CoroutineContext（取自 flow { } block 的 Continuation），原生 Flow 收集与 emit 必须带它。 */
    private var hostContext: Any? = null

    @Volatile
    private var emittedText = false

    @Volatile
    private var thinkingLogged = false

    @Volatile
    private var thinkingErrorLogged = false

    fun buildFlow(): Any? {
        val flowMethod = targets.flowMethod ?: return null
        val block = HostBridge.function2(targets) { collector, continuation ->
            // flow { } 的 block 必须在宿主收集协程的线程上同步 emit，另起线程会触发
            // "Flow invariant is violated"；Eta 事件由 Binder 回调线程放进阻塞队列。
            hostContext = HostBridge.contextOf(continuation)
            log("XiaoAiBridge: flow block invoked")
            try {
                runTurn(collector)
            } catch (t: Throwable) {
                log("XiaoAiBridge: eta turn failed ${t.javaClass.simpleName}: ${t.message}")
            }
            Unit
        }
        return try {
            flowMethod.invoke(null, block)
        } catch (t: Throwable) {
            log("XiaoAiBridge: flow invoke failed ${t.javaClass.simpleName}: ${t.message}")
            throw t
        }
    }

    private fun runTurn(collector: Any) {
        val queue = java.util.concurrent.LinkedBlockingQueue<BridgeEvent>()
        val runId = "xiaoai-" + UUID.randomUUID()
        val callback = object : IXiaoAiRunCallback.Stub() {
            override fun onEvent(eventJson: String?) {
                handleEvent(eventJson, queue)
            }

            override fun onResult(resultJson: String?) {
                val obj = runCatching { JSONObject(resultJson ?: "{}") }.getOrNull()
                val ok = obj?.optBoolean("ok", true) ?: true
                val error = obj?.optString("error").orEmpty().ifBlank { "result failed" }
                queue.offer(if (ok) BridgeEvent.Finished else BridgeEvent.Failed(error))
            }
        }
        val started = try {
            bridge.startRun(JSONObject().put("runId", runId).put("prompt", prompt).toString(), callback)
        } catch (t: Throwable) {
            log("XiaoAiBridge: startRun failed ${t.javaClass.simpleName}")
            null
        }
        if (started.isNullOrBlank()) {
            if (XiaoAiBridgeHooks.fallbackEnabled()) {
                collectNative(collector)
            } else {
                emitFallbackTail(collector, "（Eta 暂时不可用；失败回退已在 Eta 设置中关闭）")
            }
            return
        }
        XiaoAiActiveRun.set(started, bridge)
        try {
        val deadline = System.currentTimeMillis() + TOTAL_TIMEOUT_MS
        emittedText = false
        var first = true
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                if (!emittedText) collectNative(collector) else emitFallbackTail(collector, "（Eta 处理超时，已停止本次回复。）")
                return
            }
            val waitMs = if (first) FIRST_EVENT_TIMEOUT_MS.coerceAtMost(remaining) else remaining
            val ev = queue.poll(waitMs, TimeUnit.MILLISECONDS) ?: BridgeEvent.Timeout
            if (ev is BridgeEvent.Timeout) {
                if (!emittedText) {
                    if (XiaoAiBridgeHooks.fallbackEnabled()) {
                        log("XiaoAiBridge: eta timeout before output, fallback native")
                        collectNative(collector)
                    } else {
                        log("XiaoAiBridge: eta timeout before output, native fallback disabled")
                        emitFallbackTail(collector, "（Eta 处理超时；失败回退已在 Eta 设置中关闭）")
                    }
                } else {
                    emitFallbackTail(collector, "（Eta 处理超时，已停止本次回复。）")
                }
                return
            }
            first = false
            when (ev) {
                is BridgeEvent.Delta -> {
                    if (ev.thinking) {
                        emitThinking(collector, ev.text)
                    } else {
                        if (!emittedText && ev.text.isNotEmpty()) log("XiaoAiBridge: eta first text len=${ev.text.length}")
                        if (ev.text.isNotEmpty()) emittedText = true
                        emitText(collector, ev.text)
                    }
                }
                is BridgeEvent.ToolStart -> {
                    EtaTurnBus.offer(ToolCardEvent("tool_start", ev.name, ev.id, ev.args, "", true))
                    emitThinking(collector, "")
                }
                is BridgeEvent.ToolDone -> {
                    EtaTurnBus.offer(
                        ToolCardEvent(if (ev.success) "tool_done" else "tool_failed", ev.name, ev.id, "", ev.result, ev.success)
                    )
                    emitThinking(collector, "")
                }
                is BridgeEvent.Finished -> {
                    EtaTurnBus.closeOpenTools()
                    emitThinking(collector, "")
                    emitFinished(collector)
                    return
                }
                is BridgeEvent.Failed -> {
                    if (XiaoAiActiveRun.cancelled) {
                        log("XiaoAiBridge: eta run cancelled by user (${ev.reason})")
                        return
                    }
                    if (!emittedText) {
                        if (XiaoAiBridgeHooks.fallbackEnabled()) {
                            log("XiaoAiBridge: eta failed before output (${ev.reason}), fallback native")
                            collectNative(collector)
                        } else {
                            log("XiaoAiBridge: eta failed before output (${ev.reason}), native fallback disabled")
                            emitFallbackTail(collector, "（Eta 处理失败：${ev.reason}；失败回退已在 Eta 设置中关闭）")
                        }
                    } else {
                        emitFallbackTail(collector, "（Eta 暂时无法完成这次回复，请稍后再试。）")
                    }
                    return
                }
                is BridgeEvent.Timeout -> {
                }
            }
        }
        } finally {
            XiaoAiActiveRun.clear(started)
        }
    }

    private fun handleEvent(json: String?, queue: java.util.concurrent.LinkedBlockingQueue<BridgeEvent>) {
        if (json == null) return
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "block_delta" -> {
                val kind = obj.optString("kind")
                val delta = obj.optString("delta")
                if (kind == "thinking") queue.offer(BridgeEvent.Delta(true, delta))
                else if (kind == "text") queue.offer(BridgeEvent.Delta(false, delta))
            }
            "tool_started" -> {
                log("XiaoAiBridge: eta tool_started name=${obj.optString("name")} id=${obj.optString("toolCallId")}")
                queue.offer(
                    BridgeEvent.ToolStart(obj.optString("toolCallId"), obj.optString("name"), obj.optString("argsPreview"))
                )
            }
            "tool_finished" -> {
                log("XiaoAiBridge: eta tool_finished name=${obj.optString("name")} id=${obj.optString("toolCallId")} ok=${obj.optBoolean("success", true)}")
                queue.offer(
                    BridgeEvent.ToolDone(
                        obj.optString("toolCallId"),
                        obj.optString("name"),
                        obj.optString("resultSummary"),
                        obj.optBoolean("success", true),
                    )
                )
            }
            "run_finished" -> queue.offer(BridgeEvent.Finished)
            "run_failed" -> queue.offer(BridgeEvent.Failed(obj.optString("reason")))
        }
    }

    private fun emitFallbackTail(collector: Any, text: String) {
        emitText(collector, text)
        EtaTurnBus.closeOpenTools()
        emitThinking(collector, "")
        emitFinished(collector)
    }

    private fun emitText(collector: Any, text: String) {
        val ctor = targets.textCtor ?: return
        try {
            emit(collector, ctor.newInstance(text))
        } catch (_: Throwable) {
        }
    }

    private fun emitThinking(collector: Any, text: String) {
        val ctor = targets.thinkingCtor ?: return
        try {
            emit(collector, ctor.newInstance(text))
            if (text.isNotEmpty() && !thinkingLogged) {
                thinkingLogged = true
                log("XiaoAiBridge: thinking emitted len=${text.length} cls=${ctor.declaringClass.name}")
            }
        } catch (t: Throwable) {
            if (!thinkingErrorLogged) {
                thinkingErrorLogged = true
                log("XiaoAiBridge: thinking emit failed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun emitFinished(collector: Any) {
        val ctor = targets.finishedCtor
        if (ctor != null) {
            try {
                emit(collector, ctor.newInstance(targets.finishStop, false, emptySet<Any>(), false, 0))
            } catch (_: Throwable) {
            }
        }
        val usage = targets.usageCtor
        if (usage != null) {
            try {
                emit(collector, usage.newInstance(0L, 0L, 0L, 0L))
            } catch (_: Throwable) {
            }
        }
    }

    private fun emit(collector: Any, event: Any) {
        HostBridge.emitBlocking(collector, event, targets, hostContext)
    }

    private fun invokeNative(): Any? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Any?>()
        val proxyCont = HostBridge.continuationProxy(targets, hostContext) { result ->
            resultRef.set(result)
            latch.countDown()
        }
        val r = try {
            originalMethod.invoke(receiver, originalArgs[0], originalArgs[1], originalArgs[2], proxyCont)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
        if (r === HostBridge.suspended(targets)) {
            latch.await(30, TimeUnit.SECONDS)
            return HostBridge.resultValue(resultRef.get(), targets)
        }
        return r
    }

    private fun collectFlow(flow: Any, collector: Any) {
        val collect = targets.flowCollectMethod ?: return
        val latch = CountDownLatch(1)
        val proxyCont = HostBridge.continuationProxy(targets, hostContext) { latch.countDown() }
        val r = try {
            collect.invoke(flow, collector, proxyCont)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
        val suspended = r === HostBridge.suspended(targets)
        log("XiaoAiBridge: collectFlow flow=${flow.javaClass.name} suspended=$suspended")
        if (suspended) {
            val done = latch.await(60, TimeUnit.SECONDS)
            log("XiaoAiBridge: collectFlow done=$done")
        }
    }

    /** 降级：直接调用小爱原生 streamCompletion，把原生 Flow 原样转发给收集器。 */
    private fun collectNative(collector: Any) {
        val prev = NativeFallbackGuard.active.get()
        NativeFallbackGuard.active.set(true)
        NativeFallbackGuard.suppressUntil = System.currentTimeMillis() + 90_000L
        try {
            log("XiaoAiBridge: native fallback start")
            val nativeFlow = invokeNative()
            if (nativeFlow != null) {
                val anyEvent = java.util.concurrent.atomic.AtomicBoolean(false)
                val counting = HostBridge.countingCollector(targets, collector) { anyEvent.set(true) }
                collectFlow(nativeFlow, counting)
                log("XiaoAiBridge: native fallback done emitted=$emittedText any=${anyEvent.get()}")
                if (!anyEvent.get()) {
                    emitFallbackTail(collector, "（Eta 响应超时，小爱原生模型也没有返回内容，请稍后再试。）")
                }
            } else {
                log("XiaoAiBridge: native fallback no flow")
                if (!emittedText) {
                    emitFallbackTail(collector, "（Eta 暂时不可用，小爱原生模型也没有返回内容，请稍后再试。）")
                }
            }
        } catch (t: Throwable) {
            log("XiaoAiBridge: native fallback failed ${t.javaClass.simpleName}: ${t.message}")
            if (!emittedText) {
                try {
                    emitFallbackTail(collector, "（Eta 暂时不可用，小爱原生模型也没有返回内容，请稍后再试。）")
                } catch (_: Throwable) {
                }
            }
        } finally {
            if (prev == true) NativeFallbackGuard.active.set(true) else NativeFallbackGuard.active.remove()
        }
    }

    private companion object {
        const val FIRST_EVENT_TIMEOUT_MS = 45_000L
        const val TOTAL_TIMEOUT_MS = 600_000L
    }
}

/**
 * 包装 StreamingTurnExecutor.dispatch 返回的 Flow<OsbotResponse>：
 * 在每个原生响应转发前，把 EtaTurnBus 里待发的工具卡片事件（OsbotResponse.StreamingEvent）插进流里。
 */
internal object XiaoAiToolCardFlow {
    fun wrap(original: Any, targets: XiaoAiTargets, log: (String) -> Unit): Any? {
        val transform = targets.transformMethod ?: return original
        val lambda = HostBridge.function3(targets) { collector, value, continuation ->
            // 同样必须在宿主收集协程线程上同步 emit，否则触发 Flow invariant 异常。
            val context = HostBridge.contextOf(continuation)
            try {
                val cards = EtaTurnBus.drain()
                if (cards.isNotEmpty()) {
                    log("XiaoAiBridge: card drain size=${cards.size} kinds=${cards.joinToString(",") { it.kind + ":" + it.toolName }}")
                }
                // 先发工具事件（StreamingEvent tool_start/tool_done → 原生思考面板步骤「正在调用工具…」），
                // 再转发原生产出的值，避免随后的 reasoning_delta 把界面重置回「推理中」而吞掉工具步骤。
                for (card in cards) {
                    val event = buildStreamingEvent(card, targets, log) ?: continue
                    HostBridge.emitBlocking(collector, event, targets, context)
                }
                HostBridge.emitBlocking(collector, value, targets, context)
            } catch (t: Throwable) {
                log("XiaoAiBridge: card emit failed ${t.javaClass.simpleName}: ${t.message}")
            }
            Unit
        }
        return try {
            transform.invoke(null, original, lambda)
        } catch (t: Throwable) {
            log("XiaoAiBridge: wrap dispatch flow failed ${t.javaClass.simpleName}: ${t.message} " +
                t.stackTrace.take(14).joinToString(" | ") { "${it.className}.${it.methodName}:${it.lineNumber}" })
            original
        }
    }

    private fun buildStreamingEvent(card: ToolCardEvent, targets: XiaoAiTargets, log: (String) -> Unit): Any? {
        return try {
            val cl = targets.classLoader
            val jsonObjectCls = Class.forName("kotlinx.serialization.json.JsonObject", false, cl)
            val jsonPrimitiveCls = Class.forName("kotlinx.serialization.json.JsonPrimitive", false, cl)
            val stringCtor = runCatching { jsonPrimitiveCls.getConstructor(String::class.java) }.getOrNull()
            val primitiveFactory = targets.primitiveFactory ?: runCatching {
                Class.forName("kotlinx.serialization.json.JsonElementKt", false, cl).methods.firstOrNull {
                    it.name == "JsonPrimitive" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
                }
            }.getOrNull()
            log("XiaoAiBridge: jsonPrimitive ctor=${stringCtor != null} factory=${primitiveFactory != null}")
            fun primitive(text: String): Any {
                if (stringCtor != null) return stringCtor.newInstance(text)
                if (primitiveFactory != null) return primitiveFactory.invoke(null, text)
                throw NoSuchMethodException("JsonPrimitive(String)")
            }
            val map = LinkedHashMap<String, Any>()
            map["tool"] = primitive(card.toolName)
            map["tool_call_id"] = primitive(card.toolCallId)
            val eventType: String
            when (card.kind) {
                "tool_start" -> {
                    eventType = "tool_start"
                    map["arguments"] = primitive(card.argsPreview)
                }
                "tool_failed" -> {
                    eventType = "tool_failed"
                    map["error"] = primitive(card.resultSummary)
                }
                else -> {
                    eventType = "tool_done"
                    map["result"] = primitive(card.resultSummary)
                }
            }
            val payload = jsonObjectCls.getConstructor(Map::class.java).newInstance(map)
            val eventCls = Class.forName("com.aios.osbot.facade.OsbotResponse\$StreamingEvent", false, cl)
            val built = eventCls.getConstructor(String::class.java, jsonObjectCls).newInstance(eventType, payload)
            log("XiaoAiBridge: card built type=$eventType tool=${card.toolName}")
            built
        } catch (t: Throwable) {
            log("XiaoAiBridge: build card event failed ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }
}
