package io.github.mangi.eta.xiaoai

import android.content.SharedPreferences
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.config.Prefs

/**
 * 超级小爱链路的设置读取：设置页写入 LSPosed RemotePreferences（eta_prefs），
 * 小爱进程里的 Hook 与 Eta 主进程里的 Runtime / 桥接服务都读同一份，改完即生效。
 */
internal object XiaoAiConfig {
    fun prefs(): SharedPreferences? =
        runCatching { Prefs.remotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull()
            ?: runCatching { Prefs.cachedRemotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull()
            ?: Prefs.localAgentPreferences()

    /** 写入与读取走同一条链：先 LSPosed RemotePreferences，不可用时退到本地 Agent 配置。 */
    private fun writablePrefs(): SharedPreferences? =
        runCatching { Prefs.remotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull()
            ?: Prefs.localAgentPreferences()

    fun string(key: String, default: String = ""): String =
        runCatching { prefs()?.getString(key, default) }.getOrNull() ?: default

    fun boolean(key: String, default: Boolean): Boolean =
        runCatching { prefs()?.getBoolean(key, default) }.getOrNull() ?: default

    fun int(key: String, default: Int): Int = string(key, "").trim().toIntOrNull() ?: default

    fun putString(key: String, value: String): Boolean =
        runCatching { writablePrefs()?.edit()?.putString(key, value)?.commit() == true }.getOrDefault(false)

    fun putBoolean(key: String, value: Boolean): Boolean =
        runCatching { writablePrefs()?.edit()?.putBoolean(key, value)?.commit() == true }.getOrDefault(false)

    fun putInt(key: String, value: Int): Boolean = putString(key, value.toString())
}
