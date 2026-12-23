package io.github.mangi.eta.xiaoai

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import org.json.JSONObject

/**
 * 把 Eta 的进程内 Agent 事件编码为 JSON 字符串，经 AIDL 回调送到小爱进程。
 * 小爱侧由 XiaoAiStreamSession 解码成原生流式事件 / 工具卡片。
 */
internal object XiaoAiBridgeCodec {
    fun eventToJson(event: AgentEvent): String = when (event) {
        is AgentEvent.RunStarted -> JSONObject()
            .put("type", "run_started")
            .put("toolCount", event.toolCount)
            .toString()

        is AgentEvent.RoundStarted -> JSONObject()
            .put("type", "round_started")
            .put("round", event.round)
            .toString()

        is AgentEvent.AssistantBlockStart -> JSONObject()
            .put("type", "block_start")
            .put("round", event.round)
            .put("kind", event.kind.name.lowercase())
            .put("index", event.index)
            .putOpt("name", event.name)
            .toString()

        is AgentEvent.AssistantBlockDelta -> JSONObject()
            .put("type", "block_delta")
            .put("round", event.round)
            .put("kind", event.kind.name.lowercase())
            .put("index", event.index)
            .put("delta", event.delta)
            .toString()

        is AgentEvent.AssistantBlockEnd -> JSONObject()
            .put("type", "block_end")
            .put("round", event.round)
            .put("kind", event.kind.name.lowercase())
            .put("index", event.index)
            .putOpt("replacement", event.replacementContent)
            .put("contentChars", event.contentChars)
            .toString()

        is AgentEvent.ToolStarted -> JSONObject()
            .put("type", "tool_started")
            .put("round", event.round)
            .put("toolCallId", event.toolCallId)
            .put("name", event.name)
            .put("argsPreview", event.argsPreview)
            .toString()

        is AgentEvent.ToolFinished -> JSONObject()
            .put("type", "tool_finished")
            .put("round", event.round)
            .put("toolCallId", event.toolCallId)
            .put("name", event.name)
            .put("resultSummary", event.resultSummary)
            .putOpt("success", event.success)
            .toString()

        is AgentEvent.HostedToolStarted -> JSONObject()
            .put("type", "tool_started")
            .put("round", event.round)
            .put("toolCallId", event.toolCallId)
            .put("name", event.name)
            .put("argsPreview", "")
            .toString()

        is AgentEvent.HostedToolFinished -> JSONObject()
            .put("type", "tool_finished")
            .put("round", event.round)
            .put("toolCallId", event.toolCallId)
            .put("name", event.name)
            .put("resultSummary", "")
            .put("success", event.success)
            .toString()

        is AgentEvent.RunFinished -> JSONObject()
            .put("type", "run_finished")
            .put("round", event.round)
            .put("contentChars", event.contentChars)
            .toString()

        is AgentEvent.RunFailed -> JSONObject()
            .put("type", "run_failed")
            .put("reason", event.reason)
            .toString()

        else -> JSONObject().put("type", "other").toString()
    }

    fun resultToJson(result: AgentRuntimeWire.RunResult): String = JSONObject()
        .put("runId", result.runId)
        .put("ok", result.ok)
        .put("content", result.content)
        .putOpt("error", result.error)
        .toString()
}
