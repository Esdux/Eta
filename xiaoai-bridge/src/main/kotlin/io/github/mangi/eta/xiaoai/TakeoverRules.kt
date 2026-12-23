package io.github.mangi.eta.xiaoai

/**
 * 接管分流规则，设计照搬 zafiro 的 RuntimeTakeoverSettings / TakeoverResolver：
 * - 默认目标 + 有序规则列表；规则按顺序检查，首个命中生效；
 * - 每条规则可带多条 pattern，命中任意一条即生效；
 * - pattern 按正则解释，正则非法时回落为不区分大小写的包含匹配。
 *
 * 与 zafiro 的差异只在默认值：这里内置了「系统指令放行原生」规则，默认目标为 ETA，
 * 让超级小爱的普通对话交给 Eta，而手电、闹钟等短系统指令仍由小爱原生秒回。
 */
enum class TakeoverTarget { NATIVE, ETA }

data class TakeoverRule(
    val id: String,
    val name: String,
    val target: TakeoverTarget,
    val patterns: List<String>,
    val enabled: Boolean = true,
)

data class TakeoverSettings(
    val defaultTarget: TakeoverTarget,
    val rules: List<TakeoverRule>,
)

data class TakeoverDecision(
    val target: TakeoverTarget,
    val ruleId: String? = null,
    val ruleName: String? = null,
)

object TextPatternMatcher {
    fun matchesAny(text: String, patterns: List<String>): Boolean =
        patterns.any { pattern -> matches(text, pattern) }

    fun matches(text: String, pattern: String): Boolean {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty() || text.isEmpty()) return false
        return try {
            Regex(trimmed).find(text)?.value?.isNotEmpty() == true
        } catch (_: IllegalArgumentException) {
            text.contains(trimmed, ignoreCase = true)
        }
    }
}

object TakeoverResolver {
    fun resolve(query: String, settings: TakeoverSettings = TakeoverRules.defaults): TakeoverDecision {
        val matched = settings.rules.firstOrNull { rule ->
            rule.enabled && TextPatternMatcher.matchesAny(query, rule.patterns)
        }
        return if (matched == null) {
            TakeoverDecision(settings.defaultTarget)
        } else {
            TakeoverDecision(matched.target, matched.id, matched.name)
        }
    }
}

object TakeoverRules {
    /**
     * 内置规则：顺序即优先级。系统指令类放行小爱原生；其余默认交给 Eta。
     * 规则来自 zafiro 文档列出的放行场景（天气/闹钟/手电筒/倒计时/电话/亮度音量/导航）。
     */
    val defaults: TakeoverSettings = TakeoverSettings(
        defaultTarget = TakeoverTarget.ETA,
        rules = listOf(
            TakeoverRule(
                id = "system_flashlight",
                name = "手电筒",
                target = TakeoverTarget.NATIVE,
                patterns = listOf("手电(筒)?", "(打开|关闭|开|关).{0,4}照明"),
            ),
            TakeoverRule(
                id = "system_alarm",
                name = "闹钟",
                target = TakeoverTarget.NATIVE,
                patterns = listOf("闹钟", "叫我起床", "(定|设).{0,8}闹钟", "(明早|明天|今天).{0,8}点.{0,6}叫我"),
            ),
            TakeoverRule(
                id = "system_timer",
                name = "倒计时",
                target = TakeoverTarget.NATIVE,
                patterns = listOf("倒计时", "计时器", "定时(关闭|打开|关机)", "\\d+.{0,4}分钟后(提醒|叫我|关闭)"),
            ),
            TakeoverRule(
                id = "system_call",
                name = "电话",
                target = TakeoverTarget.NATIVE,
                patterns = listOf("打电话", "拨打", "呼叫", "致电", "给.{1,12}打.{0,2}电话"),
            ),
            TakeoverRule(
                id = "system_weather",
                name = "天气",
                target = TakeoverTarget.NATIVE,
                patterns = listOf("天气", "气温", "下雨", "下雪", "空气质量", "多少度", "穿什么"),
            ),
            TakeoverRule(
                id = "system_volume_brightness",
                name = "亮度与音量",
                target = TakeoverTarget.NATIVE,
                patterns = listOf("亮度", "音量", "静音", "大声点", "小点声", "响一点", "(调低|调高|增大|减小).{0,4}(亮度|音量)"),
            ),
            TakeoverRule(
                id = "system_navigation",
                name = "导航",
                target = TakeoverTarget.NATIVE,
                patterns = listOf("导航", "怎么去", "开车去", "步行去", "坐公交", "路线"),
            ),
            TakeoverRule(
                id = "system_reminder",
                name = "提醒与日程",
                target = TakeoverTarget.NATIVE,
                patterns = listOf("提醒我", "备忘录", "日程", "设.{0,4}(提醒|日程)"),
            ),
            TakeoverRule(
                id = "system_device_switch",
                name = "设备开关",
                target = TakeoverTarget.NATIVE,
                patterns = listOf(
                    "(打开|关闭|开启|关掉).{0,4}(蓝牙|Wi-?Fi|热点|飞行模式|省电模式|移动数据)",
                    "(打开|关闭|开启|关掉).{0,4}(手电|相机|闹钟|计时器)",
                ),
            ),
        ),
    )
}
