package com.eleventv.tv.data.repo

import com.eleventv.tv.data.model.SmbServer

/**
 * 媒体来源显示顺序（2.4.17）。
 *
 * 以前 [LocalRepository.saveServer] 每次都把服务器列表按名称重排，用户没法自己决定顺序；
 * 现在保存时保留现有顺序：编辑已有的服务器原位替换（不会因为改了个密码就跳到末尾），
 * 新增的追加到末尾；「上移 / 下移」通过 [moveServerOrder] 交换相邻位置。
 * 纯函数，JVM 单测直接覆盖。
 */
internal fun upsertServerOrder(current: List<SmbServer>, server: SmbServer): List<SmbServer> {
    val index = current.indexOfFirst { it.id == server.id }
    if (index < 0) return current + server
    return current.toMutableList().also { it[index] = server }
}

/** 把 [id] 对应的服务器移动 [delta] 位（-1 上移 / +1 下移）；越界或找不到时原样返回 */
internal fun moveServerOrder(current: List<SmbServer>, id: String, delta: Int): List<SmbServer> {
    val from = current.indexOfFirst { it.id == id }
    if (from < 0 || delta == 0) return current
    val to = (from + delta).coerceIn(0, current.lastIndex)
    if (to == from) return current
    val list = current.toMutableList()
    val item = list.removeAt(from)
    list.add(to, item)
    return list
}
