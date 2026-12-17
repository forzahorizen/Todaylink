package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.todaylink.app.ui.theme.BrandBlue

/**
 * 首页头像按钮：点了进「我的」。
 *
 * 这里原来还揣着整张「操作记录」折叠卡（早已搬到 OperationDetailScreen，零引用），
 * 只留下这个按钮，导入也跟着清干净了。
 */
@Composable
fun HomeAvatarButton(
    avatarBase64: String,
    name: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(BrandBlue.copy(alpha = 0.10f)),
        contentAlignment = Alignment.Center,
    ) {
        UserAvatar(
            avatarBase64 = avatarBase64,
            fallbackText = name,
            size = 38.dp,
            modifier = Modifier.clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        )
    }
}
