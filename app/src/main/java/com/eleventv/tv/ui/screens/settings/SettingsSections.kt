package com.eleventv.tv.ui.screens.settings

import androidx.compose.runtime.Composable
import com.eleventv.tv.data.health.LibraryHealthReport
import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.health.StorageHealthData
import com.eleventv.tv.data.model.AppSettings
import com.eleventv.tv.data.model.JobState
import com.eleventv.tv.data.model.SmbServer
import com.eleventv.tv.ui.screens.SettingsSectionId

/**
 * 设置二级页的路由：按 [sectionId] 分发到对应分类。
 *
 * 每个分类各是一个独立 Composable、各自持有自己的弹窗与焦点记忆——这样进入一个分类时，
 * 别的分类的服务器列表、备份列表、编辑草稿都不会参与组合，滚动和焦点也从零开始，
 * 不会出现「从媒体库退出来再进网络存储，焦点停在某个不存在的按钮上」。
 */
@Composable
fun SettingsSectionScreen(
    sectionId: String,
    servers: List<SmbServer>,
    settings: AppSettings,
    scanJob: JobState,
    scrapeJob: JobState,
    libraryStorageFault: Boolean,
    entryCount: Int,
    scrapedCount: Int,
    unmatchedCount: Int,
    onOpenUnmatched: () -> Unit,
    libraryHealth: LibraryHealthReport,
    storageHealth: StorageHealthData,
    playerFailure: PlayerFailureReport?,
    onOpenSubSection: (String) -> Unit,
    onOpenEntry: (String) -> Unit,
    onTest: suspend (SmbServer, Boolean) -> Result<SmbServer>,
    onMeasureThroughput: suspend (SmbServer) -> com.eleventv.tv.data.model.ThroughputSample?,
    onSaveServer: (SmbServer) -> Unit,
    onDeleteServer: (String) -> Unit,
    onMoveServer: (String, Int) -> Unit,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onFullScan: () -> Unit,
    onScrapeAll: (Boolean) -> Unit,
    onClearScraped: () -> Unit,
    onExportNfo: suspend () -> com.eleventv.tv.data.model.AppText,
    onDiagnose: suspend () -> List<com.eleventv.tv.data.scrape.ScrapeDiagnostics.Item>,
    onDiagnosePlayer: suspend () -> List<com.eleventv.tv.ui.player.Check>,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onListBackups: () -> List<com.eleventv.tv.data.store.BackupFile>,
    onExportBackup: suspend (String) -> com.eleventv.tv.data.store.ExportResult,
    onInspectBackup: (String) -> com.eleventv.tv.data.store.InspectResult,
    onRestoreBackup: suspend (String) -> com.eleventv.tv.data.store.RestoreResult,
    onDeleteBackup: (String) -> com.eleventv.tv.data.store.DeleteResult,
    backupDir: String,
    onUiLanguageChange: (String) -> Unit,
    onBack: () -> Unit,
) {
    when (sectionId) {
        SettingsSectionId.PLAYBACK -> PlaybackSettings(
            settings = settings,
            playerFailure = playerFailure,
            onUpdateSettings = onUpdateSettings,
            onDiagnosePlayer = onDiagnosePlayer,
            onBack = onBack,
        )

        SettingsSectionId.LIBRARY -> LibrarySettings(
            settings = settings,
            scanJob = scanJob,
            scrapeJob = scrapeJob,
            libraryStorageFault = libraryStorageFault,
            entryCount = entryCount,
            scrapedCount = scrapedCount,
            unmatchedCount = unmatchedCount,
            onOpenHealth = { onOpenSubSection(SettingsSectionId.LIBRARY_HEALTH) },
            onOpenUnmatched = onOpenUnmatched,
            onUpdateSettings = onUpdateSettings,
            onScan = onScan,
            onStopScan = onStopScan,
            onFullScan = onFullScan,
            onScrapeAll = onScrapeAll,
            onClearScraped = onClearScraped,
            onExportNfo = onExportNfo,
            onDiagnose = onDiagnose,
            onBack = onBack,
        )

        SettingsSectionId.STORAGE -> StorageSettings(
            servers = servers,
            settings = settings,
            onTest = { server -> onTest(server, true) },
            onMeasureThroughput = onMeasureThroughput,
            onSaveServer = onSaveServer,
            onDeleteServer = onDeleteServer,
            onMoveServer = onMoveServer,
            onOpenHealth = { onOpenSubSection(SettingsSectionId.STORAGE_HEALTH) },
            onBack = onBack,
        )

        SettingsSectionId.LIBRARY_HEALTH -> LibraryHealthScreen(
            report = libraryHealth,
            onOpenEntry = onOpenEntry,
            onScan = onScan,
            onScrapeAll = onScrapeAll,
            onBack = onBack,
        )

        SettingsSectionId.STORAGE_HEALTH -> StorageHealthScreen(
            servers = servers,
            data = storageHealth,
            onTest = onTest,
            onMeasureThroughput = onMeasureThroughput,
            onScan = onScan,
            onBack = onBack,
        )

        SettingsSectionId.IPTV -> IptvSettings(
            settings = settings,
            onUpdateSettings = onUpdateSettings,
            onBack = onBack,
        )

        SettingsSectionId.APPEARANCE -> AppearanceSettings(
            settings = settings,
            onUpdateSettings = onUpdateSettings,
            onUiLanguageChange = onUiLanguageChange,
            onBack = onBack,
        )

        SettingsSectionId.BACKUP -> BackupSettings(
            onListBackups = onListBackups,
            onExportBackup = onExportBackup,
            onInspectBackup = onInspectBackup,
            onRestoreBackup = onRestoreBackup,
            onDeleteBackup = onDeleteBackup,
            backupDir = backupDir,
            onBack = onBack,
        )

        SettingsSectionId.ABOUT -> AboutSettings(
            onOpenHelp = { onOpenSubSection(SettingsSectionId.HELP) },
            onBack = onBack,
        )

        SettingsSectionId.HELP -> HelpSettings(
            settings = settings,
            servers = servers,
            entryCount = entryCount,
            scrapedCount = scrapedCount,
            playerFailure = playerFailure,
            onBack = onBack,
        )

        // 未知 id 不应该出现（入口全来自 SettingsSectionId）；退回设置首页而不是空白页
        else -> onBack()
    }
}
