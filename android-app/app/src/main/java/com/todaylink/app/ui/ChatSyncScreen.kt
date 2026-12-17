package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.TlType

/**
 * 聊天同步（规范 `ChatSyncPanel`）。
 *
 * 两个动作都是**显式**的，不做「后台偷偷传」：
 * - 本地 → 服务器：把本地存档里还没推上去的消息补发（`uploaded = false` 的那些）；
 * - 服务器 → 本地：把服务端全部记录灌回本地存档。
 *
 * 为什么要给用户按钮：这两个方向都可能「无声失败」——离线时发的消息留在本地、
 * 换设备后本地没有历史。给一个能自己点的地方，比让用户猜「为什么对方没收到」强。
 */
@Composable
fun ChatSyncScreen(
    autoSync: Boolean,
    running: Boolean,
    result: String,
    onToggleAutoSync: (Boolean) -> Unit,
    onPushToServer: () -> Unit,
    onPullFromServer: () -> Unit,
    onClearLocal: () -> Unit = {},
    onBack: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        TlPanelHead(
            title = "聊天同步",
            sub = "只存你自己的服务器",
            onBack = onBack,
        ) {
            Pill(
                if (running) "同步中" else "已连接",
                tone = if (running) PillTone.Amber else PillTone.Green,
                dot = true,
            )
        }

        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- 自动同步 ----
            TodayCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Brush.linearGradient(listOf(BrandBlue, BrandSky))),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(TlIcons.Sync, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("自动同步", style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold), color = Ink)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "进入聊天页时自动把未发送的消息补传一次（不自动删本地记录）",
                            style = TlType.secDesc,
                            color = InkSoft,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    TlSwitch(checked = autoSync, onCheckedChange = onToggleAutoSync)
                }
            }

            // ---- 推送 ----
            TodayCard {
                SectionTitle("推送本地记录", "上行 · 本机 → 服务器")
                Text(
                    "把本机还没发出去的消息补传给服务器，对方就能收到。只处理聊天文字与到达/离开报备。",
                    style = TlType.secDesc,
                    color = InkSoft,
                    modifier = Modifier.padding(bottom = 11.dp),
                )
                PrimaryButton(
                    text = "立即推送",
                    onClick = onPushToServer,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !running,
                    loading = running,
                )
                if (!running && result.isNotBlank()) SyncResult(result)
            }

            // ---- 拉取 ----
            TodayCard {
                SectionTitle("拉取最新消息", "下行 · 服务器 → 本机")
                Text(
                    "把服务器上的历史记录拉回本机，换手机或清过数据后用。",
                    style = TlType.secDesc,
                    color = InkSoft,
                    modifier = Modifier.padding(bottom = 11.dp),
                )
                GhostButton(
                    text = "立即拉取",
                    onClick = onPullFromServer,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !running,
                )
            }

            // ---- 同步详情（只写真实存在的机制，不冒充端到端加密） ----
            TodayCard {
                SectionTitle("同步详情")
                InfoRow("传输通道", "HTTP / HTTPS · 你自己的服务器", icon = TlIcons.Lock, textual = true)
                InfoRow("同步范围", "聊天文字 · 到达/离开报备", icon = TlIcons.Chat, textual = true)
                InfoRow("位置与应用数据", "不参与同步", icon = TlIcons.Shield, textual = true)
                InfoRow("自动同步", if (autoSync) "已开启" else "已关闭", icon = TlIcons.Sync, textual = true, last = true)
            }

            // ---- 本机记录 ----
            TodayCard {
                SectionTitle("本机记录", "只清这台手机")
                Text(
                    "只删除这台手机上的聊天记录，不会删除对方或服务器上的消息。",
                    style = TlType.secDesc,
                    color = InkSoft,
                    modifier = Modifier.padding(bottom = 11.dp),
                )
                Text(
                    "清空本机聊天记录",
                    style = TlType.button,
                    color = BrandRed,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFFFEF2F2))
                        .clickable(enabled = !running) { confirmClear = true }
                        .padding(vertical = 12.dp),
                )
            }

            Text(
                "聊天界面直接读取本机记录，进页面不再等网络；云端只做后台增量。",
                style = TlType.foot,
                color = InkFaint,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空本机聊天记录？") },
            text = {
                Text("这台手机上的聊天记录会被删除，之后只接收新消息。服务器和对方手机上的记录不受影响。")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    onClearLocal()
                }) { Text("清空", color = BrandRed) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}

/** 规范 `.tl-sync-result`：绿勾 + 一行结果 */
@Composable
private fun SyncResult(text: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(BrandGreen.copy(alpha = 0.09f))
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(TlIcons.Check, contentDescription = null, tint = BrandGreen, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(7.dp))
        Text(text, style = TlType.secDesc, color = InkSoft)
    }
}
