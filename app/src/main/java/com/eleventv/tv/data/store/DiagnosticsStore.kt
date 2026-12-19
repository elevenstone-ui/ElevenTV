package com.eleventv.tv.data.store

import com.eleventv.tv.data.health.PlayerFailureReport
import com.eleventv.tv.data.health.StorageHealthData
import java.io.File

/**
 * NAS 健康与扫描摘要的本地缓存（2.4.0）。
 *
 * 不是业务真相，仅是「最近一次按需检测」的结果缓存：文件损坏/丢失时回退空数据，
 * 下次检测会重建；不纳入备份包，也不参与任何业务写入链路。
 */
class StorageHealthStore(file: File) {
    private val store = JsonStore(file)

    fun read(): StorageHealthData =
        store.read(StorageHealthData.serializer(), StorageHealthData())

    fun write(data: StorageHealthData): Boolean =
        store.write(StorageHealthData.serializer(), data)
}

/**
 * 最近一次播放故障报告（2.4.0）。仅本地诊断文件，不进备份。
 * `at == 0` 表示尚无记录。
 */
class PlayerFailureStore(file: File) {
    private val store = JsonStore(file)

    fun read(): PlayerFailureReport? {
        val report = store.read(PlayerFailureReport.serializer(), PlayerFailureReport())
        return report.takeIf { it.at > 0L }
    }

    fun write(report: PlayerFailureReport): Boolean =
        store.write(PlayerFailureReport.serializer(), report)
}
