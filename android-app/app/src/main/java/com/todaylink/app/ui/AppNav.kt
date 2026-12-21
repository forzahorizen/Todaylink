package com.todaylink.app.ui

import android.util.Log
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.todaylink.app.core.ChatPresence
import com.todaylink.app.NavRequests
import com.todaylink.app.notify.ChatNotifier
import com.todaylink.app.ui.glass.GlassBackground
import com.todaylink.app.ui.glass.GlassNavBar
import com.todaylink.app.ui.glass.GlassTab
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.Motion
import com.todaylink.app.ui.theme.Space
import com.todaylink.app.vm.AuthViewModel
import com.todaylink.app.vm.HistoryViewModel
import com.todaylink.app.vm.MainViewModel
import com.todaylink.app.vm.AlbumViewModel
import com.todaylink.app.vm.PartnerState
import com.todaylink.app.vm.ChatUiState
import com.todaylink.app.vm.ReportViewModel
import com.todaylink.app.vm.RuntimeHealthViewModel
import com.todaylink.app.vm.SettingsViewModel
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze

/**
 * 四个 tab。
 *
 * 图标统一换成自绘线性图标（[TodayIcons]）：原来位置/设置用 Material Filled 实心图标、
 * 聊天/报告用 PNG drawable，四者线宽和圆角都不一样，放在玻璃导航栏里尤其明显。
 * 现在四个图标同一套 24dp 网格 + 1.8dp 描边，选中态只改 tint，不换图形。
 */
private val tabs = listOf(
    // 完整地图包叫「位置」；无地图 Key 的轻量包隐藏所有定位板块，这里变成普通首页
    GlassTab("home", if (com.todaylink.app.BuildConfig.HAS_MAP) "位置" else "首页", TlIcons.Place),
    // 原来用 Send（纸飞机）：和聊天页的发送按钮撞图形，且「去聊天」和「发出去」含义相反
    GlassTab("chat", "聊天", TlIcons.Chat),
    /*
     * 相册（1.6.0 M2）：照片是两人之间的内容，和聊天同级，所以放在导航里而不是某个二级页。
     * 服务端没升级（features.album=false）时整项隐藏，见 MainScaffold 的 visibleTabs。
     */
    GlassTab("album", "相册", TlIcons.Album),
    // 原来用 Info（圆圈 i）：那是「关于」，不是「数据报告」
    GlassTab("report", "报告", TlIcons.Report),
    // 「我的」在首页右上角头像，设置位于最后一个 tab
    GlassTab("settings", "设置", TlIcons.Settings),
)

/** 底部 tab 的固定顺序，用来判断左右滑入方向 */
private val tabOrder = tabs.map { it.route }

private fun isTabRoute(route: String?): Boolean = route != null && tabOrder.contains(route)

/** 全屏面板：从右侧推入，返回时再退回去 */
private fun isPanelRoute(route: String?): Boolean =
    route == "map" || route == "permissions" || route == "timeline" ||
        route == "device" || route == "profile" || route == "profileEdit" ||
        route == "operations" || route == "chatSync" ||
        route == "runtimeHealth" ||
        // 1.1.0：备忘录 / 表情包也是从侧边推入的全屏面板
        route == "memo" || route == "stickers"

private enum class AppStage { Boot, ServerSetup, Login, Pair, Main }

/**
 * 页面转场统一在这里定义，规则：
 * - 底部 tab 之间：淡入 + 屏宽 1/18 的横向位移，方向跟随 tab 顺序（左→右就是向前）
 * - 进全屏面板（地图/权限引导）：从右侧整屏推入，返回反向退出
 * - 退出永远比进入快 80ms，避免两个页面长时间叠在一起发灰
 */
private fun AnimatedContentTransitionScope<NavBackStackEntry>.enter(): androidx.compose.animation.EnterTransition {
    val from = initialState.destination.route
    val to = targetState.destination.route
    return when {
        isPanelRoute(to) ->
            slideInHorizontally(
                animationSpec = tween(Motion.DurationEmphasis, easing = Motion.EnterEasing),
            ) { it } + fadeIn(tween(Motion.DurationFast))

        isTabRoute(from) && isTabRoute(to) -> {
            val forward = tabOrder.indexOf(to) > tabOrder.indexOf(from)
            fadeIn(tween(Motion.DurationBase)) +
                slideInHorizontally(
                    animationSpec = tween(Motion.DurationBase, easing = Motion.EnterEasing),
                ) { if (forward) it / Motion.Distance else -it / Motion.Distance }
        }

        else -> fadeIn(tween(Motion.DurationFast))
    }
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.exit(): androidx.compose.animation.ExitTransition {
    val from = initialState.destination.route
    val to = targetState.destination.route
    return when {
        isPanelRoute(to) ->
            fadeOut(tween(Motion.DurationFast, easing = Motion.ExitEasing)) +
                slideOutHorizontally(
                    animationSpec = tween(Motion.DurationFast, easing = Motion.ExitEasing),
                ) { -it / Motion.Distance }

        isTabRoute(from) && isTabRoute(to) -> {
            val forward = tabOrder.indexOf(to) > tabOrder.indexOf(from)
            fadeOut(tween(Motion.DurationFast, easing = Motion.ExitEasing)) +
                slideOutHorizontally(
                    animationSpec = tween(Motion.DurationFast, easing = Motion.ExitEasing),
                ) { if (forward) -it / Motion.Distance else it / Motion.Distance }
        }

        else -> fadeOut(tween(Motion.DurationFast, easing = Motion.ExitEasing))
    }
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.popEnter(): androidx.compose.animation.EnterTransition {
    val to = targetState.destination.route
    return if (isTabRoute(to)) {
        fadeIn(tween(Motion.DurationFast)) +
            slideInHorizontally(
                animationSpec = tween(Motion.DurationBase, easing = Motion.EnterEasing),
            ) { -it / Motion.Distance }
    } else {
        fadeIn(tween(Motion.DurationFast))
    }
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.popExit(): androidx.compose.animation.ExitTransition {
    val from = initialState.destination.route
    return if (isPanelRoute(from)) {
        fadeOut(tween(Motion.DurationFast, easing = Motion.ExitEasing)) +
            slideOutHorizontally(
                animationSpec = tween(Motion.DurationBase, easing = Motion.ExitEasing),
            ) { it }
    } else {
        fadeOut(tween(Motion.DurationFast, easing = Motion.ExitEasing))
    }
}

@Composable
fun AppNav(
    authVm: AuthViewModel,
    mainVm: MainViewModel,
    historyVm: HistoryViewModel,
    reportVm: ReportViewModel,
    settingsVm: SettingsViewModel,
    albumVm: AlbumViewModel,
    runtimeHealthVm: RuntimeHealthViewModel,
) {
    val authState by authVm.state.collectAsStateWithLifecycle()
    val mainState by mainVm.state.collectAsStateWithLifecycle()
    val historyState by historyVm.state.collectAsStateWithLifecycle()
    val reportState by reportVm.state.collectAsStateWithLifecycle()
    val settings by settingsVm.settings.collectAsStateWithLifecycle()
    val settingsState by settingsVm.state.collectAsStateWithLifecycle()
    val albumState by albumVm.state.collectAsStateWithLifecycle()

    // 实时通道挂在 Activity 生命周期上：切 tab 不再断开，只有真正退到后台才断开。
    val activityOwner = LocalLifecycleOwner.current
    val shouldConnect = authState.loggedIn && authState.pairId.isNotBlank()
    DisposableEffect(activityOwner, shouldConnect) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (shouldConnect) {
                        mainVm.ensureTrackingService()
                        mainVm.startRealtime()
                        mainVm.refresh()
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    /*
                     * 退到后台时聊天页并没有 dispose（composition 还留着），
                     * 所以 ChatPresence.open 会一直停在 true —— 之后对方再发消息，
                     * 采集服务那边判定「人在聊天页」直接跳过通知，表现就是「发了不推送」。
                     * 界面不可见就必须复位。
                     */
                    ChatPresence.exit()
                    // 只要还在共享位置（采集服务在跑，进程不会被回收），实时通道就保持连接，
                    // 否则对方会看到我们「掉线」，自己回前台还要再等一次重连
                    if (settings.backgroundCollectionEnabled) {
                        Log.d("TodayLinkWS", "ON_STOP: keep realtime (background collection enabled)")
                    } else {
                        mainVm.stopRealtime()
                    }
                }
                else -> Unit
            }
        }
        activityOwner.lifecycle.addObserver(observer)
        if (shouldConnect && activityOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            mainVm.ensureTrackingService()
            mainVm.startRealtime()
        }
        onDispose {
            activityOwner.lifecycle.removeObserver(observer)
            // 不在这里断开：effect 会因为 shouldConnect 变化而重建，
            // 断开只由 ON_STOP（真正退到后台/销毁）触发，避免登录后刚连上又被掐掉。
        }
    }

    // 被原手机撤销共享 / 令牌失效：清掉本机登录态，回到登录页
    LaunchedEffect(mainState.sessionRevoked) {
        if (mainState.sessionRevoked) {
            authVm.logout()
            settingsVm.logout()
        }
    }

    val stage = when {
        !authState.bootstrapped -> AppStage.Boot
        // 1.5.0：包内不内置地址，没配置过服务器就先停在「填写地址」页
        !authState.serverReady -> AppStage.ServerSetup
        !authState.loggedIn -> AppStage.Login
        authState.pairId.isBlank() -> AppStage.Pair
        else -> AppStage.Main
    }

    Crossfade(
        targetState = stage,
        animationSpec = tween(Motion.DurationBase, easing = Motion.StandardEasing),
        label = "app-stage",
    ) { current ->
        when (current) {
            AppStage.Boot -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }

            AppStage.ServerSetup -> ServerSetupScreen(
                state = authState,
                onServerUrl = authVm::setServerUrl,
                onConnect = authVm::confirmServer,
            )

            AppStage.Login -> LoginScreen(
                state = authState,
                onAccount = authVm::setAccount,
                onPassword = authVm::setPassword,
                onName = authVm::setName,
                onServerUrl = authVm::setServerUrl,
                onTestServer = authVm::testServer,
                onToggleServerEditing = authVm::toggleServerEditing,
                onSubmit = authVm::submit,
                onToggleMode = authVm::toggleMode,
                onCancelPending = authVm::cancelPending,
                onVerifyAnswer = authVm::onVerifyAnswer,
                onSubmitVerify = authVm::submitVerify,
                onCancelVerify = authVm::cancelVerify,
                onSmsCode = authVm::setSmsCode,
                onSendSmsCode = authVm::sendSmsCode,
            )

            AppStage.Pair -> PairScreen(
                state = authState,
                onGenerate = authVm::createPairCode,
                onRedeem = authVm::redeemCode,
                onSaveConsent = authVm::saveConsent,
                onWatch = authVm::watchPair,
                onLogout = authVm::logout,
            )

            AppStage.Main -> MainScaffold(
                mainState = mainState,
                historyState = historyState,
                reportState = reportState,
                settings = settings,
                settingsState = settingsState,
                albumState = albumState,
                albumSupported = authState.albumSupported,
                runtimeHealthSupported = authState.runtimeHealthSupported == true,
                mainVm = mainVm,
                historyVm = historyVm,
                reportVm = reportVm,
                settingsVm = settingsVm,
                albumVm = albumVm,
                runtimeHealthVm = runtimeHealthVm,
                onLogout = {
                    authVm.logout()
                    settingsVm.logout()
                },
            )
        }
    }
}

@Composable
private fun MainScaffold(
    mainState: com.todaylink.app.vm.MainUiState,
    historyState: com.todaylink.app.vm.HistoryUiState,
    reportState: com.todaylink.app.vm.ReportUiState,
    settings: com.todaylink.app.core.AppSettings,
    settingsState: com.todaylink.app.vm.SettingsUiState,
    albumState: com.todaylink.app.vm.AlbumUiState,
    /** null = 还没探活（先显示）；false = 服务端明确不支持相册 */
    albumSupported: Boolean?,
    runtimeHealthSupported: Boolean,
    mainVm: MainViewModel,
    historyVm: HistoryViewModel,
    reportVm: ReportViewModel,
    settingsVm: SettingsViewModel,
    albumVm: AlbumViewModel,
    runtimeHealthVm: RuntimeHealthViewModel,
    onLogout: () -> Unit,
) {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route
    /*
     * 服务端没有相册（features.album=false）时把这一项摘掉：
     * 旧服务端上点进去只会拿到一堆 404，不如干脆不出现。
     * 顺序仍然按 tabs 走，所以左右滑入方向不会因为少一项而反过来。
     */
    val visibleTabs = remember(albumSupported) {
        if (albumSupported == false) tabs.filter { it.route != "album" } else tabs
    }
    val showTabs = visibleTabs.any { it.route == currentRoute }
    // 键盘弹出时把底栏藏起来：它会浮在键盘上方压住聊天输入框，
    // 而且此时 ChatScreen 已经把给栏子预留的高度退掉了，两边必须同一个判据
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    // 通知点进来：跳到指定 tab（当前在 App 内也能用）
    //
    // 冷启动时 MainScaffold 挂载晚于 NavRequests.request()，如果只在 pendingRoute 变化时触发，
    // 这次跳转会丢（华为/vivo 上表现为点通知停在首页）。把 currentRoute 也作为 key：
    // NavHost 一挂载（currentRoute 从 null 变成 home），就把还没消费的路由补跳一次。
    val pendingRoute by NavRequests.route.collectAsStateWithLifecycle()
    LaunchedEffect(pendingRoute, currentRoute) {
        val target = pendingRoute ?: return@LaunchedEffect
        if (currentRoute == null) return@LaunchedEffect
        if (tabs.any { it.route == target }) {
            if (target != currentRoute) {
                nav.navigate(target) {
                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            }
        }
        // 无论目标是不是 tab 路由都要消费一次：MainActivity 的 intent extra 可能是
        // map / timeline / device 这类面板路由，当前没有对应跳转实现，不消费会让
        // pendingRoute 永久卡在 StateFlow 里，之后所有导航请求都进不来。
        NavRequests.consume()
    }

    Box(Modifier.fillMaxSize()) {
        /*
         * 底栏是**浮层**，不再占用 Scaffold 的 bottomBar 槽位。
         *
         * 原因：bottomBar 会占位，列表永远滑不到它下面 —— 栏子底下只剩页面底色，
         * Haze 没有任何东西可模糊，玻璃就退化成一块白雾。
         * 现在内容一直铺到屏幕底部，各页面用 `GlassNavBarBottomSpace()` 留出可滚动余量，
         * 于是卡片会真的从玻璃底下经过（截图里能看到模糊的色块在动）。
         */
        val hazeState = remember { HazeState() }

        Box(Modifier.fillMaxSize().haze(hazeState)) {
            // 玻璃需要有东西可「透」才成立：纯色底上放玻璃栏，看起来就是一块淡灰方块。
            // 所以页面底色从纯 PageBg 换成「PageBg + 三团光斑」，画在 Scaffold 之下。
            GlassBackground()
            Scaffold(
                // 透明：让下面的光斑透上来。各个页面自己不画不透明背景。
                containerColor = Color.Transparent,
            ) { padding ->
                /*
                 * 1.1.0 的全局初始化：备忘录订阅、表情列表、今日使用时长。
                 * 放在这里而不是各个页面里，是因为首页卡片和聊天表情面板
                 * 都要用到同一份数据，进哪个页面都该是热的。
                 */
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    mainVm.observeMemos()
                    mainVm.loadStickers()
                    mainVm.refreshSelfUsage()
                    mainVm.pullMemos()
                }
                // 换账号：相册的内存/磁盘缓存都清掉，不能让新账号看到上一个配对的照片
                LaunchedEffect(settings.userId) { albumVm.ensureAccount(settings.userId) }
                NavHost(
                    navController = nav,
                    startDestination = "home",
                    modifier = Modifier.padding(padding).consumeWindowInsets(padding),
                    enterTransition = { enter() },
                    exitTransition = { exit() },
                    popEnterTransition = { popEnter() },
                    popExitTransition = { popExit() },
                ) {
            composable("home") {
                HomeScreen(
                    state = mainState,
                    historyState = historyState,
                    readOnly = mainState.readOnly,
                    myAvatar = mainState.myAvatar,
                    myName = mainState.myProfile?.name.orEmpty().ifBlank { settings.userName },
                    locationMode = settings.locationMode,
                    seekPrecision = settings.seekPrecision,
                    onToggleTracking = mainVm::setTracking,
                    onOpenPermissions = { nav.navigate("permissions") },
                    onOpenMap = { nav.navigate("map") },
                    onOpenProfile = { nav.navigate("profile") },
                    onSelectDate = historyVm::selectDate,
                    onRefreshHistory = historyVm::refresh,
                    onOpenTimeline = { nav.navigate("timeline") },
                    onOpenDevice = { nav.navigate("device") },
                    onOpenOperations = { nav.navigate("operations") },
                    onEnsureService = mainVm::ensureTrackingService,
                    onStartForegroundFix = mainVm::startForegroundFix,
                    onStopForegroundFix = mainVm::stopForegroundFix,
                    memos = mainState.memos,
                    onOpenMemo = { nav.navigate("memo") },
                    onBackfillSteps = mainVm::onBackfillStepsClick,
                )
            }
            composable("map") {
                // 无地图 Key 时 FeatureMapScreen 为空实现（入口也不会出现）
                FeatureMapScreen(
                    // 必须用 partnerLabel（备注 > 昵称 > 「对方」），不能直接用 partnerName。
                    // 首页小窗传的是 partnerLabel，全屏地图原来传 partnerName，
                    // 于是同一个人在两处渲染出的「首字头像」不一样（备注 alias → a，昵称 对方 → 受）。
                    partnerName = mainState.partnerLabel,
                    partnerLat = mainState.partnerPoint?.lat,
                    partnerLon = mainState.partnerPoint?.lon,
                    partnerAccuracy = mainState.partnerPoint?.accuracy ?: 0f,
                    ownLat = mainState.ownPoint?.lat,
                    ownLon = mainState.ownPoint?.lon,
                    ownAccuracy = mainState.ownPoint?.accuracy ?: 0f,
                    date = historyState.selectedDate,
                    onBack = { nav.popBackStack() },
                    ownAvatar = mainState.myAvatar,
                    ownInitial = mainState.myProfile?.name.orEmpty()
                        .ifBlank { settings.userName },
                    partnerAvatar = mainState.partnerAvatar,
                )
            }
            composable("timeline") {
                FeatureTimelineScreen(
                    state = historyState,
                    offline = mainState.partnerDisconnected,
                    lastSeenLabel = mainState.lastUpdateLabel,
                    onSelectDate = historyVm::selectDate,
                    onBack = { nav.popBackStack() },
                )
            }
            composable("device") {
                DeviceDetailScreen(
                    partnerName = mainState.partnerName,
                    device = mainState.device,
                    devices = mainState.partnerDevices,
                    loading = mainState.loading,
                    onBack = { nav.popBackStack() },
                    onRefresh = mainVm::refresh,
                )
            }
            composable("operations") {
                OperationDetailScreen(
                    partnerLabel = mainState.partnerLabel,
                    events = mainState.partnerEvents,
                    offline = mainState.partnerDisconnected,
                    onBack = { nav.popBackStack() },
                    // 屏幕时长/解锁次数用系统汇总，和报告页同一个数
                    screenOnMs = mainState.partnerUsage?.screenOnMs ?: 0L,
                    unlockCount = mainState.partnerUsage?.unlockCount ?: 0,
                )
            }
            composable("chat") {
                // 进聊天页：清零未读 + 收起通知 + 标记「聊天页开着」
                LaunchedEffect(Unit) {
                    mainVm.loadChat()
                    mainVm.markChatRead()
                    ChatPresence.enter()
                    ChatNotifier.clear(nav.context)
                }
                DisposableEffect(Unit) {
                    onDispose { ChatPresence.exit() }
                }
                ChatScreen(
                    partnerName = mainState.partnerLabel,
                    partnerRealName = mainState.partnerName,
                    partnerOnline = mainState.partnerState == PartnerState.Online ||
                        mainState.partnerState == PartnerState.Moving,
                    partnerStale = mainState.partnerState == PartnerState.Stale,
                    partnerActiveLabel = mainState.partnerActiveLabel,
                    myAvatar = mainState.myAvatar,
                    partnerAvatar = mainState.partnerAvatar,
                    partnerProfile = mainState.partnerProfile,
                    remark = mainState.partnerAlias,
                    onSaveRemark = mainVm::setPartnerAlias,
                    state = ChatUiState(
                        messages = mainState.chatMessages,
                        draft = mainState.chatDraft,
                        sending = mainState.chatSending,
                        quoting = mainState.chatQuoting,
                        attaching = mainState.chatAttaching,
                        transcripts = mainState.chatTranscripts,
                        transcribingId = mainState.chatTranscribingId,
                    ),
                    onDraftChange = mainVm::onChatDraft,
                    onSend = mainVm::sendChat,
                    partnerTyping = mainState.partnerTyping,
                    onOpenSync = { nav.navigate("chatSync") },
                    stickers = mainState.stickerFavs,
                    myUserId = settings.userId,
                    onSendVoice = mainVm::sendChatVoice,
                    onTranscribeMessage = mainVm::transcribeMessage,
                    onQuote = mainVm::quoteChat,
                    onCancelQuote = mainVm::clearChatQuote,
                    onRecall = mainVm::recallChat,
                    onImagePicked = mainVm::sendChatImage,
                    onSendSticker = mainVm::sendSticker,
                    onOpenStickerManage = { nav.navigate("stickers") },
                    onSaveSticker = mainVm::saveStickerFromMessage,
                    resolveMediaUrl = { path ->
                        if (path.isBlank() || path.startsWith("http")) {
                            path
                        } else {
                            settings.serverUrl.trimEnd('/') + path
                        }
                    },
                    albumPhotos = albumState.photos,
                    onSendAlbumRef = { ids ->
                        mainVm.sendAlbumRef(
                            photoIds = ids,
                            coverUrl = albumState.photos.firstOrNull { it.id == ids.firstOrNull() }?.url.orEmpty(),
                        )
                    },
                    onAddToAlbum = albumVm::importFromChat,
                )
            }
            composable("album") {
                // 首次进页面拉一次；页面内部的 ON_RESUME 只负责「从后台回来」那一次刷新
                LaunchedEffect(Unit) { albumVm.refresh() }
                AlbumScreen(
                    state = albumState,
                    resolveUrl = { path ->
                        if (path.isBlank() || path.startsWith("http")) {
                            path
                        } else {
                            settings.serverUrl.trimEnd('/') + path
                        }
                    },
                    myUserId = settings.userId,
                    onUpload = albumVm::upload,
                    onRetryFailed = albumVm::retryFailed,
                    onRefresh = albumVm::refresh,
                    onLoadMore = albumVm::loadMore,
                    onEnterSelection = albumVm::enterSelection,
                    onToggleSelection = albumVm::toggleSelection,
                    onToggleAll = albumVm::toggleSelectAll,
                    onExitSelection = albumVm::exitSelection,
                    onConsumeToast = albumVm::consumeToast,
                    onDeleteSelected = albumVm::requestDeleteSelected,
                    onSendRef = { photos ->
                        // 「引用到聊天」：把选中照片的 id 交给聊天发一条 album_ref
                        mainVm.sendAlbumRef(
                            photoIds = photos.map { it.id },
                            coverUrl = photos.firstOrNull()?.url.orEmpty(),
                        )
                    },
                    onOpenPhoto = albumVm::openPhoto,
                    onClosePhoto = albumVm::closePhoto,
                    onAddRecord = albumVm::addRecord,
                    onDeleteRecord = albumVm::deleteRecord,
                    onRespondDelete = albumVm::respondDelete,
                    onCancelDelete = albumVm::cancelDelete,
                )
            }
            composable("report") {
                ReportScreen(
                    state = reportState,
                    onShiftDate = reportVm::shiftDate,
                    onRefresh = reportVm::load,
                )
            }
            composable("profile") {
                ProfileScreen(
                    settings = settings,
                    state = mainState,
                    readOnly = mainState.readOnly,
                    onBack = { nav.popBackStack() },
                    onOpenEdit = { nav.navigate("profileEdit") },
                    onOpenSettings = { nav.navigate("settings") },
                    onSaveAvatar = mainVm::updateMyAvatar,
                    onSaveAlias = mainVm::setPartnerAlias,
                    onRefresh = mainVm::refresh,
                    onLogout = onLogout,
                )
            }
            composable("profileEdit") {
                ProfileEditScreen(
                    state = mainState,
                    onBack = { nav.popBackStack() },
                    onProfileSaved = mainVm::updateMyProfile,
                )
            }
            composable("settings") {
                SettingsScreen(
                    settings = settings,
                    state = settingsState,
                    runtimeHealthSupported = runtimeHealthSupported,
                    readOnly = mainState.readOnly,
                    devices = mainState.devices,
                    pendingDevices = mainState.pendingDevices,
                    myDeviceStatus = mainState.myDeviceStatus,
                    devicesLoaded = mainState.devicesLoaded,
                    devicesHint = mainState.devicesHint,
                    onLocationMode = settingsVm::setLocationMode,
                    onSeekPrecision = settingsVm::setSeekPrecision,
                    onRetention = settingsVm::setRetentionDays,
                    onChatRetention = settingsVm::setChatRetention,
                    onOpenPermissions = { nav.navigate("permissions") },
                    onOpenRuntimeHealth = { nav.navigate("runtimeHealth") },
                    onOpenProfile = { nav.navigate("profile") },
                    onClearData = settingsVm::clearLocalData,
                    onLogout = onLogout,
                    onRefreshServerVersion = settingsVm::refreshServerVersion,
                    onOpenUpdateNotes = { nav.navigate("updateNotes") },
                    onRefreshDevices = mainVm::loadDevices,
                    onApproveDevice = mainVm::approveDevice,
                    onRejectDevice = mainVm::rejectDevice,
                    onRevokeDevice = mainVm::revokeDevice,
                    onSwitchPrimary = mainVm::switchPrimary,
                    onLocationShare = mainVm::setLocationShare,
                    onCheckUpdate = settingsVm::checkUpdate,
                    onStartDownload = settingsVm::startDownload,
                    onInstallUpdate = settingsVm::installDownloaded,
                    onDismissUpdate = settingsVm::dismissUpdate,
                    onConsumeUpdatePrompt = settingsVm::consumeUpdatePrompt,
                )
            }
            composable("chatSync") {
                ChatSyncScreen(
                    autoSync = settings.chatAutoSync,
                    running = mainState.chatSyncRunning,
                    result = mainState.chatSyncResult,
                    onToggleAutoSync = settingsVm::setChatAutoSync,
                    onPushToServer = mainVm::syncChatToServer,
                    onPullFromServer = mainVm::syncChatFromServer,
                    onClearLocal = mainVm::clearLocalChat,
                    onBack = { nav.popBackStack() },
                )
            }
            composable("memo") {
                MemoScreen(
                    memos = mainState.memos,
                    onBack = { nav.popBackStack() },
                    onSave = { id, title, content, kind, planDate, done, pinned ->
                        mainVm.saveMemo(id, title, content, kind, planDate, done, pinned)
                    },
                    onToggle = mainVm::toggleMemoDone,
                    onDelete = mainVm::deleteMemo,
                    onPullFromServer = mainVm::pullMemos,
                )
            }
            composable("updateNotes") {
                UpdateNotesScreen(
                    currentVersion = com.todaylink.app.BuildConfig.VERSION_NAME,
                    onBack = { nav.popBackStack() },
                )
            }
            composable("stickers") {                StickerScreen(
                    stickers = mainState.stickerFavs,
                    onBack = { nav.popBackStack() },
                    onAdd = mainVm::addSticker,
                    onRemove = mainVm::removeSticker,
                    resolveMediaUrl = { path ->
                        if (path.isBlank() || path.startsWith("http")) {
                            path
                        } else {
                            settings.serverUrl.trimEnd('/') + path
                        }
                    },
                )
            }
            composable("permissions") {                PermissionGuideScreen(onBack = { nav.popBackStack() })
            }
            composable("runtimeHealth") {
                val runtimeHealthState by runtimeHealthVm.state.collectAsStateWithLifecycle()
                RuntimeHealthScreen(
                    state = runtimeHealthState,
                    onBack = { nav.popBackStack() },
                    onRefresh = runtimeHealthVm::refresh,
                    onPrevDay = runtimeHealthVm::previousDay,
                    onNextDay = runtimeHealthVm::nextDay,
                )
            }
        }
        }
        }

        /*
         * 底部栏浮在最上层。跟着页面一起进出（AnimatedVisibility 用 align 修饰），
         * 避免从首页点进地图时「啪」地消失、或者底下的内容突然多出一截。
         */
        AnimatedVisibility(
            visible = showTabs && !imeVisible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(
                animationSpec = tween(Motion.DurationBase, easing = Motion.EnterEasing),
            ) { it } + fadeIn(tween(Motion.DurationFast)),
            exit = slideOutVertically(
                animationSpec = tween(Motion.DurationFast, easing = Motion.ExitEasing),
            ) { it } + fadeOut(tween(Motion.DurationFast)),
        ) {
            GlassNavBar(
                tabs = visibleTabs,
                currentRoute = currentRoute,
                unread = mainState.chatUnread,
                // 相册角标只数「等我确认的删除请求」，自己的待确认不打扰自己
                badges = if (albumState.waitingForMe > 0) {
                    mapOf("album" to albumState.waitingForMe)
                } else {
                    emptyMap()
                },
                hazeState = hazeState,
                onSelect = { route ->
                    if (currentRoute != route) {
                        nav.navigate(route) {
                            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                },
            )
        }

        // 相册大图：Activity 内全屏 overlay（不套 Dialog，避免顶部露缝）
        val viewerId = albumState.viewerId
        if (viewerId != null && albumState.photos.isNotEmpty()) {
            AlbumViewerOverlay(
                photos = albumState.photos,
                viewerId = viewerId,
                resolveUrl = { path ->
                    if (path.isBlank() || path.startsWith("http")) {
                        path
                    } else {
                        settings.serverUrl.trimEnd('/') + path
                    }
                },
                myUserId = settings.userId,
                detail = albumState.detail,
                onDismiss = albumVm::closePhoto,
                onPageChange = { photo -> albumVm.openPhoto(photo.id) },
                onAddRecord = albumVm::addRecord,
                onDeleteRecord = albumVm::deleteRecord,
                onRespondDelete = albumVm::respondDelete,
                onCancelDelete = albumVm::cancelDelete,
            )
        }

        // 页面级消息浮层：对方掉线/恢复时从顶部滑下，任何 tab 都能看到
        LinkNoticeHost(
            notices = mainVm.notices,
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }

    // 有另一台手机申请共享账号：只有主设备能审批，也只应该有主设备看到这个窗
    val request = mainState.pendingDevices.firstOrNull()
    if (request != null && mainState.deviceRole == "owner") {
        DeviceApprovalDialog(
            request = request,
            onApprove = { mainVm.approveDevice(request.id) },
            onReject = { mainVm.rejectDevice(request.id) },
        )
    }

    // 旧版本冷启动的版本推送卡片；1.5.3.test1 可用 intent extra 预览
    StartupUpdatePrompt()
}
