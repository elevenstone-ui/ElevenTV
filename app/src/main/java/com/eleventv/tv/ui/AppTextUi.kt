package com.eleventv.tv.ui

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import com.eleventv.tv.data.model.AppText

/**
 * 把数据层产出的 [AppText] 渲染成当前语言的字符串。
 *
 * 走 `LocalResources`（2.2.4 起由 `AppRoot` 按 `uiLanguage` 提供）：切界面语言时
 * 这份 Resources 会换，正在显示的任务栏、诊断结果、备份提示都跟着变，
 * 不会留一条「扫描完成：338 部」卡在旧语言上。
 *
 * 组合函数之外的场合（例如要给 `ContentDescription` 预先算好，或在非组合的
 * 回调里比较文案）用 [resolveWith] 显式传 Resources。
 */
@Composable
fun AppText.resolve(): String = resolveWith(LocalResources.current)

fun AppText.resolveWith(res: Resources): String = when (this) {
    is AppText.Of -> when (val ref = id.resRef()) {
        is ResRef.Str -> res.getString(ref.id, *args.unwrapAll(res))
        // 数量文案被当成普通文案用了：按 1 取，至少不崩。
        // 复数格式串里通常用 %1$d 承载数量（「%1$d 个目录读取失败」），调用方没传参数时
        // 要把 1 补成格式参数，否则 getQuantityString 无参格式化会抛
        // MissingFormatArgumentException。
        is ResRef.Plurals -> {
            val fmt = args.unwrapAll(res)
            res.getQuantityString(ref.id, 1, *(if (fmt.isEmpty()) arrayOf<Any>(1) else fmt))
        }
    }

    is AppText.Count -> when (val ref = id.resRef()) {
        // 数量文案：count 既决定英文 one / other，也对应格式串里的 %1$d，
        // 必须作为第一个格式参数传进去（2.2.30 真机崩溃：扫描有失败目录后，
        // 打开「设置 → 媒体库」渲染 SCAN_DONE_FAILED_DIRS 直接抛
        // MissingFormatArgumentException: Format specifier '%1$d'）。
        // 其余 args 依次对应 %2$…。
        is ResRef.Plurals -> res.getQuantityString(ref.id, count, count, *args.unwrapAll(res))
        // 普通 string 被当成数量文案用了：退回 getString，不让界面因为一条文案
        // 的类型写错而崩掉
        is ResRef.Str -> res.getString(ref.id, *args.unwrapAll(res))
    }

    is AppText.Raw -> text

    is AppText.Join -> {
        val sep = separator?.let { (it.resRef() as ResRef.Str).id.let(res::getString) }.orEmpty()
        parts.joinToString(sep) { it.resolveWith(res) }
    }

    AppText.None -> ""
}

/** 参数里嵌的 [AppText] 先解开成字符串，其余类型原样交给 `String.format`。 */
private fun List<Any>.unwrapAll(res: Resources): Array<Any> =
    map { if (it is AppText) it.resolveWith(res) else it }.toTypedArray()
