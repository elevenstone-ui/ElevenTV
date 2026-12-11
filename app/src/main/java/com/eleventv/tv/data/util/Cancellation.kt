package com.eleventv.tv.data.util

import kotlinx.coroutines.CancellationException

/**
 * `runCatching` 的协程安全版：取消信号继续往上抛，只把真正的业务异常收进 `Result.failure`。
 *
 * ## 为什么原生 runCatching 在这里是错的
 *
 * `runCatching` 捕获 `Throwable`，而协程的取消正是通过 `CancellationException` 传递的。
 * 一旦它被吞掉，协程会带着「已取消」的上下文继续执行，直到下一个挂起点再抛一次、
 * 再被同一个 `runCatching` 吞掉——于是循环体一圈圈跑完，只是每次都在第一个挂起点立刻失败。
 *
 * 刮削上的表现：点了停止（或离开页面导致协程作用域被取消）后，整库剩下的条目仍会
 * 逐条走一遍失败分支，每条都刷新一次进度、还可能触发一次整库落盘。网络请求确实不会
 * 再发出去，但「停下」要等 N 条空转跑完，资源释放也跟着推迟。
 *
 * 刮削本身是「尽力而为」的语义：单个源失败可以吞，**任务被取消不能吞**。
 */
internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
