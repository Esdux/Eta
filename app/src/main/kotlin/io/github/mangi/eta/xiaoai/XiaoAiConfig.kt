package io.github.mangi.eta.xiaoai

import android.content.SharedPreferences
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.config.Prefs
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 超级小爱配置。
 *
 * 小爱进程里的 Hook 只能读取 LSPosed RemotePreferences，所以只有 Hook 自己用到的键
 * （接管开关、自动模式规则、失败回退开关）保存在 RemotePreferences（eta_prefs）；
 * 其余设置（主会话 ID、专属模型、提示词、难度路由、压缩阈值）全部读写 Eta 本地的
 * Agent 配置（eta_agent_preferences），设置页、桥接服务与 Runtime 共享同一份数据。
 */
internal object XiaoAiConfig {
    /** 仅这些键需要暴露给小爱进程的 Hook。 */
    private val HOOK_KEYS = setOf(
        Prefs.Keys.XIAOAI_BRIDGE_TAKEOVER,
        Prefs.Keys.XIAOAI_AUTO_MODE_RULES,
        Prefs.Keys.XIAOAI_FALLBACK_ON_ERROR,
    )

    private val migrated = AtomicBoolean(false)

    /** 给小爱进程 Hook 读取的 RemotePreferences（设置页监听也用它）。 */
    fun prefs(): SharedPreferences? =
        runCatching { Prefs.remotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull()
            ?: runCatching { Prefs.cachedRemotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull()
            ?: Prefs.localAgentPreferences()

    private fun hookWritablePrefs(): SharedPreferences? =
        runCatching { Prefs.remotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull()
            ?: Prefs.localAgentPreferences()

    private fun localPrefs(): SharedPreferences? = Prefs.localAgentPreferences()

    private fun readable(key: String): SharedPreferences? =
        if (key in HOOK_KEYS) {
            prefs()
        } else {
            migrateLegacyRemoteOnce()
            localPrefs()
        }

    private fun writable(key: String): SharedPreferences? =
        if (key in HOOK_KEYS) hookWritablePrefs() else localPrefs()

    /** 旧版本把全部小爱设置写进了 RemotePreferences；首次访问时把本地缺失的非 Hook 键搬回本地。 */
    private fun migrateLegacyRemoteOnce() {
        if (!migrated.compareAndSet(false, true)) return
        runCatching {
            val local = localPrefs() ?: return
            val remote = runCatching { Prefs.remotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull() ?: return
            val editor = local.edit()
            var changed = false
            for ((key, value) in remote.all) {
                if (key !in HOOK_KEYS && key.startsWith("xiaoai_") && !local.contains(key) && value != null) {
                    when (value) {
                        is String -> editor.putString(key, value)
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Float -> editor.putFloat(key, value)
                        else -> continue
                    }
                    changed = true
                }
            }
            if (changed) editor.commit()
        }
    }

    fun string(key: String, default: String = ""): String =
        runCatching { readable(key)?.getString(key, default) }.getOrNull() ?: default

    fun boolean(key: String, default: Boolean): Boolean =
        runCatching { readable(key)?.getBoolean(key, default) }.getOrNull() ?: default

    fun int(key: String, default: Int): Int = string(key, "").trim().toIntOrNull() ?: default

    fun putString(key: String, value: String): Boolean =
        runCatching { writable(key)?.edit()?.putString(key, value)?.commit() == true }.getOrDefault(false)

    fun putBoolean(key: String, value: Boolean): Boolean =
        runCatching { writable(key)?.edit()?.putBoolean(key, value)?.commit() == true }.getOrDefault(false)

    fun putInt(key: String, value: Int): Boolean = putString(key, value.toString())
}
