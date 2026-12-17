package com.todaylink.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.todaylink.app.ui.theme.TodayLinkTheme

/**
 * Health Connect 的权限用途说明页。
 *
 * Android 14+ 要求声明了健康数据权限的应用同时提供一个处理
 * `android.intent.action.VIEW_PERMISSION_USAGE` +
 * `android.intent.category.HEALTH_PERMISSIONS` 的 Activity，用来说明「为什么要读这些数据」。
 *
 * 缺了它，Health Connect 会判定权限状态不正确（Incorrect health permission state），
 * 即使用户在系统设置里开了「步数」也一条数据都读不到 —— 实测 vivo / Android 16 就是这样。
 * 系统授权流程在用户点开权限说明时会跳到这个页面。
 */
class HealthPermissionUsageActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TodayLinkTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 28.dp, vertical = 40.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        "读取步数，只为算今日移动",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "TodayLink 通过系统「健康数据共享」读取今天的步数，用来在「我的今日活动」里" +
                            "显示今天走了多少路。\n\n" +
                            "步数只在本机计算，不会上传服务器，也不会分享给对方。你可以随时在" +
                            "系统健康设置里关掉这项授权。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(28.dp))
                    Button(onClick = { finish() }) {
                        Text("知道了")
                    }
                }
            }
        }
    }
}
