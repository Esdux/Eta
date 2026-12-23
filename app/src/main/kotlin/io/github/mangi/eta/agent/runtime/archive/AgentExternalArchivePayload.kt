package io.github.mangi.eta.agent.runtime.archive

import io.github.mangi.eta.data.model.ReasoningEffort
import org.json.JSONObject

/**
 * Generic handoff payload for runs initiated outside the first-party Agent UI.
 *
 * Entry adapters may include their own opaque adapter payload, but the core UI
 * only reads the archive fields below. This keeps app-specific adapter details
 * out of the Agent conversation model.
 */
internal data class AgentExternalArchivePayload(
    val userText: String,
    val conversationKey: String,
    val title: String,
    val thinkingEnabled: Boolean? = null,
    val reasoningEffort: ReasoningEffort? = null,
    /** 小爱难度路由为本次 run 选定的思考强度（入口不覆盖模型，由 Runtime 侧应用）。 */
    val xiaoaiEffort: ReasoningEffort? = null,
    /**
     * 小爱接管直接写入的主会话 ID。非空时这次 run 的消息由入口直接写进该会话，
     * Runtime 不再归档，也不生成新的归档会话。
     */
    val targetConversationId: String? = null,
    val adapterPayload: JSONObject = JSONObject(),
) {
    fun toJson(): String =
        JSONObject()
            .put("type", TYPE)
            .put("version", VERSION)
            .put("userText", userText)
            .put("conversationKey", conversationKey)
            .put("title", title)
            .also { json ->
                (thinkingEnabled ?: reasoningEffort?.enablesReasoning)
                    ?.let { json.put("thinkingEnabled", it) }
                reasoningEffort?.let { json.put("reasoningEffort", it.wireValue) }
                xiaoaiEffort?.let { json.put("xiaoaiEffort", it.wireValue) }
                targetConversationId?.takeIf { it.isNotBlank() }?.let { json.put("targetConversationId", it) }
                if (adapterPayload.length() > 0) {
                    json.put("adapterPayload", adapterPayload)
                }
            }
            .toString()

    companion object {
        private const val TYPE = "external_archive"
        private const val VERSION = 1

        fun from(raw: String): AgentExternalArchivePayload? =
            runCatching {
                val json = JSONObject(raw)
                if (json.optString("type") != TYPE) return null
                AgentExternalArchivePayload(
                    userText = json.optString("userText"),
                    conversationKey = json.optString("conversationKey"),
                    title = json.optString("title"),
                    thinkingEnabled = if (json.has("thinkingEnabled") && !json.isNull("thinkingEnabled")) {
                        json.optBoolean("thinkingEnabled")
                    } else {
                        null
                    },
                    reasoningEffort = if (json.has("reasoningEffort") && !json.isNull("reasoningEffort")) {
                        ReasoningEffort.fromWireValue(json.optString("reasoningEffort"))
                            ?: ReasoningEffort.DEFAULT
                    } else {
                        null
                    },
                    xiaoaiEffort = if (json.has("xiaoaiEffort") && !json.isNull("xiaoaiEffort")) {
                        ReasoningEffort.fromWireValue(json.optString("xiaoaiEffort"))
                            ?: ReasoningEffort.DEFAULT
                    } else {
                        null
                    },
                    targetConversationId = json.optString("targetConversationId").takeIf { it.isNotBlank() },
                    adapterPayload = json.optJSONObject("adapterPayload") ?: JSONObject(),
                )
            }.getOrNull()?.takeIf { payload ->
                payload.userText.isNotBlank() && payload.conversationKey.isNotBlank()
            }
    }
}
