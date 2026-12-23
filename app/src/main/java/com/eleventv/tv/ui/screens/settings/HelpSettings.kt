package com.eleventv.tv.ui.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.BuildConfig
import com.eleventv.tv.ImageCache
import com.eleventv.tv.R
import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.util.FeedbackReport
import com.eleventv.tv.ui.components.InfoRow
import com.eleventv.tv.ui.components.MessageDialog
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 问题反馈的 GitHub Issues 地址 */
private const val FEEDBACK_URL = "https://github.com/elevenstone-ui/ElevenTV/issues"

/**
 * 使用帮助与问题反馈（从「关于 ElevenTV」进入）。
 *
 * 把「首次使用怎么走」和「遇到问题先查什么」放在电视上随手能打开的地方：
 * 快速上手 4 步、常见问题、以及问题反馈（导出不含凭据的诊断信息 / 复制 / 打开 GitHub Issues）。
 * 反馈信息拼装见 [FeedbackReport]，导出到 `Android/data/com.eleventv.tv/files/feedback/`，
 * 用户可以用 `adb pull` 或文件管理器取出后贴到 Issue 里。
 */
@Composable
fun HelpSettings(
    settings: AppSettings,
    servers: List<SmbServer>,
    entryCount: Int,
    scrapedCount: Int,
    playerFailure: PlayerFailureReport?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = rememberSettingsFocus()

    var cacheBytes by remember { mutableStateOf(0L) }
    var message by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(Unit) {
        cacheBytes = withContext(Dispatchers.IO) { ImageCache.diskUsageBytes(context) }
    }

    fun buildReport(): String = FeedbackReport.build(
        versionName = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE,
        buildStamp = BuildConfig.BUILD_STAMP,
        device = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim(),
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        androidSdk = Build.VERSION.SDK_INT,
        abis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
        settings = settings,
        servers = servers,
        entryCount = entryCount,
        scrapedCount = scrapedCount,
        imageCacheBytes = cacheBytes,
        playerFailure = playerFailure,
    )

    val exportOkTitle = stringResource(R.string.help_feedback_export_ok_title)
    val exportOkTpl = stringResource(R.string.help_feedback_export_ok_body_fmt)
    val exportFailTitle = stringResource(R.string.help_feedback_export_fail)
    val copiedText = stringResource(R.string.help_feedback_copied)
    val openFailTpl = stringResource(R.string.help_feedback_open_fail_fmt)
    val feedbackTitle = stringResource(R.string.help_feedback_title)

    val faq = listOf(
        stringResource(R.string.help_faq_q1) to stringResource(R.string.help_faq_a1),
        stringResource(R.string.help_faq_q2) to stringResource(R.string.help_faq_a2),
        stringResource(R.string.help_faq_q3) to stringResource(R.string.help_faq_a3),
        stringResource(R.string.help_faq_q4) to stringResource(R.string.help_faq_a4),
        stringResource(R.string.help_faq_q5) to stringResource(R.string.help_faq_a5),
        stringResource(R.string.help_faq_q6) to stringResource(R.string.help_faq_a6),
        stringResource(R.string.help_faq_q7) to stringResource(R.string.help_faq_a7),
        stringResource(R.string.help_faq_q8) to stringResource(R.string.help_faq_a8),
    )

    SettingsSectionScaffold(
        title = stringResource(R.string.settings_about_help_title),
        onBack = onBack,
    ) {
        item("help_quick") {
            SettingsCard(
                title = stringResource(R.string.help_quick_title),
                modifier = Modifier.focusRing(onClick = null, shape = RoundedCornerShape(12.dp)),
            ) {
                TvText(
                    text = stringResource(R.string.help_quick_1),
                    style = T.Body2,
                    color = C.Text2,
                )
                VSpace(D.Sm)
                TvText(
                    text = stringResource(R.string.help_quick_2),
                    style = T.Body2,
                    color = C.Text2,
                )
                VSpace(D.Sm)
                TvText(
                    text = stringResource(R.string.help_quick_3),
                    style = T.Body2,
                    color = C.Text2,
                )
                VSpace(D.Sm)
                TvText(
                    text = stringResource(R.string.help_quick_4),
                    style = T.Body2,
                    color = C.Text2,
                )
            }
        }

        item("help_faq") {
            SettingsCard(
                title = stringResource(R.string.help_faq_title),
                modifier = Modifier.focusRing(onClick = null, shape = RoundedCornerShape(12.dp)),
            ) {
                faq.forEachIndexed { index, (q, a) ->
                    if (index > 0) VSpace(D.Lg)
                    TvText(text = q, style = T.Label, color = C.Text1)
                    VSpace(D.Xs)
                    TvText(text = a, style = T.Body2, color = C.Text2)
                }
            }
        }

        item("help_feedback") {
            SettingsCard(
                title = stringResource(R.string.help_feedback_title),
                modifier = Modifier.focusRing(onClick = null, shape = RoundedCornerShape(12.dp)),
            ) {
                TvText(
                    text = stringResource(R.string.help_feedback_desc),
                    style = T.Body2,
                    color = C.Text2,
                )
                VSpace(D.Sm)
                TvText(
                    text = stringResource(R.string.help_feedback_privacy),
                    style = T.Caption,
                    color = C.Text3,
                )
                VSpace(D.Md)
                InfoRow(
                    label = stringResource(R.string.help_feedback_url_label),
                    value = FEEDBACK_URL,
                    valueMaxLines = Int.MAX_VALUE,
                )
                VSpace(D.Md)
                Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                    TvButton(
                        modifier = focus.bind("btn_feedback_export"),
                        label = stringResource(R.string.help_feedback_export),
                        variant = TvButtonVariant.Primary,
                        onClick = {
                            scope.launch {
                                val report = buildReport()
                                val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
                                val dir = File(baseDir, FeedbackReport.DIR_NAME)
                                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                                    .format(Date())
                                val file = File(dir, "eleventv-feedback-$stamp.txt")
                                val ok = runCatching {
                                    dir.mkdirs()
                                    file.writeText(report)
                                }.isSuccess
                                message = if (ok) {
                                    exportOkTitle to exportOkTpl.format(
                                        Locale.getDefault(),
                                        file.absolutePath,
                                        file.absolutePath,
                                    )
                                } else {
                                    exportFailTitle to file.absolutePath
                                }
                            }
                        },
                    )
                    TvButton(
                        modifier = focus.bind("btn_feedback_copy"),
                        label = stringResource(R.string.help_feedback_copy),
                        variant = TvButtonVariant.Ghost,
                        onClick = {
                            val ok = runCatching {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("ElevenTV", buildReport()))
                            }.isSuccess
                            if (ok) message = copiedText to FEEDBACK_URL
                        },
                    )
                    TvButton(
                        modifier = focus.bind("btn_feedback_open"),
                        label = stringResource(R.string.help_feedback_open),
                        variant = TvButtonVariant.Ghost,
                        onClick = {
                            val opened = runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(FEEDBACK_URL))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.isSuccess
                            if (!opened) {
                                message = feedbackTitle to
                                    openFailTpl.format(Locale.getDefault(), FEEDBACK_URL)
                            }
                        },
                    )
                }
            }
        }
    }

    RestoreFocusOnDialogClose(focus, message != null)

    message?.let { (title, text) ->
        MessageDialog(title = title, text = text, onDismiss = { message = null })
    }
}
