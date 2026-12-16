package com.eleventv.tv.data.model

import com.eleventv.tv.data.nfs.NfsException
import com.eleventv.tv.data.smb.SmbException
import com.eleventv.tv.data.webdav.DavException

/**
 * 异常 → 用户可见文案。
 *
 * SMB / WebDAV 的异常带 [AppText]（`text`），`message` 只写给日志看的技术串
 * （`PROPFIND 401 …` / `read failed: …`）。界面要显示原因时一律走这里，
 * 别直接读 `message`——那会把英文技术串塞进中文界面，反过来也一样。
 */
fun Throwable.userText(): AppText? = when (this) {
    is SmbException -> text
    is DavException -> text
    is NfsException -> text
    else -> null
}
