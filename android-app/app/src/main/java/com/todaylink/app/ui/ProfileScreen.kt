package com.todaylink.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.AppSettings
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.ProfileDto
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.Radius
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.MainUiState
import com.todaylink.app.vm.PartnerState
import kotlinx.coroutines.launch

private val STATUS_COLORS = listOf(
    "" to BrandBlue,
    "#F59E0B" to Color(0xFFF59E0B),
    "#10B981" to BrandGreen,
    "#8B5CF6" to Color(0xFF8B5CF6),
    "#EF4444" to Color(0xFFEF4444),
)

/**
 * 我的（规范 `ProfilePanel`）。
 *
 * 版式：面板头（右上编辑钮）→ 只读提示 → 头像/名字/状态 hero 卡 → 资料四行
 * → 我的配对（对方头像 + 改备注）→ 关于 → 危险区「退出登录」。
 */
@Composable
fun ProfileScreen(
    settings: AppSettings,
    state: MainUiState,
    onBack: () -> Unit,
    /** 共享查看设备：资料、头像、状态、账号 ID 全部只读 */
    readOnly: Boolean = false,
    onOpenEdit: () -> Unit,
    onOpenSettings: () -> Unit,
    onSaveAvatar: (String) -> Unit,
    onSaveAlias: (String) -> Unit,
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
) {
    val context = LocalContext.current
    val api = remember { ApiClient(context) }
    val prefs = remember { AppPrefs(context) }
    val scope = rememberCoroutineScope()

    var profile by remember { mutableStateOf<ProfileDto?>(null) }
    var showStatusEditor by remember { mutableStateOf(false) }
    var showAliasEditor by remember { mutableStateOf(false) }
    var uploadingAvatar by remember { mutableStateOf(false) }
    var showAvatarPreview by remember { mutableStateOf(false) }
    var cropUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun reload() {
        scope.launch {
            api.profile()
                .onSuccess { profile = it.user }
                .onFailure { error = it.message }
        }
    }

    LaunchedEffect(Unit) { reload() }

    val name = profile?.name?.ifBlank { settings.userName } ?: settings.userName
    val account = profile?.account ?: settings.account
    val avatar = profile?.avatar.orEmpty().ifBlank { settings.myAvatar }
    val statusText = profile?.statusText.orEmpty()
    val statusColor = STATUS_COLORS.firstOrNull { it.first == profile?.statusBg }?.second ?: BrandBlue

    // 相册选图 → 圆形裁剪 → 上传；先预览头像，不直接弹相册
    fun uploadAvatar(dataUrl: String) {
        uploadingAvatar = true
        scope.launch {
            api.updateAvatar(dataUrl)
                .onSuccess {
                    uploadingAvatar = false
                    error = null
                    profile = profile?.copy(avatar = dataUrl)
                    runCatching { prefs.setMyAvatar(dataUrl) }
                    onSaveAvatar(dataUrl)
                }
                .onFailure { e ->
                    uploadingAvatar = false
                    error = e.message
                }
        }
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) cropUri = uri
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TlPanelHead(
            title = "我的",
            sub = "账号与个人资料",
            onBack = onBack,
            horizontalPadding = 0.dp,
        ) {
            if (!readOnly) {
                TlIconButton(TlIcons.Edit, "编辑资料", onClick = onOpenEdit)
            }
        }

        if (readOnly) ReadOnlyDeviceBanner()

        error?.let {
            Text(
                // 服务端还没升级时会拿到 404「接口不存在」，翻译成人话
                if (it.contains("接口不存在")) {
                    "服务端还是旧版本：头像 / 状态 / 操作记录需要先升级服务端"
                } else {
                    it
                },
                style = TlType.secDesc,
                color = BrandRed,
            )
        }

        // ---- hero 卡（规范 .tl-profile-hero：92dp 头像 + 27sp 名字 + 状态胶囊） ----
        TodayCard {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier
                        .size(92.dp)
                        .clip(CircleShape)
                        .clickable(enabled = !uploadingAvatar && !readOnly) { showAvatarPreview = true },
                    contentAlignment = Alignment.Center,
                ) {
                    UserAvatar(avatarBase64 = avatar, fallbackText = name, size = 92.dp)
                    if (uploadingAvatar) {
                        Box(
                            Modifier
                                .size(92.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.35f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                Modifier.size(24.dp),
                                strokeWidth = 2.dp,
                                color = Color.White,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    name.ifBlank { "未命名" },
                    style = TlType.loginName.copy(fontSize = 21.sp),
                    color = Ink,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    // 自定义账号 ID 已下线（配对走 6 位配对码），这里只显示脱敏账号
                    GeoUtils.maskAccount(account).ifBlank { "—" },
                    style = TlType.secDesc,
                    color = InkSoft,
                )
                Spacer(Modifier.height(12.dp))
                // .tl-statusbar-edit：内容是「宽度自适应」的胶囊，不是整宽横条
                // （整宽会把 hero 视觉重心压成一条横幅，和设计规范的「一枚状态徽章」不是一回事）
                val expiry = statusExpiryText(profile?.statusExpiresAt ?: 0L)
                Row(
                    Modifier
                        .clip(PillShape)
                        .background(
                            Brush.linearGradient(
                                listOf(statusColor, statusColor.copy(alpha = 0.8f)),
                            ),
                        )
                        .clickable(enabled = !readOnly) { showStatusEditor = true }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        TlIcons.Bolt,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.9f),
                        modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        statusText.ifBlank { "设置我的状态" },
                        style = TlType.bodySm.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                        maxLines = 1,
                    )
                    if (expiry.isNotBlank()) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            expiry,
                            style = TlType.foot,
                            color = Color.White.copy(alpha = 0.75f),
                            maxLines = 1,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                InfoRow("性别", profile?.gender?.ifBlank { "未设置" } ?: "未设置", icon = TlIcons.User, textual = true)
                InfoRow("地区", profile?.region?.ifBlank { "未设置" } ?: "未设置", icon = TlIcons.Place, textual = true)
                InfoRow("签名", profile?.bio?.ifBlank { "未设置" } ?: "未设置", icon = TlIcons.Edit, textual = true)
                InfoRow("账号", GeoUtils.maskAccount(account).ifBlank { "—" }, icon = TlIcons.Lock, last = true)
            }
        }

        // ---- 我的配对（规范：对方头像 + 备注/昵称/在线 + 改备注） ----
        TodayCard {
            SectionTitle("我的配对", "仅彼此可见")
            Row(verticalAlignment = Alignment.CenterVertically) {
                UserAvatar(
                    avatarBase64 = state.partnerAvatar,
                    fallbackText = state.partnerLabel,
                    size = 46.dp,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        state.partnerLabel.ifBlank { "未配对" },
                        style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                        color = Ink,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        buildString {
                            append(settings.partnerName.ifBlank { "对方" })
                            append(" · ")
                            append(
                                when (state.partnerState) {
                                    PartnerState.Online, PartnerState.Moving -> "在线"
                                    PartnerState.Stale -> "网络不稳"
                                    PartnerState.Offline -> "离线"
                                },
                            )
                        },
                        style = TlType.secDesc,
                        color = InkSoft,
                    )
                }
                GhostButton(
                    "改备注",
                    onClick = { showAliasEditor = true },
                    enabled = !readOnly,
                    modifier = Modifier,
                )
            }
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(Radius.chipShape)
                    .background(BrandBlue.copy(alpha = 0.07f))
                    .padding(horizontal = 11.dp, vertical = 9.dp),
            ) {
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        TlIcons.Shield,
                        contentDescription = null,
                        tint = InkSoft,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        "展示名优先级：备注 > 昵称 > 「对方」。账号数据只保存在你们自己的服务器。",
                        style = TlType.secDesc,
                        color = InkSoft,
                    )
                }
            }
        }

        // ---- 危险区 ----
        Text(
            "退出登录",
            style = TlType.button,
            color = BrandRed,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .clip(PillShape)
                .background(Color(0xFFFEF2F2))
                .clickable(onClick = onLogout)
                .padding(vertical = 13.dp),
        )
    }

    if (showAvatarPreview) {
        AvatarPreviewDialog(
            avatarBase64 = avatar,
            fallbackText = name,
            canChange = !readOnly,
            onDismiss = { showAvatarPreview = false },
            onChange = {
                showAvatarPreview = false
                picker.launch("image/*")
            },
        )
    }

    cropUri?.let { uri ->
        AvatarCropDialog(
            uri = uri,
            onDismiss = { cropUri = null },
            onConfirm = { dataUrl ->
                cropUri = null
                uploadAvatar(dataUrl)
            },
        )
    }

    if (showStatusEditor) {
        StatusEditorDialog(
            current = statusText,
            currentBg = profile?.statusBg.orEmpty(),
            onDismiss = { showStatusEditor = false },
            onSave = { text, bg, expiresAt ->
                showStatusEditor = false
                scope.launch {
                    api.updateStatus(text, bg, expiresAt)
                        .onSuccess {
                            profile = profile?.copy(
                                statusText = text,
                                statusBg = bg,
                                statusExpiresAt = expiresAt,
                            )
                        }
                        .onFailure { error = it.message }
                }
            },
        )
    }

    if (showAliasEditor) {
        var alias by remember { mutableStateOf(state.partnerAlias) }
        TlDialog(
            icon = TlIcons.Edit,
            title = "备注名",
            onDismiss = { showAliasEditor = false },
            content = {
                Text(
                    "只有你自己看得到，首页和聊天标题会改用它",
                    style = TlType.secDesc,
                    color = InkSoft,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(10.dp))
                TlField(
                    value = alias,
                    onValueChange = { if (it.length <= 24) alias = it },
                    placeholder = "输入备注",
                    height = 46.dp,
                    backgroundColor = Color(0xFFF1F5F9),
                    borderColor = Color(0xFFCBD5E1),
                )
            },
            buttons = {
                TlDialogButton("关闭", onClick = { showAliasEditor = false })
                TlDialogButton(
                    "保存",
                    primary = true,
                    onClick = {
                        onSaveAlias(alias.trim())
                        showAliasEditor = false
                    },
                )
            },
        )
    }
}

/**
 * 状态剩余有效期（规范 `.se`）：0 表示常驻，不显示；过期的也不显示。
 * 只到「天 / 小时」两档 —— 状态不是倒计时器，写到分钟反而像在催。
 */
private fun statusExpiryText(expiresAt: Long): String {
    if (expiresAt <= 0L) return ""
    val left = expiresAt - System.currentTimeMillis()
    if (left <= 0L) return ""
    val hours = left / 3_600_000L
    return if (hours >= 24) "${hours / 24} 天" else "${hours.coerceAtLeast(1)} 小时"
}

@Composable
private fun StatusEditorDialog(
    current: String,
    currentBg: String,
    onDismiss: () -> Unit,
    onSave: (String, String, Long) -> Unit,
) {
    var text by remember { mutableStateOf(current) }
    var bg by remember { mutableStateOf(currentBg) }
    var hours by remember { mutableStateOf(24) }

    TlDialog(
        icon = TlIcons.Bolt,
        title = "当前状态",
        onDismiss = onDismiss,
        content = {
            TlField(
                value = text,
                onValueChange = { if (it.length <= 40) text = it },
                placeholder = "在忙 / 路上 / 睡了…",
                height = 44.dp,
            )
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                STATUS_COLORS.forEach { (hex, color) ->
                    Box(
                        Modifier.size(26.dp).clip(CircleShape).background(color).clickable { bg = hex },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (bg == hex) Text("✓", color = Color.White, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(1 to "1 小时", 24 to "1 天", 168 to "7 天", 0 to "常驻").forEach { (h, label) ->
                    Text(
                        label,
                        style = TlType.pill,
                        color = if (hours == h) Color.White else InkSoft,
                        modifier = Modifier
                            .clip(PillShape)
                            .background(if (hours == h) BrandBlue else Color.White.copy(alpha = 0.7f))
                            .clickable { hours = h }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        },
        buttons = {
            TlDialogButton("取消", onClick = onDismiss)
            TlDialogButton(
                "保存",
                primary = true,
                onClick = {
                    val expiresAt = if (hours <= 0) 0L else System.currentTimeMillis() + hours * 3_600_000L
                    onSave(text.trim(), bg, expiresAt)
                },
            )
        },
    )
}
