package com.eleventv.tv.ui.components

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.eleventv.tv.R
import com.eleventv.tv.data.local.LocalPaths
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T

/** 本地 / USB 存储权限工具（2.4.16）。 */
object LocalAccess {
    private const val REQ_LEGACY = 4201

    /**
     * 是否已拿到读取本机 / U 盘目录的权限。
     *
     * Android 11+ 走「所有文件访问权限」（`Environment.isExternalStorageManager`）；
     * 更早的系统用旧的读存储权限。
     */
    fun granted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
        }

    /** 打开系统授权页（Android 11+）或弹旧版权限请求（Android 10 及以下） */
    fun request(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val appIntent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
            val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            val ok = runCatching { context.startActivity(appIntent) }.isSuccess ||
                runCatching { context.startActivity(fallback) }.isSuccess
            if (!ok) return
        } else {
            val activity = context as? Activity ?: return
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
                REQ_LEGACY,
            )
        }
    }
}

/**
 * 本地目录输入框（2.4.16）：路径输入 + 检测到的存储卷快捷按钮 + 权限授权入口。
 *
 * 设置页的服务器编辑弹窗与首次引导共用，保证两处行为一致。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalPathField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String = stringResource(R.string.server_editor_local_path),
    placeholder: String = stringResource(R.string.server_editor_local_path_ph),
    focusRequester: FocusRequester? = null,
) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(LocalAccess.granted(context)) }
    var volumes by remember {
        mutableStateOf(if (LocalAccess.granted(context)) LocalPaths.detectVolumes() else emptyList())
    }
    // 从系统授权页返回后刷新状态与卷列表
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val now = LocalAccess.granted(context)
        granted = now
        volumes = if (now) LocalPaths.detectVolumes() else emptyList()
    }
    val internalLabel = stringResource(R.string.local_storage_internal)
    val current = LocalPaths.normalize(value)

    Column(modifier = modifier) {
        TvTextField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            placeholder = placeholder,
            focusRequester = focusRequester,
        )
        if (volumes.isNotEmpty()) {
            VSpace(D.Sm)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(D.Sm),
                verticalArrangement = Arrangement.spacedBy(D.Sm),
            ) {
                volumes.take(6).forEach { path ->
                    val text = if (path == "/storage/emulated/0") {
                        internalLabel
                    } else {
                        path.substringAfterLast('/').ifBlank { path }
                    }
                    TvButton(
                        onClick = { onValueChange(path) },
                        label = text,
                        variant = if (current == path) TvButtonVariant.Primary else TvButtonVariant.Ghost,
                    )
                }
            }
        }
        if (!granted) {
            VSpace(D.Sm)
            TvButton(
                onClick = { LocalAccess.request(context) },
                label = stringResource(R.string.local_storage_grant),
                icon = R.drawable.ic_storage,
                variant = TvButtonVariant.Ghost,
            )
        }
        VSpace(D.Sm)
        TvText(
            text = stringResource(
                if (granted) R.string.local_storage_hint else R.string.local_storage_hint_ungranted,
            ),
            style = T.Caption,
            color = if (granted) C.Text3 else C.Error,
            maxLines = 3,
        )
    }
}
