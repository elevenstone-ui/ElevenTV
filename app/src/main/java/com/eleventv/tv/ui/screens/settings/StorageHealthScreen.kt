package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.health.ServerHealthRecord
import com.eleventv.tv.data.health.StorageHealthData
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.data.model.ThroughputSample
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.TvButton
import com.eleventv.tv.ui.components.TvButtonVariant
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * NAS 健康与媒体可用性面板（2.4.0）。
 *
 * 原则：**按需检测**——打开页面时后台检测一次启用中的服务器（仅连通性/延迟），
 * 手动「检测」/「检测全部」会连测速一起刷新；另有上次扫描摘要（失败目录、超深跳过）。
 * 不做常驻轮询，避免反复唤醒 NAS 与电视待机耗电。检测结果由仓储持久化到本地缓存。
 */
@Composable
fun StorageHealthScreen(
    servers: List<SmbServer>,
    data: StorageHealthData,
    /** 第二参数 countHealth：自动探活传 false，不递增 okCount/failCount（2.4.10 审查 P3-3） */
    onTest: suspend (SmbServer, Boolean) -> Result<SmbServer>,
    onMeasureThroughput: suspend (SmbServer) -> ThroughputSample?,
    onScan: () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(setOf<String>()) }

    val runChecks: suspend (List<SmbServer>, Boolean) -> Unit = { targets, countHealth ->
        for (srv in targets) {
            if (!srv.enabled || srv.id in checking) continue
            checking = checking + srv.id
            try {
                val result = onTest(srv, countHealth)
                if (result.isSuccess && countHealth) onMeasureThroughput(srv)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 失败状态已由仓储写入健康缓存；这里只负责不中断后续服务器的检测
            } finally {
                checking = checking - srv.id
            }
        }
    }

    // 打开页面时按需检测一次（不进后台循环）。key 固定 Unit：本次进入只自动跑一次。
    LaunchedEffect(Unit) {
        runChecks(servers.filter { it.enabled }, false)
    }

    SettingsSectionScaffold(
        title = stringResource(R.string.storage_health_title),
        onBack = onBack,
    ) {
        item("healthIntro") {
            SettingsCard(title = stringResource(R.string.storage_health_title)) {
                TvText(
                    text = stringResource(R.string.settings_storage_health_desc),
                    style = T.Body2,
                    color = C.Text2,
                    maxLines = 3,
                )
                VSpace(D.Lg)
                if (servers.isEmpty()) {
                    TvText(
                        text = stringResource(R.string.storage_health_no_servers),
                        style = T.Body2,
                        color = C.Text3,
                        maxLines = 2,
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                        TvButton(
                            onClick = {
                                scope.launch {
                                    runChecks(servers.filter { it.enabled }, true)
                                }
                            },
                            label = stringResource(R.string.storage_health_check_all),
                            icon = R.drawable.ic_gauge,
                            variant = TvButtonVariant.Primary,
                            enabled = servers.any { it.enabled } && checking.isEmpty(),
                            loading = checking.isNotEmpty(),
                        )
                    }
                }
            }
        }

        item("scanHealth") {
            val scan = data.scan
            SettingsCard(title = stringResource(R.string.storage_health_scan_card)) {
                if (scan.at <= 0L) {
                    TvText(
                        text = stringResource(R.string.storage_health_scan_none),
                        style = T.Body2,
                        color = C.Text3,
                    )
                } else {
                    val ok = scan.ok && scan.failedDirs.isEmpty()
                    TvText(
                        text = stringResource(
                            if (ok) R.string.storage_health_scan_ok else R.string.storage_health_scan_failed,
                        ),
                        style = T.Body2,
                        color = if (ok) C.Mint else C.Error,
                        maxLines = 2,
                    )
                    VSpace(D.Xs)
                    TvText(
                        text = stringResource(R.string.storage_health_scan_at_fmt, formatHealthTime(scan.at)),
                        style = T.Caption,
                        color = C.Text2,
                        maxLines = 1,
                    )
                    VSpace(D.Xs)
                    TvText(
                        text = stringResource(
                            R.string.storage_health_scan_detail_fmt,
                            scan.entryCount,
                            scan.failedDirs.size,
                            scan.skippedDeepDirs,
                        ),
                        style = T.Caption,
                        color = C.Text2,
                        maxLines = 2,
                    )
                    if (scan.failedDirs.isNotEmpty()) {
                        VSpace(D.Xs)
                        TvText(
                            text = stringResource(
                                R.string.storage_health_scan_failed_dirs_fmt,
                                scan.failedDirs.joinToString("\n"),
                            ),
                            style = T.Caption,
                            color = C.Error,
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                }
                VSpace(D.Lg)
                Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                    TvButton(
                        onClick = onScan,
                        label = stringResource(R.string.health_action_rescan),
                        icon = R.drawable.ic_scan,
                        variant = TvButtonVariant.Ghost,
                    )
                }
            }
        }

        servers.forEach { server ->
            item("serverHealth_${server.id}") {
                val rec = data.recordOf(server.id)
                val isChecking = server.id in checking
                val statusRes = when {
                    !server.enabled -> R.string.storage_health_status_disabled
                    isChecking -> R.string.storage_health_status_checking
                    rec?.lastOk == true -> R.string.storage_health_status_ok
                    rec?.lastOk == false -> R.string.storage_health_status_fail
                    else -> R.string.storage_health_status_unknown
                }
                val statusColor = when {
                    !server.enabled -> C.Text3
                    isChecking -> C.Text2
                    rec?.lastOk == true -> C.Mint
                    rec?.lastOk == false -> C.Error
                    else -> C.Text3
                }
                SettingsCard(title = server.name) {
                    TvText(
                        text = "${server.display} · " +
                            (if (server.protocol == com.eleventv.tv.data.model.StorageProtocol.LOCAL) {
                                stringResource(R.string.protocol_local)
                            } else {
                                server.protocol.label
                            }) +
                            " · ${stringResource(statusRes)}",
                        style = T.Body2,
                        color = statusColor,
                        maxLines = 2,
                    )
                    if (rec != null) {
                        VSpace(D.Sm)
                        if (rec.lastCheckAt > 0L) {
                            TvText(
                                text = stringResource(
                                    R.string.storage_health_last_check_fmt,
                                    formatHealthTime(rec.lastCheckAt),
                                    rec.latencyMs,
                                ),
                                style = T.Caption,
                                color = C.Text2,
                                maxLines = 1,
                            )
                        }
                        if (rec.okCount > 0 || rec.failCount > 0) {
                            VSpace(D.Xs)
                            TvText(
                                text = stringResource(
                                    R.string.storage_health_counts_fmt,
                                    rec.okCount,
                                    rec.failCount,
                                ),
                                style = T.Caption,
                                color = C.Text2,
                                maxLines = 1,
                            )
                        }
                        if (rec.lastOkAt > 0L) {
                            VSpace(D.Xs)
                            TvText(
                                text = stringResource(
                                    R.string.storage_health_last_ok_fmt,
                                    formatHealthTime(rec.lastOkAt),
                                ),
                                style = T.Caption,
                                color = C.Text2,
                                maxLines = 1,
                            )
                        }
                        if (rec.lastFailAt > 0L) {
                            VSpace(D.Xs)
                            TvText(
                                text = stringResource(
                                    R.string.storage_health_last_fail_fmt,
                                    formatHealthTime(rec.lastFailAt),
                                ),
                                style = T.Caption,
                                color = C.Text2,
                                maxLines = 1,
                            )
                        }
                        VSpace(D.Xs)
                        TvText(
                            text = if (rec.throughputMbps != null) {
                                stringResource(
                                    R.string.storage_health_throughput_fmt,
                                    rec.throughputMbps,
                                    rec.throughputBytes / 1_048_576.0,
                                    rec.throughputMs,
                                )
                            } else {
                                stringResource(R.string.storage_health_no_throughput)
                            },
                            style = T.Caption,
                            color = C.Text2,
                            maxLines = 2,
                        )
                        if (rec.lastError.isNotBlank()) {
                            VSpace(D.Xs)
                            TvText(
                                text = stringResource(
                                    R.string.storage_health_last_error_fmt,
                                    rec.lastError,
                                ),
                                style = T.Caption,
                                color = C.Error,
                                maxLines = 3,
                            )
                        }
                    }
                    VSpace(D.Lg)
                    Row(horizontalArrangement = Arrangement.spacedBy(D.Lg)) {
                        TvButton(
                            onClick = {
                                scope.launch { runChecks(listOf(server), true) }
                            },
                            label = stringResource(
                                if (isChecking) R.string.storage_health_status_checking
                                else R.string.storage_health_check_one,
                            ),
                            icon = R.drawable.ic_refresh,
                            variant = TvButtonVariant.Ghost,
                            enabled = server.enabled,
                            loading = isChecking,
                        )
                    }
                }
            }
        }
    }
}

private fun formatHealthTime(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
