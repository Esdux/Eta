package io.github.mangi.eta.ui.screens.settings

import android.content.SharedPreferences
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationIdentity
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.xiaoai.XiaoAiConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

/**
 * 超级小爱的二级设置页：接管开关、接管分类规则、常驻会话、专属模型、全局提示词、
 * 思考强度路由、上下文压缩阈值与失败回退。所有修改直接写入远端 SharedPreferences，
 * Hook 进程下一次读取即生效，无需重启。
 */
@Composable
fun XiaoAiSettingsScreen(
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var revision by remember { mutableStateOf(0) }
    var prefs by remember {
        mutableStateOf(
            Prefs.cachedRemotePreferencesForUi(EtaApp.serviceInstance)
                ?: Prefs.remotePreferencesForUi(EtaApp.serviceInstance),
        )
    }
    LaunchedEffect(Unit) {
        if (prefs == null) {
            prefs = Prefs.cachedRemotePreferencesForUi(EtaApp.serviceInstance)
                ?: Prefs.remotePreferencesForUi(EtaApp.serviceInstance)
            revision += 1
        }
    }

    var showSessionSheet by remember { mutableStateOf(false) }
    var showModelSheet by remember { mutableStateOf(false) }

    val providers by ProviderRepository.providersFlow()
        .collectAsStateWithLifecycle(initialValue = ProviderRepository.cachedProviders())
    val modelOptions = remember(providers) {
        providers.flatMap { provider ->
            provider.models.filter { it.isEnabled }.map { ModelOption(provider.name, it) }
        }
    }

    // 常驻会话列表（用于绑定/查看）
    var conversationItems by remember { mutableStateOf<List<ConversationIdentity>>(emptyList()) }
    LaunchedEffect(Unit) {
        conversationItems = loadConversationIdentities(context)
    }

    val residentId = XiaoAiConfig.string(Prefs.Keys.XIAOAI_RESIDENT_CONVERSATION_ID).trim()
    val residentTitle = remember(residentId, conversationItems, revision) {
        conversationItems.find { it.id == residentId }?.title?.takeIf { it.isNotBlank() } ?: ""
    }

    fun read(key: String): String = XiaoAiConfig.string(key)
    fun toast(resId: Int) {
        Toast.makeText(context, resId, Toast.LENGTH_SHORT).show()
    }
    fun writeString(key: String, value: String) {
        if (prefs?.edit()?.putString(key, value)?.commit() == true) revision += 1
        else toast(R.string.xiaoai_settings_write_failed)
    }
    fun writeBoolean(key: String, value: Boolean) {
        if (prefs?.edit()?.putBoolean(key, value)?.commit() == true) revision += 1
        else toast(R.string.xiaoai_settings_write_failed)
    }
    fun writeInt(key: String, value: Int) {
        if (prefs?.edit()?.putInt(key, value)?.commit() == true) revision += 1
        else toast(R.string.xiaoai_settings_write_failed)
    }

    val takeover = read(Prefs.Keys.XIAOAI_BRIDGE_TAKEOVER).toBooleanStrictOrNull() ?: false
    val fallback = read(Prefs.Keys.XIAOAI_FALLBACK_ON_ERROR).toBooleanStrictOrNull() ?: true
    val routerEnabled = read(Prefs.Keys.XIAOAI_ROUTER_ENABLED).toBooleanStrictOrNull() ?: true
    val routerModelId = read(Prefs.Keys.XIAOAI_ROUTER_MODEL_ID)
    val routerEffort = read(Prefs.Keys.XIAOAI_ROUTER_EFFORT).ifEmpty { ReasoningEffort.OFF.wireValue }
    val routerThreshold = read(Prefs.Keys.XIAOAI_ROUTER_THRESHOLD).toIntOrNull()?.coerceIn(1, 5) ?: 4
    val routerTimeoutSec = read(Prefs.Keys.XIAOAI_ROUTER_TIMEOUT_SEC).toIntOrNull()?.coerceIn(1, 60) ?: 3
    val highEffort = read(Prefs.Keys.XIAOAI_ROUTER_HIGH_EFFORT).ifEmpty { ReasoningEffort.MAX.wireValue }
    val lowMode = read(Prefs.Keys.XIAOAI_ROUTER_LOW_MODE).ifEmpty { "default" }
    val lowEffort = read(Prefs.Keys.XIAOAI_ROUTER_LOW_EFFORT).ifEmpty { ReasoningEffort.MEDIUM.wireValue }
    val promptMode = read(Prefs.Keys.XIAOAI_PROMPT_MODE).ifEmpty { "follow" }
    val takeoverToast = stringResource(R.string.settings_xiaoai_bridge_takeover_toast)

    val effortOptions = remember {
        ReasoningEffort.entries.map { it.wireValue }
    }

    ScaffoldPage(
        title = stringResource(R.string.xiaoai_settings_title),
        onBack = onBack,
        overlay = {
            if (showSessionSheet) {
                GlassBottomSheet(
                    show = true,
                    backdrop = currentGlassOverlayBackdrop(),
                    progressiveBlur = true,
                    title = stringResource(R.string.xiaoai_settings_sheet_session),
                    onDismissRequest = { showSessionSheet = false },
                    content = { _ ->
                        Column(
                            modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            conversationItems.forEach { identity ->
                                ArrowPreference(
                                    title = identity.title.ifBlank { identity.id },
                                    summary = identity.id,
                                    onClick = {
                                        writeString(Prefs.Keys.XIAOAI_RESIDENT_CONVERSATION_ID, identity.id)
                                        showSessionSheet = false
                                    },
                                    holdDownState = residentId == identity.id,
                                )
                            }
                        }
                    },
                )
            }
            if (showModelSheet) {
                val xiaoaiModelId = read(Prefs.Keys.XIAOAI_MODEL_ID)
                GlassBottomSheet(
                    show = true,
                    backdrop = currentGlassOverlayBackdrop(),
                    progressiveBlur = true,
                    title = stringResource(R.string.xiaoai_settings_sheet_model),
                    onDismissRequest = { showModelSheet = false },
                    content = { _ ->
                        Column(
                            modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            ArrowPreference(
                                title = stringResource(R.string.xiaoai_settings_model_follow),
                                onClick = {
                                    writeString(Prefs.Keys.XIAOAI_MODEL_ID, "")
                                    showModelSheet = false
                                },
                                holdDownState = xiaoaiModelId.isBlank(),
                            )
                            modelOptions.forEach { option ->
                                ArrowPreference(
                                    title = "${option.providerName} / ${option.model.displayName}",
                                    onClick = {
                                        writeString(Prefs.Keys.XIAOAI_MODEL_ID, option.model.id)
                                        showModelSheet = false
                                    },
                                    holdDownState = xiaoaiModelId == option.model.id,
                                )
                            }
                        }
                    },
                )
            }
        },
    ) {
        item(key = "xiaoai_note") {
            FooterHint(
                text = stringResource(R.string.xiaoai_settings_note),
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
            )
        }

        item(key = "xiaoai_section_bridge_title") {
            SmallTitle(stringResource(R.string.xiaoai_settings_group_bridge))
        }
        item(key = "xiaoai_section_bridge") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.settings_xiaoai_bridge_takeover_title),
                    summary = stringResource(R.string.settings_xiaoai_bridge_takeover_summary),
                    checked = takeover,
                    onCheckedChange = { value ->
                        writeBoolean(Prefs.Keys.XIAOAI_BRIDGE_TAKEOVER, value)
                        if (value) {
                            Toast.makeText(context, takeoverToast, Toast.LENGTH_LONG).show()
                        }
                    },
                )
                TextSetting(
                    label = stringResource(R.string.xiaoai_settings_rules_title),
                    key = Prefs.Keys.XIAOAI_AUTO_MODE_RULES,
                    defaultValue = "",
                    multiline = true,
                    hint = stringResource(R.string.xiaoai_settings_rules_hint),
                    onWritten = { revision += 1 },
                )
            }
        }

        item(key = "xiaoai_section_session_title") {
            SmallTitle(stringResource(R.string.xiaoai_settings_group_session))
        }
        item(key = "xiaoai_section_session") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                BasicComponent(
                    title = stringResource(R.string.xiaoai_settings_session_bound),
                    summary = residentTitle.ifBlank {
                        stringResource(R.string.xiaoai_settings_session_unbound)
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.xiaoai_settings_session_pick),
                    onClick = { showSessionSheet = true },
                    holdDownState = false,
                )
                ArrowPreference(
                    title = stringResource(R.string.xiaoai_settings_session_new),
                    onClick = {
                        scope.launch {
                            val created = createResidentConversation(context)
                            if (created != null) {
                                writeString(Prefs.Keys.XIAOAI_RESIDENT_CONVERSATION_ID, created)
                                conversationItems = loadConversationIdentities(context)
                            }
                        }
                    },
                    holdDownState = false,
                )
            }
        }

        item(key = "xiaoai_section_model_title") {
            SmallTitle(stringResource(R.string.xiaoai_settings_group_model))
        }
        item(key = "xiaoai_section_model") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                ArrowPreference(
                    title = stringResource(R.string.xiaoai_settings_model_title),
                    summary = modelOptions.find { it.model.id == read(Prefs.Keys.XIAOAI_MODEL_ID) }
                        ?.let { "${it.providerName} / ${it.model.displayName}" }
                        ?: stringResource(R.string.xiaoai_settings_model_follow),
                    onClick = { showModelSheet = true },
                    holdDownState = false,
                )
            }
        }

        item(key = "xiaoai_section_prompt_title") {
            SmallTitle(stringResource(R.string.xiaoai_settings_group_prompt))
        }
        item(key = "xiaoai_section_prompt") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                GlassDropdownPreference(
                    title = stringResource(R.string.xiaoai_settings_prompt_mode_title),
                    items = listOf(
                        stringResource(R.string.xiaoai_settings_prompt_mode_follow),
                        stringResource(R.string.xiaoai_settings_prompt_mode_append),
                        stringResource(R.string.xiaoai_settings_prompt_mode_replace),
                    ),
                    selectedIndex = when (promptMode) {
                        "append" -> 1
                        "replace" -> 2
                        else -> 0
                    },
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        val mode = when (index) {
                            1 -> "append"
                            2 -> "replace"
                            else -> "follow"
                        }
                        writeString(Prefs.Keys.XIAOAI_PROMPT_MODE, mode)
                    },
                )
                TextSetting(
                    label = stringResource(R.string.xiaoai_settings_prompt_text),
                    key = Prefs.Keys.XIAOAI_PROMPT_TEXT,
                    defaultValue = "",
                    multiline = true,
                    hint = stringResource(R.string.xiaoai_settings_prompt_hint),
                    onWritten = { revision += 1 },
                )
            }
        }

        item(key = "xiaoai_section_router_title") {
            SmallTitle(stringResource(R.string.xiaoai_settings_group_router))
        }
        item(key = "xiaoai_section_router") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.xiaoai_settings_router_enabled),
                    summary = stringResource(R.string.xiaoai_settings_router_enabled_summary),
                    checked = routerEnabled,
                    onCheckedChange = { value ->
                        writeBoolean(Prefs.Keys.XIAOAI_ROUTER_ENABLED, value)
                    },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.xiaoai_settings_router_model),
                    items = listOf(stringResource(R.string.xiaoai_settings_router_none)) +
                        modelOptions.map { "${it.providerName} / ${it.model.displayName}" },
                    selectedIndex = (if (routerModelId.isBlank()) 0 else
                        modelOptions.indexOfFirst { it.model.id == routerModelId } + 1).coerceAtLeast(0),
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        writeString(
                            Prefs.Keys.XIAOAI_ROUTER_MODEL_ID,
                            if (index == 0) "" else modelOptions.getOrNull(index - 1)?.model?.id ?: "",
                        )
                    },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.xiaoai_settings_router_effort),
                    items = effortOptions.map { wire ->
                        ReasoningEffort.fromWireValue(wire)?.displayName ?: wire
                    },
                    selectedIndex = effortOptions.indexOf(routerEffort).coerceAtLeast(0),
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        writeString(Prefs.Keys.XIAOAI_ROUTER_EFFORT, effortOptions.getOrNull(index).orEmpty())
                    },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.xiaoai_settings_router_threshold),
                    items = listOf("1", "2", "3", "4", "5"),
                    selectedIndex = routerThreshold - 1,
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        writeInt(Prefs.Keys.XIAOAI_ROUTER_THRESHOLD, index + 1)
                    },
                )
                TextSetting(
                    label = stringResource(R.string.xiaoai_settings_router_timeout),
                    key = Prefs.Keys.XIAOAI_ROUTER_TIMEOUT_SEC,
                    defaultValue = "3",
                    multiline = false,
                    onWritten = { revision += 1 },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.xiaoai_settings_router_high),
                    items = effortOptions.map { wire ->
                        ReasoningEffort.fromWireValue(wire)?.displayName ?: wire
                    },
                    selectedIndex = effortOptions.indexOf(highEffort).coerceAtLeast(0),
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        writeString(Prefs.Keys.XIAOAI_ROUTER_HIGH_EFFORT, effortOptions.getOrNull(index).orEmpty())
                    },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.xiaoai_settings_router_low_mode),
                    items = listOf(
                        stringResource(R.string.xiaoai_settings_low_default),
                        stringResource(R.string.xiaoai_settings_low_configured),
                        stringResource(R.string.xiaoai_settings_low_fixed),
                    ),
                    selectedIndex = when (lowMode) {
                        "configured" -> 1
                        "fixed" -> 2
                        else -> 0
                    },
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        val mode = when (index) {
                            1 -> "configured"
                            2 -> "fixed"
                            else -> "default"
                        }
                        writeString(Prefs.Keys.XIAOAI_ROUTER_LOW_MODE, mode)
                    },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.xiaoai_settings_router_low_effort),
                    items = effortOptions.map { wire ->
                        ReasoningEffort.fromWireValue(wire)?.displayName ?: wire
                    },
                    selectedIndex = effortOptions.indexOf(lowEffort).coerceAtLeast(0),
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        writeString(Prefs.Keys.XIAOAI_ROUTER_LOW_EFFORT, effortOptions.getOrNull(index).orEmpty())
                    },
                )
            }
        }

        item(key = "xiaoai_section_compress_title") {
            SmallTitle(stringResource(R.string.xiaoai_settings_group_compress))
        }
        item(key = "xiaoai_section_compress") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                TextSetting(
                    label = stringResource(R.string.xiaoai_settings_compress_global),
                    key = Prefs.Keys.AGENT_COMPACTION_PERCENT,
                    defaultValue = "30",
                    multiline = false,
                    onWritten = { revision += 1 },
                )
                TextSetting(
                    label = stringResource(R.string.xiaoai_settings_compress_xiaoai),
                    key = Prefs.Keys.XIAOAI_COMPACTION_PERCENT,
                    defaultValue = "30",
                    multiline = false,
                    hint = stringResource(R.string.xiaoai_settings_compress_hint),
                    onWritten = { revision += 1 },
                )
            }
        }

        item(key = "xiaoai_section_fallback_title") {
            SmallTitle(stringResource(R.string.xiaoai_settings_group_fallback))
        }
        item(key = "xiaoai_section_fallback") {
            Card(
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 24.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.xiaoai_settings_fallback_title),
                    summary = stringResource(R.string.xiaoai_settings_fallback_summary),
                    checked = fallback,
                    onCheckedChange = { value ->
                        writeBoolean(Prefs.Keys.XIAOAI_FALLBACK_ON_ERROR, value)
                    },
                )
            }
        }
    }
}

private data class ModelOption(val providerName: String, val model: Model)

/**
 * 多行/单行文本设置。文本先更新本地状态，延迟写入远端 SharedPreferences，
 * 避免每敲一个字符都发起一次 Binder 提交，同时保持修改即时生效。
 */
@Composable
private fun TextSetting(
    label: String,
    key: String,
    defaultValue: String,
    multiline: Boolean,
    hint: String? = null,
    prefs: SharedPreferences? = Prefs.cachedRemotePreferencesForUi(EtaApp.serviceInstance),
    onWritten: () -> Unit = {},
) {
    val stored = prefs?.getString(key, null) ?: defaultValue
    var show by remember { mutableStateOf(false) }
    var draft by remember(show, stored) { mutableStateOf(stored) }
    val summary = stored.trim().replace('\n', ' ').let { if (it.length > 48) it.take(48) + "…" else it }
    ArrowPreference(
        title = label,
        summary = summary.ifBlank { stringResource(R.string.xiaoai_settings_value_unset) },
        onClick = {
            if (prefs != null) {
                draft = stored
                show = true
            }
        },
    )
    if (show) {
        GlassDialog(
            show = true,
            backdrop = currentGlassOverlayBackdrop(),
            title = label,
            summary = hint,
            onDismissRequest = { show = false },
        ) {
            SettingsTextField(
                label = hint ?: label,
                value = draft,
                singleLine = !multiline,
                enabled = prefs != null,
                onChange = { draft = it },
            )
            DialogActions(
                confirmText = stringResource(R.string.settings_xiaoai_bridge_auto_rules_save),
                confirmEnabled = prefs != null,
                onCancel = { show = false },
                onConfirm = {
                    val target = prefs
                    if (target != null && target.edit().putString(key, draft).commit()) {
                        onWritten()
                        show = false
                    }
                },
            )
        }
    }
}

private suspend fun loadConversationIdentities(context: Context): List<ConversationIdentity> = withContext(Dispatchers.IO) {
    runCatching {
        val dao = io.github.mangi.eta.data.db.EtaDatabase.get(context.applicationContext).conversationDao()
        dao.conversationIdentities().sortedByDescending { it.updatedAt }
    }.getOrDefault(emptyList())
}

private suspend fun createResidentConversation(context: Context): String? = withContext(Dispatchers.IO) {
    runCatching {
        val id = "xiaoai-resident-" + java.util.UUID.randomUUID().toString().take(8)
        val dao = io.github.mangi.eta.data.db.EtaDatabase.get(context.applicationContext).conversationDao()
        dao.insertConversationRow(
            ConversationEntity(
                id = id,
                title = "超级小爱常驻会话",
                thinkingEnabled = true,
                reasoningEffort = ReasoningEffort.DEFAULT.wireValue,
                historyJson = "[]",
                appliedRuntimeRunIdsJson = "[]",
                roleplayJson = "",
                revisionsJson = "",
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                modelId = null,
                isPinned = false,
                projectId = null,
            ),
        )
        dao.updateContextCheckpoint(id, "[]", "")
        id
    }.getOrNull()
}
