package io.github.mangi.eta.xiaoai

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 小爱进程与 Eta 主进程之间的桥接协议常量（AIDL 生成类在 io.github.mangi.eta.xiaoai 包）。 */
internal object XiaoAiBridgeProtocol {
    const val ETA_PACKAGE = "io.github.mangi.eta"
    const val ACTION_BIND = "io.github.mangi.eta.xiaoai.BIND"
    const val SERVICE_CLASS = "io.github.mangi.eta.xiaoai.XiaoAiBridgeService"

    // AIDL 回调事件 type 字段。
    const val EVENT_RUN_STARTED = "run_started"
    const val EVENT_ROUND_STARTED = "round_started"
    const val EVENT_BLOCK_START = "block_start"
    const val EVENT_BLOCK_DELTA = "block_delta"
    const val EVENT_BLOCK_END = "block_end"
    const val EVENT_TOOL_STARTED = "tool_started"
    const val EVENT_TOOL_FINISHED = "tool_finished"
    const val EVENT_RUN_FINISHED = "run_finished"
    const val EVENT_RUN_FAILED = "run_failed"
}

/**
 * 在小爱进程里以小爱自身 UID 绑定 Eta 的 XiaoAiBridgeService。
 * 连接按进程缓存；断连后下次调用自动重连。
 */
internal class EtaBridgeClient(private val context: Context) {
    @Volatile
    private var bridge: IXiaoAiBridge? = null

    private val lock = Any()

    fun get(timeoutMs: Long = 1200L): IXiaoAiBridge? {
        bridge?.let { current ->
            if (runCatching { current.asBinder().isBinderAlive }.getOrDefault(false)) return current
        }
        synchronized(lock) {
            bridge?.let { current ->
                if (runCatching { current.asBinder().isBinderAlive }.getOrDefault(false)) return current
            }
            val intent = Intent(XiaoAiBridgeProtocol.ACTION_BIND).setComponent(
                ComponentName(XiaoAiBridgeProtocol.ETA_PACKAGE, XiaoAiBridgeProtocol.SERVICE_CLASS),
            )
            // 小爱进程里 Eta 可能处于 cached/frozen 甚至已被回收：单次绑定后保持连接等待回调
            // （onServiceConnected 在服务创建/进程拉起后才到达，中途解绑会取消这次连接）。
            // 只有整段等待超时才解绑重试一次。
            for (attempt in 0 until 2) {
                val latch = CountDownLatch(1)
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        try {
                            bridge = IXiaoAiBridge.Stub.asInterface(service)
                            android.util.Log.i("XiaoAiBridgeDiag", "connected binder=${service != null} iface=${bridge != null}")
                        } catch (t: Throwable) {
                            android.util.Log.i("XiaoAiBridgeDiag", "asInterface failed ${t.javaClass.name}: ${t.message}")
                        }
                        latch.countDown()
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        android.util.Log.i("XiaoAiBridgeDiag", "onServiceDisconnected")
                        bridge = null
                    }

                    override fun onBindingDied(name: ComponentName?) {
                        android.util.Log.i("XiaoAiBridgeDiag", "onBindingDied")
                        bridge = null
                    }
                }
                val bound = runCatching { context.bindService(intent, connection, Context.BIND_AUTO_CREATE) }
                    .onFailure { android.util.Log.i("XiaoAiBridgeDiag", "bindService threw ${it.javaClass.name}: ${it.message}") }
                    .getOrDefault(false)
                if (!bound) {
                    android.util.Log.i("XiaoAiBridgeDiag", "attempt=$attempt bindService returned false")
                    continue
                }
                val totalWaitMs = maxOf(timeoutMs, 2000L) * 6
                val got = latch.await(totalWaitMs, TimeUnit.MILLISECONDS)
                val current = bridge
                android.util.Log.i("XiaoAiBridgeDiag", "attempt=$attempt bound=$bound got=$got iface=${current != null} waited=${totalWaitMs}ms")
                if (current != null) return current
                runCatching { context.unbindService(connection) }
            }
            return null
        }
    }
}
