package com.todaylink.app.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.core.AppSettings
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.core.ServerEndpoint
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.core.VersionCompat
import com.todaylink.app.net.DeviceRequestDto
import com.todaylink.app.net.DeviceSessionDto
import com.todaylink.app.track.LocationTiers
import com.todaylink.app.ui.glass.GlassNavBarBottomSpace
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandAmber
import com.todaylink.app.ui.theme.BrandAmberInk
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandBlueSoft
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandGreenInk
import com.todaylink.app.ui.theme.BrandGreenSoft
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandSkyInk
import com.todaylink.app.ui.theme.BrandSkySoft
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.BuildConfig
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.Line
import com.todaylink.app.ui.theme.LineSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.SettingsUiState
import com.todaylink.app.vm.UpdateState

/**
 * 设置页（设计规范 SettingsScreen）。
 *
 * 结构：账号与配对 → 我的设备 → 定位档位 → 本地留存 → 权限 → 数据 → 关于 → 危险区。
 * 每一块都是「玻璃卡 + 分组行」：行高 12dp 上下、图标 32dp 圆角块、右侧值是 11.5sp 灰字。
 *
 * 功能一个都没删：设备审批 / 切换主设备 / 定位展示 / 撤销 / 清空本机 / 退出登录
 * 全部保留，只是把原来分散的按钮改成设计规范里的「xs 幽灵按钮」和行内开关。
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    state: SettingsUiState,
    /** 服务端支持后台稳定性聚合时才显示入口（老服务端隐藏，避免点进去 404） */
    runtimeHealthSupported: Boolean = true,
    onLocationMode: (String) -> Unit,
    onSeekPrecision: (Boolean) -> Unit = {},
    onRetention: (Int) -> Unit,
    onOpenPermissions: () -> Unit,
    /** 1.6.7：后台运行排查（我 / 对方 24 小时稳定性，精简页） */
    onOpenRuntimeHealth: () -> Unit = {},
    /** 账号与配对行 → 当前用户个人主页 */
    onOpenProfile: () -> Unit = {},
    onClearData: () -> Unit,
    onLogout: () -> Unit,
    onRefreshServerVersion: () -> Unit,
    /** 1.1.0：打开「版本更新说明」页 */
    onOpenUpdateNotes: () -> Unit = {},
    /** 共享查看设备：账号级设置只读 */
    readOnly: Boolean = false,
    devices: List<DeviceSessionDto> = emptyList(),
    pendingDevices: List<DeviceRequestDto> = emptyList(),
    /** 本账号各台手机上报的状态（机型 / 电量 / 网络） */
    myDeviceStatus: List<com.todaylink.app.net.DeviceStatusDto> = emptyList(),
    /** 设备列表是否已加载出结果 */
    devicesLoaded: Boolean = false,
    /** 设备卡片的提示（空列表 / 本机未登记 / 服务端太旧） */
    devicesHint: String? = null,
    onChatRetention: (Boolean) -> Unit = {},
    onRefreshDevices: () -> Unit = {},
    onApproveDevice: (String) -> Unit = {},
    onRejectDevice: (String) -> Unit = {},
    onRevokeDevice: (String) -> Unit = {},
    /** 把某台共享设备切换为主设备 */
    onSwitchPrimary: (String) -> Unit = {},
    /** 主设备开关某台共享设备的「自身定位展示」（仅展示用、最低精度） */
    onLocationShare: (String, Boolean) -> Unit = { _, _ -> },
    /** 检查更新。silent = 进页面静默查一次，失败不打扰 */
    onCheckUpdate: (Boolean) -> Unit = {},
    onStartDownload: () -> Unit = {},
    /** 返回非 null 表示没装成功，值是要显示的提示 */
    onInstallUpdate: () -> String? = { null },
    onDismissUpdate: () -> Unit = {},
    /** 自动弹窗消费掉后清标记，避免来回切页反复弹 */
    onConsumeUpdatePrompt: () -> Unit = {},
) {
    var showClear by remember { mutableStateOf(false) }
    var showLogout by remember { mutableStateOf(false) }
    var revokeTarget by remember { mutableStateOf<DeviceSessionDto?>(null) }
    var primaryTarget by remember { mutableStateOf<DeviceSessionDto?>(null) }
    var showUpdate by remember { mutableStateOf(false) }
    var updateNote by remember { mutableStateOf<String?>(null) }

    val versionLabel = rememberVersionLabel()
    val clientVersion = rememberClientVersionName()

    // 进页面就拉一次设备列表。
    // 以前靠后台每 20 秒轮询兜着；现在共享设备不再轮询审批相关接口，
    // 只看设备列表的话按需拉一次就够，不必常驻连接。
    LaunchedEffect(Unit) {
        onRefreshDevices()
        onCheckUpdate(true)
    }

    // 用户主动点「检查更新」查出新版 → 直接弹窗（否则他只看到行里文字变了，以为没反应）
    LaunchedEffect(state.update.prompt) {
        if (state.update.prompt) {
            showUpdate = true
            onConsumeUpdatePrompt()
        }
    }

    // 下载完成后自动把弹窗拉回来（用户可能中途退出过设置页）
    LaunchedEffect(state.update.ready) {
        if (state.update.ready != null) showUpdate = true
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = 12.dp,
                bottom = 16.dp + GlassNavBarBottomSpace(),
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        /* ── 页头 ── */
        Column {
            Text("设置", style = TlType.head, color = Ink)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(TlIcons.Shield, contentDescription = null, tint = InkSoft, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    if (readOnly) "共享设备 · 部分设置只读" else "主设备 · 全部权限",
                    style = TlType.headSub,
                    color = InkSoft,
                )
            }
        }

        if (readOnly) ReadOnlyDeviceBanner()

        /* ── 账号与配对 ── */
        TodayCard {
            SectionTitle("账号与配对")
            SetRow(
                icon = TlIcons.User,
                iconTint = BrandBlue,
                iconBg = Color(0xE6DBEAFE),
                title = settings.userName.ifBlank { settings.account.ifBlank { "未登录" } },
                desc = buildString {
                    append("账号 ")
                    append(GeoUtils.maskAccount(settings.account).ifBlank { "—" })
                    append(" · 对方 ")
                    append(settings.partnerName.ifBlank { "未配对" })
                },
                value = null,
                leadingAvatar = settings.myAvatar,
                onClick = onOpenProfile,
                trailing = {
                    Icon(TlIcons.Chevron, contentDescription = "进入个人主页", tint = InkFaint, modifier = Modifier.size(14.dp))
                },
            )
            SetRow(
                icon = TlIcons.Link,
                iconTint = BrandGreenInk,
                iconBg = BrandGreenSoft,
                title = "自己的服务器",
                desc = ServerEndpoint.hostLabel(settings.serverUrl),
                value = {
                    Pill(
                        if (settings.serverUrl.startsWith("https://", true)) "HTTPS" else "HTTP",
                        tone = if (settings.serverUrl.startsWith("https://", true)) PillTone.Green else PillTone.Amber,
                    )
                },
                last = true,
            )
        }

        /* ── 我的设备 ── */
        TodayCard {
            Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("历史登录设备", style = TlType.secTitle, color = Ink)
                Spacer(Modifier.width(8.dp))
                Text(
                    "同一时间只有一台在线",
                    style = TlType.secDesc,
                    color = InkFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(PillShape)
                        .glassSurface(shape = PillShape, shadowElevation = 3.dp, fillTop = 0.72f, fillBottom = 0.46f)
                        .tapable(onRefreshDevices),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(TlIcons.Refresh, contentDescription = "刷新设备", tint = InkSoft, modifier = Modifier.size(13.dp))
                }
            }

            if (!devicesLoaded) {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = BrandBlue)
                    Spacer(Modifier.width(8.dp))
                    Text("正在读取设备列表…", style = TlType.secDesc, color = InkSoft)
                }
            } else if (devices.isEmpty()) {
                EmptyState("还没有设备记录", devicesHint ?: "登录后本机会自动登记", TlIcons.Phone)
            } else {
                devices.forEachIndexed { index, device ->
                    val status = myDeviceStatus.firstOrNull { it.deviceId == device.deviceId }
                        ?: myDeviceStatus.firstOrNull()
                    DeviceRow(
                        device = device,
                        status = status,
                        isCurrent = device.deviceId == settings.deviceId,
                        readOnly = readOnly,
                        last = index == devices.lastIndex && pendingDevices.isEmpty() && !readOnly,
                        onRevoke = { revokeTarget = device },
                        onSwitchPrimary = { primaryTarget = device },
                        onLocationShare = { onLocationShare(device.id, it) },
                    )
                }
            }

            // 待审批的绑定申请
            if (!readOnly) {
                pendingDevices.forEach { request ->
                    Spacer(Modifier.height(8.dp))
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(15.dp))
                            .background(Color(0xD9FFFBEB))
                            .border(1.dp, BrandAmber.copy(alpha = 0.35f), RoundedCornerShape(15.dp))
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(TlIcons.Alert, contentDescription = null, tint = BrandAmberInk, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "${request.deviceName.ifBlank { "新设备" }} 申请成为共享设备",
                                style = TlType.info.copy(fontWeight = FontWeight.SemiBold),
                                color = Color(0xFF92400E),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "${TimeUtils.dateTimeLabel(request.createdAt)} 发起",
                            style = TlType.secDesc,
                            color = BrandAmberInk,
                        )
                        Spacer(Modifier.height(9.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SmallGhostButton("拒绝") { onRejectDevice(request.id) }
                            SmallPrimaryButton("同意") { onApproveDevice(request.id) }
                        }
                    }
                }
            }

            if (readOnly) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xD9F0F9FF))
                        .padding(horizontal = 13.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(TlIcons.Lock, contentDescription = null, tint = BrandSkyInk, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "共享设备不能切换主设备、撤销设备或审批申请。",
                        style = TlType.secDesc,
                        color = BrandSkyInk,
                    )
                }
            }
        }

        /* ── 定位档位（无地图 Key 轻量包整块不构建） ── */
        if (BuildConfig.HAS_MAP) {
        TodayCard {
            SectionTitle("定位档位", if (readOnly) "只读" else "三选一 · 即时生效")
            GearRow(
                title = LocationTiers.SAVER.title,
                desc = LocationTiers.SAVER.detail,
                selected = settings.locationMode == LocationTiers.SAVER.wire,
                enabled = !readOnly,
            ) { onLocationMode(LocationTiers.SAVER.wire) }
            GearRow(
                title = LocationTiers.BALANCED.title,
                desc = LocationTiers.BALANCED.detail,
                selected = settings.locationMode == LocationTiers.BALANCED.wire,
                enabled = !readOnly,
            ) { onLocationMode(LocationTiers.BALANCED.wire) }
            GearRow(
                title = LocationTiers.HIGH.title,
                desc = LocationTiers.HIGH.detail,
                selected = settings.locationMode == LocationTiers.HIGH.wire,
                enabled = !readOnly,
                last = true,
            ) { onLocationMode(LocationTiers.HIGH.wire) }

            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xD9FEF3C7)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(TlIcons.Target, contentDescription = null, tint = BrandAmberInk, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f)) {
                    Text("精准寻找", style = TlType.rowTitle, color = Ink)
                    Text("5 秒 / 3 米 · 3 分钟不动自动关闭", style = TlType.rowDesc, color = InkSoft)
                }
                TlSwitch(
                    checked = settings.seekPrecision,
                    onCheckedChange = onSeekPrecision,
                    enabled = !readOnly,
                    mini = true,
                )
            }
        }
        }

        /* ── 本地留存 ── */
        TodayCard {
            SectionTitle("本地留存", "轨迹与记录保存在本机的天数")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(7, 15, 30).forEach { days ->
                    val on = settings.retentionDays == days
                    Box(
                        Modifier
                            .clip(PillShape)
                            .then(
                                if (on) {
                                    Modifier.background(BrandBlue)
                                } else {
                                    Modifier.background(Color(0xB3FFFFFF)).border(1.dp, Line, PillShape)
                                },
                            )
                            .tapable { onRetention(days) }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            "$days 天",
                            style = TlType.buttonSm,
                            color = if (on) Color.White else InkSoft,
                        )
                    }
                }
            }
        }

        /* ── 权限 ── */
        TodayCard {
            SectionTitle("权限", "必需 / 报告类 / 保活 · 逐项检查")
            SetRow(
                icon = TlIcons.Shield,
                iconTint = BrandAmberInk,
                iconBg = Color(0xD9FEF3C7),
                title = "打开权限引导",
                desc = "缺哪一项、去哪开，逐条列出来",
                value = null,
                last = !runtimeHealthSupported,
                trailing = {
                    Icon(TlIcons.Chevron, contentDescription = null, tint = InkFaint, modifier = Modifier.size(14.dp))
                },
                onClick = onOpenPermissions,
            )
            if (runtimeHealthSupported) {
                SetRow(
                    icon = TlIcons.Activity,
                    iconTint = BrandBlue,
                    iconBg = BrandBlueSoft,
                    title = "后台运行排查",
                    desc = "查看我与对方的 24 小时稳定性",
                    value = null,
                    last = true,
                    trailing = {
                        Icon(TlIcons.Chevron, contentDescription = null, tint = InkFaint, modifier = Modifier.size(14.dp))
                    },
                    onClick = onOpenRuntimeHealth,
                )
            }
        }

        /* ── 数据 ── */
        TodayCard {
            SectionTitle("数据")
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(BrandSkySoft),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(TlIcons.Chat, contentDescription = null, tint = BrandSkyInk, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f)) {
                    Text("聊天记录允许留存服务器", style = TlType.rowTitle, color = Ink)
                    Text(
                        if (readOnly) "共享设备只读" else "关闭后仅存本机 · 同步不再上传",
                        style = TlType.rowDesc,
                        color = InkSoft,
                    )
                }
                TlSwitch(
                    checked = settings.chatRetention,
                    onCheckedChange = onChatRetention,
                    enabled = !readOnly,
                    mini = true,
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
            Spacer(Modifier.height(4.dp))
            Text(
                if (BuildConfig.HAS_MAP) {
                    "轻量化说明：后台按档位采集，3 分钟系统闹钟兜底心跳；熄屏收口上传，醒来补传。不额外获取共享设备定位。"
                } else {
                    "轻量化说明：无地图版本不申请定位权限、不采集位置；设备状态与使用统计 15 分钟一次，3 分钟系统闹钟兜底心跳。"
                },
                style = TlType.secDesc,
                color = InkFaint,
            )
        }

        /* ── 关于 ── */
        TodayCard {
            SectionTitle("关于")
            UpdateRow(
                update = state.update,
                clientVersion = clientVersion,
                onClick = {
                    updateNote = null
                    if (state.update.info != null || state.update.ready != null) {
                        showUpdate = true
                    } else {
                        onCheckUpdate(false)
                    }
                },
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
            AboutLine("客户端版本", value = clientVersion, pill = null)
            AboutLine(
                "服务端版本",
                value = state.serverVersion ?: "未连接",
                pill = when {
                    state.serverVersion == null -> null
                    else -> when (
                        VersionCompat.evaluate(state.serverVersion, clientVersion, state.serverProto)
                    ) {
                        is VersionCompat.Status.Same -> "版本一致" to PillTone.Green
                        is VersionCompat.Status.PatchDrift -> "协议兼容" to PillTone.Green
                        is VersionCompat.Status.Incompatible -> "协议不兼容" to PillTone.Red
                    }
                },
            )
            AboutLine("同步协议", value = "v1", pill = null)
            AboutLine(
                "传输加密",
                value = null,
                pill = if (settings.serverUrl.startsWith("https://", true)) {
                    "HTTPS 已启用" to PillTone.Green
                } else {
                    "HTTP 明文（未加密）" to PillTone.Amber
                },
            )
            AboutLine("设备 ID", value = settings.deviceId.ifBlank { "初始化中" }, pill = null, last = true)

            /*
             * 1.1.0：更新说明独立成一页。
             * 之前 changelog 是塞在「发现新版本」弹窗里的一个字符串列表，
             * 没有新版时用户根本看不到自己这版改了什么。
             */
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(PillShape)
                    .tapable(onOpenUpdateNotes)
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    TlIcons.Info,
                    contentDescription = null,
                    tint = BrandBlue,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("更新说明", style = TlType.rowTitle, color = Ink, modifier = Modifier.weight(1f))
                Text("这一版改了什么", style = TlType.statUnit, color = InkFaint)
                Icon(
                    TlIcons.Chevron,
                    contentDescription = null,
                    tint = InkFaint,
                    modifier = Modifier.size(12.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("完整版本 $versionLabel", style = TlType.statUnit, color = InkFaint)
                Spacer(Modifier.weight(1f))
                Text(
                    "重新检测",
                    style = TlType.secAction,
                    color = BrandBlue,
                    modifier = Modifier
                        .clip(PillShape)
                        .tapable(onRefreshServerVersion)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }

        state.message?.let { msg ->
            Text(
                msg,
                style = TlType.secDesc,
                color = if (state.error) BrandRed else InkSoft,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            )
        }

        /* ── 危险区 ── */
        Column(
            Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DangerButton(TlIcons.Trash, "清空本机数据") { showClear = true }
            Spacer(Modifier.height(6.dp))
            DangerButton(TlIcons.Logout, if (readOnly) "退出这台设备的共享" else "退出登录") { showLogout = true }
        }
    }

    /* ── 弹窗（保持原逻辑） ── */
    if (showUpdate) {
        val u = state.update
        val info = u.info
        TlDialog(
            icon = TlIcons.Refresh,
            title = when {
                u.ready != null -> "安装包已就绪"
                info != null -> "发现新版本 ${info.versionName}"
                else -> "版本更新"
            },
            onDismiss = {
                // 下载中不让点外面关掉，避免用户以为中断了；用按钮「后台下载」
                if (!u.downloading) {
                    showUpdate = false
                    updateNote = null
                }
            },
            content = {
                val desc = TlType.secDesc
                when {
                    u.downloading -> {
                        Text(
                            "正在下载 ${u.progress}%",
                            style = desc,
                            color = Ink,
                        )
                        Spacer(Modifier.height(10.dp))
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { u.progress / 100f },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(PillShape),
                            color = BrandBlue,
                            trackColor = BrandBlue.copy(alpha = 0.14f),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            if (info != null && info.sizeBytes > 0) {
                                "共 ${formatBytes(info.sizeBytes)} · 下载期间可以退出这个页面"
                            } else {
                                "下载期间可以退出这个页面"
                            },
                            style = desc,
                            color = InkFaint,
                        )
                    }

                    u.ready != null -> {
                        Text(
                            "安装包已下载并校验通过。点「立即安装」交给系统安装器，" +
                                "系统还会再确认一次；覆盖安装不会丢数据。",
                            style = desc,
                            color = InkSoft,
                        )
                    }

                    info != null -> {
                        Text(
                            "当前 ${clientVersion} → ${info.versionName}" +
                                if (info.sizeBytes > 0) " · ${formatBytes(info.sizeBytes)}" else "",
                            style = desc,
                            color = Ink,
                        )
                        if (info.changelog.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            info.changelog.take(6).forEach { line ->
                                Text("· $line", style = desc, color = InkSoft)
                            }
                        }
                        if (info.force) {
                            Spacer(Modifier.height(8.dp))
                            Text("这是必要更新，旧版本可能无法继续使用。", style = desc, color = BrandRed)
                        }
                    }

                    else -> Text("暂时没有可用的更新信息。", style = desc, color = InkSoft)
                }
                updateNote?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(it, style = desc, color = BrandRed)
                }
            },
            buttons = {
                when {
                    u.downloading -> TlDialogButton("后台下载", onClick = { showUpdate = false })

                    u.ready != null -> {
                        TlDialogButton("稍后", onClick = { showUpdate = false; updateNote = null })
                        TlDialogButton(
                            "立即安装",
                            primary = true,
                            onClick = { updateNote = onInstallUpdate() },
                        )
                    }

                    else -> {
                        TlDialogButton("稍后", onClick = { showUpdate = false; onDismissUpdate() })
                        TlDialogButton("下载更新", primary = true, onClick = onStartDownload)
                    }
                }
            },
        )
    }

    if (showClear) {
        TlDialog(
            icon = TlIcons.Trash,
            title = "清空本机数据？",
            onDismiss = { showClear = false },
            iconGradient = listOf(Color(0xFFEF4444), Color(0xFFF43F5E)),
            content = {
                Text(
                    "会删除本机的" + (if (BuildConfig.HAS_MAP) "定位点、行程、" else "设备事件、") + "设备状态与使用/通话统计，不影响服务端。",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            },
            buttons = {
                TlDialogButton("取消", onClick = { showClear = false })
                TlDialogButton("清空", onClick = { showClear = false; onClearData() }, danger = true)
            },
        )
    }

    if (showLogout) {
        TlDialog(
            icon = TlIcons.Logout,
            title = if (readOnly) "退出这台设备的共享？" else "退出登录？",
            onDismiss = { showLogout = false },
            iconGradient = listOf(Color(0xFFEF4444), Color(0xFFF43F5E)),
            content = {
                Text(
                    if (readOnly) "退出后这台手机将无法查看共享数据，需要重新申请并由原手机同意。"
                    else if (BuildConfig.HAS_MAP) "退出后会停止位置共享；重新登录即可恢复。"
                    else "退出后会停止后台同步与消息推送；重新登录即可恢复。",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            },
            buttons = {
                TlDialogButton("取消", onClick = { showLogout = false })
                TlDialogButton("退出", onClick = { showLogout = false; onLogout() }, danger = true)
            },
        )
    }

    revokeTarget?.let { target ->
        TlDialog(
            icon = TlIcons.Trash,
            title = "移除这条登录记录？",
            onDismiss = { revokeTarget = null },
            iconGradient = listOf(Color(0xFFEF4444), Color(0xFFF43F5E)),
            content = {
                Text(
                    "「${target.deviceName.ifBlank { "未知设备" }}」将从列表里消失，" +
                        "那台手机需要重新登录才能再用。历史轨迹和定位数据不受影响。",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            },
            buttons = {
                TlDialogButton("取消", onClick = { revokeTarget = null })
                TlDialogButton("移除", onClick = { onRevokeDevice(target.id); revokeTarget = null }, danger = true)
            },
        )
    }

    primaryTarget?.let { target ->
        TlDialog(
            icon = TlIcons.Swap,
            title = "切换主设备？",
            onDismiss = { primaryTarget = null },
            iconGradient = listOf(Color(0xFFEF4444), Color(0xFFF43F5E)),
            content = {
                Text(
                    "「${target.deviceName.ifBlank { "未知设备" }}」将成为主设备，" +
                        "手机定位与轨迹定位从此以它为准。当前主设备会立即停止并释放定位占用，" +
                        "定位档位统一切到最低档。",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            },
            buttons = {
                TlDialogButton("取消", onClick = { primaryTarget = null })
                TlDialogButton("确认切换", onClick = { onSwitchPrimary(target.id); primaryTarget = null }, danger = true)
            },
        )
    }
}

/* ────────────────────────── 组件 ────────────────────────── */

/** 设置分组行（规范 .tl-set-row）：32dp 色块图标 + 标题/说明 + 右侧值 */
@Composable
private fun SetRow(
    icon: ImageVector,
    iconTint: Color,
    iconBg: Color,
    title: String,
    desc: String?,
    value: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    last: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    /** 非空时用真实头像替换左侧图标（账号与配对行） */
    leadingAvatar: String? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.tapable(onClick) else Modifier)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingAvatar != null) {
            UserAvatar(
                avatarBase64 = leadingAvatar,
                fallbackText = title,
                size = 32.dp,
            )
        } else {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(16.dp))
            }
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = TlType.rowTitle, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!desc.isNullOrBlank()) {
                Text(desc, style = TlType.rowDesc, color = InkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            value?.invoke()
            trailing?.invoke()
        }
    }
    if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
}

/** 定位档位的一行（规范 .tl-radio-row）：20dp 圆点 + 标题/说明 + 「当前」胶囊 */
@Composable
private fun GearRow(
    title: String,
    desc: String,
    selected: Boolean,
    enabled: Boolean,
    last: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(15.dp))
            .then(
                if (selected) {
                    Modifier
                        .background(Color(0xBFF0F6FF))
                        .border(1.dp, BrandBlue.copy(alpha = 0.35f), RoundedCornerShape(15.dp))
                } else {
                    Modifier
                },
            )
            .then(if (enabled) Modifier.tapable(onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 11.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .padding(top = 1.dp)
                .size(20.dp)
                .clip(PillShape)
                .background(Color.White)
                .border(2.dp, if (selected) BrandBlue else Color(0xFFCBD5E1), PillShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(Modifier.size(10.dp).clip(PillShape).background(BrandBlue))
            }
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = TlType.rowTitle, color = Ink)
            Text(desc, style = TlType.secDesc, color = InkSoft)
        }
        if (selected) Pill("当前", tone = PillTone.Blue)
    }
    if (!last) Spacer(Modifier.height(2.dp))
}

/** 关于卡的一行（规范 .tl-about-line） */
@Composable
private fun AboutLine(
    label: String,
    value: String?,
    pill: Pair<String, PillTone>?,
    last: Boolean = false,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = TlType.rowValue, color = InkSoft, modifier = Modifier.weight(1f))
        if (value != null) {
            Text(value, style = TlType.rowValue, color = Ink, maxLines = 1)
        }
        if (pill != null) {
            Spacer(Modifier.width(7.dp))
            Pill(pill.first, tone = pill.second)
        }
    }
    if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
}

/**
 * 「版本更新」行。
 *
 * 单独做一行而不是塞进 AboutLine：AboutLine 右侧只能放静态文字/胶囊，
 * 这行要能点、要在检查中显示转圈、下载中显示进度，状态是活的。
 */
@Composable
private fun UpdateRow(
    update: UpdateState,
    clientVersion: String,
    onClick: () -> Unit,
) {
    val sub = when {
        update.checking -> "正在检查…"
        update.downloading -> "下载中 ${update.progress}%"
        update.ready != null -> "安装包已就绪，点这里安装"
        update.info != null -> "有新版本 ${update.info.versionName}（当前 $clientVersion）"
        update.failed -> update.hint ?: "检查失败"
        update.hint != null -> update.hint
        else -> "检查是否有新版本"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .tapable(onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(BrandBlue.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                TlIcons.Refresh,
                contentDescription = null,
                tint = BrandBlue,
                modifier = Modifier.size(17.dp),
            )
        }
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text("版本更新", style = TlType.rowTitle, color = Ink)
            Text(
                sub,
                style = TlType.rowDesc,
                color = when {
                    update.failed -> BrandRed
                    update.info != null || update.ready != null -> BrandBlue
                    else -> InkSoft
                },
            )
        }
        when {
            update.checking || update.downloading -> CircularProgressIndicator(
                modifier = Modifier.size(15.dp),
                strokeWidth = 2.dp,
                color = BrandBlue,
            )
            update.ready != null -> Text("安装", style = TlType.secAction, color = BrandBlue)
            update.info != null -> Pill("可更新", tone = PillTone.Blue)
            else -> Icon(
                TodayChevron,
                contentDescription = null,
                tint = InkFaint,
                modifier = Modifier.size(13.dp),
            )
        }
        Spacer(Modifier.width(6.dp))
    }
}

/** 字节数转人话：49 MB / 1.2 MB / 860 KB */
private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format("%.1f GB", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
    bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

/** 设备行（规范 .tl-devrow） */
@Composable
private fun DeviceRow(
    device: DeviceSessionDto,
    status: com.todaylink.app.net.DeviceStatusDto?,
    isCurrent: Boolean,
    readOnly: Boolean,
    last: Boolean,
    onRevoke: () -> Unit,
    onSwitchPrimary: () -> Unit,
    onLocationShare: (Boolean) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xE6F1F5F9))
                    .border(1.dp, Line, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (device.deviceName.contains("Pad", true)) TlIcons.Screen else TlIcons.Phone,
                    contentDescription = null,
                    tint = InkSoft,
                    modifier = Modifier.size(17.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        device.deviceName.ifBlank { "未知设备" },
                        style = TlType.rowTitle,
                        color = Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(7.dp))
                    /*
                     * 1.1.0：不再有「主设备 / 共享设备」两种角色。
                     * 列表是**登录记录**：当前这台标「在线」，其余都是历史（含被顶下线的）。
                     */
                    Pill(
                        if (isCurrent) "在线" else "历史",
                        tone = if (isCurrent) PillTone.Green else PillTone.Gray,
                        dot = true,
                    )
                    if (isCurrent) {
                        Spacer(Modifier.width(5.dp))
                        Pill("当前", tone = PillTone.Sky)
                    }
                }
                Spacer(Modifier.height(3.dp))
                val detail = buildList {
                    if (status != null) {
                        if (status.battery >= 0) add("电量 ${status.battery}%")
                        if (status.network.isNotBlank()) add(GeoUtils.networkLabel(status.network))
                    }
                    add(
                        "最后活跃 " + if (device.lastSeenAt > 0) {
                            TimeUtils.dateTimeLabel(device.lastSeenAt)
                        } else {
                            "—"
                        },
                    )
                }.joinToString(" · ")
                Text(detail, style = TlType.rowDesc, color = InkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        /*
         * 只有「非当前」的那几台才有操作，而且只剩一个：把这条登录记录移除。
         * 换设备登录不再需要另一台点同意（见服务端 /auth/login 的验证码接手），
         * 所以这里没有「切换主设备 / 定位展示」这类多设备语义。
         */
        if (!readOnly && !isCurrent) {
            Spacer(Modifier.height(9.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                SmallGhostButton("移除记录", TlIcons.Trash, onClick = onRevoke, danger = true)
            }
        }
    }
    if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
}

/** xs 幽灵按钮（规范 .tl-btn.ghost.xs） */
@Composable
private fun SmallGhostButton(
    text: String,
    icon: ImageVector? = null,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .clip(PillShape)
            .background(Color(0xB3FFFFFF))
            .border(1.dp, Color(0xE6FFFFFF), PillShape)
            .tapable(onClick)
            .padding(horizontal = 11.dp, vertical = 5.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (danger) BrandRed else InkSoft,
                modifier = Modifier.size(12.dp),
            )
            Spacer(Modifier.width(4.dp))
        }
        Text(
            text,
            style = TlType.buttonSm.copy(fontSize = 11.sp),
            color = if (danger) BrandRed else Ink,
        )
    }
}

/** xs 主按钮（渐变） */
@Composable
private fun SmallPrimaryButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(PillShape)
            .background(BrandBlue)
            .tapable(onClick)
            .padding(horizontal = 11.dp, vertical = 5.5.dp),
    ) {
        Text(text, style = TlType.buttonSm.copy(fontSize = 11.sp), color = Color.White)
    }
}

/** 危险区按钮（规范 .tl-danger-btn）：红字，无边框 */
@Composable
private fun DangerButton(icon: ImageVector, text: String, onClick: () -> Unit) {
    Row(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .tapable(onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = BrandRed, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = TlType.rowTitle.copy(fontSize = 13.sp), color = BrandRed)
    }
}

/**
 * 版本号直接读 APK 清单，避免界面文案和 build.gradle.kts 各写一份对不上。
 */
@Composable
private fun rememberVersionLabel(): String {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName} ($code)"
        }.getOrDefault("未知")
    }
}

/** 只取 versionName，用来和服务端 /api/health 的 version 对比 */
@Composable
private fun rememberClientVersionName(): String {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "未知"
        }.getOrDefault("未知")
    }
}
