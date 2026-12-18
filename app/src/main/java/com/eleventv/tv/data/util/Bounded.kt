package com.eleventv.tv.data.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * 用**固定数量**的 worker 处理 [items]，而不是对全部条目一次性 `map { async {} }`。
 *
 * 审查 2.2.27 P2：刮削/导出/目录扫描原先先为每个条目创建一个协程、再用 `Semaphore`
 * 限制真正进入临界区的数量。信号量能限住并发 I/O，却限不住预先创建的协程与闭包——
 * 几千条目的媒体库或宽目录会先造出几千个任务对象，低内存电视上白白增加调度与 GC 压力。
 *
 * 这里只启动 [workers] 个协程，共享一个原子游标领取下标。取消语义沿用外层作用域：
 * 任一 worker 抛出取消异常都会取消整个 [coroutineScope]，其余 worker 在下一轮
 * [ensureActive] 退出；非取消异常同样会让整个作用域失败并取消其余 worker。
 */
internal suspend fun <T> runBounded(
    items: List<T>,
    workers: Int,
    context: CoroutineContext = Dispatchers.IO,
    action: suspend (T) -> Unit,
) {
    if (items.isEmpty()) return
    val count = workers.coerceAtLeast(1).coerceAtMost(items.size)
    val cursor = AtomicInteger(0)
    coroutineScope {
        repeat(count) {
            launch(context) {
                while (true) {
                    ensureActive()
                    val index = cursor.getAndIncrement()
                    if (index >= items.size) break
                    action(items[index])
                }
            }
        }
    }
}
