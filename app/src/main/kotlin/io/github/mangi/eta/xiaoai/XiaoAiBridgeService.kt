package io.github.mangi.eta.xiaoai

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Process
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 小爱进程内 Hook 调用 Eta 本体 Agent 的 Binder 入口。
 *
 * 只把「一句用户输入」转成进程内 AgentRuntimeService.submitInProcess(...) 调用；
 * 不导出 AgentRuntimeService 的 Messenger，不经过 MiAIPlus 的 EtaBridge 协议。
 * 仅接受 com.miui.voiceassist（或 Eta 自身）UID 调用。
 */
class XiaoAiBridgeService : Service() {
    private val runtimeReady = CountDownLatch(1)

    private val bridge = object : IXiaoAiBridge.Stub() {
        override fun isReady(): Boolean {
            ensureCallerAllowed()
            return runCatching {
                kotlinx.coroutines.runBlocking { RuntimeConfigRepository.currentRuntimeConfig() != null }
            }.getOrDefault(false)
        }

        override fun startRun(requestJson: String, callback: IXiaoAiRunCallback?): String {
            ensureCallerAllowed()
            val json = runCatching { JSONObject(requestJson) }
                .getOrElse { throw IllegalArgumentException("invalid request json") }
            val prompt = json.optString("prompt").trim()
            if (prompt.isEmpty()) throw IllegalArgumentException("empty prompt")
            val runId = json.optString("runId").takeIf { it.isNotBlank() } ?: ("xiaoai-" + UUID.randomUUID())
            if (!runtimeReady.await(RUNTIME_BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Agent Runtime 尚未就绪")
            }
            val runtime = AgentRuntimeService.activeForBridge()
                ?: throw IllegalStateException("Agent Runtime 尚未就绪")
            // 入口 config：工具开关沿用语音入口默认值；真实模型与凭据由 Runtime 侧按 eta_voice 规则替换。
            val config = AgentModelClient.loadConfig()
            val conversationKey = if (runId.startsWith("xiaoai-")) runId else "xiaoai-$runId"
            val payload = AgentExternalArchivePayload(
                userText = prompt,
                conversationKey = conversationKey,
                title = prompt.take(40),
            ).toJson()
            val request = AgentRuntimeWire.RunRequest(
                runId = runId,
                prompt = prompt,
                config = config,
                images = emptyList(),
                history = emptyList(),
                modelSessionId = conversationKey,
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = "$conversationKey:$runId",
                    source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                    payload = payload,
                    dismissEntrySurfaceOnForegroundOperation = false,
                ),
            )
            runtime.submitInProcess(
                request = request,
                onEvent = { event ->
                    runCatching {
                        val json = XiaoAiBridgeCodec.eventToJson(event)
                        if (!event.javaClass.simpleName.startsWith("AssistantBlockDelta")) {
                            android.util.Log.i("XiaoAiBridgeSvc", "event ${event.javaClass.simpleName}")
                        }
                        callback?.onEvent(json)
                    }.onFailure {
                        android.util.Log.i("XiaoAiBridgeSvc", "onEvent failed ${it.javaClass.simpleName}: ${it.message}")
                    }
                },
                onResult = { result ->
                    runCatching {
                        android.util.Log.i("XiaoAiBridgeSvc", "result ok=${result.ok} err=${result.error}")
                        callback?.onResult(XiaoAiBridgeCodec.resultToJson(result))
                    }.onFailure {
                        android.util.Log.i("XiaoAiBridgeSvc", "onResult failed ${it.javaClass.simpleName}: ${it.message}")
                    }
                },
            )
            return runId
        }

        override fun cancelRun(runId: String) {
            ensureCallerAllowed()
            AgentRuntimeService.activeForBridge()?.cancelInProcess(runId)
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

    private fun ensureCallerAllowed() {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return
        val expected = runCatching { packageManager.getPackageUid(XIAOAI_PACKAGE, 0) }.getOrDefault(-1)
        if (uid != expected) throw SecurityException("caller uid $uid is not allowed to use XiaoAi bridge")
    }

    companion object {
        const val ACTION_BIND = "io.github.mangi.eta.xiaoai.BIND"
        private const val XIAOAI_PACKAGE = "com.miui.voiceassist"
        private const val RUNTIME_BIND_TIMEOUT_MS = 4000L
    }
}
