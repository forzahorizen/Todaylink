package com.todaylink.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.todaylink.app.data.StickerFavEntity
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType

/**
 * 表情包管理。
 *
 * 表情就是「自己收藏的图」：从相册选一张，压缩后本机留一份、服务端留一份。
 * 发出去时走图片消息通道（kind=sticker），对方不需要也收藏过才能看到。
 *
 * 点一下是删除（带二次确认），不是发出去 —— 这个页面只管理，不聊天。
 */
@Composable
fun StickerScreen(
    stickers: List<StickerFavEntity>,
    onBack: () -> Unit,
    onAdd: (Uri) -> Unit,
    onRemove: (String) -> Unit,
    resolveMediaUrl: (String) -> String,
) {
    var pendingDelete by remember { mutableStateOf<StickerFavEntity?>(null) }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) onAdd(uri)
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(TlIcons.ArrowLeft, contentDescription = "返回", tint = Ink, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.size(6.dp))
            Column(Modifier.weight(1f)) {
                Text("表情包", style = TlType.head, color = Ink)
                Text(
                    if (stickers.isEmpty()) "还没有" else "${stickers.size} 张 · 点一下删除",
                    style = TlType.headSub,
                    color = InkSoft,
                )
            }
            Box(
                Modifier
                    .clip(PillShape)
                    .background(BrandBlue.copy(alpha = 0.12f))
                    .clickable { pickImage.launch("image/*") }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text("添加", style = TlType.secDesc, color = BrandBlue)
            }
        }

        if (stickers.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(96.dp)
                            .clip(CircleShape)
                            .glassSurface(shape = CircleShape, shadowElevation = 6.dp, fillTop = 0.9f, fillBottom = 0.7f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(TlIcons.Emoji, contentDescription = null, tint = InkFaint, modifier = Modifier.size(38.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Text("还没有自定义表情", style = TlType.secTitle, color = Ink)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "从相册选一张图，它会变成你们之间的暗号",
                        style = TlType.secDesc,
                        color = InkSoft,
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp, end = 16.dp, top = 4.dp, bottom = 90.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(stickers, key = { it.id }) { sticker ->
                    val src = sticker.localPath.ifBlank { resolveMediaUrl(sticker.url) }
                    RemoteImage(
                        url = src,
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { pendingDelete = sticker },
                        contentScale = ContentScale.Fit,
                    )
                }
            }
        }
    }

    pendingDelete?.let { target ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除表情", style = TlType.secTitle, color = Ink) },
            text = {
                Text(
                    "删除后聊天面板里也会消失，已经发出去的消息不受影响。",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            },
            confirmButton = {
                Text(
                    "删除",
                    style = TlType.rowTitle,
                    color = BrandRed,
                    modifier = Modifier
                        .clip(PillShape)
                        .clickable {
                            onRemove(target.id)
                            pendingDelete = null
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            },
            dismissButton = {
                Text(
                    "取消",
                    style = TlType.rowTitle,
                    color = InkSoft,
                    modifier = Modifier
                        .clip(PillShape)
                        .clickable { pendingDelete = null }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            },
            containerColor = Color.White,
        )
    }
}
