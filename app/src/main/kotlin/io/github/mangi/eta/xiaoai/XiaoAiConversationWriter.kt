package io.github.mangi.eta.xiaoai

import android.content.Context
import android.util.Log
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.UserMessageUi
import io.github.mangi.eta.ui.state.AgentConversationStore
import io.github.mangi.eta.ui.state.AgentRunMessageProjector
import io.github.mangi.eta.ui.state.AgentRuntimeHistoryReducer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 把小爱接管的一轮 run 直接写进选中的主会话。
 *
 * 复用 Eta 界面自己的事件投影（AgentRunMessageProjector）与历史提交（AgentRuntimeHistoryReducer），
 * 因此思考块、工具调用/结果、正文与 checkpoint 与在 Eta 里发消息得到的是同一种数据；
 * 不写归档、不新建会话、不额外写纯正文副本。
 */
internal object XiaoAiConversationWriter {
    private const val LOG_TAG = "XiaoAiBridgeSvc"
    private const val DEFAULT_TITLE = "超级小爱常驻会话"
    private val writeMutex = Mutex()

    suspend fun persist(
        context: Context,
        conversationId: String,
        runId: String,
        prompt: String,
        events: List<AgentEvent>,
        result: AgentRuntimeWire.RunResult,
        effort: ReasoningEffort?,
    ) = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val base = AgentConversationStore.loadConversation(appContext, conversationId) ?: return@withContext
            if (runId in base.appliedRuntimeRunIds) return@withContext
            val effectiveEffort = effort ?: base.reasoningEffort
            val projector = AgentRunMessageProjector()
            val replayEpochMs = System.currentTimeMillis()
            var state = base.copy(
                input = "",
                isStreaming = true,
                thinkingEnabled = effectiveEffort.enablesReasoning,
                reasoningEffort = effectiveEffort,
                pendingImages = emptyList(),
                messages = base.messages +
                    UserMessageUi(id = "user-$runId", content = prompt) +
                    AgentMessageUi(id = "assistant-$runId", content = "", isStreaming = true, renderMarkdown = false),
            )
            for (event in events) {
                val projection = runCatching {
                    projector.projectEvent(
                        runId = runId,
                        event = event,
                        messages = state.messages,
                        liveTurnUsage = state.liveTurnUsage,
                        replayEpochMs = replayEpochMs,
                    )
                }.getOrNull() ?: continue
                state = state.copy(messages = projection.messages, liveTurnUsage = projection.liveTurnUsage)
            }
            val finalized = projector.finishContextCompaction(
                runId = runId,
                messages = projector.finalizeRun(runId, state.messages),
                detail = if (result.ok) {
                    appContext.getString(R.string.ui_misc_compaction_completed)
                } else {
                    result.error?.takeIf { it.isNotBlank() } ?: appContext.getString(R.string.ui_misc_compaction_failed)
                },
                failed = !result.ok,
            )
            state = state.copy(messages = finalized)

            if (result.contextSnapshotRef.isBlank()) {
                val outcome = AgentRuntimeHistoryReducer.apply(
                    state = state,
                    runId = runId,
                    additions = result.transcript,
                    snapshot = result.contextSnapshot,
                    retainPendingSupplements = !result.ok || result.contextSnapshot != null,
                )
                state = outcome.state
            } else if (runId !in state.appliedRuntimeRunIds) {
                state = state.copy(appliedRuntimeRunIds = state.appliedRuntimeRunIds + runId)
            }

            val stopped = result.error == "已停止" || result.error == "eta_status:stopped" ||
                result.error == "Stopped" || result.error == appContext.getString(R.string.runtime_err_stopped)
            val notice = when {
                result.ok && result.content.isNotBlank() -> null
                result.ok -> SystemNoticeCode.EmptyResult
                stopped -> SystemNoticeCode.Stopped
                else -> SystemNoticeCode.RuntimeFailed
            }
            val finalMessages = AgentRunMessageProjector.applyResult(
                runId = runId,
                messages = state.messages,
                content = result.content,
                notice = notice,
                detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
                pendingUsage = state.liveTurnUsage?.usage,
            )
            state = state.copy(messages = finalMessages, liveTurnUsage = null, isStreaming = false)

            val meta = EtaDatabase.get(appContext).conversationDao().conversationMetadataRow(conversationId)
            val now = System.currentTimeMillis()
            val firstLine = prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(20).orEmpty()
            val title = when {
                meta == null -> firstLine.ifBlank { DEFAULT_TITLE }
                meta.title.isBlank() || meta.title == DEFAULT_TITLE -> firstLine.ifBlank { meta.title }
                else -> meta.title
            }
            AgentConversationStore.saveConversationState(appContext, conversationId, state, title, now)
            Log.i(
                LOG_TAG,
                "persisted runId=$runId conversation=$conversationId messages=${state.messages.size} " +
                    "history=${state.history.size} ok=${result.ok}",
            )
        }
    }
}
