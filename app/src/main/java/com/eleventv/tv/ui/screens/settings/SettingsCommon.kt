package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.annotation.StringRes
import com.eleventv.tv.R
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.Decoder
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.data.model.userText
import com.eleventv.tv.ui.resolve
import com.eleventv.tv.ui.resolveWith
import com.eleventv.tv.data.model.JobStatus
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.MediaRoot
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.local.LocalPaths
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.data.webdav.SslTrust
import com.eleventv.tv.ui.TimeAgo
import com.eleventv.tv.ui.labelRes
import com.eleventv.tv.ui.components.ProtocolPicker
import com.eleventv.tv.ui.components.LocalPathField
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvDialog
import com.eleventv.tv.ui.components.ToggleRow
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.TvTextField
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.LocalDarkTheme
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/**
 * 设置页各个二级页共用的零件。
 *
 * 从原来的单页 `SettingsScreen.kt` 拆出来：服务器条目、凭证行、任务状态行、
 * 两个编辑弹窗，以及枚举的中文/英文标签。文案全部走 String Resources。
 */

/** 解码方式的资源 id（[Decoder.label] 仍是硬编码中文，UI 层不直接用） */
@get:StringRes
val Decoder.labelRes: Int
    get() = when (this) {
        Decoder.Auto -> R.string.decoder_auto
        Decoder.Hardware -> R.string.decoder_hardware
        Decoder.Software -> R.string.decoder_software
    }

/** 列表连接符（中文「、」，英文「, 」），拼多目录、多扩展名时用 */
@Composable
fun enumSeparator(): String = stringResource(R.string.common_enum_sep)

/**
 * 单字段编辑（TMDB Key、直播源地址这类）。
 *
 * [fieldLabel] / [placeholder] 为 null 时用「凭证」那一套默认文案；
 * 直播源会传自己的两个值。**默认值不能写 `stringResource`**——data class 的参数
 * 在非 composable 上下文求值，所以这里用 null 当哨兵，到 InputDialog 里再解析。
 */
data class KeyEdit(
    val label: String,
    val value: String,
    val fieldLabel: String? = null,
    val placeholder: String? = null,
    /** 可选的输入校验：返回 false 时不保存并提示 [invalidMessage]（如 URL 必须以 http/https 开头） */
    val validate: ((String) -> Boolean)? = null,
    val invalidMessage: String? = null,
    val apply: (AppSettings, String) -> AppSettings,
)

/** 凭证行：只显示是否已填，不显示明文——截图分享设置页时不会泄露 */
@Composable
fun KeyRow(label: String, value: String, onEdit: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .padding(horizontal = D.Lg),
    ) {
        TvText(label, style = T.Body2, color = C.Text2, modifier = Modifier.weight(1f), maxLines = 1)
        TvText(
            text = if (value.isBlank()) {
                stringResource(R.string.common_not_set)
            } else {
                stringResource(
                    R.string.key_row_configured_fmt,
                    value.take(4),
                    value.takeLast(4),
                )
            },
            style = T.Caption,
            color = if (value.isBlank()) C.Text3 else C.Mint,
            maxLines = 1,
        )
        Box(Modifier.width(D.Lg))
        TvButton(onClick = onEdit, label = stringResource(R.string.common_modify), variant = TvButtonVariant.Ghost)
    }
}

/** 扫描 / 刮削任务的一行状态。Idle 时不占地方。 */
@Composable
fun JobLine(job: JobState, label: String, color: androidx.compose.ui.graphics.Color) {
    if (job.status == JobStatus.Idle) return

    val filesText = stringResource(R.string.settings_job_files_fmt, job.current)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Md),
        modifier = Modifier.padding(vertical = 3.dp),
    ) {
        when (job.status) {
            JobStatus.Running -> CircularProgressIndicator(
                color = color,
                strokeWidth = 1.5.dp,
                modifier = Modifier.size(11.dp),
            )

            JobStatus.Done -> Icon(
                painter = painterResource(R.drawable.ic_check_circle),
                contentDescription = null,
                tint = C.Mint,
                modifier = Modifier.size(11.dp),
            )

            else -> Icon(
                painter = painterResource(R.drawable.ic_alert),
                contentDescription = null,
                tint = C.Error,
                modifier = Modifier.size(11.dp),
            )
        }

        Column(Modifier.weight(1f)) {
            TvText(
                text = buildString {
                    append(label)
                    if (job.status == JobStatus.Running && job.current > 0) {
                        // 扫描阶段不知道总数（`total = 0`），只报已处理的文件数。
                        // 以前无条件拼 `/${job.total}`，电视上会显示「扫描 2300/0」。
                        if (job.total > 0) append(" ${job.current}/${job.total}") else append(" ").append(filesText)
                    }
                    val detail = (job.error ?: job.message).resolve()
                    if (detail.isNotBlank()) append("　").append(detail)
                },
                style = T.Caption,
                color = if (job.status == JobStatus.Failed) C.Error else C.Text2,
                maxLines = 1,
            )
            // 失败目录路径清单：主行只报个数，这里展开到具体哪条路径（收敛前 2 条 + 数量），
            // 排查「是哪个目录读不动」不用再翻 logcat。
            if (job.details.isNotEmpty()) {
                val head = stringResource(R.string.settings_job_failed_dirs)
                val more = stringResource(R.string.settings_job_failed_dirs_more, job.details.size)
                TvText(
                    text = buildString {
                        append(head)
                        append(job.details.take(2).joinToString("；"))
                        if (job.details.size > 2) append(more)
                    },
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 一条服务器：地址、共享、起始目录 + 测试/编辑/删除 */
@Composable
fun ServerBlock(
    server: SmbServer,
    testing: Boolean = false,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    /** 启用 / 停用。停用的服务器完全不参与扫描，媒体库里不会留下它的文件 */
    onToggle: () -> Unit = {},
    /** 2.4.17：媒体来源显示顺序（上移 / 下移），到头时对应按钮置灰 */
    canMoveUp: Boolean = false,
    canMoveDown: Boolean = false,
    onMoveUp: () -> Unit = {},
    onMoveDown: () -> Unit = {},
    /**
     * 设置页焦点记忆（B-10）：四个按钮各自绑定稳定 key，服务器列表变化后
     * RestoreFocusOnSettingsChange 才能把焦点还给刚操作的那个按钮。
     */
    focus: SettingsFocusState? = null,
) {
    val sep = enumSeparator()
    val kindTpl = stringResource(R.string.settings_server_root_kind_fmt)
    // joinToString 的 lambda 不是 composable 上下文，类型名先查成 map
    val kindLabels = MediaKind.entries.associateWith { stringResource(it.labelRes) }
    val neverText = stringResource(R.string.common_never)
    // 相对时间走 LocalResources：就地切语言时这份 Resources 会换，卡片文案跟着变
    val lastScan = TimeAgo.format(
        TimeAgo.of(LocalResources.current),
        System.currentTimeMillis(),
        server.lastScanAt,
    ).ifEmpty { neverText }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Lg),
        modifier = Modifier
            .fillMaxWidth()
            // 服务器条目是「卡片里的子卡片」，要比外层卡片亮（浮起）。
            // 但 ink1/ink3 的亮暗在深浅色下是反的：深色下 ink3(#192635) > ink1(#111B28)，
            // 浅色下 ink3(#D6DCE6) < ink1(#FFFFFF)——固定用 ink3 会让浅色下的条目发灰、
            // 比白卡片还暗，看着像凹陷。所以按主题取：深色用 ink3，浅色用 ink1（白）。
            .background(
                if (LocalDarkTheme.current) C.Ink3 else C.Ink1,
                RoundedCornerShape(D.RadiusPoster),
            )
            .padding(horizontal = D.Xl, vertical = D.Md),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_storage),
            contentDescription = null,
            tint = if (server.enabled) C.Mint else C.Text3,
            modifier = Modifier.size(15.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            TvText(server.name, style = T.Body2, color = C.Text1, maxLines = 1)
            TvText(
                // 协议名打头：同一台 NAS 的 SMB 与 WebDAV 条目地址形态不同（UNC vs URL），
                // 不标明时两个条目看起来一模一样，选错了表现就是「一直转圈」。
                text = when (server.protocol) {
                    StorageProtocol.SMB -> "SMB · \\\\${server.display}\\${server.share}"
                    StorageProtocol.WEBDAV -> "WebDAV · ${server.baseUrl}"
                    StorageProtocol.NFS -> "NFS · ${server.nfsUrl}"
                    StorageProtocol.LOCAL -> "${stringResource(R.string.protocol_local)} · ${server.localRootPath}"
                } + server.roots.takeIf { it.isNotEmpty() }?.joinToString(sep) { root ->
                    val slash = if (server.protocol == StorageProtocol.SMB) "\\" else "/"
                        slash + root.path.replace("/", slash) +
                            (root.kind?.let { kindTpl.format(kindLabels[it].orEmpty()) } ?: "")
                    }
                    .orEmpty(),
                style = T.Caption,
                color = C.Text3,
                // 两行：WebDAV 的 baseUrl 本身就长（http://host:port/Multimedia/Movie），
                // 后面还要拼各根目录与类型，单行必然把「/TV…」这类关键信息吃掉。
                // SMB 的 UNC 路径同理。留两行只让真正超长的条目变高，短条目不受影响。
                maxLines = 2,
            )
            // 目录数 + 最近扫描：2.2.3 起补上，规范 3.5 要求卡片能一眼看到这两项
            TvText(
                text = stringResource(
                    R.string.settings_server_dirs_fmt,
                    server.mediaRoots.size,
                    lastScan,
                ),
                style = T.Caption,
                color = C.Text3,
                maxLines = 1,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(D.Sm)) {
            // 2.4.17：上移 / 下移（纯图标，避免 6 个带字按钮把卡片撑出屏幕）
            TvButton(
                modifier = focus?.bind("srv_${server.id}_up") ?: Modifier,
                onClick = onMoveUp,
                icon = R.drawable.ic_chevron_up,
                contentDescription = stringResource(R.string.settings_server_move_up),
                variant = TvButtonVariant.Icon,
                enabled = canMoveUp,
            )
            TvButton(
                modifier = focus?.bind("srv_${server.id}_down") ?: Modifier,
                onClick = onMoveDown,
                icon = R.drawable.ic_chevron_down,
                contentDescription = stringResource(R.string.settings_server_move_down),
                variant = TvButtonVariant.Icon,
                enabled = canMoveDown,
            )
            // 启用开关放在最左：同一台 NAS 常同时配 SMB 与 WebDAV 两个条目，
            // 两个都启用会让扫描把同一部片扫两遍（条目内同一集出现两份文件），
            // 播放用哪个协议就变得不可预期。这里给用户一个直接的选择。
            TvButton(
                modifier = focus?.bind("srv_${server.id}_toggle") ?: Modifier,
                onClick = onToggle,
                label = stringResource(if (server.enabled) R.string.common_disable else R.string.common_enable),
                icon = if (server.enabled) R.drawable.ic_check_circle else R.drawable.ic_alert,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                modifier = focus?.bind("srv_${server.id}_test") ?: Modifier,
                onClick = onTest,
                label = stringResource(if (testing) R.string.common_testing else R.string.common_test),
                icon = R.drawable.ic_globe,
                variant = TvButtonVariant.Ghost,
                enabled = !testing,
            )
            TvButton(
                modifier = focus?.bind("srv_${server.id}_edit") ?: Modifier,
                onClick = onEdit,
                label = stringResource(R.string.common_edit),
                icon = R.drawable.ic_metadata,
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                modifier = focus?.bind("srv_${server.id}_delete") ?: Modifier,
                onClick = onDelete,
                label = stringResource(R.string.common_delete),
                icon = R.drawable.ic_close,
                variant = TvButtonVariant.Ghost,
            )
        }
    }
    VSpace(D.Md)
}

/** 自定义直播源的草稿：多一个「归国内还是全球」的字段 */
data class LiveSourceDraft(
    val id: String,
    val name: String,
    val url: String,
    val domestic: Boolean,
)

/**
 * 添加自定义直播源弹窗：名称（可空）+ M3U 地址 + 国内/全球归属。
 *
 * 归属用两个可聚焦 chip（[focusRing]）而不是下拉框：TV 上左右切换比展开下拉再选省事。
 */
@Composable
fun LiveSourceDialog(
    draft: LiveSourceDraft,
    onDraftChange: (LiveSourceDraft) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val nameFocus = remember { FocusRequester() }
    TvDialog(title = stringResource(R.string.settings_iptv_add), onDismiss = onDismiss, width = 620) {
        Box(Modifier.focusRequester(nameFocus)) {
            TvTextField(
                value = draft.name,
                onValueChange = { onDraftChange(draft.copy(name = it)) },
                label = stringResource(R.string.live_draft_name),
                placeholder = stringResource(R.string.live_draft_name_ph),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        VSpace(D.Lg)
        TvTextField(
            value = draft.url,
            onValueChange = { onDraftChange(draft.copy(url = it)) },
            label = stringResource(R.string.live_draft_url),
            placeholder = stringResource(R.string.live_draft_url_ph),
            modifier = Modifier.fillMaxWidth(),
        )
        VSpace(D.Lg)
        TvText(stringResource(R.string.live_draft_group), style = T.Caption, color = C.Text3)
        VSpace(D.Sm)
        Row(horizontalArrangement = Arrangement.spacedBy(D.Md)) {
            listOf(
                true to stringResource(R.string.common_domestic),
                false to stringResource(R.string.common_world),
            ).forEach { (dom, label) ->
                val sel = draft.domestic == dom
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        // 底色在焦点环之后：scale 只缩放后面的绘制，否则环会跟胶囊脱开
                        .focusRing(
                            onClick = { onDraftChange(draft.copy(domestic = dom)) },
                            scale = 1.06f,
                            shape = CircleShape,
                        )
                        .background(if (sel) C.SelectedTint else C.Glass, CircleShape)
                        .padding(horizontal = D.ChipPadH, vertical = D.Sm),
                ) {
                    TvText(
                        text = label,
                        style = T.Caption.copy(
                            fontWeight = if (sel) androidx.compose.ui.text.font.FontWeight(700)
                            else androidx.compose.ui.text.font.FontWeight(400),
                        ),
                        color = if (sel) C.Mint else C.Text2,
                        maxLines = 1,
                    )
                }
            }
        }
        VSpace(D.Xl)
        Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
            TvButton(
                onClick = onDismiss,
                label = stringResource(R.string.common_cancel),
                variant = TvButtonVariant.Ghost,
            )
            TvButton(
                onClick = onConfirm,
                label = stringResource(R.string.common_add),
                variant = TvButtonVariant.Primary,
                enabled = draft.url.isNotBlank(),
            )
        }
    }
    LaunchedEffect(Unit) { runCatching { nameFocus.requestFocus() } }
}

/**
 * 服务器编辑弹窗。
 *
 * 与引导页共用同一套字段，但不做目录浏览——编辑状态下用户已经知道路径，
 * 再塞一棵目录树进来只会让弹窗变得又高又难按。
 */
@Composable
fun ServerEditorDialog(
    initial: SmbServer?,
    onTest: suspend (SmbServer) -> Result<SmbServer>,
    /** [correction] 非 null 表示测试时自动改了配置（WebDAV 路径大小写），界面要告知用户 */
    onSave: (SmbServer, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var protocol by remember(initial) { mutableStateOf(initial?.protocol ?: StorageProtocol.SMB) }
    var host by remember(initial) { mutableStateOf(initial?.host.orEmpty()) }
    var port by remember(initial) {
        mutableStateOf((initial?.port ?: protocol.defaultPort).toString())
    }
    var share by remember(initial) { mutableStateOf(initial?.share.orEmpty()) }
    var basePath by remember(initial) { mutableStateOf(initial?.basePath.orEmpty()) }
    var nfsUidText by remember(initial) { mutableStateOf((initial?.nfsUid ?: 1000).toString()) }
    var nfsGidText by remember(initial) { mutableStateOf((initial?.nfsGid ?: 1000).toString()) }
    var nfsPipelined by remember(initial) { mutableStateOf(initial?.nfsPipelined ?: false) }
    var user by remember(initial) { mutableStateOf(initial?.username.orEmpty()) }
    var pass by remember(initial) { mutableStateOf(initial?.password.orEmpty()) }

    // HTTPS 与证书 pin 只在 WebDAV 下生效。fingerprint 存规范化后的 64 位小写十六进制；
    // 空串表示「只信系统 CA」。untrustedFingerprint 是测试失败时探测到的候选指纹，
    // 等用户点「信任此证书并重试」才写入 fingerprint。
    var tls by remember(initial) {
        mutableStateOf(
            (initial?.protocol ?: StorageProtocol.SMB) == StorageProtocol.WEBDAV &&
                initial?.tls == true,
        )
    }
    var fingerprint by remember(initial) {
        mutableStateOf(SslTrust.normalizeFingerprint(initial?.tlsFingerprint.orEmpty()).orEmpty())
    }
    var untrustedFingerprint by remember { mutableStateOf<String?>(null) }

    // WebDAV 的默认端口随 TLS 变：HTTP 5005 / HTTPS 5006（与 NAS 常见默认一致）
    fun defaultPortFor(p: StorageProtocol, https: Boolean): Int =
        if (p == StorageProtocol.WEBDAV && https) 5006 else p.defaultPort

    // 修正说明的模板在组合期取，供非 composable 的 onSuccess lambda 组装
    val pathTpl = stringResource(R.string.settings_correction_path_fmt)
    val rootsTpl = stringResource(R.string.settings_correction_roots_fmt)
    val emptyWord = stringResource(R.string.settings_correction_empty)
    val joinSep = stringResource(R.string.common_list_sep)
    val pathSep = stringResource(R.string.common_enum_sep)
    // 测试结果在协程里组装，拿不到组合上下文：先取当前语言的 Resources
    val res = LocalResources.current

    // 多目录的类型映射在引导页完成；弹窗里只维护路径的快速编辑，
    // 路径没变的目录保留原有类型
    var root by remember(initial, pathSep) {
        mutableStateOf(initial?.roots?.joinToString(pathSep) { it.path }.orEmpty())
    }

    var testing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun correctionNote(draft: SmbServer, tested: SmbServer): String? {
        val parts = buildList {
            if (tested.basePath != draft.basePath) {
                add(
                    pathTpl.format(
                        Locale.getDefault(),
                        draft.basePath.ifBlank { emptyWord },
                        tested.basePath,
                    ),
                )
            }
            if (tested.roots != draft.roots) {
                add(
                    rootsTpl.format(
                        Locale.getDefault(),
                        draft.roots.joinToString(pathSep) { it.path },
                        tested.roots.joinToString(pathSep) { it.path },
                    ),
                )
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(joinSep)
    }

    fun build() = SmbServer(
        id = initial?.id ?: ("srv-" + UUID.randomUUID().toString().take(8)),
        name = name.trim().ifBlank {
            if (protocol == StorageProtocol.LOCAL) {
                LocalPaths.normalize(host).substringAfterLast('/').ifBlank { "本地存储" }
            } else {
                host.trim()
            }
        },
        host = if (protocol == StorageProtocol.LOCAL) LocalPaths.normalize(host) else host.trim(),
        // 本地存储不走网络：端口固定 0，不参与任何连接逻辑
        port = if (protocol == StorageProtocol.LOCAL) {
            0
        } else {
            port.toIntOrNull()?.takeIf { it in 1..65535 } ?: defaultPortFor(protocol, tls)
        },
        // 切到 WebDAV 时**不清空** share：它虽然不再参与连接，但它是文件 id 的一段
        // （`serverId|share|path`）。清掉会让整库的 id 全变，播放记录随之失联。
        // 隐藏字段留着当 id 盐，是这里唯一刻意的取舍。
        // NFS 的 share 存的是导出路径（如 `/volume1/media`），必须保留前导 `/`；
        // SMB/WebDAV 的共享名不带斜杠，维持原来的 trim。
        share = if (protocol == StorageProtocol.NFS) {
            com.eleventv.tv.data.nfs.NfsPaths.normalizeExport(share)
        } else {
            share.trim().trim('/')
        },
        username = user.trim(),
        password = pass,
        protocol = protocol,
        // 留空时用共享名兜底：NAS 一律不允许列根目录，留空的必然结果是 403。
        // 顺带保住 id 稳定（id 里带 share），切协议不会让整库记录失配。
        basePath = if (protocol == StorageProtocol.WEBDAV) {
            basePath.trim().ifBlank { share.trim() }.trim('/')
        } else {
            ""
        },
        mediaRoots = root.split('、', ',')
            .map { it.trim().trim('/') }
            .filter { it.isNotBlank() }
            .distinct()
            .map { path -> MediaRoot(path, initial?.roots?.firstOrNull { it.path == path }?.kind) },
        // 编辑已有服务器时透传这三个字段（B-09）：漏掉会让保存后 enabled 被重置为 true、
        // lastScanAt 归零、tls 被关掉。指纹只在 WebDAV + HTTPS 时保留，避免切协议/关 TLS
        // 后把旧 pin 偷偷存成下一台服务器的信任锚。
        enabled = initial?.enabled ?: true,
        tls = protocol == StorageProtocol.WEBDAV && tls,
        tlsFingerprint = if (protocol == StorageProtocol.WEBDAV && tls) {
            SslTrust.normalizeFingerprint(fingerprint).orEmpty()
        } else {
            ""
        },
        nfsUid = nfsUidText.toIntOrNull()?.takeIf { it in 0..Int.MAX_VALUE } ?: 1000,
        nfsGid = nfsGidText.toIntOrNull()?.takeIf { it in 0..Int.MAX_VALUE } ?: 1000,
        nfsPipelined = nfsPipelined,
        lastScanAt = initial?.lastScanAt ?: 0L,
    )

    /**
     * 测试连接（可选带刚确认的 pin）。
     *
     * 失败且像是证书问题时，探测服务器证书指纹并展示让用户确认；探测只做 TLS 握手、
     * 不发 HTTP 请求，不会把用户名密码带出去。成功则沿用「测通即存」：把实际测通的
     * 那份（可能带 WebDAV 路径大小写修正）交给 onSave。
     */
    fun runTest(trustPin: String? = null) {
        testing = true
        error = null
        untrustedFingerprint = null
        scope.launch {
            val draft = build().let { d ->
                if (trustPin != null) d.copy(tls = true, tlsFingerprint = trustPin) else d
            }
            val r = onTest(draft)
            testing = false
            val ex = r.exceptionOrNull()
            if (ex != null) {
                val probe = if (draft.protocol == StorageProtocol.WEBDAV && draft.tls &&
                    SslTrust.isCertificateFailure(ex)
                ) {
                    withContext(Dispatchers.IO) {
                        SslTrust.probeResult(draft.host, draft.port)
                    }
                } else {
                    null
                }
                when {
                    // 过期 / 未生效证书不能给「信任并重试」按钮：pin 命中也会被有效期校验拒绝，
                    // 点了只会无限回到同一页。直接说明原因和该去 NAS 做什么。
                    probe != null && probe.isExpired() -> {
                        if (trustPin != null) fingerprint = ""
                        error = res.getString(
                            R.string.server_editor_tls_expired_fmt,
                            formatCertTime(probe.notAfter),
                        )
                    }
                    probe != null && probe.isNotYetValid() -> {
                        if (trustPin != null) fingerprint = ""
                        error = res.getString(
                            R.string.server_editor_tls_not_yet_valid_fmt,
                            formatCertTime(probe.notBefore),
                        )
                    }
                    probe != null -> untrustedFingerprint = probe.fingerprint
                    else -> error = ex.userText()?.resolveWith(res) ?: ex.message
                }
                return@launch
            }
            r.onSuccess { ok ->
                // 保存的是**测通的那份**，不是手里这份草稿：WebDAV 会在 404 时
                // 自动把路径大小写改成服务器实际写法，存草稿等于白测。
                onSave(ok, correctionNote(draft, ok))
            }
        }
    }

    // WebDAV 不需要共享名（路径直接在 URL 里），本地存储只需要目录路径，所以必填项随协议变
    val valid = if (protocol == StorageProtocol.LOCAL) {
        LocalPaths.normalize(host).isNotBlank()
    } else {
        host.isNotBlank() && (protocol == StorageProtocol.WEBDAV || share.isNotBlank())
    }

    TvDialog(
        title = stringResource(
            if (initial == null) R.string.server_editor_add else R.string.server_editor_edit,
        ),
        onDismiss = onDismiss,
        width = 560,
        actions = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(D.Lg),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TvButton(
                    onClick = { runTest() },
                    label = stringResource(R.string.server_editor_test_save),
                    icon = if (testing) null else R.drawable.ic_globe,
                    variant = TvButtonVariant.Primary,
                    enabled = valid && !testing,
                    loading = testing,
                )
                TvButton(
                    onClick = { onSave(build(), null) },
                    label = stringResource(R.string.server_editor_save),
                    variant = TvButtonVariant.Ghost,
                    enabled = valid,
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    TvButton(
                        onClick = onDismiss,
                        label = stringResource(R.string.common_cancel),
                        variant = TvButtonVariant.Ghost,
                    )
                }
            }
        },
    ) {
        ProtocolPicker(
            selected = protocol,
            onSelect = { picked ->
                if (picked != protocol) {
                    // 端口还停在旧协议的默认值时才跟着切，用户手填过的端口不动
                    if (port.toIntOrNull() == defaultPortFor(protocol, tls)) {
                        port = picked.defaultPort.toString()
                    }
                    // 切到 SMB 时清掉 HTTPS 与旧 pin：tls 只对 WebDAV 有意义，
                    // 残留的 pin 会让下次切回 WebDAV 时悄悄信任一张旧证书。
                    if (picked != StorageProtocol.WEBDAV) {
                        tls = false
                        fingerprint = ""
                        untrustedFingerprint = null
                    }
                    // SMB → WebDAV 时用共享名兜底路径前缀。
                    //
                    // NAS 的 WebDAV 把「共享文件夹」暴露成根下的第一层，所以共享名就是天然的
                    // 前缀。不补这一层，文件相对路径会从 `剧集/Show/01.mkv` 变成
                    // `media/剧集/Show/01.mkv`——扫描后文件 id 全变，播放记录、已刮削的
                    // 海报与简介全部对不上（id 由 serverId|share|path 派生）。
                    if (picked == StorageProtocol.WEBDAV && basePath.isBlank() && share.isNotBlank()) {
                        basePath = share.trim('/')
                    }
                    protocol = picked
                    error = null
                }
            },
        )
        VSpace(D.Lg)
        if (protocol == StorageProtocol.LOCAL) {
            LocalPathField(
                value = host,
                onValueChange = { host = it; error = null },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                Box(Modifier.weight(1f)) {
                    TvTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = stringResource(R.string.server_editor_host),
                        placeholder = stringResource(R.string.server_editor_host_ph),
                    )
                }
                Box(Modifier.width(96.dp)) {
                    TvTextField(
                        value = port,
                        onValueChange = { port = it },
                        label = stringResource(R.string.server_editor_port),
                        numberOnly = true,
                    )
                }
            }
        }
        VSpace(D.Lg)
        if (protocol == StorageProtocol.LOCAL) {
            // 本地存储没有共享名 / 路径前缀 / 账号密码
        } else if (protocol == StorageProtocol.SMB) {
            TvTextField(
                value = share,
                onValueChange = { share = it },
                label = stringResource(R.string.server_editor_share),
                placeholder = stringResource(R.string.server_editor_share_ph),
            )
        } else if (protocol == StorageProtocol.NFS) {
            TvTextField(
                value = share,
                onValueChange = { share = it },
                label = stringResource(R.string.server_editor_nfs_export),
                placeholder = stringResource(R.string.server_editor_nfs_export_ph),
            )
            VSpace(D.Sm)
            TvText(
                text = stringResource(R.string.server_editor_nfs_hint),
                style = T.Caption,
                color = C.Text3,
                maxLines = 3,
            )
        } else {
            TvTextField(
                value = basePath,
                onValueChange = { basePath = it },
                label = stringResource(R.string.server_editor_path),
                placeholder = stringResource(R.string.server_editor_path_ph),
            )
            VSpace(D.Sm)
            ToggleRow(
                label = stringResource(R.string.server_editor_tls),
                description = stringResource(R.string.server_editor_tls_desc),
                checked = tls,
                onToggle = {
                    val next = !tls
                    // 只在端口还停在旧默认值（HTTP 5005 / HTTPS 5006）时跟着切，
                    // 用户手填过的自定义端口不动。
                    if (port.toIntOrNull() == defaultPortFor(StorageProtocol.WEBDAV, tls)) {
                        port = defaultPortFor(StorageProtocol.WEBDAV, next).toString()
                    }
                    tls = next
                    untrustedFingerprint = null
                    error = null
                    // 关掉 HTTPS 即撤销已信任的证书 pin，避免下次打开时沿用旧指纹
                    if (!next) fingerprint = ""
                },
            )
        }
        VSpace(D.Lg)
        if (protocol == StorageProtocol.NFS) {
            // NFS 没有密码认证：身份是 AUTH_SYS 里的 uid/gid，由 NAS 按来源 IP 授权
            Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                Box(Modifier.weight(1f)) {
                    TvTextField(
                        value = nfsUidText,
                        onValueChange = { nfsUidText = it },
                        label = stringResource(R.string.server_editor_nfs_uid),
                        placeholder = "1000",
                        numberOnly = true,
                    )
                }
                Box(Modifier.weight(1f)) {
                    TvTextField(
                        value = nfsGidText,
                        onValueChange = { nfsGidText = it },
                        label = stringResource(R.string.server_editor_nfs_gid),
                        placeholder = "1000",
                        numberOnly = true,
                    )
                }
            }
            VSpace(D.Sm)
            ToggleRow(
                label = stringResource(R.string.server_editor_nfs_pipelined),
                description = stringResource(R.string.server_editor_nfs_pipelined_desc),
                checked = nfsPipelined,
                onToggle = { nfsPipelined = !nfsPipelined },
            )
        } else if (protocol != StorageProtocol.LOCAL) {
            Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                Box(Modifier.weight(1f)) {
                    TvTextField(
                        value = user,
                        onValueChange = { user = it },
                        label = stringResource(R.string.server_editor_user),
                        placeholder = stringResource(R.string.server_editor_user_ph),
                    )
                }
                Box(Modifier.weight(1f)) {
                    TvTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = stringResource(R.string.server_editor_pass),
                        password = true,
                    )
                }
            }
        }
        // WebDAV 走 HTTP + Basic 认证（用户名密码明文走网线），局域网内被嗅探即泄露；
        // SMB 是协议内加密握手，不在此列。HTTP 时用错误色醒目警告；HTTPS 时说明
        // 自签证书的信任流程并展示已信任的指纹。
        if (protocol == StorageProtocol.WEBDAV) {
            VSpace(D.Sm)
            if (!tls) {
                TvText(
                    text = stringResource(R.string.server_editor_webdav_warning),
                    style = T.Caption,
                    color = C.Error,
                    maxLines = 2,
                )
            } else {
                TvText(
                    text = stringResource(R.string.server_editor_webdav_https_hint),
                    style = T.Caption,
                    color = C.Text3,
                    maxLines = 2,
                )
                SslTrust.normalizeFingerprint(fingerprint)?.let { pin ->
                    TvText(
                        text = stringResource(
                            R.string.server_editor_tls_trusted_fmt,
                            SslTrust.formatFingerprint(pin),
                        ),
                        style = T.Caption,
                        color = C.Text3,
                        maxLines = 3,
                    )
                }
            }
        }
        VSpace(D.Lg)
        TvTextField(
            value = root,
            onValueChange = { root = it },
            label = stringResource(R.string.server_editor_roots),
            placeholder = stringResource(
                if (protocol == StorageProtocol.LOCAL) {
                    R.string.server_editor_roots_local_ph
                } else {
                    R.string.server_editor_roots_ph
                },
            ),
        )
        VSpace(D.Lg)
        TvTextField(
            value = name,
            onValueChange = { name = it },
            label = stringResource(R.string.server_editor_name),
            placeholder = stringResource(R.string.server_editor_name_ph),
        )

        if (untrustedFingerprint == null) {
            error?.let {
                VSpace(D.Lg)
                // 6 行：WebDAV 的 404 诊断会把「实际可用的子目录/大小写」一并带出来，
                // 4 行不够，截掉的正好是最有用的那半句
                TvText(it, style = T.Caption, color = C.Error, maxLines = 6)
            }
        }
        untrustedFingerprint?.let { fp ->
            VSpace(D.Lg)
            TvText(
                text = stringResource(R.string.server_editor_tls_untrusted),
                style = T.Caption,
                color = C.Error,
                maxLines = 4,
            )
            VSpace(D.Sm)
            TvText(
                text = SslTrust.formatFingerprint(fp),
                style = T.Caption,
                color = C.Text1,
                maxLines = 3,
            )
            VSpace(D.Sm)
            TvButton(
                onClick = {
                    fingerprint = fp
                    runTest(fp)
                },
                label = stringResource(R.string.server_editor_tls_trust_retry),
                icon = R.drawable.ic_check_circle,
                variant = TvButtonVariant.Ghost,
                enabled = !testing,
            )
        }
    }
}

/** 证书有效期展示：本地时区 `yyyy-MM-dd HH:mm`，仅用于「证书已过期/尚未生效」报错 */
internal fun formatCertTime(epochMs: Long): String =
    java.time.Instant.ofEpochMilli(epochMs)
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.getDefault()))
