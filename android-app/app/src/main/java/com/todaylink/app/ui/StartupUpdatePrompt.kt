package com.todaylink.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.todaylink.app.BuildConfig
import com.todaylink.app.core.UpdateChecker
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private const val UPDATE_PREF = "todaylink_update_prompt"
private const val UPDATE_SKIP_KEY = "skip_code"

/**
 * 冷启动版本推送卡片，复用 App 现有的玻璃 Dialog / 品牌蓝按钮。
 *
 * 旧版本打开时拉一次 latest.json：只有 versionCode 严格大于本机才弹；
 * 「不再提醒」把该 versionCode 记下来，下一次真正升版本后 code 变了会重新提示。
 * `1.5.3.test1` 测试包可以用 `am start ... --ez preview_update true` 预览卡片，
 * 正式版本名不含 test，不会触发这个入口。
 */
@Composable
fun StartupUpdatePrompt() {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    var info by remember { mutableStateOf<UpdateChecker.UpdateInfo?>(null) }
    var visible by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var ready by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val preview = BuildConfig.VERSION_NAME.contains("test", ignoreCase = true) &&
        activity?.intent?.getBooleanExtra("preview_update", false) == true

    LaunchedEffect(Unit) {
        // updateBase 由 /api/health 异步下发；最多等 3 秒，没下发就不打扰
        for (i in 0 until 12) {
            if (UpdateChecker.available()) break
            delay(250)
        }
        if (!UpdateChecker.available()) return@LaunchedEffect

        val found = if (preview) {
            UpdateChecker.fetchLatest(context)
        } else {
            when (val r = UpdateChecker.check(context)) {
                is UpdateChecker.CheckResult.Available -> r.info
                else -> null
            }
        } ?: return@LaunchedEffect

        val shouldShow = preview ||
            (found.versionCode > BuildConfig.VERSION_CODE &&
                (found.force || !isSkipped(context, found.versionCode)))
        if (shouldShow) {
            info = found
            visible = true
        }
    }

    val current = info ?: return
    if (!visible) return
    val latestLabel = current.versionName.trim().let {
        if (it.startsWith("v", ignoreCase = true)) it else "v$it"
    }

    fun startDownload() {
        if (downloading) return
        downloading = true
        error = ""
        progress = 0
        scope.launch {
            runCatching {
                UpdateChecker.download(context, current) { p, _, _ -> progress = p }
            }.onSuccess {
                ready = it
                // 用户可能点了「后台下载」把弹窗收起；下载完成后拉回来让 TA 安装
                visible = true
            }.onFailure {
                error = it.message ?: "下载失败，请稍后再试"
                visible = true
            }
            downloading = false
        }
    }

    TlDialog(
        icon = TlIcons.Refresh,
        title = "发现新版本",
        onDismiss = {
            if (!current.force) visible = false
        },
        content = {
            Text(
                "$latestLabel · ${formatUpdateSize(current.sizeBytes)}",
                style = TlType.body,
                color = Ink,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "当前 ${BuildConfig.VERSION_NAME} → $latestLabel",
                style = TlType.secDesc,
                color = InkSoft,
            )
            if (current.changelog.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column {
                    current.changelog.take(6).forEach { line ->
                        Text("· $line", style = TlType.secDesc, color = InkSoft)
                    }
                }
            }
            if (current.force) {
                Spacer(Modifier.height(8.dp))
                Text("这是必要更新，旧版本可能无法继续使用。", style = TlType.secDesc, color = BrandRed)
            }
            if (downloading) {
                Spacer(Modifier.height(14.dp))
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(PillShape),
                    color = BrandBlue,
                    trackColor = BrandBlue.copy(alpha = 0.14f),
                )
                Spacer(Modifier.height(6.dp))
                Text("正在下载 $progress%", style = TlType.secDesc, color = InkFaint)
            }
            ready?.let {
                Spacer(Modifier.height(10.dp))
                Text("安装包已下载并校验通过，覆盖安装不会丢数据。", style = TlType.secDesc, color = InkSoft)
            }
            if (error.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(error, style = TlType.secDesc, color = BrandRed)
            }
        },
        buttons = {
            when {
                downloading -> TlDialogButton("后台下载", onClick = { visible = false })
                ready != null -> {
                    TlDialogButton("稍后", onClick = { visible = false })
                    TlDialogButton(
                        "立即安装",
                        primary = true,
                        onClick = {
                            val file = ready
                            if (file != null && UpdateChecker.install(context, file)) {
                                visible = false
                            } else {
                                error = "无法拉起系统安装器"
                            }
                        },
                    )
                }
                else -> {
                    if (!current.force) {
                        TlDialogButton(
                            "不再提醒",
                            onClick = {
                                markSkipped(context, current.versionCode)
                                visible = false
                            },
                        )
                    }
                    TlDialogButton("我要更新", primary = true, onClick = { startDownload() })
                }
            }
        },
    )
}

private fun isSkipped(context: Context, versionCode: Int): Boolean =
    context.getSharedPreferences(UPDATE_PREF, Context.MODE_PRIVATE)
        .getInt(UPDATE_SKIP_KEY, 0) == versionCode

private fun markSkipped(context: Context, versionCode: Int) {
    context.getSharedPreferences(UPDATE_PREF, Context.MODE_PRIVATE)
        .edit().putInt(UPDATE_SKIP_KEY, versionCode).apply()
}

private fun formatUpdateSize(bytes: Long): String = when {
    bytes <= 0 -> "大小未知"
    bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
    else -> "${bytes / 1024} KB"
}

private fun Context.findActivity(): Activity? {
    var c: Context = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return c as? Activity
}
