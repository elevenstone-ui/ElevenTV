package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.ui.components.ConfirmDialog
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
import com.eleventv.tv.ui.resolveWith
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 数据备份与恢复（规范 3.6 第 6 类）。
 *
 * 支持导出、选一份恢复、删除不再需要的旧备份。删除走二次确认且只删备份目录内的
 * 合法 zip（见 [com.eleventv.tv.data.store.BackupManager.delete]）。条数多时只展示
 * 最近 5 份——电视上列表越长，遥控器越难挪。
 */
@Composable
fun BackupSettings(
    onListBackups: () -> List<com.eleventv.tv.data.store.BackupFile>,
    onExportBackup: suspend (String) -> com.eleventv.tv.data.store.ExportResult,
    onInspectBackup: (String) -> com.eleventv.tv.data.store.InspectResult,
    onRestoreBackup: suspend (String) -> com.eleventv.tv.data.store.RestoreResult,
    onDeleteBackup: (String) -> com.eleventv.tv.data.store.DeleteResult,
    backupDir: String,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // 导出/恢复结果在协程里取，拿不到组合上下文：先取当前语言的 Resources
    val res = LocalResources.current
    val focus = rememberSettingsFocus()

    var backups by remember { mutableStateOf(onListBackups()) }
    var restoreCandidate by remember {
        mutableStateOf<Pair<String, com.eleventv.tv.data.store.InspectResult>?>(null)
    }
    var deleteCandidate by remember {
        mutableStateOf<Pair<String, com.eleventv.tv.data.store.BackupFile>?>(null)
    }
    var exporting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Pair<String, String>?>(null) }

    // 协程里不能 stringResource，模板一律先取
    val exportOkTitle = stringResource(R.string.settings_backup_export_ok)
    val exportOkTpl = stringResource(R.string.settings_backup_export_ok_body_fmt)
    val emptyTitle = stringResource(R.string.settings_backup_empty_title)
    val emptyBody = stringResource(R.string.settings_backup_empty_body)
    val exportFailTitle = stringResource(R.string.settings_backup_export_fail)
    val restoreOkTitle = stringResource(R.string.settings_backup_restore_ok)
    val restoreOkTpl = stringResource(R.string.settings_backup_restore_ok_body_fmt)
    val restoreFailTitle = stringResource(R.string.settings_backup_restore_fail)
    val badTitle = stringResource(R.string.settings_backup_bad)
    val deleteOkTitle = stringResource(R.string.settings_backup_delete_ok)
    val deleteOkTpl = stringResource(R.string.settings_backup_delete_ok_body_fmt)
    val deleteFailTitle = stringResource(R.string.settings_backup_delete_fail)


    SettingsSectionScaffold(
        title = stringResource(R.string.settings_cat_backup),
        onBack = onBack,
    ) {
        item("backup") {
            SettingsCard(title = stringResource(R.string.settings_cat_backup)) {
                TvText(
                    text = stringResource(R.string.settings_backup_intro),
                    style = T.Body2,
                    color = C.Text2,
                )
                VSpace(D.Sm)
                InfoRow(
                    label = stringResource(R.string.settings_backup_dir),
                    value = backupDir,
                    valueMaxLines = Int.MAX_VALUE,
                )
                InfoRow(
                    label = stringResource(R.string.settings_backup_count),
                    value = stringResource(R.string.settings_backup_count_fmt, backups.size),
                )
                VSpace(D.Md)
                Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                    TvButton(
                        modifier = focus.bind("btn_export_backup"),
                        label = stringResource(
                            if (exporting) R.string.settings_backup_exporting else R.string.settings_backup_export,
                        ),
                        variant = TvButtonVariant.Primary,
                        enabled = !exporting,
                        loading = exporting,
                        onClick = {
                            exporting = true
                            scope.launch {
                                // 时间戳做文件名，冒号在 Linux/文件名里非法，用横杠
                                val stamp = java.text.SimpleDateFormat(
                                    "yyyyMMdd-HHmmss", Locale.US,
                                ).format(java.util.Date())
                                val r = onExportBackup(stamp)
                                exporting = false
                                backups = onListBackups()
                                message = when (r) {
                                    is com.eleventv.tv.data.store.ExportResult.Success ->
                                        exportOkTitle to exportOkTpl.format(
                                            Locale.getDefault(),
                                            r.name,
                                            r.fileCount,
                                            r.size / 1024,
                                            backupDir,
                                            "$backupDir/${r.name}",
                                        )

                                    is com.eleventv.tv.data.store.ExportResult.Empty ->
                                        emptyTitle to emptyBody

                                    is com.eleventv.tv.data.store.ExportResult.Failure ->
                                        exportFailTitle to r.reason.resolveWith(res)
                                }
                            }
                        },
                    )
                }
                if (backups.isNotEmpty()) {
                    VSpace(D.Lg)
                    TvText(
                        stringResource(R.string.settings_backup_existing),
                        style = T.Label,
                        color = C.Text3,
                    )
                    VSpace(D.Xs)
                    backups.take(5).forEach { b ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(D.Sm),
                        ) {
                            TvButton(
                                modifier = focus.bind("btn_restore_${b.name}"),
                                label = stringResource(R.string.settings_backup_restore_fmt, b.stamp, b.size / 1024),
                                variant = TvButtonVariant.Ghost,
                                onClick = {
                                    // 先只读校验，坏包不弹确认框，直接报错
                                    when (val ins = onInspectBackup(b.name)) {
                                        is com.eleventv.tv.data.store.InspectResult.Ok ->
                                            restoreCandidate = b.name to ins

                                        is com.eleventv.tv.data.store.InspectResult.Bad ->
                                            message = badTitle to ins.reason.resolveWith(res)
                                    }
                                },
                            )
                            TvButton(
                                modifier = focus.bind("btn_delete_${b.name}"),
                                label = stringResource(R.string.settings_backup_delete),
                                variant = TvButtonVariant.Ghost,
                                onClick = { deleteCandidate = b.name to b },
                            )
                        }
                        VSpace(D.Xs)
                    }
                }
            }
        }
    }

    RestoreFocusOnDialogClose(focus, restoreCandidate != null || deleteCandidate != null || message != null)

    restoreCandidate?.let { (name, ins) ->
        val names = (ins as? com.eleventv.tv.data.store.InspectResult.Ok)?.names ?: emptyList()
        ConfirmDialog(
            title = stringResource(R.string.settings_backup_restore_title),
            text = stringResource(
                R.string.settings_backup_restore_body_fmt,
                name.removePrefix("eleventv-backup-").removeSuffix(".zip"),
                names.size,
            ),
            confirmLabel = stringResource(R.string.settings_backup_restore_confirm),
            danger = true,
            onConfirm = {
                restoreCandidate = null
                scope.launch {
                    val r = onRestoreBackup(name)
                    backups = onListBackups()
                    message = when (r) {
                        is com.eleventv.tv.data.store.RestoreResult.Success ->
                            restoreOkTitle to restoreOkTpl.format(Locale.getDefault(), r.fileCount)

                        is com.eleventv.tv.data.store.RestoreResult.Failure ->
                            restoreFailTitle to r.reason.resolveWith(res)
                    }
                }
            },
            onDismiss = { restoreCandidate = null },
        )
    }

    deleteCandidate?.let { (name, file) ->
        ConfirmDialog(
            title = stringResource(R.string.settings_backup_delete_title),
            text = stringResource(
                R.string.settings_backup_delete_body_fmt,
                file.stamp,
                file.size / 1024,
            ),
            confirmLabel = stringResource(R.string.settings_backup_delete_confirm),
            danger = true,
            onConfirm = {
                deleteCandidate = null
                scope.launch {
                    val r = onDeleteBackup(name)
                    backups = onListBackups()
                    message = when (r) {
                        is com.eleventv.tv.data.store.DeleteResult.Success -> {
                            // 刚删掉的按钮已不在组合里：焦点改指到稳定存在的导出按钮
                            focus.redirectTo("btn_export_backup")
                            deleteOkTitle to deleteOkTpl.format(
                                Locale.getDefault(),
                                file.stamp,
                                backups.size,
                            )
                        }

                        is com.eleventv.tv.data.store.DeleteResult.Failure ->
                            deleteFailTitle to r.reason.resolveWith(res)
                    }
                }
            },
            onDismiss = { deleteCandidate = null },
        )
    }

    message?.let { (title, text) ->
        MessageDialog(title = title, text = text, onDismiss = { message = null })
    }
}
