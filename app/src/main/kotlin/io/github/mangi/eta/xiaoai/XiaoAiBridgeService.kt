package io.github.mangi.eta.xiaoai

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.util.Log
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.db.ConversationDao
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 小爱进程内 Hook 调用 Eta 本体 Agent 的 Binder 入口。
 *
 * 只把「一句用户输入」转成进程内 AgentRuntimeService.submitInProcess(...) 调用；
 * 不导出 AgentRuntimeService 的 Messenger，不经过 MiAIPlus 的 EtaBridge 协议。
 * 仅接受 com.miui.voiceassist（或 Eta 自身）UID 调用。
 *
 * 新版链路：
 * - 每次语音唤醒续同一个「小爱常驻会话」：读取该会话历史作为 request.history，完成后把
 *   Agent 返回的最终 transcript（含自动压缩后的历史）写回 checkpoint 与消息表；
 * - 提交前按小爱设置做难度路由（规则 → 判断模型 → 高效/低档思考强度），写进 handoff payload；
 * - 模型选择/提示词模式/压缩阈值由 Runtime 侧按同一份 RemotePreferences 应用；
 * - 取消：小爱停止/打断/退出时调用 cancelRun，准备阶段或运行中的 run 都会取消且不写回。
 */
class XiaoAiBridgeService : Service() {
    private val runtimeReady = CountDownLatch(1)
    private val cancelledRuns = ConcurrentHashMap.newKeySet<String>()

    private val bridge = object : IXiaoAiBridge.Stub() {
        override fun isReady(): Boolean {
            ensureCallerAllowed()
            return runCatching {
                runBlocking { RuntimeConfigRepository.xiaoAiRuntimeConfig() != null }
            }.getOrDefault(false)
        }

        override fun startRun(requestJson: String, callback: IXiaoAiRunCallback?): String {
            ensureCallerAllowed()
            val json = runCatching { JSONObject(requestJson) }
                .getOrElse { throw IllegalArgumentException("invalid request json") }
            val prompt = json.optString("prompt").trim()
            if (prompt.isEmpty()) throw IllegalArgumentException("empty prompt")
            val runId = json.optString("runId").takeIf { it.isNotBlank() } ?: ("xiaoai-" + UUID.randomUUID())
            // 立即返回 runId，配置读取/历史加载/难度判断/提交都在后台线程，避免阻塞小爱主线程。
            Thread({ runBlocking { runBridge(runId, prompt, callback) } }, "xiaoai-bridge-start").start()
            return runId
        }

        override fun cancelRun(runId: String) {
            ensureCallerAllowed()
            cancelledRuns.add(runId)
            runCatching { AgentRuntimeService.activeForBridge()?.cancelInProcess(runId) }
            log("cancel requested runId=$runId")
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 同进程绑定 AgentRuntimeService，确保主进程被小爱拉起时它已完成 onCreate（activeInstance 就绪）。
        val intent = Intent(this, AgentRuntimeService::class.java).setAction(AgentRuntimeWire.ACTION_BIND)
        runCatching {
            bindService(
                intent,
                object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        runtimeReady.countDown()
                    }

                    override fun onServiceDisconnected(name: ComponentName?) = Unit
                },
                BIND_AUTO_CREATE,
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != ACTION_BIND) return null
        return bridge
    }

    private suspend fun runBridge(runId: String, prompt: String, callback: IXiaoAiRunCallback?) {
        try {
            if (!runtimeReady.await(RUNTIME_BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Agent Runtime 尚未就绪")
            }
            val runtime = AgentRuntimeService.activeForBridge()
                ?: throw IllegalStateException("Agent Runtime 尚未就绪")
            val appContext = applicationContext
            val dao = EtaDatabase.get(appContext).conversationDao()
            val residentId = resolveResidentConversation(dao)
            val history = runCatching { readHistory(dao, residentId) }.getOrElse {
                log("read history failed ${it.javaClass.simpleName}: ${it.message}")
                emptyList()
            }
            val baseConfig = runCatching { RuntimeConfigRepository.xiaoAiRuntimeConfig() }.getOrNull()
            val decision = runCatching { XiaoAiDifficultyRouter.decide(prompt, baseConfig, ::log) }
                .getOrElse {
                    log("router failed ${it.javaClass.simpleName}: ${it.message}")
                    XiaoAiDifficultyRouter.Decision(null, null, "error")
                }
            if (cancelledRuns.remove(runId)) {
                log("cancelled before submit runId=$runId")
                return
            }
            val entryConfig = AgentModelClient.loadConfig()
            val conversationKey = if (runId.startsWith("xiaoai-")) runId else "xiaoai-$runId"
            val payload = AgentExternalArchivePayload(
                userText = prompt,
                conversationKey = conversationKey,
                title = prompt.take(40),
                xiaoaiEffort = decision.effort,
            ).toJson()
            val request = AgentRuntimeWire.RunRequest(
                runId = runId,
                prompt = prompt,
                config = entryConfig,
                images = emptyList(),
                history = history,
                modelSessionId = residentId,
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = "$conversationKey:$runId",
                    source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                    payload = payload,
                    dismissEntrySurfaceOnForegroundOperation = false,
                ),
            )
            log(
                "submit runId=$runId resident=$residentId history=${history.size} " +
                    "router=${decision.reason} score=${decision.score} effort=${decision.effort?.wireValue ?: "default"}",
            )
            runtime.submitInProcess(
                request = request,
                onEvent = { event ->
                    runCatching {
                        val json = XiaoAiBridgeCodec.eventToJson(event)
                        if (!event.javaClass.simpleName.startsWith("AssistantBlockDelta")) {
                            Log.i(LOG_TAG, "event ${event.javaClass.simpleName} runId=$runId")
                        }
                        callback?.onEvent(json)
                    }.onFailure {
                        Log.i(LOG_TAG, "onEvent failed ${it.javaClass.simpleName}: ${it.message}")
                    }
                },
                onResult = { result ->
                    cancelledRuns.remove(runId)
                    runCatching {
                        Log.i(LOG_TAG, "result ok=${result.ok} err=${result.error} runId=$runId")
                        callback?.onResult(XiaoAiBridgeCodec.resultToJson(result))
                    }.onFailure {
                        Log.i(LOG_TAG, "onResult failed ${it.javaClass.simpleName}: ${it.message}")
                    }
                    if (result.ok) {
                        Thread(
                            {
                                runCatching {
                                    runBlocking(Dispatchers.IO) {
                                        persistTurn(appContext, residentId, prompt, result)
                                    }
                                }.onFailure {
                                    Log.i(LOG_TAG, "persist turn failed ${it.javaClass.simpleName}: ${it.message}")
                                }
                            },
                            "xiaoai-bridge-persist",
                        ).start()
                    }
                },
            )
        } catch (t: Throwable) {
            cancelledRuns.remove(runId)
            Log.i(LOG_TAG, "startRun failed runId=$runId ${t.javaClass.simpleName}: ${t.message}")
            runCatching {
                val failed = JSONObject()
                    .put("runId", runId)
                    .put("ok", false)
                    .put("content", "")
                    .put("error", t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
                    .toString()
                callback?.onResult(failed)
            }
        }
    }

    private suspend fun resolveResidentConversation(dao: ConversationDao): String {
        val stored = XiaoAiConfig.string(Prefs.Keys.XIAOAI_RESIDENT_CONVERSATION_ID).trim()
        if (stored.isNotEmpty() && runCatching { dao.conversationMetadataRow(stored) }.getOrNull() != null) {
            return stored
        }
        if (stored.isNotEmpty()) {
            log("bound conversation $stored missing, recreating resident conversation")
        }
        val id = "xiaoai-resident-" + UUID.randomUUID().toString().take(8)
        val now = System.currentTimeMillis()
        dao.insertConversationRow(
            ConversationEntity(
                id = id,
                title = RESIDENT_DEFAULT_TITLE,
                thinkingEnabled = true,
                reasoningEffort = ReasoningEffort.DEFAULT.wireValue,
                historyJson = "[]",
                appliedRuntimeRunIdsJson = "[]",
                createdAt = now,
                updatedAt = now,
            ),
        )
        runCatching { dao.updateContextCheckpoint(id, "[]", "") }
        XiaoAiConfig.putString(Prefs.Keys.XIAOAI_RESIDENT_CONVERSATION_ID, id)
        log("created resident conversation $id")
        return id
    }

    private suspend fun readHistory(
        dao: ConversationDao,
        conversationId: String,
    ): List<AgentModelClient.ConversationMessage> {
        val checkpoint = dao.contextCheckpoint(conversationId)
        val history = decode(checkpoint?.historyJson)
        val journal = decode(checkpoint?.journalJson)
        val picked = history.ifEmpty { journal }
        if (picked.isNotEmpty()) return picked
        // 没有 checkpoint 的旧会话：从消息表按 sortIndex 还原纯文本历史。
        return runCatching {
            dao.messagesPage(conversationId, LEGACY_HISTORY_LIMIT, 0)
                .sortedBy { it.sortIndex }
                .filter { it.type == "user" || it.type == "assistant" }
                .map { AgentModelClient.ConversationMessage(role = it.type, content = it.content) }
        }.getOrDefault(emptyList())
    }

    private fun decode(raw: String?): List<AgentModelClient.ConversationMessage> =
        runCatching { AgentConversationCodec.decodeTranscript(raw) }.getOrDefault(emptyList())

    private suspend fun persistTurn(
        context: Context,
        conversationId: String,
        prompt: String,
        result: AgentRuntimeWire.RunResult,
    ) = withContext(Dispatchers.IO) {
        val dao = EtaDatabase.get(context).conversationDao()
        val meta = dao.conversationMetadataRow(conversationId) ?: return@withContext
        val now = System.currentTimeMillis()
        val reply = result.content.trim()
        val start = dao.nextMessageIndex(conversationId)
        val userId = UUID.randomUUID().toString()
        val assistantId = UUID.randomUUID().toString()
        val rows = buildList {
            add(
                ConversationMessageEntity(
                    id = userId,
                    conversationId = conversationId,
                    sortIndex = start,
                    type = "user",
                    content = prompt,
                ),
            )
            add(
                ConversationMessageEntity(
                    id = assistantId,
                    conversationId = conversationId,
                    sortIndex = start + 1,
                    type = "assistant",
                    content = reply,
                    renderMarkdown = true,
                ),
            )
        }
        dao.insertMessages(rows)

        // Agent 返回的最终 transcript（含压缩后的投影）优先；为空时退回旧历史 + 本轮问答。
        val transcript = result.transcript.filter { it.role != "system" && it.role != "developer" }
        val nextHistory = if (transcript.isNotEmpty()) {
            transcript
        } else {
            val checkpoint = dao.contextCheckpoint(conversationId)
            val old = decode(checkpoint?.historyJson).ifEmpty { decode(checkpoint?.journalJson) }
            old + listOf(
                AgentModelClient.ConversationMessage(role = "user", content = prompt, messageId = userId),
                AgentModelClient.ConversationMessage(role = "assistant", content = reply, messageId = assistantId),
            )
        }
        val encoded = AgentConversationCodec.encodeConversationCheckpoint(nextHistory)
        dao.updateContextCheckpoint(conversationId, encoded, encoded)

        val title = if (meta.title == RESIDENT_DEFAULT_TITLE || meta.title.isBlank()) {
            prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(20) ?: meta.title
        } else {
            meta.title
        }
        dao.updateConversationTitle(conversationId, title, now, meta.isPinned, meta.projectId)
        log("persisted turn resident=$conversationId history=${nextHistory.size} replyChars=${reply.length}")
    }

    private fun ensureCallerAllowed() {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return
        val expected = runCatching { packageManager.getPackageUid(XIAOAI_PACKAGE, 0) }.getOrDefault(-1)
        if (uid != expected) throw SecurityException("caller uid $uid is not allowed to use XiaoAi bridge")
    }

    private fun log(message: String) {
        Log.i(LOG_TAG, message)
    }

    companion object {
        const val ACTION_BIND = "io.github.mangi.eta.xiaoai.BIND"
        private const val LOG_TAG = "XiaoAiBridgeSvc"
        private const val XIAOAI_PACKAGE = "com.miui.voiceassist"
        private const val RUNTIME_BIND_TIMEOUT_MS = 4000L
        private const val RESIDENT_DEFAULT_TITLE = "超级小爱常驻会话"
        private const val LEGACY_HISTORY_LIMIT = 4000
    }
}
