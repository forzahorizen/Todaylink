package com.todaylink.app.ui

import android.media.MediaPlayer
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.todaylink.app.net.ChatMessageDto
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType

/**
 * 图片全屏预览：左右滑看历史图片，右下角「保存到相册」「定位到聊天位置」。
 *
 * 为了不和左右滑手势打架，这一版不再做双指缩放；单击图片关闭。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FullScreenImage(
    items: List<ChatMessageDto>,
    initialIndex: Int,
    resolveUrl: (String) -> String,
    onDismiss: () -> Unit,
    onSave: (ChatMessageDto) -> Unit,
    onLocate: (String) -> Unit,
) {
    if (items.isEmpty()) return
    val pager = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, items.lastIndex),
    ) { items.size }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        // 沉浸式：进入查看器时隐藏状态栏/导航栏，退出时恢复
        val view = LocalView.current
        val context = LocalContext.current
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window
        val activityWindow = context.findActivity()?.window
        val windows = listOfNotNull(dialogWindow, activityWindow).distinct()
        val controllers = windows.map { w ->
            WindowCompat.getInsetsController(w, if (w === dialogWindow) view else w.decorView)
        }
        DisposableEffect(windows) {
            val previousBehaviors = controllers.map { it.systemBarsBehavior }
            controllers.forEach {
                it.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {
                controllers.forEachIndexed { index, controller ->
                    controller.show(WindowInsetsCompat.Type.systemBars())
                    previousBehaviors.getOrNull(index)?.let { controller.systemBarsBehavior = it }
                }
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0B0F14)),
        ) {
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val item = items[page]
                RemoteImage(
                    url = resolveUrl(item.body),
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                    placeholderColor = Color(0x1FFFFFFF),
                )
            }

            if (items.size > 1) {
                Text(
                    "${pager.currentPage + 1} / ${items.size}",
                    style = TlType.statUnit,
                    color = Color(0xB3FFFFFF),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 24.dp),
                )
            }

            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 16.dp, top = 20.dp)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color(0x66000000))
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    TlIcons.Close,
                    contentDescription = "关闭",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }

            Column(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 24.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val current = items[pager.currentPage]
                ViewerActionButton(
                    icon = TlIcons.Download,
                    description = if (current.kind == "sticker") "保存表情包" else "保存到相册",
                    onClick = { onSave(current) },
                )
                ViewerActionButton(
                    icon = TlIcons.Target,
                    description = "定位到聊天位置",
                    onClick = { onLocate(current.id) },
                )
            }
        }
    }
}

@Composable
private fun ViewerActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Color(0x73000000))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = Color.White,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * 语音气泡。
 *
 * 播放器跟着气泡走（DisposableEffect 里 release），
 * 一条语音播完或滑出屏幕都不会留下一个占着音频焦点的 MediaPlayer。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VoiceBubble(
    url: String,
    mine: Boolean,
    durationMs: Long,
    /** 长按要弹消息菜单。手势放这一层，别让外层 Box 的 combinedClickable 抢走事件 */
    onLongClick: () -> Unit = {},
) {
    /*
     * 原来语音条直接画在浅色页面背景上，只剩白色 / 浅蓝的波形，几乎看不见。
     * 给它一块实心底：自己发的深蓝、对方发的白底加描边，内容色跟着一起定死。
     */
    val bubbleBg = if (mine) Color(0xFF1D4ED8) else Color(0xFFFFFFFF)
    val contentTint = if (mine) Color.White else Color(0xFF1D4ED8)
    var playing by remember { mutableStateOf(false) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }

    DisposableEffect(url) {
        onDispose {
            runCatching { player?.stop(); player?.release() }
            player = null
        }
    }

    fun toggle() {
        if (playing) {
            runCatching { player?.stop(); player?.release() }
            player = null
            playing = false
            return
        }
        runCatching {
            val mp = MediaPlayer()
            mp.setDataSource(url)
            mp.setOnPreparedListener {
                it.start()
                playing = true
            }
            mp.setOnCompletionListener {
                playing = false
                runCatching { it.release() }
                player = null
            }
            mp.setOnErrorListener { p, _, _ ->
                playing = false
                runCatching { p.release() }
                player = null
                true
            }
            mp.prepareAsync()
            player = mp
        }.onFailure {
            playing = false
        }
    }

    // 气泡宽度按时长走：3 秒和 30 秒读起来不一样长，扫一眼就知道哪条长
    val seconds = (durationMs / 1000L).coerceAtLeast(1L)
    val bars = (seconds / 3).toInt().coerceIn(3, 9)

    Row(
        Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(19.dp))
            .background(bubbleBg)
            .border(
                1.dp,
                if (mine) Color.Transparent else Color(0xFFCDD8E8),
                RoundedCornerShape(19.dp),
            )
            .combinedClickable(onClick = { toggle() }, onLongClick = onLongClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            if (playing) TlIcons.Pause else TlIcons.Play,
            contentDescription = if (playing) "暂停" else "播放",
            tint = contentTint,
            modifier = Modifier.size(15.dp),
        )
        Spacer(Modifier.width(4.dp))

        val transition = rememberInfiniteTransition(label = "voicePlaying")
        repeat(bars.coerceAtMost(6)) { index ->
            val height by transition.animateFloat(
                initialValue = 4f,
                targetValue = if (playing) 14f else 8f,
                animationSpec = infiniteRepeatable(
                    animation = tween(380, delayMillis = index * 70),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "vb$index",
            )
            Box(
                Modifier
                    .width(2.5.dp)
                    .height(height.dp)
                    .clip(PillShape)
                    .background(contentTint.copy(alpha = if (playing) 0.95f else 0.7f)),
            )
        }

        Spacer(Modifier.width(4.dp))
        // 精确到秒：3 秒 / 12 秒，不写 "0:03" —— 聊天里没人在意分钟位
        Text(
            "${seconds} 秒",
            style = TlType.statUnit.copy(fontSize = 10.sp),
            color = contentTint,
        )
    }
}

/** 播放中的小圆点，用在气泡外面标「对方在听」—— 目前只保留接口，未启用 */
@Composable
fun PlayingDot(color: Color) {
    val transition = rememberInfiniteTransition(label = "dot")
    val alpha by transition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
        label = "dotAlpha",
    )
    Box(
        Modifier
            .size(6.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha)),
    )
}

private fun Context.findActivity(): Activity? {
    var c: Context = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return c as? Activity
}
