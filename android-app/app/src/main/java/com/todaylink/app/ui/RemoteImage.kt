package com.todaylink.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.todaylink.app.core.RemoteImageStore

/**
 * 异步图片：先查缓存，没有就后台拉。
 *
 * 加载中不留白洞，画一块浅灰底 —— 聊天里一张图突然出现会比「先空一块再填上」更晃眼。
 * 失败就停在那块灰底上，不弹错误：一张图打不开不应该打断对话。
 */
@Composable
fun RemoteImage(
    url: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    placeholderColor: Color = Color(0x14202A37),
) {
    var bitmap by remember(url) {
        mutableStateOf(RemoteImageStore.peek(url)?.asImageBitmap())
    }

    LaunchedEffect(url) {
        if (bitmap == null && url.isNotBlank()) {
            bitmap = RemoteImageStore.load(url)?.asImageBitmap()
        }
    }

    Box(modifier) {
        val current: ImageBitmap? = bitmap
        if (current != null) {
            Image(
                bitmap = current,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
            )
        } else {
            Box(Modifier.fillMaxSize().background(placeholderColor))
        }
    }
}
