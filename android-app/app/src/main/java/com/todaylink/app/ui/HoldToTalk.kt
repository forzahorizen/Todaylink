package com.todaylink.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.todaylink.app.core.WavRecorder
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import kotlinx.coroutines.delay
import java.io.File

/** 按住说话时的四种状态，界面和浮层都靠它渲染 */
enum class VoicePhase {
    /** 没在录 */
    Idle,

    /** 正在录，松手就是发送 */
    Recording,

    /** 已上滑到取消区，松手丢弃 */
    WillCancel,
}

/**
 * 按住说话 / 上滑取消。
 *
 * 手势判定放在「按住」之后持续追踪指针位置，而不是用 detectDragGestures：
 * 后者要等真正拖起来才回调，用户按下去还没动的那几百毫秒录不进声音，
 * 短句语音会变成一条 0.3 秒的空音频。
 *
 * 方向判定的阈值取 60dp 的竖直位移：手指从按住位置往上抬这么高，
 * 基本可以确定「不是手抖，是真的要取消」。
 *
 * 1.1.0 调整：原来左上滑是「转文字」，现在改成发出去之后长按那条语音再转 ——
 * 录的时候还要分心选方向，说错一句就得重来，不如先发、再决定要不要转。
 */
@Composable
fun HoldToTalk(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onPhaseChange: (VoicePhase, Long) -> Unit = { _, _ -> },
    /** 松手后按「发送」：带回音频路径和时长 */
    onSendVoice: (String, Long) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val recorder = remember { WavRecorder() }

    var phase by remember { mutableStateOf(VoicePhase.Idle) }
    var elapsedMs by remember { mutableLongStateOf(0L) }
    var startedAt by remember { mutableLongStateOf(0L) }
    var pendingFile by remember { mutableStateOf<File?>(null) }
    var permissionAsked by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { recorder.cancel() }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            Toast.makeText(context, "需要麦克风权限才能发语音", Toast.LENGTH_SHORT).show()
        }
    }

    // 计时：录音期间每 100ms 刷一次，浮层上的秒数要跟着走
    LaunchedEffect(phase) {
        if (phase == VoicePhase.Idle) {
            elapsedMs = 0L
            return@LaunchedEffect
        }
        while (true) {
            if (startedAt > 0L) {
                elapsedMs = System.currentTimeMillis() - startedAt
                // 录音浮层在 ChatScreen 里，不把每 100ms 的秒数递出去，
                // 它就永远停在「0 秒」——原来只在按下那一刻传了一次 0。
                onPhaseChange(phase, elapsedMs)
            }
            delay(100)
        }
    }

    fun beginRecording(): Boolean {
        val hasPermission = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            if (!permissionAsked) {
                permissionAsked = true
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                Toast.makeText(context, "去系统设置里给个麦克风权限", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        val dir = File(context.cacheDir, "voice")
        runCatching { dir.mkdirs() }
        val file = File(dir, "rec_${System.currentTimeMillis()}.wav")

        if (!recorder.start(file)) {
            Toast.makeText(context, "录音启动失败，可能有别的应用占着麦克风", Toast.LENGTH_SHORT).show()
            return false
        }

        pendingFile = file
        startedAt = System.currentTimeMillis()
        phase = VoicePhase.Recording
        onPhaseChange(VoicePhase.Recording, 0L)
        return true
    }

    fun finishRecording(dy: Float, threshold: Float) {
        if (phase == VoicePhase.Idle) return

        val file = pendingFile
        val duration = recorder.stop()
        startedAt = 0L
        pendingFile = null

        // 松手那一刻的位置才是最终判定，中途的状态只用来给视觉反馈
        val resolved = if (dy < -threshold) VoicePhase.WillCancel else VoicePhase.Recording
        phase = VoicePhase.Idle
        onPhaseChange(VoicePhase.Idle, 0L)

        if (file == null) return

        when {
            resolved == VoicePhase.WillCancel -> {
                runCatching { file.delete() }
            }
            duration < 500L -> {
                // 太短的录音发出去对方只听到一声"咔"，不如直接提示
                runCatching { file.delete() }
                Toast.makeText(context, "说太短了，按住多说一会儿", Toast.LENGTH_SHORT).show()
            }
            else -> onSendVoice(file.absolutePath, duration)
        }
    }

    Box(
        modifier
            .height(44.dp)
            .clip(PillShape)
            .glassSurface(
                shape = PillShape,
                shadowElevation = if (phase == VoicePhase.Idle) 2.dp else 6.dp,
                fillTop = if (phase == VoicePhase.Idle) 0.82f else 0.95f,
                fillBottom = if (phase == VoicePhase.Idle) 0.62f else 0.8f,
            )
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val threshold = 60.dp.toPx()

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!beginRecording()) {
                        // 没权限或启动失败：把这次手势吃掉，避免继续往下传成点击
                        return@awaitEachGesture
                    }

                    var dy = 0f
                    var consumed = false

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break

                        // 只看竖直位移：上滑即取消，不再按左右分叉
                        dy = change.position.y - down.position.y

                        val next = if (dy < -threshold) VoicePhase.WillCancel else VoicePhase.Recording
                        if (next != phase) {
                            phase = next
                            onPhaseChange(next, elapsedMs)
                        }

                        if (!change.pressed) {
                            consumed = true
                            finishRecording(dy, threshold)
                            break
                        }
                        change.consume()
                    }

                    if (!consumed) {
                        // 手势被系统打断（来电、切后台）：按取消处理，别留下半截文件
                        recorder.cancel()
                        pendingFile = null
                        startedAt = 0L
                        phase = VoicePhase.Idle
                        onPhaseChange(VoicePhase.Idle, 0L)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            when (phase) {
                VoicePhase.Idle -> "按住 说话"
                VoicePhase.Recording -> "松开 发送 · 上滑取消"
                VoicePhase.WillCancel -> "松开 取消"
            },
            style = TlType.body,
            color = when (phase) {
                VoicePhase.WillCancel -> BrandRed
                VoicePhase.Recording -> BrandBlue
                VoicePhase.Idle -> InkSoft
            },
            maxLines = 1,
        )
    }
}

/**
 * 录音时的全屏浮层。
 *
 * 画在聊天页的最外层，不拦截触摸 —— 手指还按在按钮上，
 * 任何一层可点击的遮罩都会把这次手势吃掉一半。
 */
@Composable
fun VoiceOverlay(phase: VoicePhase, elapsedMs: Long) {
    if (phase == VoicePhase.Idle) return

    val transition = rememberInfiniteTransition(label = "voiceWave")

    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(Color(0xF21F2937))
            .padding(vertical = 18.dp, horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                when (phase) {
                    VoicePhase.WillCancel -> "松开取消"
                    else -> "正在录音"
                },
                style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
            )
            Spacer(Modifier.height(10.dp))

            // 五根柱子错峰呼吸：比一个转圈更像「在收音」
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                repeat(5) { index ->
                    val height by transition.animateFloat(
                        initialValue = 8f,
                        targetValue = 26f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(420, delayMillis = index * 90),
                            repeatMode = RepeatMode.Reverse,
                        ),
                        label = "bar$index",
                    )
                    Box(
                        Modifier
                            .width(5.dp)
                            .height(height.dp)
                            .clip(PillShape)
                            .background(
                                if (phase == VoicePhase.WillCancel) BrandRed else Color.White,
                            ),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                "${elapsedMs / 1000} 秒",
                style = TlType.statUnit,
                color = Color(0xB3FFFFFF),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "上滑取消 · 松开发送",
                style = TlType.statUnit.copy(fontSize = 10.sp),
                color = Color(0x80FFFFFF),
                textAlign = TextAlign.Center,
            )
        }
    }
}
