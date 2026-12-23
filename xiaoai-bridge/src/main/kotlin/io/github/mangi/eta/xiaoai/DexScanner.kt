package io.github.mangi.eta.xiaoai

import java.util.zip.ZipFile

/**
 * 轻量 DEX 表解析器：只读 string/type/proto/method/class_def 表，用来在小爱进程里
 * 按「方法名 + 参数签名」发现模型流入口、Flow 工具类与事件类，不依赖固定混淆类名。
 */
internal data class DexMethodSig(
    val name: String,
    val params: List<String>,
    val returnType: String,
    val codeOff: Int = 0,
)

internal data class DexClassSig(
    val name: String,
    val sourceFile: String?,
    val isInterface: Boolean,
    val dexIndex: Int,
    val methods: List<DexMethodSig>,
    val fields: List<DexFieldSig> = emptyList(),
)

internal data class DexFieldSig(
    val name: String,
    val type: String,
    val access: Int,
)

internal object DexScanner {
    private val WANTED = setOf(
        "streamCompletion", "dispatch", "transform", "flow", "sendToMiClaw", "isExpectMode", "JsonPrimitive",
        "forceStop", "interruptOngoingRequest",
    )

    fun scanApk(apkPath: String): List<DexClassSig> {
        val out = ArrayList<DexClassSig>()
        ZipFile(apkPath).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
                .toList()
            var dexIndex = 0
            for (entry in entries) {
                val bytes = try {
                    zip.getInputStream(entry).use { it.readBytes() }
                } catch (_: Throwable) {
                    null
                }
                if (bytes != null) {
                    try {
                        out += parseDex(bytes, dexIndex)
                    } catch (_: Throwable) {
                        // 单个 dex 结构异常不影响其它 dex。
                    }
                }
                dexIndex++
            }
        }
        return out
    }

    private fun u16(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or
            ((data[off + 1].toInt() and 0xFF) shl 8) or
            ((data[off + 2].toInt() and 0xFF) shl 16) or
            ((data[off + 3].toInt() and 0xFF) shl 24)

    private fun parseDex(data: ByteArray, dexIndex: Int): List<DexClassSig> {
        if (data.size < 112) return emptyList()
        if (data[0].toInt() != 'd'.code || data[1].toInt() != 'e'.code || data[2].toInt() != 'x'.code) {
            return emptyList()
        }
        val stringIdsSize = u32(data, 56)
        val stringIdsOff = u32(data, 60)
        val typeIdsSize = u32(data, 64)
        val typeIdsOff = u32(data, 68)
        val protoIdsSize = u32(data, 72)
        val protoIdsOff = u32(data, 76)
        val methodIdsSize = u32(data, 88)
        val methodIdsOff = u32(data, 92)
        val fieldIdsOff = u32(data, 84)
        val classDefsSize = u32(data, 96)
        val classDefsOff = u32(data, 100)
        if (stringIdsSize <= 0 || stringIdsOff <= 0 || typeIdsSize <= 0 || typeIdsOff <= 0 ||
            protoIdsSize <= 0 || protoIdsOff <= 0 || methodIdsSize <= 0 || methodIdsOff <= 0 ||
            classDefsSize <= 0 || classDefsOff <= 0
        ) {
            return emptyList()
        }
        val stringCache = HashMap<Int, String>()
        fun str(idx: Int): String {
            if (idx < 0 || idx >= stringIdsSize) return ""
            stringCache[idx]?.let { return it }
            val off = u32(data, stringIdsOff + idx * 4)
            if (off <= 0 || off >= data.size) return ""
            var p = off
            while (p < data.size && (data[p].toInt() and 0x80) != 0) p++
            p++
            val start = p
            while (p < data.size && data[p].toInt() != 0) p++
            val s = String(data, start, p - start, Charsets.UTF_8)
            stringCache[idx] = s
            return s
        }
        fun type(idx: Int): String {
            if (idx < 0 || idx >= typeIdsSize) return ""
            return str(u32(data, typeIdsOff + idx * 4))
        }
        fun protoParams(protoIdx: Int): List<String> {
            if (protoIdx < 0 || protoIdx >= protoIdsSize) return emptyList()
            val base = protoIdsOff + protoIdx * 12
            val paramsOff = u32(data, base + 8)
            if (paramsOff == 0) return emptyList()
            val size = u32(data, paramsOff)
            if (size < 0 || size > 64) return emptyList()
            val list = ArrayList<String>(size)
            for (i in 0 until size) list += type(u16(data, paramsOff + 4 + i * 2))
            return list
        }
        fun protoReturn(protoIdx: Int): String {
            if (protoIdx < 0 || protoIdx >= protoIdsSize) return ""
            return type(u32(data, protoIdsOff + protoIdx * 12 + 4))
        }

        val wanted = HashMap<Int, DexMethodSig>()
        val initProto = HashMap<Int, Int>()
        for (i in 0 until methodIdsSize) {
            val base = methodIdsOff + i * 8
            val name = str(u32(data, base + 4))
            val protoIdx = u16(data, base + 2)
            if (name == "<init>") {
                initProto[i] = protoIdx
            } else if (name in WANTED) {
                wanted[i] = DexMethodSig(name, protoParams(protoIdx), protoReturn(protoIdx))
            }
        }

        val out = ArrayList<DexClassSig>()
        for (i in 0 until classDefsSize) {
            val base = classDefsOff + i * 32
            val classIdx = u32(data, base)
            val access = u32(data, base + 4)
            val sourceIdx = u32(data, base + 16)
            val classDataOff = u32(data, base + 24)
            val name = type(classIdx)
            if (name.isEmpty()) continue
            val inner = name.indexOf('$') >= 0
            val sourceFile = if (sourceIdx == -1) null else str(sourceIdx)
            val keepClass = inner || sourceFile?.contains("LlmAgent") == true
            val methods = ArrayList<DexMethodSig>()
            val fields = ArrayList<DexFieldSig>()
            if (classDataOff != 0) {
                var p = classDataOff
                fun readU(): Int {
                    var result = 0
                    var shift = 0
                    while (p < data.size) {
                        val b = data[p++].toInt() and 0xFF
                        result = result or ((b and 0x7F) shl shift)
                        if ((b and 0x80) == 0) break
                        shift += 7
                    }
                    return result
                }
                val sf = readU()
                val inf = readU()
                val dm = readU()
                val vm = readU()
                // 静态字段：field_idx_diff 依次累加；字段表在 field_ids（class_idx u16 / type_idx u16 / name_idx u32）。
                var fieldIdx = 0
                repeat(sf) {
                    fieldIdx += readU()
                    val acc = readU()
                    val base = fieldIdsOff + fieldIdx * 8
                    fields += DexFieldSig(str(u32(data, base + 4)), type(u16(data, base + 2)), acc)
                }
                var instIdx = 0
                repeat(inf) {
                    instIdx += readU()
                    readU()
                }
                val raw = ArrayList<Pair<Int, Int>>()
                for (count in intArrayOf(dm, vm)) {
                    var methodIdx = 0
                    repeat(count) {
                        methodIdx += readU()
                        readU()
                        val codeOff = readU()
                        raw += methodIdx to codeOff
                    }
                }
                // 含 sendToMiClaw / isExpectMode 的类需要完整方法表（路由入口 B/D 是混淆短名）。
                val hasRouteAnchor = raw.any { (idx, _) ->
                    val name = wanted[idx]?.name
                    name == "sendToMiClaw" || name == "isExpectMode"
                }
                for ((methodIdx, codeOff) in raw) {
                    val sig = wanted[methodIdx]
                    if (sig != null) {
                        methods += sig.copy(codeOff = codeOff)
                    } else if (hasRouteAnchor) {
                        val base = methodIdsOff + methodIdx * 8
                        val name = str(u32(data, base + 4))
                        val protoIdx = u16(data, base + 2)
                        methods += DexMethodSig(name, protoParams(protoIdx), protoReturn(protoIdx), codeOff)
                    } else if (keepClass) {
                        val protoIdx = initProto[methodIdx]
                        if (protoIdx != null) {
                            methods += DexMethodSig("<init>", protoParams(protoIdx), protoReturn(protoIdx), codeOff)
                        }
                    }
                }
            }
            // Kotlin object 形态的 UI 开关（static volatile boolean）需要连同字段表一起保留。
            val hasStaticBoolFlag = fields.any { it.type == "Z" && (it.access and 0x0008) != 0 && (it.access and 0x0040) != 0 }
            if (keepClass || methods.isNotEmpty() || hasStaticBoolFlag) {
                out += DexClassSig(name, sourceFile, (access and 0x200) != 0, dexIndex, methods, fields)
            }
        }
        return out
    }
}
