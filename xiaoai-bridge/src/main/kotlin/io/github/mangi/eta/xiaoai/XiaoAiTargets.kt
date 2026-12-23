package io.github.mangi.eta.xiaoai

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

internal data class StreamTarget(val clazz: Class<*>, val method: Method)
internal data class RouteTarget(val clazz: Class<*>, val submit: Method, val route: Method)

/**
 * 运行时发现小爱 8.3.50 的模型流入口、Flow 工具类与事件类。
 * 入口按 streamCompletion 方法签名定位；事件类按同一 dex 内的内部类组 + 构造器结构 + toString 自证识别。
 */
internal class XiaoAiTargets private constructor(
    val classLoader: ClassLoader,
    val streamTargets: List<StreamTarget>,
    val configClass: Class<*>?,
    val textCtor: Constructor<*>?,
    val thinkingCtor: Constructor<*>?,
    val finishedCtor: Constructor<*>?,
    val finishStop: Any?,
    val usageCtor: Constructor<*>?,
    val errorCtor: Constructor<*>?,
    val primitiveFactory: Method?,
    val placeholderFlag: Field?,
    val flowKtClass: Class<*>?,
    val flowMethod: Method?,
    val transformMethod: Method?,
    val flowInterface: Class<*>?,
    val flowCollectorInterface: Class<*>?,
    val flowCollectMethod: Method?,
    val emitMethod: Method?,
    val dispatchTargets: List<StreamTarget>,
    val llmAgentClassName: String?,
    val routeTargets: List<RouteTarget>,
    val modeHolderClassName: String?,
    val engineForceStop: Method? = null,
    val engineInterrupt: Method? = null,
) {
    companion object {
        private fun descriptorToName(desc: String): String =
            desc.removePrefix("L").removeSuffix(";").replace('/', '.')

        fun discover(classLoader: ClassLoader, apkPath: String, log: (String) -> Unit): XiaoAiTargets? {
            val classes = DexScanner.scanApk(apkPath)
            log("XiaoAiBridge: dex classes=${classes.size}")

            val streamClasses = classes.filter { c ->
                !c.isInterface && c.methods.any { m ->
                    m.name == "streamCompletion" && m.params.size == 4 &&
                        m.params[0] == "Ljava/util/List;" && m.params[1] == "Ljava/util/List;" &&
                        m.returnType == "Ljava/lang/Object;"
                }
            }
            val streamTargets = ArrayList<StreamTarget>()
            var configClass: Class<*>? = null
            for (c in streamClasses) {
                try {
                    val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                    val m = cls.declaredMethods.firstOrNull { it.name == "streamCompletion" && it.parameterCount == 4 }
                    if (m != null) {
                        m.isAccessible = true
                        streamTargets += StreamTarget(cls, m)
                        if (configClass == null) configClass = m.parameterTypes[2]
                    }
                } catch (_: Throwable) {
                }
            }
            log("XiaoAiBridge: stream classes=${streamTargets.map { it.clazz.name }}")

            var textCtor: Constructor<*>? = null
            var thinkingCtor: Constructor<*>? = null
            var finishedCtor: Constructor<*>? = null
            var finishStop: Any? = null
            var usageCtor: Constructor<*>? = null
            var errorCtor: Constructor<*>? = null

            val streamDex = streamClasses.map { it.dexIndex }.toSet()
            val innerGroups = classes
                .filter { it.dexIndex in streamDex && it.name.contains('$') && it.methods.any { m -> m.name == "<init>" } }
                .groupBy { it.name.substringBeforeLast('$') }
            for ((outer, group) in innerGroups) {
                val ctors = group.flatMap { c -> c.methods.filter { it.name == "<init>" }.map { c to it } }
                val single = ctors.filter { it.second.params == listOf("Ljava/lang/String;") }
                val two = ctors.filter { it.second.params == listOf("Ljava/lang/String;", "Ljava/lang/String;") }
                val three = ctors.filter { it.second.params == listOf("Ljava/lang/String;", "Ljava/lang/String;", "Lkotlinx/serialization/json/JsonObject;") }
                val fourLong = ctors.filter { it.second.params == listOf("J", "J", "J", "J") }
                val five = ctors.filter {
                    it.second.params.size == 5 && it.second.params[1] == "Z" &&
                        it.second.params[2] == "Ljava/util/Set;" && it.second.params[3] == "Z" && it.second.params[4] == "I"
                }
                val seven = ctors.filter {
                    it.second.params.size == 7 && it.second.params[0] == "Ljava/lang/String;" &&
                        it.second.params[1] == "Ljava/lang/Throwable;" && it.second.params[2] == "Ljava/lang/Integer;" &&
                        it.second.params[3] == "Ljava/lang/Long;"
                }
                if (single.size < 2 || two.size < 2 || three.isEmpty() || fourLong.isEmpty() || five.isEmpty() || seven.isEmpty()) continue
                log("XiaoAiBridge: event group outer=$outer single=${single.size} two=${two.size}")
                for ((c, _) in single) {
                    try {
                        val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                        val ctor = cls.constructors.firstOrNull { it.parameterCount == 1 && it.parameterTypes[0] == String::class.java }
                            ?: continue
                        val probe = ctor.newInstance("probe")
                        val s = probe.toString()
                        if (s.contains("ReasoningContent") || s.contains("ReasoningDelta")) thinkingCtor = ctor
                        else if (s.contains("TextDelta")) textCtor = ctor
                    } catch (_: Throwable) {
                    }
                }
                try {
                    val c = five.first().first
                    val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                    val ctor = cls.constructors.firstOrNull { it.parameterCount == 5 }
                    val enumCls = ctor?.parameterTypes?.getOrNull(0)
                    val stop = enumCls?.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == "STOP" }
                        ?: runCatching { enumCls?.getField("STOP")?.get(null) }.getOrNull()
                        ?: enumCls?.enumConstants?.firstOrNull()
                    finishedCtor = ctor
                    finishStop = stop
                } catch (_: Throwable) {
                }
                try {
                    val c = fourLong.first().first
                    val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                    usageCtor = cls.constructors.firstOrNull { it.parameterCount == 4 }
                } catch (_: Throwable) {
                }
                try {
                    val c = seven.first().first
                    val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                    errorCtor = cls.constructors.firstOrNull { it.parameterCount == 7 }
                } catch (_: Throwable) {
                }
                break
            }

            var flowKtClass: Class<*>? = null
            var flowInterfaceDesc: String? = null
            val flowKtSig = classes.filter { c ->
                val transform = c.methods.firstOrNull { m ->
                    m.name == "transform" && m.params.size == 2 &&
                        m.params[1] == "Lkotlin/jvm/functions/Function3;" && m.returnType == m.params[0]
                }
                transform != null && c.methods.any { m ->
                    m.name == "flow" && m.params.size == 1 &&
                        m.params[0] == "Lkotlin/jvm/functions/Function2;" && m.returnType == transform.params[0]
                }
            }.maxByOrNull { it.methods.size }
            val transformSig = flowKtSig?.methods?.firstOrNull {
                it.name == "transform" && it.params.size == 2 &&
                    it.params[1] == "Lkotlin/jvm/functions/Function3;" && it.returnType == it.params[0]
            }
            if (flowKtSig != null && transformSig != null) {
                flowKtClass = runCatching { Class.forName(descriptorToName(flowKtSig.name), false, classLoader) }.getOrNull()
                flowInterfaceDesc = transformSig.params[0]
            }
            val flowInterface = flowInterfaceDesc?.let { runCatching { Class.forName(descriptorToName(it), false, classLoader) }.getOrNull() }
            val collectMethod = flowInterface?.methods?.firstOrNull {
                // 宿主 APK 与模块各自打包了 kotlin.coroutines.Continuation，类对象不同，只能按名称匹配。
                it.name == "collect" && it.parameterCount == 2 &&
                    it.parameterTypes[1].name == "kotlin.coroutines.Continuation"
            }
            val collectorInterface = collectMethod?.parameterTypes?.getOrNull(0)
            val emitMethod = collectorInterface?.methods?.firstOrNull {
                it.name == "emit" && it.parameterCount == 2 && it.parameterTypes[0] == Any::class.java
            }?.apply { isAccessible = true }
            val flowMethod = flowKtClass?.methods?.firstOrNull {
                it.name == "flow" && it.parameterCount == 1 &&
                    it.parameterTypes[0].name == "kotlin.jvm.functions.Function2" &&
                    (flowInterface == null || it.returnType.name == flowInterface.name)
            }
            log("XiaoAiBridge: flowKt=${flowKtClass?.name} flowCandidates=${flowKtClass?.methods?.filter { it.name == "flow" }?.map { m -> m.parameterTypes.joinToString(",") { p -> p.name } + "->" + m.returnType.name }}")
            log("XiaoAiBridge: helpers emit=${emitMethod != null} collector=${collectorInterface?.name} collect=${collectMethod != null} collectorMethods=${collectorInterface?.methods?.take(14)?.map { m -> m.name + "(" + m.parameterTypes.joinToString(",") { it.name } + ")" }}")
            val transformMethod = flowKtClass?.methods?.firstOrNull {
                it.name == "transform" && it.parameterCount == 2 && flowInterface != null && it.parameterTypes[0] == flowInterface
            }

            val dispatchTargets = ArrayList<StreamTarget>()
            if (flowInterfaceDesc != null) {
                for (c in classes) {
                    if (c.isInterface) continue
                    val sig = c.methods.firstOrNull { m ->
                        m.name == "dispatch" && m.params.size == 1 && m.params[0].endsWith("\$SendStreaming;") &&
                            m.returnType == flowInterfaceDesc
                    } ?: continue
                    try {
                        val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                        val m = cls.declaredMethods.firstOrNull {
                            it.name == "dispatch" && it.parameterCount == 1 && it.parameterTypes[0].name.endsWith("\$SendStreaming")
                        }
                        if (m != null) {
                            m.isAccessible = true
                            dispatchTargets += StreamTarget(cls, m)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            val llmAgent = classes.firstOrNull { it.sourceFile?.contains("LlmAgent") == true }
                ?.let { descriptorToName(it.name) }

            val routeTargets = ArrayList<RouteTarget>()
            for (c in classes) {
                if (c.isInterface) continue
                c.methods.firstOrNull {
                    it.name == "sendToMiClaw" && it.params.size == 4 && it.params[0] == "Ljava/lang/String;"
                } ?: continue
                val submitSig = c.methods.firstOrNull {
                    it.name == "B" && it.params == listOf("Ljava/lang/String;", "Ljava/lang/String;") && it.returnType == "V"
                }
                val routeSig = c.methods.firstOrNull {
                    it.name == "D" && it.params.isEmpty() && it.returnType == "Z"
                } ?: c.methods.firstOrNull {
                    it.name == "C" && it.params.isEmpty() && it.returnType == "Z"
                }
                if (submitSig == null || routeSig == null) continue
                try {
                    val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                    val submit = cls.declaredMethods.firstOrNull {
                        it.name == submitSig.name && it.parameterCount == 2 &&
                            it.parameterTypes[0] == String::class.java && it.parameterTypes[1] == String::class.java
                    }
                    val route = cls.declaredMethods.firstOrNull {
                        it.name == routeSig.name && it.parameterCount == 0 && it.returnType == Boolean::class.javaPrimitiveType
                    }
                    if (submit != null && route != null) {
                        submit.isAccessible = true
                        route.isAccessible = true
                        routeTargets += RouteTarget(cls, submit, route)
                    }
                } catch (_: Throwable) {
                }
            }
            val modeHolder = classes.firstOrNull { c ->
                c.methods.any { it.name == "isExpectMode" && it.params.isEmpty() && it.returnType == "Z" }
            }?.let { descriptorToName(it.name) }
            log("XiaoAiBridge: routes=${routeTargets.map { it.clazz.name + "." + it.submit.name + "/" + it.route.name }} modeHolder=$modeHolder")

            // 宿主 kotlinx.serialization.json 的 JsonPrimitive(String) 工厂：R8 之后 file facade 类名被混淆（如 qb2.m），
            // 按「静态方法 JsonPrimitive(String) 返回 JsonPrimitive」签名发现，不写死混淆名。
            val primitiveFactory = classes.asSequence()
                .flatMap { c ->
                    c.methods.asSequence().filter { m ->
                        m.name == "JsonPrimitive" && m.params.size == 1 && m.params[0] == "Ljava/lang/String;" &&
                            m.returnType == "Lkotlinx/serialization/json/JsonPrimitive;"
                    }.map { c }
                }
                .distinct()
                .firstNotNullOfOrNull { c ->
                    runCatching {
                        val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                        cls.getMethod("JsonPrimitive", String::class.java).apply { isAccessible = true }
                    }.getOrNull()
                }
            log("XiaoAiBridge: primitiveFactory=${primitiveFactory?.declaringClass?.name}")

            // 小爱 UI 层 ToolInvocationMapper（z51.i.map）的 ToolCall placeholder 开关：R8 之后的 Kotlin object 形态——
            // 只有 static 字段（自引用实例 + 两个 static volatile boolean，默认 true 表示禁用卡片），没有自定义方法。
            // 开关为 true 时 map 直接丢弃 ToolCall 事件（"ToolCall placeholder disabled by flag"），不会生成 ToolCallItem 卡片指令。
            val placeholderFlag = classes.firstNotNullOfOrNull { c ->
                val fs = c.fields
                if (fs.isEmpty() || fs.any { (it.access and 0x0008) == 0 }) null
                else {
                    val bools = fs.filter { it.type == "Z" }
                    val selfRef = fs.any { it.type == c.name }
                    val plain = c.methods.none { it.name != "<init>" && it.name != "<clinit>" }
                    if (bools.size == 2 && selfRef && plain) runCatching {
                        val cls = Class.forName(descriptorToName(c.name), false, classLoader)
                        cls.getDeclaredField(bools[0].name).apply { isAccessible = true }
                    }.getOrNull() else null
                }
            }
            log("XiaoAiBridge: placeholderFlag=${placeholderFlag?.declaringClass?.name}.${placeholderFlag?.name}")

            // 打断/停止入口（小爱 MiClawEngine）：运行时按签名发现，不写死混淆类名。
            // forceStop(boolean,int) 覆盖停止按钮/停止播报/退出会话/新话题；interruptOngoingRequest(String) 覆盖语音打断。
            val engineSig = classes.firstOrNull { c ->
                c.methods.any {
                    it.name == "forceStop" && it.params == listOf("Z", "I") && it.returnType == "V"
                } && c.methods.any {
                    it.name == "interruptOngoingRequest" && it.params == listOf("Ljava/lang/String;") && it.returnType == "V"
                }
            }
            val engineCls = engineSig?.let {
                runCatching { Class.forName(descriptorToName(it.name), false, classLoader) }.getOrNull()
            }
            val engineForceStop = engineCls?.let {
                runCatching {
                    it.getDeclaredMethod(
                        "forceStop",
                        Boolean::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).apply { isAccessible = true }
                }.getOrNull()
            }
            val engineInterrupt = engineCls?.let {
                runCatching {
                    it.getDeclaredMethod("interruptOngoingRequest", String::class.java).apply { isAccessible = true }
                }.getOrNull()
            }
            log("XiaoAiBridge: engine=${engineCls?.name} forceStop=${engineForceStop != null} interrupt=${engineInterrupt != null}")

            return XiaoAiTargets(
                classLoader = classLoader,
                streamTargets = streamTargets,
                configClass = configClass,
                textCtor = textCtor,
                thinkingCtor = thinkingCtor,
                finishedCtor = finishedCtor,
                finishStop = finishStop,
                usageCtor = usageCtor,
                errorCtor = errorCtor,
                primitiveFactory = primitiveFactory,
                placeholderFlag = placeholderFlag,
                flowKtClass = flowKtClass,
                flowMethod = flowMethod,
                transformMethod = transformMethod,
                flowInterface = flowInterface,
                flowCollectorInterface = collectorInterface,
                flowCollectMethod = collectMethod?.apply { isAccessible = true },
                emitMethod = emitMethod,
                dispatchTargets = dispatchTargets,
                llmAgentClassName = llmAgent,
                routeTargets = routeTargets,
                modeHolderClassName = modeHolder,
                engineForceStop = engineForceStop,
                engineInterrupt = engineInterrupt,
            )
        }
    }
}
