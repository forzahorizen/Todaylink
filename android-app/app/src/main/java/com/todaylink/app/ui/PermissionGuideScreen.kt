package com.todaylink.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import com.todaylink.app.ui.glass.TlIcons
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.todaylink.app.BuildConfig
import com.todaylink.app.core.AutoStartHelper
import com.todaylink.app.core.VivoHelper
import com.todaylink.app.notify.ChatNotifier
import com.todaylink.app.track.HeartbeatReceiver
import com.todaylink.app.track.LocationTracker
import com.todaylink.app.track.StepCounter
import com.todaylink.app.track.TrackingService
import com.todaylink.app.track.UsageStatsCollector
import com.todaylink.app.ui.theme.BrandAmberInk
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType

@Composable
fun PermissionGuideScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val tracker = remember { LocationTracker(context) }
    val usageCollector = remember { UsageStatsCollector(context) }

    var fine by remember { mutableStateOf(false) }
    var coarse by remember { mutableStateOf(false) }
    var background by remember { mutableStateOf(false) }
    var notifications by remember { mutableStateOf(true) }
    var callLog by remember { mutableStateOf(false) }
    // 1.0.15：蜂窝网络详情（精确运营商 / PLMN / 信号 / SIM 状态）
    var phoneState by remember { mutableStateOf(false) }
    var usageAccess by remember { mutableStateOf(false) }
    var batteryOk by remember { mutableStateOf(false) }
    var locationOn by remember { mutableStateOf(false) }
    var dndOn by remember { mutableStateOf(false) }
    var exactAlarm by remember { mutableStateOf(true) }
    // 计步权限：没有它 TYPE_STEP_COUNTER 不吐数据，判定层拿到的 steps 恒为 -1
    var activity by remember { mutableStateOf(false) }
    // 3 分钟闹钟健康度：最近一次心跳 / 自检的触发时间
    var lastTick by remember { mutableStateOf(0L) }
    var lastCheck by remember { mutableStateOf(0L) }
    var checkArmed by remember { mutableStateOf(0L) }
    // 计步链路：传感器在不在、注册成没成、多久没吐值
    var stepHealth by remember { mutableStateOf(StepCounter.health(context)) }
    // 精确引导弹窗：点「精确引导」先把步骤讲清楚，再一键跳到对应系统页
    var guide by remember { mutableStateOf<PreciseGuide?>(null) }
    var guideFallback by remember { mutableStateOf(false) }

    fun showGuide(target: PreciseGuide) {
        guideFallback = false
        guide = target
    }

    fun refresh() {
        fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        background = tracker.hasBackgroundPermission()
        notifications = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else true
        callLog = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED
        phoneState = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
        activity = if (Build.VERSION.SDK_INT >= 29) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
                PackageManager.PERMISSION_GRANTED
        } else true // Android 9 及以下是安装时权限，不需要单独申请
        usageAccess = usageCollector.hasPermission()
        batteryOk = VivoHelper.isIgnoringBatteryOptimizations(context)
        locationOn = tracker.isLocationEnabled()
        dndOn = VivoHelper.isDndOn(context)
        exactAlarm = VivoHelper.hasExactAlarm(context)
        lastTick = HeartbeatReceiver.lastTickAt(context)
        lastCheck = HeartbeatReceiver.lastSelfCheckAt(context)
        checkArmed = HeartbeatReceiver.selfCheckArmedAt(context)
        stepHealth = StepCounter.health(context)
    }

    LaunchedEffect(Unit) { refresh() }

    /*
     * 自检要等 30 秒才有结果，页面得自己刷新一次，
     * 否则用户盯着屏幕也不会看到「已触发」。
     */
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(5_000)
            lastTick = HeartbeatReceiver.lastTickAt(context)
            lastCheck = HeartbeatReceiver.lastSelfCheckAt(context)
            checkArmed = HeartbeatReceiver.selfCheckArmedAt(context)
            stepHealth = StepCounter.health(context)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    /**
     * 处理一次单权限申请结果。被拒且系统不再弹 rationale（用户勾了「不再询问」）时，
     * 再点「授权」也不会有弹窗、按钮像没反应一样 —— 直接把用户送到应用详情里
     * 手动开启，避免引导死循环（E-A13）。
     */
    fun onPermissionResult(permission: String, granted: Boolean) {
        refresh()
        if (granted) return
        val activity = context.findActivity() ?: return
        val permanent = ContextCompat.checkSelfPermission(context, permission) !=
            PackageManager.PERMISSION_GRANTED &&
            !androidx.core.app.ActivityCompat
                .shouldShowRequestPermissionRationale(activity, permission)
        if (permanent) VivoHelper.openAppDetails(context)
    }

    /** RequestMultiplePermissions 的多结果版本 */
    fun onPermissionsResult(result: Map<String, Boolean>) {
        refresh()
        val activity = context.findActivity() ?: return
        val permanent = result.any { (permission, granted) ->
            !granted &&
                ContextCompat.checkSelfPermission(context, permission) !=
                    PackageManager.PERMISSION_GRANTED &&
                !androidx.core.app.ActivityCompat
                    .shouldShowRequestPermissionRationale(activity, permission)
        }
        if (permanent) VivoHelper.openAppDetails(context)
    }

    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { onPermissionsResult(it) }

    val backgroundLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { onPermissionResult(Manifest.permission.ACCESS_BACKGROUND_LOCATION, it) }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { onPermissionResult(Manifest.permission.POST_NOTIFICATIONS, it) }

    val callLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { onPermissionResult(Manifest.permission.READ_CALL_LOG, it) }

    val phoneLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { onPermissionResult(Manifest.permission.READ_PHONE_STATE, it) }

    val activityLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { onPermissionResult(Manifest.permission.ACTIVITY_RECOGNITION, it) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TlPanelHead(
            title = "权限中心",
            sub = "最小必要 · 随时可撤销",
            onBack = onBack,
            horizontalPadding = 0.dp,
        ) {
            TlIconButton(TlIcons.Refresh, "刷新状态", onClick = { refresh() })
        }

        // ---- 授权进度（规范 .tl-storebar + 百分比） ----
        val checks = buildList {
            if (BuildConfig.HAS_MAP) {
                add(fine || coarse)
                add(background)
                add(locationOn)
            }
            add(notifications)
            add(usageAccess)
            add(activity)
            add(callLog)
            add(phoneState)
            add(batteryOk)
        }
        val onCount = checks.count { it }
        val pct = if (checks.isEmpty()) 0 else onCount * 100 / checks.size
        TodayCard {
            SectionTitle("授权进度", "$pct% 已就绪")
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(PillShape)
                    .background(Color(0x141F2937)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(pct / 100f)
                        .height(8.dp)
                        .clip(PillShape)
                        .background(Brush.horizontalGradient(listOf(BrandBlue, BrandSky))),
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "已授权 $onCount / ${checks.size} 项 · 未授权的报告类别在报告页整块隐藏",
                style = TlType.secDesc,
                color = InkSoft,
            )
        }

        TodayCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionTitle(
                    "必需",
                    if (BuildConfig.HAS_MAP) "缺少会导致位置共享不可用" else "后台服务与消息提醒所需",
                )
                if (BuildConfig.HAS_MAP) {
                PermissionRow(
                    title = "前台位置",
                    description = "GPS / 网络定位。",
                    granted = fine || coarse,
                    actionLabel = "授权",
                    onAction = {
                        locationLauncher.launch(
                            buildList {
                                add(Manifest.permission.ACCESS_FINE_LOCATION)
                                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                                // 顺手把计步权限一起要了：它和定位是同一类「感知身体/位置」的授权，
                                // 分两次弹窗只会让人多点一次
                                if (Build.VERSION.SDK_INT >= 29) {
                                    add(Manifest.permission.ACTIVITY_RECOGNITION)
                                }
                            }.toTypedArray(),
                        )
                    },
                )
                PermissionRow(
                    title = "后台定位",
                    description = "锁屏或切到后台后继续共享。Android 11+ 需在应用详情里选「始终允许」。",
                    granted = background,
                    actionLabel = if (Build.VERSION.SDK_INT >= 30) "精确引导" else "授权",
                    onAction = {
                        if (Build.VERSION.SDK_INT >= 30) {
                            showGuide(
                                PreciseGuide(
                                    title = "后台定位 · 精确步骤",
                                    summary = "系统要求手动把定位改成「始终允许」，应用不能代点。",
                                    steps = listOf(
                                        "点下方「打开应用详情」",
                                        "点「权限」→「位置信息」",
                                        "选择「始终允许」",
                                        "返回本页，状态会自动刷新",
                                    ),
                                    openLabel = "打开应用详情",
                                    open = { VivoHelper.openAppDetails(context) },
                                ),
                            )
                        } else {
                            backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                        }
                    },
                )
                PermissionRow(
                    title = "通知",
                    description = "后台服务常驻通知。",
                    granted = notifications,
                    actionLabel = "授权",
                    onAction = {
                        if (Build.VERSION.SDK_INT >= 33 && !notifications) {
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            VivoHelper.openNotificationSettings(context)
                        }
                    },
                )
                PermissionRow(
                    title = "系统定位开关",
                    description = "手机 GPS / 位置信息总开关。",
                    granted = locationOn,
                    actionLabel = "打开",
                    onAction = { VivoHelper.openLocationSettings(context) },
                )
                } else {
                PermissionRow(
                    title = "通知",
                    description = "后台服务常驻通知（设备状态 / 消息提醒）。",
                    granted = notifications,
                    actionLabel = "授权",
                    onAction = {
                        if (Build.VERSION.SDK_INT >= 33 && !notifications) {
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            VivoHelper.openNotificationSettings(context)
                        }
                    },
                )
                }
                PermissionRow(
                    title = "消息提醒方式",
                    description = if (dndOn) {
                        "系统当前开着勿扰，消息只会静默进通知栏（不响、不弹横幅）。" +
                            "要不要打扰由你决定：进频道设置里打开「悬浮通知」，或直接关掉勿扰。"
                    } else {
                        "想让消息拉横幅提醒，可在这里打开「悬浮通知」。"
                    },
                    granted = null,
                    actionLabel = "频道设置",
                    onAction = { VivoHelper.openChannelSettings(context, ChatNotifier.CHANNEL_ID) },
                )
                // 曾经勾过「不再询问」的权限不会再弹窗，按钮点了没反应。给一个
                // 常驻的手动入口，任何情况下都能进系统设置把权限开回来（E-A13）。
                PermissionRow(
                    title = "权限被永久拒绝？",
                    description = "若曾勾选「不再询问」，申请弹窗不会再出现，请到系统「应用详情 → 权限」里手动开启。",
                    granted = null,
                    actionLabel = "精确引导",
                    onAction = {
                        showGuide(
                            PreciseGuide(
                                title = "权限被永久拒绝？",
                                summary = "系统不会再弹申请窗，只能到「应用详情 → 权限」里手动打开。",
                                steps = listOf(
                                    "点下方「打开应用详情」",
                                    "点「权限」",
                                    "找到被拒绝的权限（位置、通知等），改为「允许」",
                                    "返回本页，状态会自动刷新",
                                ),
                                openLabel = "打开应用详情",
                                open = { VivoHelper.openAppDetails(context) },
                            ),
                        )
                    },
                )
            }
        }

        TodayCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionTitle("报告类（可选）", "不授权也能共享位置，只是报告页缺数据")
                PermissionRow(
                    title = "使用情况访问",
                    description = "屏幕时长、解锁次数、分应用时长、流量统计。vivo 需在系统设置手动开启。",
                    granted = usageAccess,
                    actionLabel = "精确引导",
                    onAction = {
                        showGuide(
                            PreciseGuide(
                                title = "使用情况访问 · 精确步骤",
                                summary = "系统只提供应用列表，没有直达 TodayLink 的入口，在列表里选中它即可。",
                                steps = listOf(
                                    "在打开的列表里找到 TodayLink",
                                    "打开「允许使用情况访问」开关",
                                    "返回本页，状态会自动刷新",
                                ),
                                openLabel = "打开列表",
                                open = { VivoHelper.openUsageAccess(context) },
                                fallbackNote = "没有打开系统列表，请到 设置 → 应用 → 特殊应用权限 → 使用情况访问 手动开启。",
                            ),
                        )
                    },
                )
                PermissionRow(
                    title = "运动与健身（计步）",
                    description = "判定「到了没、还在不在走」用。没有它只能靠位移，"
                        + "坐着不动时识别不出「真的停下来了」。",
                    granted = activity,
                    actionLabel = "授权",
                    onAction = {
                        if (Build.VERSION.SDK_INT >= 29) {
                            activityLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                        }
                    },
                )
                PermissionRow(
                    title = "计步传感器",
                    description = stepSensorDesc(stepHealth, activity),
                    granted = when {
                        !stepHealth.sensorPresent -> false
                        stepHealth.registered && stepHealth.lastEventAt > 0 -> true
                        else -> false
                    },
                    actionLabel = if (activity) "重启采集" else "授权",
                    onAction = {
                        if (!activity && Build.VERSION.SDK_INT >= 29) {
                            activityLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                        } else {
                            // 有权限却收不到值：多半是服务启动时注册失败，重启一次采集链
                            runCatching { TrackingService.start(context) }
                            refresh()
                        }
                    },
                )
                PermissionRow(
                    title = "通话记录",
                    description = "只统计来电/去电/未接次数与总时长，不读取号码与内容。",
                    granted = callLog,
                    actionLabel = "授权",
                    onAction = { callLauncher.launch(Manifest.permission.READ_CALL_LOG) },
                )
                PermissionRow(
                    title = "电话状态（蜂窝网络详情）",
                    description = "读取运营商、PLMN、网络制式、信号强度与漫游状态，"
                        + "用于「手机状态」里的蜂窝网络信息。不读取号码、通话或短信内容。",
                    granted = phoneState,
                    actionLabel = "授权",
                    onAction = { phoneLauncher.launch(Manifest.permission.READ_PHONE_STATE) },
                )
            }
        }

        TodayCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionTitle(
                    "${AutoStartHelper.brandLabel} 后台设置",
                    "系统会主动清理后台，不放进白名单就会静默停摆",
                )
                PermissionRow(
                    title = "精确闹钟",
                    description = "3 分钟心跳靠它准时触发。没有这个权限时，息屏后会被系统拖到 9~15 分钟一次。",
                    granted = exactAlarm,
                    actionLabel = "去开启",
                    onAction = { VivoHelper.openExactAlarmSettings(context) },
                )
                PermissionRow(
                    title = "心跳闹钟",
                    description = heartbeatDesc(lastTick),
                    granted = lastTick > 0 && System.currentTimeMillis() - lastTick < 10 * 60_000,
                    actionLabel = "重排",
                    onAction = {
                        HeartbeatReceiver.scheduleNext(context)
                        refresh()
                    },
                )
                PermissionRow(
                    title = "闹钟自检",
                    description = selfCheckDesc(checkArmed, lastCheck),
                    granted = when {
                        checkArmed <= 0L -> null
                        lastCheck >= checkArmed -> true
                        else -> null
                    },
                    actionLabel = "自检",
                    onAction = {
                        HeartbeatReceiver.scheduleSelfCheck(context)
                        refresh()
                    },
                )
                PermissionRow(
                    title = "电池优化 → 不优化",
                    description = "避免锁屏后定位服务被冻结。",
                    granted = batteryOk,
                    actionLabel = "去设置",
                    onAction = { VivoHelper.requestIgnoreBattery(context) },
                )
                if (VivoHelper.isVivoBrand) {
                    PermissionRow(
                        title = "后台高耗电（防冻结）",
                        description = "vivo/iQOO 会冻结后台应用，连正在运行的定位前台服务也会冻；" +
                            "不放行的话熄屏约半分钟就会被冻结、上报全停。",
                        granted = null,
                        actionLabel = "精确引导",
                        onAction = {
                            showGuide(
                                PreciseGuide(
                                    title = "允许后台高耗电",
                                    summary = "将直接打开「设置 → 电池 → 后台耗电管理」，把 TodayLink 放行即可。",
                                    steps = listOf(
                                        "在打开的「后台耗电管理」页面找到 TodayLink",
                                        "点进去，选择「允许后台高耗电」",
                                        "建议再到多任务卡片下拉锁定 TodayLink",
                                        "返回本页（vivo 不开放读取该开关，需自行确认）",
                                    ),
                                    openLabel = "打开页面",
                                    open = { VivoHelper.openBackgroundHighPower(context) },
                                    fallbackNote = "没找到「后台耗电管理」页面，已打开「应用详情」；" +
                                        "请到 设置 → 电池 → 后台耗电管理 手动放行。",
                                ),
                            )
                        },
                    )
                }
                PermissionRow(
                    title = "自启动 / 后台管理",
                    description = AutoStartHelper.hint,
                    granted = null,
                    actionLabel = "精确引导",
                    onAction = {
                        showGuide(
                            PreciseGuide(
                                title = "${AutoStartHelper.brandLabel} 后台设置 · 精确步骤",
                                summary = AutoStartHelper.hint,
                                steps = AutoStartHelper.steps,
                                openLabel = "打开设置页",
                                open = { AutoStartHelper.open(context) },
                                fallbackNote = "这台手机没有识别到厂商专属页面，已打开「应用详情」，请按上面步骤手动进入。",
                            ),
                        )
                    },
                )
                Text(
                    "系统不提供读取该开关的接口，请在打开的页面里手动确认已允许。" +
                        "这一步没做的话，手机重启或被「清理」之后，共享会一直停着。",
                    style = TlType.foot,
                    color = InkSoft,
                )
            }
        }

        Text(
            if (BuildConfig.HAS_MAP) {
                "轻量化说明：定位在平衡档下 1 分钟/30 米触发一次；上传 3 分钟或 20 个点一次；" +
                    "设备/使用/通话统计 15 分钟一次；退到后台仍保留实时推送，" +
                    "另有一条 3 分钟的系统闹钟做兜底拉取。"
            } else {
                "当前为无地图轻量版：不包含定位权限与位置采集；" +
                    "后台仍会同步设备状态、使用/通话统计与消息推送，每 3 分钟由系统闹钟兜底心跳。"
            },
            style = TlType.foot,
            color = InkFaint,
        )
    }

    // 精确引导弹窗：先讲清楚在系统页面上点哪里，再一键跳到对应页面
    val activeGuide = guide
    if (activeGuide != null) {
        PreciseGuideDialog(
            guide = activeGuide,
            fallbackShown = guideFallback,
            onOpen = { guideFallback = !activeGuide.open() },
            onDone = {
                refresh()
                guide = null
                guideFallback = false
            },
            onDismiss = {
                guide = null
                guideFallback = false
            },
        )
    }
}

/**
 * 精确引导弹窗的内容模型。
 *
 * @param steps 打开系统页面后照着点的步骤（按当前品牌/页面定制）
 * @param open 执行跳转；返回 false 表示没打开到目标页面、已回落到应用详情
 * @param fallbackNote 回落到应用详情时显示的补救说明
 */
private data class PreciseGuide(
    val title: String,
    val summary: String,
    val steps: List<String>,
    val openLabel: String,
    val open: () -> Boolean,
    val fallbackNote: String? = null,
)

@Composable
private fun PreciseGuideDialog(
    guide: PreciseGuide,
    fallbackShown: Boolean,
    onOpen: () -> Unit,
    onDone: () -> Unit,
    onDismiss: () -> Unit,
) {
    TlDialog(
        icon = TlIcons.Shield,
        title = guide.title,
        onDismiss = onDismiss,
        content = {
            Text(
                guide.summary,
                style = TlType.bodySm,
                color = InkSoft,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(10.dp))
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                guide.steps.forEachIndexed { index, step ->
                    Row(verticalAlignment = Alignment.Top) {
                        Text(
                            "${index + 1}.",
                            style = TlType.secDesc,
                            color = BrandBlue,
                            modifier = Modifier.width(16.dp),
                        )
                        Text(
                            step,
                            style = TlType.secDesc,
                            color = Ink,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            if (fallbackShown && guide.fallbackNote != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    guide.fallbackNote,
                    style = TlType.foot,
                    color = BrandAmberInk,
                    textAlign = TextAlign.Center,
                )
            }
        },
        buttons = {
            TlDialogButton("我已完成", onClick = onDone)
            TlDialogButton(guide.openLabel, onClick = onOpen, primary = true)
        },
    )
}

@Composable
private fun PermissionRow(
    title: String,
    description: String,
    granted: Boolean?,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = Ink,
                    maxLines = 1,
                )
                if (granted != null) {
                    Spacer(Modifier.width(7.dp))
                    Pill(
                        if (granted) "已授权" else "未授权",
                        tone = if (granted) PillTone.Green else PillTone.Gray,
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(description, style = TlType.secDesc, color = InkSoft)
        }
        Spacer(Modifier.width(10.dp))
        // 规范 .tl-permrow 右侧：小号玻璃胶囊 + chevron
        Row(
            Modifier
                .clip(PillShape)
                .glassSurface(PillShape, soft = true, shadowElevation = 2.dp)
                .tapable(onClick = onAction)
                .padding(start = 11.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(actionLabel, style = TlType.pill, color = InkSoft)
            Icon(TlIcons.Chevron, contentDescription = null, tint = InkSoft, modifier = Modifier.size(14.dp))
        }
    }
}

/**
 * 「心跳闹钟」这一行的状态描述。
 *
 * 3 分钟一跳是设计值；超过 10 分钟没触发基本就是被 ROM 清掉了闹钟
 * （华为的「清理」、vivo 的深度休眠都会），这时候要去加自启动白名单。
 */
private fun heartbeatDesc(lastTick: Long): String {
    if (lastTick <= 0L) {
        return "还没有触发记录。刚装或闹钟被系统拦了，点「重排」后观察三分钟。"
    }
    val minutes = (System.currentTimeMillis() - lastTick) / 60_000
    return when {
        minutes < 10 -> "最近一次 ${minutes} 分钟前，正常（设计 3 分钟一跳）"
        else -> "最近一次 ${minutes} 分钟前，已经超时——多半被 ROM 清掉了闹钟，去加下面的自启动白名单"
    }
}

/**
 * 「闹钟自检」这一行的状态描述：排了多久、有没有回来。
 */
private fun selfCheckDesc(armedAt: Long, firedAt: Long): String {
    if (armedAt <= 0L) {
        return "点「自检」会排一条 30 秒后的闹钟，用来确认系统真的会送到这个应用"
    }
    if (firedAt >= armedAt) {
        return "上次自检成功，系统闹钟能正常送达"
    }
    val waited = (System.currentTimeMillis() - armedAt) / 1000
    return if (waited < 45) {
        "已排 ${waited} 秒，等它触发（30 秒左右）"
    } else {
        "等了 ${waited} 秒还没触发——系统把闹钟拦了，去加白名单"
    }
}

/**
 * 「计步传感器」这一行的状态描述。
 *
 * 华为端实测：没有 ACTIVITY_RECOGNITION 时 registerListener 返回 false 而不抛异常，
 * 上报的 steps 恒为 0，但界面上看不出来 —— 这行就是把这个沉默失败摊开。
 */
private fun stepSensorDesc(health: StepCounter.Health, hasPermission: Boolean): String {
    if (!health.sensorPresent) {
        return "这台手机没有向第三方开放计步传感器（部分华为/荣耀机型如此），只能按位移判断移动"
    }
    if (!hasPermission) {
        return "传感器在，但没给「运动与健身」权限，读不到步数"
    }
    if (!health.registered) {
        return "权限有了但监听没注册上，点「重启采集」重试"
    }
    if (health.lastEventAt <= 0L) {
        return "已注册，还没收到第一个值；走几十步后回来看"
    }
    val minutes = (System.currentTimeMillis() - health.lastEventAt) / 60_000
    val label = if (minutes < 1) "刚刚" else "${minutes} 分钟前"
    return "正常：最近一次 $label，累计 ${health.lastValue.toInt()} 步"
}

/** LocalContext.current 常常是 ContextWrapper，逐层剥出 Activity 才能问 rationale */
private fun android.content.Context.findActivity(): android.app.Activity? {
    var c: android.content.Context? = this
    while (c is android.content.ContextWrapper) {
        if (c is android.app.Activity) return c
        c = c.baseContext
    }
    return null
}
