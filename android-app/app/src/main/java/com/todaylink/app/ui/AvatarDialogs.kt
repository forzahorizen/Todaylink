package com.todaylink.app.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.TlType
import kotlinx.coroutines.launch

/**
 * 点头像先看大图，不直接弹相册。
 * 「更换头像」放在头像下方，预览和更换是两个动作。
 */
@Composable
fun AvatarPreviewDialog(
    avatarBase64: String?,
    fallbackText: String,
    canChange: Boolean,
    onDismiss: () -> Unit,
    onChange: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(Color(0xFA101720))
                .padding(horizontal = 22.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            UserAvatar(
                avatarBase64 = avatarBase64,
                fallbackText = fallbackText,
                size = 220.dp,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                fallbackText.ifBlank { "我的头像" },
                color = Color.White,
                style = TlType.rowTitle,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(18.dp))
            if (canChange) {
                Button(
                    onClick = onChange,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = BrandBlue),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text("更换头像", color = Color.White)
                }
                Spacer(Modifier.height(4.dp))
            }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text("关闭", color = Color(0xCCFFFFFF))
            }
        }
    }
}

/**
 * 圆形头像选择区：图片在圆内拖动/双指缩放，确认后按可见区域裁 256×256。
 */
@Composable
fun AvatarCropDialog(
    uri: Uri,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val viewportDp = 280.dp
    val viewportPx = with(density) { viewportDp.toPx() }

    var bitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(uri) { mutableStateOf(true) }
    var error by remember(uri) { mutableStateOf<String?>(null) }
    var zoom by remember(uri) { mutableFloatStateOf(1f) }
    var offsetX by remember(uri) { mutableFloatStateOf(0f) }
    var offsetY by remember(uri) { mutableFloatStateOf(0f) }
    var saving by remember(uri) { mutableStateOf(false) }

    LaunchedEffect(uri) {
        loading = true
        bitmap = AvatarUtils.loadSquareBitmap(context, uri, 512)
        loading = false
        if (bitmap == null) error = "这张图读不出来，换一张试试"
    }

    val transform = rememberTransformableState { zoomChange, panChange, _ ->
        val nextZoom = (zoom * zoomChange).coerceIn(1f, 4f)
        val maxOffset = viewportPx * (nextZoom - 1f) / 2f
        zoom = nextZoom
        offsetX = (offsetX + panChange.x).coerceIn(-maxOffset, maxOffset)
        offsetY = (offsetY + panChange.y).coerceIn(-maxOffset, maxOffset)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xF20A0F16))
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text("选择头像区域", color = Color.White, style = TlType.secTitle)
            Spacer(Modifier.height(6.dp))
            Text(
                "拖动图片或双指缩放，圆内就是最终头像",
                color = Color(0x99FFFFFF),
                style = TlType.secDesc,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(22.dp))

            Box(
                Modifier
                    .size(viewportDp)
                    .clip(CircleShape)
                    .background(Color.Black)
                    .border(2.dp, Color(0xCCFFFFFF), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = bitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "头像选择区域",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = zoom,
                                scaleY = zoom,
                                translationX = offsetX,
                                translationY = offsetY,
                            )
                            .transformable(transform),
                    )
                } else if (loading) {
                    CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp)
                } else {
                    Text("无法预览", color = Color(0x99FFFFFF), style = TlType.secDesc)
                }
            }

            error?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, color = Color(0xFFFF8A8A), style = TlType.secDesc, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(22.dp))

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("取消", color = Color(0xCCFFFFFF))
                }
                Button(
                    onClick = {
                        if (saving || bitmap == null) return@Button
                        saving = true
                        scope.launch {
                            val data = AvatarUtils.cropToDataUrl(
                                context, uri, zoom, offsetX, offsetY, viewportPx,
                            )
                            saving = false
                            if (data != null) onConfirm(data) else error = "裁剪失败，再试一次"
                        }
                    },
                    enabled = !saving && bitmap != null,
                    modifier = Modifier.weight(1.4f),
                    colors = ButtonDefaults.buttonColors(containerColor = BrandBlue),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    if (saving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color.White,
                        )
                    } else {
                        Text("使用这张", color = Color.White)
                    }
                }
            }
        }
    }
}
