package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.net.PartnerProfileDto
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.ui.theme.PillShape

/**
 * 对方资料卡：聊天页点对方头像弹出。
 * 名字 / 头像 / 自定义 ID / 性别 / 地区 / 签名 / 状态，外加一个「备注」输入框——
 * 备注只写本机，对方看不到，首页和聊天标题会改用它。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PartnerInfoSheet(
    profile: PartnerProfileDto?,
    realName: String,
    remark: String,
    onDismiss: () -> Unit,
    onSaveRemark: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var alias by remember(remark) { mutableStateOf(remark) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xF7FFFFFF),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                UserAvatar(
                    avatarBase64 = profile?.avatar.orEmpty(),
                    fallbackText = realName.ifBlank { profile?.name.orEmpty() }.ifBlank { "对" },
                    size = 64.dp,
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        realName.ifBlank { profile?.name.orEmpty() }.ifBlank { "对方" },
                        style = TlType.panelTitle.copy(fontSize = 20.sp),
                        color = Ink,
                    )
                    val handle = profile?.handle.orEmpty()
                    if (handle.isNotBlank()) {
                        Text(
                            "ID $handle",
                            style = TlType.secDesc,
                            color = InkSoft,
                        )
                    }
                    val status = profile?.statusText.orEmpty()
                    if (status.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Box(
                            Modifier
                                .clip(PillShape)
                                .background(BrandBlue.copy(alpha = 0.12f))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(
                                status,
                                style = TlType.foot.copy(fontWeight = FontWeight.SemiBold),
                                color = BrandBlue,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            InfoRow("性别", profile?.gender?.ifBlank { "未设置" } ?: "未设置", icon = TlIcons.User, textual = true)
            InfoRow("地区", profile?.region?.ifBlank { "未设置" } ?: "未设置", icon = TlIcons.Place, textual = true)
            InfoRow("签名", profile?.bio?.ifBlank { "未设置" } ?: "未设置", icon = TlIcons.Edit, textual = true)

            Spacer(Modifier.height(16.dp))

            Text(
                "备注名",
                style = TlType.secDesc.copy(fontWeight = FontWeight.SemiBold),
                color = InkSoft,
            )
            Spacer(Modifier.height(6.dp))
            TlField(
                value = alias,
                onValueChange = { if (it.length <= 24) alias = it },
                placeholder = "只有你能看到，比如「老婆」「老爸」",
                leading = TlIcons.Edit,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (alias.isNotBlank()) {
                    Box(Modifier.weight(1f)) {
                        PrimaryButton(
                            text = "保存备注",
                            onClick = { onSaveRemark(alias.trim()); onDismiss() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Text(
                    if (alias.isNotBlank()) "清空备注" else "关闭",
                    style = TlType.button,
                    color = BrandBlue,
                    modifier = Modifier
                        .clip(PillShape)
                        .clickable {
                            if (alias.isNotBlank()) {
                                onSaveRemark("")
                            }
                            onDismiss()
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

/**
 * 小头像（聊天用），带点击时打开资料卡。
 *
 * [size] 对应规范里的两处：顶部联系人 40dp、气泡旁 30dp；
 * [ring] 是顶部那个白色描边圈（规范 `.tl-avatar.ring`），气泡旁不加。
 */
@Composable
fun ChatAvatar(
    avatarBase64: String,
    fallbackText: String,
    mine: Boolean,
    onClick: (() -> Unit)? = null,
    size: Dp = 34.dp,
    ring: Boolean = false,
) {
    val accent = if (mine) BrandBlue else InkSoft
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .then(
                if (ring) {
                    Modifier
                        .border(2.dp, Color.White.copy(alpha = 0.9f), CircleShape)
                        .shadow(4.dp, CircleShape)
                } else {
                    Modifier
                },
            )
            .then(
                if (onClick != null) {
                    Modifier.clickable(onClick = onClick)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (avatarBase64.isNotBlank()) {
            UserAvatar(avatarBase64 = avatarBase64, fallbackText = fallbackText, size = size)
        } else {
            Box(
                Modifier
                    .size(size)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    fallbackText.take(1).ifBlank { if (mine) "我" else "对" },
                    style = TlType.buttonSm,
                    color = accent,
                    fontWeight = FontWeight.Bold,
                    fontSize = (size.value * 0.41f).sp,
                )
            }
        }
    }
}
