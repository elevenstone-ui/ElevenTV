package com.eleventv.tv

import android.app.Application
import android.content.Context
import android.util.Log
import coil.Coil
import com.eleventv.tv.data.repo.LocalRepository
import com.eleventv.tv.data.scrape.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * 应用容器。
 *
 * 全局只在这里创建一次 [LocalRepository]：扫描、刮削、播放记录必须共享同一份状态，
 * 否则一边扫描一边播放时，两处看到的媒体库会对不上。
 */
class ElevenApp : Application() {

    lateinit var repository: LocalRepository
        private set

    /** 应用级作用域：跟随进程存活，不随 Activity 销毁而取消 */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 在 `super` 之前把 base context 的 locale 覆盖成 [uiLanguage]。
     *
     * 这一步早于 `onCreate`（也早于 `repository.init()` 的协程读配置），所以不能依赖
     * repository，直接同步读 `settings.json` 的 `uiLanguage` 字段。选 `zh`/`zh-TW`/`en`
     * 就覆盖整个进程默认 Locale，后续所有 Activity 的 resources 都会走对应该语言；
     * `auto` 或读不到就不动，交给系统。
     */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.applyLanguage(base, LocaleHelper.readUiLanguage(base)))
    }

    override fun onCreate() {
        super.onCreate()

        // 备份 zip 放外部专属目录：无需存储权限，且 adb pull/push 就能取放
        // （这台电视的 SAF 文件选择器是系统占位桩，弹不出文件管理器）。
        val backupDir = getExternalFilesDir("backup") ?: File(filesDir, "eleventv-backup")
        repository = LocalRepository(filesDir, appScope, backupDir)
        appScope.launch { repository.init() }

        // 图片反代前缀跟着设置走：改完设置页立刻生效，不用重启、不用重刮。
        // collect 会先发一次当前值（含刚从 settings.json 读出的旧配置），
        // 所以冷启动首屏也用得上。
        appScope.launch {
            repository.settings.collect {
                Http.imageBaseUrl = it.imageBaseUrl
                Http.fanartImageBaseUrl = it.fanartImageBaseUrl
            }
        }

        // 海报域名与刮削必须共用同一个客户端（共用 DoH 解析缓存），
        // 否则刮削拿到了海报地址、列表却一片灰。
        // 缓存配置（磁盘 256MB / 内存 20%）见 [ImageCache]：Coil 默认没有磁盘缓存，
        // 冷启动每张海报都要重新下载 + 解码，滚动卡顿主要来源就在这。
        Coil.setImageLoader(ImageCache.newImageLoader(this))

        // SMB 空闲连接回收：原来只在「下一次访问 NAS」时才顺带清理，看完片不再用
        // 就一直挂到进程结束（NAS 侧会看到一条常驻会话，部分机型还会在长时间空闲后
        // 单方面踢掉，下次起播多一次握手）。这里按分钟级定时清理，与用前清理并存。
        appScope.launch {
            while (true) {
                delay(SMB_SWEEP_INTERVAL_MS)
                runCatching { repository.smb.sweepIdle() }
                    .onFailure { Log.w("ElevenTV", "SMB 空闲连接回收失败：${it.message}") }
            }
        }
    }

    private companion object {
        /** 1 分钟扫一次：IDLE_MS（3 分钟）本身已经限定了不会误伤在用连接 */
        const val SMB_SWEEP_INTERVAL_MS = 60_000L
    }
}
