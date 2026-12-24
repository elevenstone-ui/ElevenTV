package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.userText
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.ui.components.ConfirmDialog
import com.eleventv.tv.ui.components.MessageDialog
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.resolveWith
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 网络与存储（规范 3.6 第 3 类）：SMB / WebDAV 服务器列表与增删改测。
 *
 * 六步添加流程的「选协议 → 填地址 → 测试 → 选目录 → 设类型 → 保存并扫描」里，
 * 设置页这条路径覆盖了前四步的手填版本；目录树浏览在引导页（Onboarding）。
 */
@Composable
fun StorageSettings(
    servers: List<SmbServer>,
    settings: AppSettings,
    onTest: suspend (SmbServer) -> Result<SmbServer>,
    onMeasureThroughput: suspend (SmbServer) -> com.eleventv.tv.data.model.ThroughputSample?,
    onSaveServer: (SmbServer) -> Unit,
    onDeleteServer: (String) -> Unit,
    onMoveServer: (String, Int) -> Unit = { _, _ -> },
    onOpenHealth: () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = rememberSettingsFocus()

    var editor by remember { mutableStateOf<SmbServer?>(null) }
    var editorOpen by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SmbServer?>(null) }
    var message by remember { mutableStateOf<Pair<String, String>?>(null) }
    var testingServerId by remember { mutableStateOf<String?>(null) }

    // Keystore 可用性：seal 不可用时服务器密码会以明文写进 servers.json（见 SecretBox 降级策略）。
    // 探测含一次真实加解密往返，只在首组缓存，避免重组时反复跑。
    val keystoreUnavailable = remember { !com.eleventv.tv.data.store.SecretBox.isAvailable() }

    // 协程里不能调 stringResource，模板与固定文案先在这里取好
    val okTitle = stringResource(R.string.settings_test_ok)
    val failTitle = stringResource(R.string.settings_test_fail)
    val unknownError = stringResource(R.string.common_unknown_error)
    // 测速/测试在协程里跑，拿不到组合上下文：先取当前语言的 Resources
    val res = LocalResources.current
    val speedFail = stringResource(R.string.settings_test_speed_fail)
    val speedTpl = stringResource(R.string.settings_test_speed_fmt)
    val okBodyTpl = stringResource(R.string.settings_test_ok_body_fmt)
    val correctionTitle = stringResource(R.string.settings_correction_title)
    val correctionBodyTpl = stringResource(R.string.settings_correction_body_fmt)


    SettingsSectionScaffold(
        title = stringResource(R.string.settings_cat_storage),
        onBack = onBack,
    ) {
        item("servers") {
            SettingsCard(title = stringResource(R.string.settings_storage_title)) {
                if (servers.isEmpty()) {
                    TvText(
                        text = stringResource(R.string.settings_no_servers),
                        style = T.Body2,
                        color = C.Text3,
                    )
                    VSpace(D.Lg)
                }

                // 本机 Keystore 不可用时，服务器密码会以明文写进 servers.json。
                // 以前只有日志一行警告，用户在界面上完全无感——补一个可见提示。
                if (keystoreUnavailable && servers.any { it.password.isNotBlank() }) {
                    TvText(
                        text = stringResource(R.string.settings_keystore_warning),
                        style = T.Caption,
                        color = C.Error,
                        modifier = Modifier.padding(bottom = D.Md),
                    )
                }

                servers.forEachIndexed { index, server ->
                    ServerBlock(
                        server = server,
                        testing = testingServerId == server.id,
                        canMoveUp = index > 0,
                        canMoveDown = index < servers.lastIndex,
                        onMoveUp = {
                            onMoveServer(server.id, -1)
                            // 移到第一位后「上移」按钮会置灰（不可聚焦），把待恢复焦点改到
                            // 仍可用的「下移」，否则设置刷新后焦点找不到节点会掉回页首
                            if (index == 1) focus.redirectTo("srv_${server.id}_down")
                        },
                        onMoveDown = {
                            onMoveServer(server.id, 1)
                            if (index == servers.lastIndex - 1) focus.redirectTo("srv_${server.id}_up")
                        },
                        focus = focus,
                        onTest = {
                            scope.launch {
                                testingServerId = server.id
                                try {
                                    val r = onTest(server)
                                    message = if (r.isSuccess) {
                                        // 连通性通了就顺带测一次下载速度，给用户一个可量化的参考。
                                        // 测速失败（没有够大的文件 / 读到断流）不影响连通性结论，
                                        // 只在文字里说明「未能测出速度」，不改成失败。
                                        val speed = onMeasureThroughput(server)
                                        val speedText = when {
                                            speed == null -> speedFail
                                            else -> speedTpl.format(
                                                Locale.getDefault(),
                                                "%.1f".format(speed.mbPerSec),
                                                "%.1f".format(speed.bytesRead / 1_048_576.0),
                                                speed.elapsedMs,
                                                speed.samplePath,
                                            )
                                        }
                                        okTitle to okBodyTpl.format(
                                            Locale.getDefault(),
                                            server.display,
                                            server.share,
                                            speedText,
                                        )
                                    } else {
                                        failTitle to (
                                            r.exceptionOrNull()?.let {
                                                it.userText()?.resolveWith(res) ?: it.message
                                            } ?: unknownError
                                            )
                                    }
                                } finally {
                                    testingServerId = null
                                }
                            }
                        },
                        onEdit = {
                            editor = server
                            editorOpen = true
                        },
                        onDelete = { deleting = server },
                        onToggle = { onSaveServer(server.copy(enabled = !server.enabled)) },
                    )
                }

                VSpace(D.Sm)
                TvButton(
                    modifier = focus.bind("server_add"),
                    onClick = {
                        editor = null
                        editorOpen = true
                    },
                    label = stringResource(R.string.settings_add_server),
                    icon = R.drawable.ic_plus,
                    variant = TvButtonVariant.Primary,
                )
                if (servers.size > 1) {
                    VSpace(D.Lg)
                    TvText(
                        text = stringResource(R.string.settings_dual_protocol_hint),
                        style = T.Caption,
                        color = C.Text3,
                    )
                }
                VSpace(D.Lg)
                TvButton(
                    modifier = focus.bind("storage_health_open"),
                    onClick = onOpenHealth,
                    label = stringResource(R.string.settings_storage_health_open),
                    icon = R.drawable.ic_gauge,
                    variant = TvButtonVariant.Ghost,
                )
                VSpace(D.Xs)
                TvText(
                    text = stringResource(R.string.settings_storage_health_desc),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 2,
                )
            }
        }
    }

    // 服务器列表变化（启用/停用、保存、删除）后焦点重建，还给刚点的控件。
    // 监听 servers 而不是 settings：saveServer/deleteServer 不改 settings（B-10）。
    RestoreFocusOnSettingsChange(focus, servers)
    RestoreFocusOnDialogClose(focus, editorOpen || deleting != null || message != null)

    if (editorOpen) {
        ServerEditorDialog(
            initial = editor,
            onTest = onTest,
            onSave = { server, correction ->
                onSaveServer(server)
                editorOpen = false
                // 自动改过就必须说一声：不然用户下次手填时还以为自己是照原样填对的
                if (correction != null) {
                    message = correctionTitle to correctionBodyTpl.format(Locale.getDefault(), correction)
                }
            },
            onDismiss = { editorOpen = false },
        )
    }

    deleting?.let { target ->
        ConfirmDialog(
            title = stringResource(R.string.settings_delete_server),
            text = stringResource(R.string.settings_delete_server_confirm_fmt, target.name),
            confirmLabel = stringResource(R.string.common_delete),
            danger = true,
            onConfirm = {
                onDeleteServer(target.id)
                deleting = null
            },
            onDismiss = { deleting = null },
        )
    }

    message?.let { (title, text) ->
        MessageDialog(title = title, text = text, onDismiss = { message = null })
    }
}
