package io.github.mangi.eta.xiaoai

/**
 * 超级小爱三种对话模式（自动 / 快速 / 专家）下的接管决策。
 *
 * - EXPERT：原生路由本来就走 MiClaw，返回 null 表示不干预（随后在模型流入口被接管为 Eta）。
 * - QUICK：保留小爱原生，返回 null 表示不干预。
 * - AUTO：由用户可编辑的规则决定是否强制走 MiClaw（专家路径 → Eta）。
 *
 * 规则文本每行一条：`eta <正则>` 或 `native <正则>`（也接受 `eta:`/`native:`/`eta=`/`native=` 分隔；
 * 先命中先生效，`#` 开头为注释）；
 * 全部未命中时默认由 Eta 接管（返回 true）。
 */
internal object XiaoAiRouteRules {
    private val etaPrefix = Regex("(?i)^eta(?![a-zA-Z])")

    /** 用户以 eta 开头（不区分大小写）显式点名 Eta：优先级高于规则表与模式默认。 */
    fun hasEtaPrefix(query: String?): Boolean {
        val q = query?.trimStart() ?: return false
        return etaPrefix.containsMatchIn(q)
    }

    /** 去掉句首的 eta 触发词与紧随的分隔符，得到真正要问 Eta 的内容。 */
    fun stripEtaPrefix(query: String): String {
        val t = query.trim()
        val m = etaPrefix.find(t) ?: return query
        val rest = t.substring(m.range.last + 1).trimStart(' ', '\t', '\n', '，', ',', '：', ':', '、')
        return rest.ifBlank { t }
    }

    fun decide(modeName: String?, query: String?, rulesText: String): Boolean? {
        val eta = hasEtaPrefix(query)
        return when (modeName?.uppercase()) {
            "EXPERT" -> null
            "QUICK" -> if (eta) true else null
            "AUTO" -> if (eta) true else decideAuto(query, rulesText)
            else -> null
        }
    }

    fun decideAuto(query: String?, rulesText: String): Boolean {
        val q = query ?: ""
        if (hasEtaPrefix(q)) return true
        for (raw in rulesText.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val sep = line.indexOfFirst { it == ' ' || it == '\t' || it == ':' || it == '：' || it == '=' }
            if (sep <= 0) continue
            val action = line.substring(0, sep).trim().lowercase()
            val pattern = line.substring(sep + 1).trim().trim(':', '：', '=', ' ', '\t')
            if (pattern.isEmpty()) continue
            val hit = try {
                Regex(pattern).containsMatchIn(q)
            } catch (_: Throwable) {
                false
            }
            if (!hit) continue
            return when (action) {
                "native", "放行", "原生" -> false
                "eta", "接管" -> true
                else -> continue
            }
        }
        return true
    }
}
