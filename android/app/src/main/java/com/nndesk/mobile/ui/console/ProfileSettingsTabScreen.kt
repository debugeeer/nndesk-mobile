// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.BuildConfig
import com.nndesk.mobile.bridge.ConsoleBridge
import com.nndesk.mobile.bridge.ConsoleUiState
import com.nndesk.mobile.bridge.RelayStrategyUi
import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.bridge.RegistrationModeUi
import com.nndesk.mobile.bridge.RegistrationPolicy
import com.nndesk.mobile.bridge.SessionInteractionMode
import com.nndesk.mobile.bridge.registrationErrorCodeFor
import com.nndesk.mobile.bridge.registrationModeFor
import com.nndesk.mobile.bridge.shortenEndpointId
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.theme.NnDeskThemeMode
import com.nndesk.mobile.ui.components.ConfirmActionDialog
import com.nndesk.mobile.ui.components.LinkDiagnosisCard
import com.nndesk.mobile.ui.components.OutlineActionButton
import com.nndesk.mobile.ui.components.PrimaryActionButton
import kotlinx.coroutines.launch

/**
 * Tab 3「我的」与设置页：自建 `nndesk-server` 账号同步/吊销退出、远控操控默认偏好与网络诊断。
 */
@Composable
fun ProfileSettingsTabScreen(
    state: ConsoleUiState,
    bridge: ConsoleBridge,
    modifier: Modifier = Modifier,
) {
    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes
    val prefs = state.preferences
    val account = state.account
    val scope = rememberCoroutineScope()
    val authoritativeLocalName = state.localDeviceName.ifBlank {
        state.moreDevices.firstOrNull { it.isLocal }?.name.orEmpty()
    }
    var localNameForm by remember(state.localEndpointId) {
        mutableStateOf(
            LocalDeviceNameFormState(
                draft = authoritativeLocalName,
                authoritativeName = authoritativeLocalName,
            ),
        )
    }
    LaunchedEffect(state.localEndpointId, authoritativeLocalName) {
        localNameForm = localNameForm.withAuthoritativeName(authoritativeLocalName)
    }

    var serverUrlDraft by rememberSaveable(account.serverUrl, prefs.serverUrl) {
        mutableStateOf(account.serverUrl.ifEmpty { prefs.serverUrl })
    }
    var usernameDraft by rememberSaveable { mutableStateOf("") }
    var passwordDraft by rememberSaveable { mutableStateOf("") }
    val cleanServerUrl = serverUrlDraft.trim().trimEnd('/')
    // 以归一化 URL 为 saveable key：换服时邀请码草稿必须清空，同 URL 重组则保留。
    var inviteCodeDraft by rememberSaveable(cleanServerUrl) { mutableStateOf("") }
    var registerMode by rememberSaveable { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    val registrationMode = account.registrationModeFor(cleanServerUrl)
    val registrationErrorCode = account.registrationErrorCodeFor(cleanServerUrl)
    val registrationClosed = registrationMode == RegistrationModeUi.CLOSED ||
        registrationErrorCode == RegistrationPolicy.REGISTRATION_CLOSED
    val inviteCodeRequired = registrationMode == RegistrationModeUi.INVITE ||
        registrationErrorCode == RegistrationPolicy.INVITE_CODE_INVALID
    val showInviteCodeField = registerMode && !registrationClosed &&
        registrationMode != RegistrationModeUi.OPEN
    val registrationSubmitBlocked = registerMode && registrationClosed

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. 自建服务器与账号同步卡
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shapes.card)
                .background(colors.surface)
                .border(1.dp, colors.border, shapes.card)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "自建服务器与账号同步",
                style = NnDeskTheme.typography.heading,
                color = colors.foreground,
            )

            if (account.loggedIn) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shapes.ctrl)
                        .background(colors.surfaceSubtle)
                        .border(1.dp, colors.border, shapes.ctrl)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = account.username,
                        style = NnDeskTheme.typography.heading,
                        color = colors.foreground,
                    )
                    Text(
                        text = account.serverUrl,
                        style = NnDeskTheme.typography.monoXs,
                        color = colors.muted,
                    )
                    Text(
                        text = account.displaySyncStatusLine,
                        style = NnDeskTheme.typography.xs,
                        color = if (account.isLegacyServerMode) colors.warning else colors.success,
                    )
                    if (account.isLegacyServerMode) {
                        Text(
                            text = "服务端版本偏旧，暂不支持同账号免密直连；升级 nndesk-server 至 v0.1.1+ 后点击「立即同步」即可开启。",
                            style = NnDeskTheme.typography.micro,
                            color = colors.muted,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlineActionButton(
                        text = if (account.syncing) "同步中…" else "立即同步",
                        enabled = !account.syncing,
                        onClick = bridge::syncAccountDevices,
                        modifier = Modifier.weight(1f),
                    )
                    OutlineActionButton(
                        text = "退出登录",
                        isDanger = true,
                        onClick = { confirmLogout = true },
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = serverUrlDraft,
                        onValueChange = {
                            serverUrlDraft = it
                            bridge.onServerUrlDraftChanged(it)
                        },
                        singleLine = true,
                        label = { Text("自建服务器地址") },
                        placeholder = { Text("http://192.168.1.10:8080") },
                        textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                        modifier = Modifier.weight(1f),
                    )
                    OutlineActionButton(
                        text = if (account.probing) "探测中" else "测试连通",
                        enabled = !account.probing && serverUrlDraft.isNotBlank(),
                        onClick = { bridge.probeServer(serverUrlDraft) },
                    )
                }

                if (!account.probeMessage.isNullOrBlank()) {
                    Text(
                        text = account.probeMessage.orEmpty(),
                        style = NnDeskTheme.typography.xs,
                        color = if (account.probeLatencyMs != null) colors.success else colors.warning,
                    )
                }

                if (registerMode && (registrationMode != RegistrationModeUi.UNKNOWN || registrationErrorCode != null)) {
                    Text(
                        text = when {
                            registrationClosed -> "服务器已关闭注册，请切换为登录或联系管理员"
                            inviteCodeRequired -> "服务器要求邀请码，注册前请先填写有效邀请码"
                            registrationMode == RegistrationModeUi.OPEN -> "服务器开放注册，无需邀请码"
                            else -> "未识别注册策略，邀请码可选；失败时会按服务端结构化错误提示"
                        },
                        style = NnDeskTheme.typography.xs,
                        color = if (registrationClosed) colors.danger else colors.muted,
                    )
                }

                OutlinedTextField(
                    value = usernameDraft,
                    onValueChange = { usernameDraft = it },
                    singleLine = true,
                    label = { Text("账号用户名") },
                    textStyle = NnDeskTheme.typography.body.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = passwordDraft,
                    onValueChange = { passwordDraft = it },
                    singleLine = true,
                    label = { Text("密码") },
                    visualTransformation = PasswordVisualTransformation(),
                    textStyle = NnDeskTheme.typography.body.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (showInviteCodeField) {
                    OutlinedTextField(
                        value = inviteCodeDraft,
                        onValueChange = { inviteCodeDraft = it },
                        singleLine = true,
                        label = { Text(if (inviteCodeRequired) "邀请码（必填）" else "邀请码（可选，兼容旧版服务器）") },
                        textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (!account.errorMessage.isNullOrBlank()) {
                    Text(
                        text = account.errorMessage.orEmpty(),
                        style = NnDeskTheme.typography.xs,
                        color = colors.danger,
                    )
                }

                PrimaryActionButton(
                    text = when {
                        account.authenticating -> "正在验证…"
                        registerMode -> "注册并同步电脑"
                        else -> "登录并同步电脑"
                    },
                    enabled = !account.authenticating && !registrationSubmitBlocked &&
                        cleanServerUrl.isNotBlank() && usernameDraft.isNotBlank() && passwordDraft.isNotEmpty() &&
                        (!registerMode || !inviteCodeRequired || inviteCodeDraft.isNotBlank()),
                    onClick = {
                        if (registrationSubmitBlocked) return@PrimaryActionButton
                        if (registerMode) {
                            bridge.registerAccount(
                                serverUrlDraft,
                                usernameDraft,
                                passwordDraft,
                                if (registrationMode == RegistrationModeUi.OPEN) null
                                else inviteCodeDraft.trim().ifEmpty { null },
                            )
                        } else {
                            bridge.loginAccount(serverUrlDraft, usernameDraft, passwordDraft)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "不登录也可纯局域网 / 口令直连",
                        style = NnDeskTheme.typography.xs,
                        color = colors.subtle,
                    )
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
                            .clickable(
                                enabled = !registrationClosed || registerMode,
                                role = Role.Button,
                            ) { registerMode = !registerMode }
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (registerMode) "已有账号？去登录" else "注册新账号",
                            style = NnDeskTheme.typography.smMedium,
                            color = colors.accent,
                        )
                    }
                }
            }
        }

        // 2. 本机设备名称（服务端优先写入，失败保留草稿并内联提示）
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shapes.card)
                .background(colors.surface)
                .border(1.dp, colors.border, shapes.card)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "本机设备名称",
                style = NnDeskTheme.typography.heading,
                color = colors.foreground,
            )
            Text(
                text = if (authoritativeLocalName.isBlank()) {
                    "当前名称尚未读取"
                } else {
                    "当前名称：$authoritativeLocalName"
                },
                style = NnDeskTheme.typography.smMedium,
                color = colors.foreground,
            )
            Text(
                text = "用于同账号设备列表与「更多」只读信息中的本机展示；已登录时以服务端返回名称为准。",
                style = NnDeskTheme.typography.xs,
                color = colors.muted,
            )
            OutlinedTextField(
                value = localNameForm.draft,
                onValueChange = { value ->
                    localNameForm = localNameForm.withDraft(value)
                },
                singleLine = true,
                enabled = !localNameForm.submitting,
                isError = localNameForm.displayError != null,
                label = { Text("设备名称") },
                placeholder = { Text("输入便于识别的手机名称") },
                textStyle = NnDeskTheme.typography.body.copy(color = colors.foreground),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "去除首尾空白后需为 1–64 个字符 · ${localNameForm.characterCount}/${LocalDeviceNameFormState.MAX_LENGTH}",
                style = NnDeskTheme.typography.xs,
                color = if (localNameForm.characterCount > LocalDeviceNameFormState.MAX_LENGTH) {
                    colors.danger
                } else {
                    colors.muted
                },
            )
            if (!localNameForm.displayError.isNullOrBlank()) {
                Text(
                    text = localNameForm.displayError.orEmpty(),
                    style = NnDeskTheme.typography.xs,
                    color = colors.danger,
                )
            }
            PrimaryActionButton(
                text = if (localNameForm.submitting) "保存中…" else "保存本机名称",
                enabled = localNameForm.canSubmit,
                onClick = {
                    if (localNameForm.submitting) return@PrimaryActionButton
                    val submittedDraft = localNameForm.draft.trim()
                    localNameForm = localNameForm.startSubmit()
                    scope.launch {
                        val result = bridge.renameLocalDevice(submittedDraft)
                        localNameForm = result.fold(
                            onSuccess = { canonical -> localNameForm.completeSuccess(canonical) },
                            onFailure = { err -> localNameForm.completeFailure(readableError(err)) },
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // 3. 远控与交互默认偏好分组
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shapes.card)
                .background(colors.surface)
                .border(1.dp, colors.border, shapes.card)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "远控与交互偏好",
                style = NnDeskTheme.typography.heading,
                color = colors.foreground,
            )

            Text(text = "外观主题", style = NnDeskTheme.typography.smMedium, color = colors.muted)
            SegmentedOptionRow(
                options = listOf(
                    NnDeskThemeMode.SYSTEM to "跟随系统",
                    NnDeskThemeMode.LIGHT to "浅色",
                    NnDeskThemeMode.DARK to "深色",
                ),
                selected = prefs.themeMode,
                onSelect = bridge::updateThemeMode,
            )

            Text(text = "默认操控模式", style = NnDeskTheme.typography.smMedium, color = colors.muted)
            SegmentedOptionRow(
                options = listOf(
                    SessionInteractionMode.POINTER to "鼠标指针",
                    SessionInteractionMode.TOUCH to "触屏直点",
                    SessionInteractionMode.SCROLL to "单指滚屏",
                ),
                selected = prefs.defaultInteractionMode,
                onSelect = { mode ->
                    bridge.updatePreferences { it.copy(defaultInteractionMode = mode) }
                },
            )

            HorizontalDivider(thickness = 1.dp, color = colors.border)

            SettingSwitchRow(
                title = "进入远控自动横屏",
                subtitle = "进入会话自动切换横屏全画面，退出恢复竖屏",
                checked = prefs.defaultLandscape,
                onCheckedChange = { checked ->
                    bridge.updatePreferences { it.copy(defaultLandscape = checked) }
                },
            )
            SettingSwitchRow(
                title = "进入远控默认开启声音",
                subtitle = "连接成功后实时播放被控电脑 Opus 音频流",
                checked = prefs.defaultAudioEnabled,
                onCheckedChange = { checked ->
                    bridge.updatePreferences { it.copy(defaultAudioEnabled = checked) }
                },
            )
            SettingSwitchRow(
                title = "粘贴板口令自动拆填",
                subtitle = "聚焦口令框或粘贴整段文案时自动拆分票据与验证码",
                checked = prefs.autoReadClipboardTicket,
                onCheckedChange = { checked ->
                    bridge.updatePreferences { it.copy(autoReadClipboardTicket = checked) }
                },
            )
            SettingSwitchRow(
                title = "减少动态效果",
                subtitle = "关闭过渡动画以获得瞬时界面切换",
                checked = prefs.reduceMotion,
                onCheckedChange = { checked ->
                    bridge.updatePreferences { it.copy(reduceMotion = checked) }
                },
            )
        }

        // 4. 网络、安全与诊断分组
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shapes.card)
                .background(colors.surface)
                .border(1.dp, colors.border, shapes.card)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "网络与诊断",
                style = NnDeskTheme.typography.heading,
                color = colors.foreground,
            )

            Text(text = "中继传输策略", style = NnDeskTheme.typography.smMedium, color = colors.muted)
            SegmentedOptionRow(
                options = listOf(
                    RelayStrategyUi.DEFAULT_N0 to "自动 P2P/中继",
                    RelayStrategyUi.CUSTOM_RELAY to "私有中继",
                    RelayStrategyUi.LAN_ONLY to "仅直连",
                ),
                selected = prefs.relayStrategy,
                onSelect = { strategy ->
                    bridge.updatePreferences { it.copy(relayStrategy = strategy) }
                },
            )

            if (prefs.relayStrategy == RelayStrategyUi.CUSTOM_RELAY) {
                OutlinedTextField(
                    value = prefs.customRelayUrl,
                    onValueChange = { url ->
                        bridge.updatePreferences { it.copy(customRelayUrl = url) }
                    },
                    singleLine = true,
                    label = { Text("自定义 iroh-relay 地址") },
                    placeholder = { Text("https://relay.example.com") },
                    textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            SettingSwitchRow(
                title = "局域网 mDNS 自动发现",
                subtitle = "在「远程协助」页可见且连接 Wi-Fi 时扫描同网段电脑",
                checked = prefs.enableLanDiscovery,
                onCheckedChange = { checked ->
                    bridge.updatePreferences { it.copy(enableLanDiscovery = checked) }
                },
            )

            HorizontalDivider(thickness = 1.dp, color = colors.border)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = NnDeskTheme.spacing.minTouchTarget)
                    .clip(shapes.ctrl)
                    .clickable(
                        enabled = state.localEndpointId.isNotEmpty(),
                        role = Role.Button,
                    ) {
                        bridge.copyTextToClipboard("本机主控节点标识", state.localEndpointId)
                    }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "本机主控节点标识（点击复制）",
                        style = NnDeskTheme.typography.bodyMedium,
                        color = colors.foreground,
                    )
                    Text(
                        text = if (state.localEndpointId.isEmpty()) "正在初始化节点密钥…" else shortenEndpointId(state.localEndpointId),
                        style = NnDeskTheme.typography.monoXs,
                        color = colors.subtle,
                    )
                }
                Text(
                    text = "复制",
                    style = NnDeskTheme.typography.smMedium,
                    color = colors.accent,
                )
            }

            HorizontalDivider(thickness = 1.dp, color = colors.border)

            LinkDiagnosisCard(
                diagnosis = state.localLinkDiagnosis,
                loading = state.localLinkDiagnosing,
                title = "本机网络环境体检",
                onRunDiagnosis = bridge::runLocalLinkDiagnosis,
                onCopyProxyRules = { label, text -> bridge.copyTextToClipboard(label, text) },
                onCopyAiPrompt = { label, text -> bridge.copyTextToClipboard(label, text) },
            )

            OutlineActionButton(
                text = "导出并分享诊断日志",
                onClick = bridge::exportAndShareDiagnostics,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // 4. 应用内版本检查与 APK 在线覆盖升级卡
        AppUpdateCard()

        Text(
            text = "nnDesk Mobile v${BuildConfig.VERSION_NAME}",
            style = NnDeskTheme.typography.xs,
            color = colors.subtle,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        Spacer(modifier = Modifier.height(6.dp))
    }

    if (confirmLogout) {
        ConfirmActionDialog(
            title = "退出登录并解绑凭证",
            message = "退出后将立即通知服务端吊销本手机的同账号免密信任凭证，后续连接需重新验证。",
            confirmLabel = "退出登录",
            onConfirm = {
                bridge.logoutAccount()
                confirmLogout = false
            },
            onDismiss = { confirmLogout = false },
        )
    }
}
