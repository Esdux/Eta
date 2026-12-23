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
        runCatching { Prefs.cachedRemotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull()
            ?: runCatching { Prefs.remotePreferencesForUi(EtaApp.serviceInstance) }.getOrNull()
            ?: Prefs.localAgentPreferences()

    fun string(key: String, default: String = ""): String =
        runCatching { prefs()?.getString(key, default) }.getOrNull() ?: default

    fun boolean(key: String, default: Boolean): Boolean =
        runCatching { prefs()?.getBoolean(key, default) }.getOrNull() ?: default

    fun int(key: String, default: Int): Int = string(key, "").trim().toIntOrNull() ?: default

    fun putString(key: String, value: String) {
        runCatching { prefs()?.edit()?.putString(key, value)?.commit() }
    }

    fun putBoolean(key: String, value: Boolean) {
        runCatching { prefs()?.edit()?.putBoolean(key, value)?.commit() }
    }

    fun putInt(key: String, value: Int) = putString(key, value.toString())
}
