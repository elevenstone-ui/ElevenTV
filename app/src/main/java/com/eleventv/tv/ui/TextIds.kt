package com.eleventv.tv.ui

import com.eleventv.tv.R
import com.eleventv.tv.data.model.TextId

/**
 * 数据层文案键 → 资源 id。
 *
 * 映射写成**穷尽** `when`：新增 [TextId] 而这里没给资源，编译期直接报错，
 * 不会等到界面上显示成空白或 `%1$s` 原样露出来。
 *
 * 参数化的键统一以 `_fmt` 结尾，与资源命名一一对应；只有数量文案走 `plurals`，
 * 由 [ResRef.Plurals] 标出来（英文要分 one / other）。
 */
sealed interface ResRef {
    data class Str(val id: Int) : ResRef
    data class Plurals(val id: Int) : ResRef
}

fun TextId.resRef(): ResRef = when (this) {
    // ---------------- 扫描 ----------------
    TextId.SCAN_NO_SERVER -> ResRef.Str(R.string.job_scan_no_server)
    TextId.SCAN_ALL_DISABLED -> ResRef.Str(R.string.job_scan_all_disabled)
    TextId.SCAN_CONNECTING -> ResRef.Str(R.string.job_scan_connecting)
    TextId.SCAN_PROGRESS_PATH -> ResRef.Str(R.string.job_scan_progress_fmt)
    TextId.SCAN_DONE_BASE -> ResRef.Str(R.string.job_scan_done_base_fmt)
    TextId.SCAN_DONE_ELAPSED -> ResRef.Str(R.string.job_scan_done_elapsed_fmt)
    TextId.SCAN_DONE_FAILED_DIRS -> ResRef.Plurals(R.plurals.job_scan_done_failed_dirs)
    TextId.SCAN_DONE_DEEP_DIRS -> ResRef.Plurals(R.plurals.job_scan_done_deep_dirs)
    TextId.SCAN_EMPTY_BASE -> ResRef.Str(R.string.job_scan_empty_base)
    TextId.SCAN_EMPTY_FAILED_DIRS -> ResRef.Plurals(R.plurals.job_scan_empty_failed_dirs)
    TextId.SCAN_EMPTY_KEPT -> ResRef.Str(R.string.job_scan_empty_kept)
    TextId.SCAN_EMPTY_NO_KEPT -> ResRef.Str(R.string.job_scan_empty_no_kept)
    TextId.SCAN_EMPTY_TAIL -> ResRef.Str(R.string.job_scan_empty_tail)
    TextId.SCAN_STOPPED -> ResRef.Str(R.string.job_scan_stopped)
    TextId.SCAN_FAILED -> ResRef.Str(R.string.job_scan_failed)
    TextId.SCAN_DONE_NFO -> ResRef.Str(R.string.job_scan_done_nfo_fmt)

    // ---------------- 刮削 ----------------
    TextId.SCRAPE_NO_KEY -> ResRef.Str(R.string.job_scrape_no_key)
    TextId.SCRAPE_ALL_DONE -> ResRef.Str(R.string.job_scrape_all_done)
    TextId.SCRAPE_PREPARING -> ResRef.Str(R.string.job_scrape_preparing)
    TextId.SCRAPE_PROGRESS -> ResRef.Str(R.string.job_scrape_progress_fmt)
    TextId.SCRAPE_NONE_OK_TOP -> ResRef.Str(R.string.job_scrape_none_ok_top_fmt)
    TextId.SCRAPE_NONE_OK -> ResRef.Str(R.string.job_scrape_none_ok_fmt)
    TextId.SCRAPE_DONE -> ResRef.Str(R.string.job_scrape_done_fmt)
    TextId.SCRAPE_DONE_FAILED -> ResRef.Str(R.string.job_scrape_done_failed_fmt)
    TextId.SCRAPE_DONE_TOP -> ResRef.Str(R.string.job_scrape_done_top_fmt)
    TextId.SCRAPE_CANCELLED -> ResRef.Str(R.string.job_scrape_cancelled)
    TextId.SCRAPE_FAILED -> ResRef.Str(R.string.job_scrape_failed)
    TextId.SCRAPE_CLEARED -> ResRef.Str(R.string.job_scrape_cleared)

    // ---------------- NFO 导入 / 导出 ----------------
    TextId.NFO_EXPORT_DONE -> ResRef.Str(R.string.job_nfo_export_done_fmt)
    TextId.NFO_EXPORT_FAILED -> ResRef.Str(R.string.job_nfo_export_failed_fmt)
    TextId.NFO_EXPORT_NOTHING -> ResRef.Str(R.string.job_nfo_export_nothing)

    // ---------------- 未命中清单 ----------------
    TextId.MISS_CAT_NETWORK -> ResRef.Str(R.string.miss_cat_network)
    TextId.MISS_CAT_NOT_FOUND -> ResRef.Str(R.string.miss_cat_not_found)
    TextId.MISS_CAT_DETAIL -> ResRef.Str(R.string.miss_cat_detail)
    TextId.MISS_CAT_NO_METADATA -> ResRef.Str(R.string.miss_cat_no_metadata)
    TextId.MISS_NO_TITLE -> ResRef.Str(R.string.miss_no_title)
    TextId.MISS_NETWORK -> ResRef.Str(R.string.miss_network_fmt)
    TextId.MISS_NOT_FOUND -> ResRef.Str(R.string.miss_not_found_fmt)
    TextId.MISS_DETAIL -> ResRef.Str(R.string.miss_detail_fmt)
    TextId.MISS_NO_POSTER -> ResRef.Str(R.string.miss_no_poster_fmt)
    TextId.MISS_NONE -> ResRef.Str(R.string.miss_none)
    TextId.MISS_NO_REASON -> ResRef.Str(R.string.diag_no_reason)

    // ---------------- Bangumi（2.4.16） ----------------
    TextId.BANGUMI_REQUEST_ERROR -> ResRef.Str(R.string.bangumi_request_error)

    // ---------------- TMDB 传输层 ----------------
    TextId.TMDB_NO_CRED -> ResRef.Str(R.string.tmdb_no_cred)
    TextId.TMDB_RATE_LIMITED -> ResRef.Str(R.string.tmdb_rate_limited_fmt)
    TextId.TMDB_BAD_BODY -> ResRef.Str(R.string.tmdb_bad_body_fmt)
    TextId.TMDB_BAD_CRED -> ResRef.Str(R.string.tmdb_bad_cred)
    TextId.TMDB_UNREACHABLE -> ResRef.Str(R.string.tmdb_unreachable)
    TextId.TMDB_HTTP -> ResRef.Str(R.string.tmdb_http_fmt)
    TextId.TMDB_NO_USABLE_CRED -> ResRef.Str(R.string.tmdb_no_usable_cred)
    TextId.TMDB_REQUEST_FAILED -> ResRef.Str(R.string.tmdb_request_failed)
    TextId.TMDB_REQUEST_ERROR -> ResRef.Str(R.string.tmdb_request_error)
    TextId.TMDB_PROBE_OK -> ResRef.Str(R.string.tmdb_probe_ok)
    TextId.TMDB_PROBE_ZERO_HITS -> ResRef.Str(R.string.tmdb_probe_zero_hits)
    TextId.TMDB_PROBE_HITS -> ResRef.Str(R.string.tmdb_probe_hits_fmt)

    // ---------------- 网络诊断 ----------------
    TextId.DIAG_DOH_NAME -> ResRef.Str(R.string.netdiag_doh_name_fmt)
    TextId.DIAG_DOH_FAIL -> ResRef.Str(R.string.netdiag_doh_fail)
    TextId.DIAG_TMDB_API -> ResRef.Str(R.string.netdiag_tmdb_api)
    TextId.DIAG_TMDB_SEARCH -> ResRef.Str(R.string.netdiag_tmdb_search)
    TextId.DIAG_TMDB_POSTER -> ResRef.Str(R.string.netdiag_tmdb_poster)
    TextId.DIAG_OK -> ResRef.Str(R.string.netdiag_ok)
    TextId.DIAG_CONNECT_SNI -> ResRef.Str(R.string.netdiag_connect_sni)
    TextId.DIAG_HTTP -> ResRef.Str(R.string.netdiag_http_fmt)
    TextId.DIAG_NO_PROXY -> ResRef.Str(R.string.netdiag_no_proxy)
    TextId.DIAG_PROXY -> ResRef.Str(R.string.netdiag_proxy_fmt)
    TextId.DIAG_PROXY_HINT -> ResRef.Str(R.string.netdiag_proxy_hint)
    TextId.DIAG_DOUBAN_IMG -> ResRef.Str(R.string.netdiag_douban_img)
    TextId.DIAG_DOUBAN_IMG_OK -> ResRef.Str(R.string.netdiag_douban_img_ok)
    TextId.DIAG_CONNECT_FAIL -> ResRef.Str(R.string.netdiag_connect_fail)
    TextId.DIAG_HTTP_418 -> ResRef.Str(R.string.netdiag_http_418_fmt)
    TextId.DIAG_FANART -> ResRef.Str(R.string.netdiag_fanart)
    TextId.DIAG_FANART_SKIP -> ResRef.Str(R.string.netdiag_fanart_skip)
    TextId.DIAG_FANART_ASSETS -> ResRef.Str(R.string.netdiag_fanart_assets)
    TextId.DIAG_FAILURE_REASON_FMT -> ResRef.Str(R.string.netdiag_failure_reason_fmt)
    TextId.DIAG_NO_FAILURE -> ResRef.Str(R.string.netdiag_no_failure)
    TextId.DIAG_HTTP_401 -> ResRef.Str(R.string.netdiag_http_401_fmt)
    TextId.DIAG_DOUBAN -> ResRef.Str(R.string.netdiag_douban)
    TextId.DIAG_DOUBAN_OK -> ResRef.Str(R.string.netdiag_douban_ok)
    TextId.DIAG_BANGUMI -> ResRef.Str(R.string.netdiag_bangumi)
    TextId.DIAG_BANGUMI_SKIP -> ResRef.Str(R.string.netdiag_bangumi_skip)

    // ---------------- 备份 / 恢复 ----------------
    TextId.BACKUP_RENAME_FAILED -> ResRef.Str(R.string.backup_rename_failed)
    TextId.BACKUP_EXPORT_FAILED -> ResRef.Str(R.string.backup_export_failed)
    TextId.BACKUP_NOT_FOUND -> ResRef.Str(R.string.backup_not_found)
    TextId.BACKUP_NO_MANIFEST -> ResRef.Str(R.string.backup_no_manifest_fmt)
    TextId.BACKUP_MANIFEST_CORRUPT -> ResRef.Str(R.string.backup_manifest_corrupt)
    TextId.BACKUP_FORMAT_NEWER -> ResRef.Str(R.string.backup_format_newer_fmt)
    TextId.BACKUP_MISSING_ITEM -> ResRef.Str(R.string.backup_missing_item_fmt)
    TextId.BACKUP_SIZE_MISMATCH -> ResRef.Str(R.string.backup_size_mismatch_fmt)
    TextId.BACKUP_SHA_MISMATCH -> ResRef.Str(R.string.backup_sha_mismatch_fmt)
    TextId.BACKUP_READ_FAILED -> ResRef.Str(R.string.backup_read_failed)
    TextId.BACKUP_TOO_LARGE -> ResRef.Str(R.string.backup_too_large)
    TextId.BACKUP_VERIFY_FAILED -> ResRef.Str(R.string.backup_verify_failed)
    TextId.BACKUP_READ_ITEM_FAILED -> ResRef.Str(R.string.backup_read_item_failed_fmt)
    TextId.BACKUP_SNAPSHOT_FAILED -> ResRef.Str(R.string.backup_snapshot_failed_fmt)
    TextId.BACKUP_WRITE_FAILED -> ResRef.Str(R.string.backup_write_failed_fmt)
    TextId.BACKUP_RESTORE_FAILED_ROLLED -> ResRef.Str(R.string.backup_restore_rolled_fmt)
    TextId.BACKUP_RESTORE_FAILED -> ResRef.Str(R.string.backup_restore_failed)
    TextId.BACKUP_DIR_UNAVAILABLE -> ResRef.Str(R.string.backup_dir_unavailable)
    TextId.BACKUP_UNKNOWN_ENTRY -> ResRef.Str(R.string.backup_unknown_entry_fmt)
    TextId.BACKUP_BAD_NAME -> ResRef.Str(R.string.backup_bad_name_fmt)
    TextId.BACKUP_UNPARSABLE_NAME -> ResRef.Str(R.string.backup_unparsable_name_fmt)
    TextId.BACKUP_ESCAPE_PATH -> ResRef.Str(R.string.backup_escape_path_fmt)
    TextId.BACKUP_DELETE_FAILED -> ResRef.Str(R.string.backup_delete_failed)
    TextId.BACKUP_DELETE_BAD_NAME -> ResRef.Str(R.string.backup_delete_bad_name_fmt)

    // ---------------- SMB ----------------
    TextId.SMB_CLOSED -> ResRef.Str(R.string.smb_closed)
    TextId.SMB_READ_FAILED -> ResRef.Str(R.string.smb_read_failed_fmt)
    TextId.SMB_OPEN_SHARE_FAILED -> ResRef.Str(R.string.smb_open_share_failed_fmt)
    TextId.SMB_LIST_DIR_FAILED -> ResRef.Str(R.string.smb_list_dir_failed_fmt)
    TextId.SMB_OPEN_PATH_FAILED -> ResRef.Str(R.string.smb_open_path_failed_fmt)
    TextId.SMB_AUTH_FAILED -> ResRef.Str(R.string.smb_auth_failed_fmt)
    TextId.SMB_CONNECT_FAILED -> ResRef.Str(R.string.smb_connect_failed_fmt)
    TextId.SMB_SHARE_NOT_FOUND -> ResRef.Str(R.string.smb_share_not_found_fmt)
    TextId.SMB_CONNECT_FAILED_REASON -> ResRef.Str(R.string.smb_connect_failed_reason_fmt)
    TextId.SMB_NO_SERVER -> ResRef.Str(R.string.smb_no_server)
    TextId.SMB_WRITE_FAILED -> ResRef.Str(R.string.smb_write_failed_fmt)

    // ---------------- WebDAV ----------------
    TextId.DAV_SSL -> ResRef.Str(R.string.dav_ssl)
    TextId.DAV_TIMEOUT -> ResRef.Str(R.string.dav_timeout_fmt)
    TextId.DAV_CONNECT_FAILED -> ResRef.Str(R.string.dav_connect_failed_fmt)
    TextId.DAV_DNS -> ResRef.Str(R.string.dav_dns_fmt)
    TextId.DAV_INTERRUPTED -> ResRef.Str(R.string.dav_interrupted_fmt)
    TextId.DAV_303 -> ResRef.Str(R.string.dav_303_fmt)
    TextId.DAV_401 -> ResRef.Str(R.string.dav_401_fmt)
    TextId.DAV_401_NO_USER -> ResRef.Str(R.string.dav_401_no_user_fmt)
    TextId.DAV_403_ROOT -> ResRef.Str(R.string.dav_403_root)
    TextId.DAV_403_PATH -> ResRef.Str(R.string.dav_403_path_fmt)
    TextId.DAV_404 -> ResRef.Str(R.string.dav_404_fmt)
    TextId.DAV_405 -> ResRef.Str(R.string.dav_405_fmt)
    TextId.DAV_409 -> ResRef.Str(R.string.dav_409_fmt)
    TextId.DAV_423 -> ResRef.Str(R.string.dav_423_fmt)
    TextId.DAV_5XX -> ResRef.Str(R.string.dav_5xx_fmt)
    TextId.DAV_OTHER -> ResRef.Str(R.string.dav_other_fmt)
    TextId.DAV_OTHER_PLAIN -> ResRef.Str(R.string.dav_other_plain_fmt)
    TextId.DAV_PATH_HINT -> ResRef.Str(R.string.dav_path_hint)
    TextId.DAV_DIRS_MORE -> ResRef.Str(R.string.dav_dirs_more_fmt)
    TextId.DAV_HINT_NO_SUBDIR -> ResRef.Str(R.string.dav_hint_no_subdir_fmt)
    TextId.DAV_HINT_DIRS_OK -> ResRef.Str(R.string.dav_hint_dirs_ok_fmt)
    TextId.DAV_HINT_DIRS_MISSING -> ResRef.Str(R.string.dav_hint_dirs_missing_fmt)
    TextId.DAV_HINT_CASE -> ResRef.Str(R.string.dav_hint_case_fmt)
    TextId.DAV_HINT_QNAP -> ResRef.Str(R.string.dav_hint_qnap_fmt)
    TextId.DAV_STATUS_400 -> ResRef.Str(R.string.dav_status_400)
    TextId.DAV_STATUS_405 -> ResRef.Str(R.string.dav_status_405)
    TextId.DAV_STATUS_406 -> ResRef.Str(R.string.dav_status_406)
    TextId.DAV_STATUS_408 -> ResRef.Str(R.string.dav_status_408)
    TextId.DAV_STATUS_413 -> ResRef.Str(R.string.dav_status_413)
    TextId.DAV_STATUS_414 -> ResRef.Str(R.string.dav_status_414)
    TextId.DAV_STATUS_422 -> ResRef.Str(R.string.dav_status_422)
    TextId.DAV_STATUS_429 -> ResRef.Str(R.string.dav_status_429)
    TextId.DAV_STATUS_501 -> ResRef.Str(R.string.dav_status_501)
    TextId.DAV_STATUS_507 -> ResRef.Str(R.string.dav_status_507)
    TextId.DAV_STATUS_REDIRECT -> ResRef.Str(R.string.dav_status_redirect)
    TextId.DAV_STATUS_SERVER_ERROR -> ResRef.Str(R.string.dav_status_server_error)
    TextId.DAV_TOO_LARGE -> ResRef.Str(R.string.dav_too_large)
    TextId.DAV_REDIRECT_BLOCKED -> ResRef.Str(R.string.dav_redirect_blocked_fmt)

    // ---------------- NFS ----------------
    TextId.NFS_CLOSED -> ResRef.Str(R.string.nfs_closed)
    TextId.NFS_TIMEOUT -> ResRef.Str(R.string.nfs_timeout_fmt)
    TextId.NFS_CONNECT_FAILED -> ResRef.Str(R.string.nfs_connect_failed_fmt)
    TextId.NFS_RPCBIND_FAILED -> ResRef.Str(R.string.nfs_rpcbind_failed_fmt)
    TextId.NFS_PORTMAP_NO_NFS -> ResRef.Str(R.string.nfs_portmap_no_nfs_fmt)
    TextId.NFS_EXPORT_REQUIRED -> ResRef.Str(R.string.nfs_export_required)
    TextId.NFS_MOUNT_FAILED -> ResRef.Str(R.string.nfs_mount_failed_fmt)
    TextId.NFS_NOT_FOUND -> ResRef.Str(R.string.nfs_not_found_fmt)
    TextId.NFS_ACCESS_DENIED -> ResRef.Str(R.string.nfs_access_denied_fmt)
    TextId.NFS_IS_DIR -> ResRef.Str(R.string.nfs_is_dir_fmt)
    TextId.NFS_NOT_DIR -> ResRef.Str(R.string.nfs_not_dir_fmt)
    TextId.NFS_STALE -> ResRef.Str(R.string.nfs_stale)
    TextId.NFS_IO_FAILED -> ResRef.Str(R.string.nfs_io_failed_fmt)
    TextId.NFS_TOO_LARGE -> ResRef.Str(R.string.nfs_too_large)
    TextId.NFS_BAD_REPLY -> ResRef.Str(R.string.nfs_bad_reply_fmt)
    TextId.NFS_BAD_PATH -> ResRef.Str(R.string.nfs_bad_path_fmt)

    // ---------------- 播放器数据源 ----------------
    TextId.PLAYER_SMB_URI_NO_PATH -> ResRef.Str(R.string.player_smb_uri_no_path_fmt)
    TextId.PLAYER_SMB_OPEN_FAILED -> ResRef.Str(R.string.player_smb_open_failed_fmt)
    TextId.PLAYER_SMB_ZERO_READ -> ResRef.Str(R.string.player_smb_zero_read_fmt)
    TextId.PLAYER_SMB_CLOSED -> ResRef.Str(R.string.player_smb_closed)

    // ---------------- 通用 ----------------
    TextId.LIST_SEP -> ResRef.Str(R.string.common_enum_sep)
    TextId.SENTENCE_SEP -> ResRef.Str(R.string.common_list_sep)
}
