package com.todaylink.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import org.json.JSONObject
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.StickerFavEntity
import com.todaylink.app.net.ChatMessageDto
import com.todaylink.app.net.preview
import com.todaylink.app.net.PartnerProfileDto
import com.todaylink.app.ui.glass.GlassNavBarBottomSpace
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.LineSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.ui.theme.bubbleShape
import com.todaylink.app.vm.ChatUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 聊天页：双方以个人身份对话。
 *
 * 1.1.0 在这页上加了四件事：语音转文字、图片、引用、撤回。
 * 它们都收在「输入区」和「长按气泡」两个入口里 —— 页面纵向空间是给消息的，
 * 不再往顶部塞新按钮。
 *
 * - 引用：长按任意气泡 → 引用，输入框上方出现一条可取消的引用条；
 * - 撤回：自己发的、60 秒内，右上角小字或长按菜单；
 * - 图片：点「+」选相册或拍照，压缩后上传，消息体里只存地址；
 * - 语音：点话筒切成「按住说话」，识别结果填进输入框而不是直接发 ——
 *   识别错了还能改，这比省一次点击重要。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    partnerName: String,
    partnerRealName: String = "",
    /** 对方主设备软件是否在线：在线判定的唯一依据，不看共享设备 */
    partnerOnline: Boolean = false,
    /** 主设备 5 分钟没动静：网络不稳，还没到断开 */
    partnerStale: Boolean = false,
    /** 「刚刚活跃 / 12 分钟前活跃」 */
    partnerActiveLabel: String = "",
    myAvatar: String = "",
    partnerAvatar: String = "",
    partnerProfile: PartnerProfileDto? = null,
    remark: String = "",
    onSaveRemark: (String) -> Unit = {},
    state: ChatUiState,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    partnerTyping: Boolean = false,
    onOpenSync: () -> Unit = {},
    /* ── 1.1.0 ── */
    stickers: List<StickerFavEntity> = emptyList(),
    myUserId: String = "",
    /** 按住说话松手（未上滑）：把这段录音发成语音消息 */
    onSendVoice: (String, Long) -> Unit = { _, _ -> },
    /** 长按语音消息 → 转文字 */
    onTranscribeMessage: (ChatMessageDto) -> Unit = {},
    onQuote: (ChatMessageDto) -> Unit = {},
    onCancelQuote: () -> Unit = {},
    onRecall: (ChatMessageDto) -> Unit = {},
    onImagePicked: (Uri, Boolean) -> Unit = { _, _ -> },
    onSendSticker: (String) -> Unit = {},
    onOpenStickerManage: () -> Unit = {},
    /** 聊天里的表情 → 软件表情包（不是系统相册） */
    onSaveSticker: (String) -> Unit = {},
    /** 服务端返回的是 /uploads/xxx 相对地址，这里拼成完整 URL */
    resolveMediaUrl: (String) -> String = { it },
    /* ── 相册库（设计规范第 5 条：@ 唤起、相册库引用） ── */
    /** 相册列表：@ 选择器和引用预览都用它 */
    albumPhotos: List<com.todaylink.app.net.AlbumPhotoDto> = emptyList(),
    /** 确认多选后发一条「相册库引用」消息 */
    onSendAlbumRef: (List<String>) -> Unit = {},
    /** 长按聊天图片 →「加入相册」（传站内相对地址） */
    onAddToAlbum: (String) -> Unit = {},
) {
    val listState = rememberLazyListState()
    var showPartnerInfo by remember { mutableStateOf(false) }
    val context = LocalContext.current

    /*
     * 消息按日期分组：日期变化时插一条分隔条。
     * 分组在渲染层做，不动数据模型 —— 消息本身还是扁平的列表（同步、分页、
     * 未读计数都按扁平走），只有画的时候才「插一条头」。
     */
    val rows = remember(state.messages) {
        buildChatRows(state.messages, System.currentTimeMillis())
    }

    // 最新消息贴底。
    // 旧写法只按 size 触发：消息「替换/更新」时 size 不变就不滚；而且首次进页面用动画滚动，
    // 布局还没稳定，最后一条会停在输入框/键盘后面。这里改成：
    // 1) key 用最后一条的 id，新增和替换都能触发；
    // 2) 首次进页面直接 scrollToItem（瞬时到底），之后新消息才用动画。
    var didInitialScroll by remember { mutableStateOf(false) }
    val lastMessageId = state.messages.lastOrNull()?.id ?: ""
    LaunchedEffect(lastMessageId) {
        if (state.messages.isEmpty()) {
            didInitialScroll = false
            return@LaunchedEffect
        }
        val lastIndex = rows.lastIndex
        if (!didInitialScroll) {
            didInitialScroll = true
            listState.scrollToItem(lastIndex)
        } else {
            listState.animateScrollToItem(lastIndex)
        }
    }

    /**
     * 键盘弹出时把最新一条拉回可视区。
     *
     * 本工程的 Activity 是 android:windowSoftInputMode="adjustResize"，
     * 键盘弹出时系统直接把窗口高度改小，WindowInsets.ime 恒为 0，
     * 而 LazyColumn 在视口变矮时会把「第一个可见项」钉在原地，
     * 底部内容于是被推出可视区。所以这里只看列表自己的高度，高度变矮就拉到底。
     */
    val scope = rememberCoroutineScope()
    var listHeight by remember { mutableStateOf(0) }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    // 顶部汉堡菜单 / 聊天搜索 / 引用定位闪烁 / 自定义聊天背景
    var headerMenu by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var highlightId by remember { mutableStateOf("") }
    // 引用/查看器定位期间，禁止“高度变矮就滚到底”的兜底抢走位置
    var suppressAutoScrollUntil by remember { mutableLongStateOf(0L) }
    var flashOn by remember { mutableStateOf(false) }
    var flashTick by remember { mutableStateOf(0) }
    var chatBg by remember { mutableStateOf<Bitmap?>(null) }
    val chatUiPrefs = remember { context.getSharedPreferences("chat_ui", Context.MODE_PRIVATE) }

    LaunchedEffect(Unit) {
        val path = chatUiPrefs.getString("bg_path", "").orEmpty()
        if (path.isNotBlank()) {
            chatBg = withContext(Dispatchers.IO) { decodeChatBackground(File(path)) }
        }
    }

    // 输入区面板：'' 收起 / 'emoji' 表情 / 'more' 更多
    var panel by remember { mutableStateOf("") }
    // 全屏图片/表情：支持左右翻看，保存到相册、定位回聊天
    var previewItems by remember { mutableStateOf<List<ChatMessageDto>>(emptyList()) }
    var previewIndex by remember { mutableStateOf(0) }

    /** 引用/搜索结果跳转：滚到原消息，浅灰闪 3 次 */
    fun jumpToMessage(id: String) {
        if (id.isBlank()) return
        val index = rows.indexOfFirst { it is ChatRow.Msg && it.message.id == id }
        if (index < 0) return
        suppressAutoScrollUntil = System.currentTimeMillis() + 5_000L
        panel = ""
        focusManager.clearFocus()
        keyboardController?.hide()
        scope.launch { listState.animateScrollToItem(index) }
        highlightId = id
        flashTick += 1
    }

    /** 打开图片/表情全屏；图片可以在所有历史图片之间左右滑 */
    fun openMediaPreview(message: ChatMessageDto) {
        val list = if (message.kind == "image") {
            state.messages.filter { it.kind == "image" && it.recalledAt <= 0L }
        } else {
            listOf(message)
        }
        val index = list.indexOfFirst { it.id == message.id }.coerceAtLeast(0)
        previewItems = list
        previewIndex = index
    }

    /**
     * 把表情包 / 图片存进系统相册。
     * Android 10+ 走 MediaStore 不需要存储权限；本地收藏的表情和远端图片
     * 都能由 RemoteImageStore.load 统一取到位图。
     */
    fun saveMessageMedia(url: String) {
        if (url.isBlank()) return
        scope.launch {
            val bitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.todaylink.app.core.RemoteImageStore.load(url)
            }
            if (bitmap == null) {
                Toast.makeText(context, "这张图还没下载好", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val saved = runCatching {
                val values = android.content.ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "TodayLink_${System.currentTimeMillis()}.png")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        put(
                            MediaStore.Images.Media.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_PICTURES + "/TodayLink",
                        )
                    }
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
                ) ?: error("相册写入失败")
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                } ?: error("打不开输出流")
            }
            Toast.makeText(
                context,
                if (saved.isSuccess) "已保存到相册" else "保存失败：${saved.exceptionOrNull()?.message}",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    LaunchedEffect(highlightId, flashTick) {
        if (highlightId.isBlank()) return@LaunchedEffect
        // 引用/搜索定位：闪 2 次，每次亮 1.2s，暗 0.3s
        repeat(2) {
            flashOn = true
            delay(1200)
            flashOn = false
            delay(300)
        }
        highlightId = ""
    }

    fun clearChatBackground() {
        chatUiPrefs.edit().remove("bg_path").apply()
        chatBg = null
        File(context.filesDir, "chat_bg.dat").delete()
    }

    /*
     * 键盘打开时，用户拖动消息列表就收起键盘。
     * 用 nestedScroll 而不是 pointerInput 拖动手势：不抢 LazyColumn 的滚动。
     */
    val hideKeyboardOnScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.Drag && available.y != 0f) {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                }
                return Offset.Zero
            }
        }
    }

    // nestedScroll 在部分 Compose 版本只对子滚动生效；列表自己滚时用状态兜底
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }
    // 语音模式：输入框换成「按住说话」
    var voiceMode by remember { mutableStateOf(false) }
    // 长按气泡弹出的操作菜单
    var menuTarget by remember { mutableStateOf<ChatMessageDto?>(null) }
    // 按键说话的状态（浮层靠它渲染）
    var voicePhase by remember { mutableStateOf(VoicePhase.Idle) }
    var voiceElapsed by remember { mutableLongStateOf(0L) }
    // 选好但还没确认发送的图片：先预览，点「发送」才真正上传
    var pendingImage by remember { mutableStateOf<Uri?>(null) }
    // @ 唤起相册库（设计规范第 5 条）：选择器 + 已选照片的引用预览
    var albumPickerOpen by remember { mutableStateOf(false) }
    var albumRefPreview by remember { mutableStateOf<ChatMessageDto?>(null) }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) pendingImage = uri
    }

    var cameraTarget by remember { mutableStateOf<Uri?>(null) }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) cameraTarget?.let { pendingImage = it }
    }

    val pickChatBg = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val file = withContext(Dispatchers.IO) { saveChatBackground(context, uri) }
                if (file != null) {
                    chatUiPrefs.edit().putString("bg_path", file.absolutePath).apply()
                    chatBg = withContext(Dispatchers.IO) { decodeChatBackground(file) }
                    Toast.makeText(context, "聊天背景已更新", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "这张图读不出来", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * 真正拉起相机。
     *
     * 1.1.0 修：Manifest 里声明了 CAMERA，系统就要求本 App 自己先拿到这个权限，
     * 否则连「调用系统相机」这一步都会被 SecurityException 挡掉。原代码把异常
     * 用 runCatching 吞了，用户点「拍照」只会看到什么都没发生。
     */
    fun doLaunchCamera() {
        val dir = File(context.cacheDir, "camera")
        if (!dir.exists() && !dir.mkdirs()) {
            Toast.makeText(context, "相机临时目录建不出来", Toast.LENGTH_SHORT).show()
            return
        }
        val file = File(dir, "chat_${System.currentTimeMillis()}.jpg")
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrElse { e ->
            Toast.makeText(context, "相机文件授权失败：${e.message}", Toast.LENGTH_SHORT).show()
            return
        }

        // 部分厂商相机不认 FileProvider 契约自动发的授权，这里显式再授一次读写
        runCatching {
            val probe = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            val targets = context.packageManager.queryIntentActivities(
                probe, PackageManager.MATCH_DEFAULT_ONLY,
            )
            for (t in targets) {
                context.grantUriPermission(
                    t.activityInfo.packageName, uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }

        cameraTarget = uri
        runCatching { takePicture.launch(uri) }.onFailure { e ->
            Toast.makeText(context, "打不开相机：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            doLaunchCamera()
        } else {
            Toast.makeText(context, "需要相机权限才能拍照", Toast.LENGTH_SHORT).show()
        }
    }

    fun launchCamera() {
        val has = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (has) {
            doLaunchCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .imePadding()
            // 底栏是浮层不占位：键盘收起时给它让出高度，否则输入框被玻璃压住
            .padding(bottom = if (imeVisible) 0.dp else GlassNavBarBottomSpace()),
    ) {
        // 顶部联系人条：原来的「聊天」大标题对用户没有信息量（他已经在聊天页了），
        // 换成头像 + 名字 + 状态，把纵向空间让给消息列表。
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChatAvatar(
                avatarBase64 = partnerAvatar,
                fallbackText = partnerRealName.ifBlank { partnerName },
                mine = false,
                onClick = { showPartnerInfo = true },
                size = 40.dp,
                ring = true,
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        partnerName.ifBlank { "对方" },
                        style = TlType.chatName,
                        color = Ink,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Icon(
                        TlIcons.Chevron,
                        contentDescription = null,
                        tint = InkFaint,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Spacer(Modifier.height(3.dp))
                // 第二行只有一个位置，优先级：正在输入 > 状态文案 > 占位
                if (partnerTyping) {
                    TypingLine()
                } else {
                    val statusText = when {
                        partnerOnline -> "在线 · " + partnerActiveLabel.ifBlank { "刚刚活跃" }
                        partnerStale -> "网络不稳 · " + partnerActiveLabel.ifBlank { "刚刚活跃" }
                        partnerActiveLabel.isNotBlank() -> "可能没网或关机 · $partnerActiveLabel"
                        else -> "可能没网或关机"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(PillShape)
                                .background(if (partnerOnline) BrandGreen else InkFaint),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            statusText,
                            style = TlType.secDesc,
                            color = InkSoft,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            // 右上角汉堡菜单：同步 / 查询聊天内容 / 自定义背景
            Box {
                ChatHeaderMenuButton(onClick = { headerMenu = true })
                DropdownMenu(
                    expanded = headerMenu,
                    onDismissRequest = { headerMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("同步聊天", style = TlType.body, color = Ink) },
                        onClick = { headerMenu = false; onOpenSync() },
                    )
                    DropdownMenuItem(
                        text = { Text("查询聊天内容", style = TlType.body, color = Ink) },
                        onClick = { headerMenu = false; searchOpen = true },
                    )
                    DropdownMenuItem(
                        text = { Text("自定义聊天背景", style = TlType.body, color = Ink) },
                        onClick = { headerMenu = false; pickChatBg.launch("image/*") },
                    )
                    if (chatBg != null) {
                        DropdownMenuItem(
                            text = { Text("恢复默认背景", style = TlType.body, color = InkSoft) },
                            onClick = { headerMenu = false; clearChatBackground() },
                        )
                    }
                }
            }
        }

        if (state.messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                EmptyState(
                    title = "还没有消息",
                    hint = "说点什么吧",
                    icon = TlIcons.Chat,
                )
            }
        } else {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(hideKeyboardOnScroll),
            ) {
                chatBg?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                    Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.55f)))
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(onTap = {
                                focusManager.clearFocus()
                                panel = ""
                            })
                        }
                        // 高度变矮 = 键盘弹出或输入框换行吃掉了空间，立刻把最后一条拉回可视区。
                        // 从全屏查看器“定位”回来时高度也会变矮，这时不能抢跳转，否则会被拉回底部。
                        .onSizeChanged { size ->
                            val previous = listHeight
                            listHeight = size.height
                            if (previous > 0 && size.height < previous &&
                                state.messages.isNotEmpty() && highlightId.isBlank() &&
                                System.currentTimeMillis() > suppressAutoScrollUntil
                            ) {
                                scope.launch {
                                    withFrameNanos { }
                                    listState.scrollToItem(rows.lastIndex)
                                }
                            }
                        },
                // 底部多留一点：最后一条气泡不会被输入栏压住
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = 14.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(
                    rows,
                    key = { row ->
                        when (row) {
                            is ChatRow.Day -> "day_${row.key}"
                            is ChatRow.Msg -> row.message.id.ifEmpty {
                                row.message.ts.toString() + row.message.body.hashCode()
                            }
                        }
                    },
                ) { row ->
                    when (row) {
                        is ChatRow.Day -> ChatDayDivider(row.label)
                        is ChatRow.Msg -> {
                            val msg = row.message
                            val highlighted = highlightId == msg.id && flashOn
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (highlighted) Color(0x247C8AA0) else Color.Transparent,
                                        RoundedCornerShape(16.dp),
                                    )
                                    .padding(vertical = 2.dp),
                            ) {
                                // 自动报备（到达/离开）不是「谁说了话」，不画头像和气泡，
                                // 画成居中的一条小提示，读起来像系统事件而不是一句台词
                                when {
                                    msg.recalledAt > 0L -> RecalledRow(mine = msg.mine)
                                    msg.kind == "stay" -> StayReportRow(text = msg.body)
                                    // 相册库引用：封面 + 「相册库引用 · N 张」，点开半屏预览
                                    msg.kind == "album_ref" -> AlbumRefBubble(
                                        message = msg,
                                        resolveMediaUrl = resolveMediaUrl,
                                        onOpen = { albumRefPreview = msg },
                                    )
                                    else -> MessageBubble(
                                        message = msg,
                                        myAvatar = myAvatar,
                                        partnerAvatar = partnerAvatar,
                                        partnerFallback = partnerRealName.ifBlank { partnerName },
                                        myUserId = myUserId,
                                        partnerName = partnerRealName.ifBlank { partnerName },
                                        resolveMediaUrl = resolveMediaUrl,
                                        onPartnerAvatarClick = { showPartnerInfo = true },
                                        onLongPress = { menuTarget = msg },
                                        onPreviewImage = { msg -> openMediaPreview(msg) },
                                        onQuoteClick = { id -> jumpToMessage(id) },
                                        transcript = state.transcripts[msg.id],
                                        transcribing = state.transcribingId == msg.id,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            }
        }

        state.error?.let {
            Text(
                it,
                style = TlType.statLabel,
                color = BrandRed,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        // ── 引用条：只在引用状态下出现，占一行，可取消 ──
        state.quoting?.let { quoted ->
            QuoteBar(
                name = if (quoted.from == myUserId) "你" else partnerName.ifBlank { "对方" },
                preview = quotePreview(quoted),
                onClose = onCancelQuote,
            )
        }

        // ── 输入区（规范 .tl-chat-input：玻璃胶囊 + 44dp 渐变圆钮）──
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            // 语音 / 键盘切换
            ChatIconButton(
                icon = if (voiceMode) TlIcons.Edit else TlIcons.Mic,
                active = voiceMode,
                onClick = {
                    voiceMode = !voiceMode
                    panel = ""
                    focusManager.clearFocus()
                },
            )
            Spacer(Modifier.width(6.dp))

            if (voiceMode) {
                HoldToTalk(
                    modifier = Modifier.weight(1f),
                    onPhaseChange = { phase, ms ->
                        voicePhase = phase
                        voiceElapsed = ms
                    },
                    onSendVoice = onSendVoice,
                )
            } else {
                Box(Modifier.weight(1f)) {
                    TlField(
                        value = state.draft,
                        onValueChange = { next ->
                            /*
                             * 输入框最后一个字符是 @ → 直接唤起相册库，并把 @ 吃掉。
                             * 只在「刚打出来的那一个 @」上触发（长度变化 1），
                             * 粘贴一段带 @ 的文字不会误弹窗。
                             */
                            val typedAt = next.length == state.draft.length + 1 &&
                                next.endsWith("@") && !next.endsWith("@@")
                            onDraftChange(if (typedAt) next.dropLast(1) else next)
                            if (typedAt) {
                                albumPickerOpen = true
                                focusManager.clearFocus()
                            }
                        },
                        placeholder = if (state.quoting != null) "回复这条…" else "发消息…",
                        height = 44.dp,
                        singleLine = false,
                    )
                }
            }

            Spacer(Modifier.width(6.dp))
            ChatIconButton(
                icon = TlIcons.Emoji,
                active = panel == "emoji",
                onClick = {
                    panel = if (panel == "emoji") "" else "emoji"
                    focusManager.clearFocus()
                },
            )
            Spacer(Modifier.width(4.dp))
            ChatIconButton(
                icon = TlIcons.Plus,
                active = panel == "more",
                onClick = {
                    panel = if (panel == "more") "" else "more"
                    focusManager.clearFocus()
                },
            )
            Spacer(Modifier.width(8.dp))

            val canSend = state.draft.isNotBlank() && !state.sending
            Box(
                Modifier
                    .size(44.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(
                        if (canSend) {
                            Brush.linearGradient(listOf(BrandBlue, BrandSky))
                        } else {
                            Brush.linearGradient(listOf(Color(0xFFCBD5E1), Color(0xFFE2E8F0)))
                        },
                    )
                    .tapable { if (canSend) { panel = ""; onSend() } },
                contentAlignment = Alignment.Center,
            ) {
                if (state.sending || state.attaching) {
                    CircularProgressIndicator(
                        Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                } else {
                    Icon(
                        TlIcons.Send,
                        contentDescription = "发送",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        // ── 面板：表情 / 更多 ──
        if (panel.isNotEmpty()) {
            PanelSurface {
                if (panel == "emoji") {
                    if (stickers.isEmpty()) {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 26.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("还没有自定义表情", style = TlType.secDesc, color = InkSoft)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "去添加",
                                style = TlType.secDesc,
                                color = BrandBlue,
                                modifier = Modifier
                                    .clip(PillShape)
                                    .tapable(onOpenStickerManage)
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                            )
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(5),
                            modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 8.dp),
                        ) {
                            items(stickers, key = { it.id }) { sticker ->
                                val src = sticker.localPath.ifBlank { resolveMediaUrl(sticker.url) }
                                RemoteImage(
                                    url = src,
                                    modifier = Modifier
                                        .aspectRatio(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .tapable { onSendSticker(sticker.url) },
                                    contentScale = ContentScale.Fit,
                                )
                            }
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "+ 添加表情",
                                style = TlType.secDesc,
                                color = BrandBlue,
                                modifier = Modifier
                                    .clip(PillShape)
                                    .tapable(onOpenStickerManage)
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                            )
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        PanelAction(TlIcons.Image, "相册") {
                            panel = ""
                            runCatching { pickImage.launch("image/*") }
                        }
                        PanelAction(TlIcons.Camera, "拍照") {
                            panel = ""
                            launchCamera()
                        }
                    }
                }
            }
        }
    }

    /*
     * 录音浮层。
     *
     * 用 focusable=false 的 Popup 而不是 Dialog：Dialog 会开一个新窗口，
     * 手指还按在「按住说话」上的那串指针事件会被它截走，松手就收不到，
     * 结果是「一直显示正在录音」。
     */
    if (voicePhase != VoicePhase.Idle) {
        Popup(
            alignment = Alignment.Center,
            properties = PopupProperties(focusable = false),
        ) {
            VoiceOverlay(voicePhase, voiceElapsed)
        }
    }

    if (previewItems.isNotEmpty()) {
        FullScreenImage(
            items = previewItems,
            initialIndex = previewIndex,
            resolveUrl = resolveMediaUrl,
            onDismiss = { previewItems = emptyList() },
            onSave = { msg ->
                val url = resolveMediaUrl(msg.body)
                if (msg.kind == "sticker") onSaveSticker(url) else saveMessageMedia(url)
            },
            onLocate = { id ->
                previewItems = emptyList()
                jumpToMessage(id)
            },
        )
    }

    pendingImage?.let { uri ->
        ImageSendConfirmDialog(
            uri = uri,
            onDismiss = { pendingImage = null },
            onSend = { original ->
                pendingImage = null
                onImagePicked(uri, original)
            },
        )
    }

    if (searchOpen) {
        ChatSearchDialog(
            messages = state.messages,
            myUserId = myUserId,
            partnerName = partnerName,
            onDismiss = { searchOpen = false },
            onPick = { id ->
                searchOpen = false
                jumpToMessage(id)
            },
        )
    }

    if (showPartnerInfo) {
        PartnerInfoSheet(
            profile = partnerProfile,
            realName = partnerRealName.ifBlank { partnerName },
            remark = remark,
            onDismiss = { showPartnerInfo = false },
            onSaveRemark = onSaveRemark,
        )
    }


    // 长按菜单：悬浮在消息上方的深色操作卡，点卡片外任意处收起
    menuTarget?.let { target ->
        Dialog(
            onDismissRequest = { menuTarget = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { menuTarget = null },
                contentAlignment = Alignment.Center,
            ) {
                MessageActions(
                    message = target,
                    canRecall = target.mine && target.recalledAt <= 0L &&
                        (target.ts <= 0L || System.currentTimeMillis() - target.ts <= 120_000L),
                    canTranscribe = target.kind == "voice" &&
                        !state.transcripts.containsKey(target.id) &&
                        state.transcribingId != target.id,
                    transcribing = state.transcribingId == target.id,
                    onTranscribe = {
                        onTranscribeMessage(target)
                        menuTarget = null
                    },
                    onQuote = {
                        onQuote(target)
                        menuTarget = null
                        panel = ""
                    },
                    onCopy = {
                        if (target.kind.isEmpty() || target.kind == "text") {
                            copyToClipboard(context, target.body)
                        }
                        menuTarget = null
                    },
                    onRecall = {
                        onRecall(target)
                        menuTarget = null
                    },
                    onSaveMedia = {
                        saveMessageMedia(resolveMediaUrl(target.body))
                        menuTarget = null
                    },
                    onSaveSticker = {
                        onSaveSticker(resolveMediaUrl(target.body))
                        menuTarget = null
                    },
                    onAddToAlbum = {
                        onAddToAlbum(target.body)
                        menuTarget = null
                    },
                )
            }
        }
    }

    // @ 唤起的相册多选：确认后发一条「相册库引用」
    if (albumPickerOpen) {
        AlbumChatPicker(
            photos = albumPhotos,
            resolveMediaUrl = resolveMediaUrl,
            onDismiss = { albumPickerOpen = false },
            onConfirm = { ids ->
                albumPickerOpen = false
                if (ids.isNotEmpty()) onSendAlbumRef(ids)
            },
        )
    }

    // 点引用气泡：半屏预览相册内容（背景虚化）
    albumRefPreview?.let { msg ->
        AlbumRefPreview(
            message = msg,
            photos = albumPhotos,
            resolveMediaUrl = resolveMediaUrl,
            onDismiss = { albumRefPreview = null },
        )
    }


}

/** 一条「已撤回」的占位：居中、浅色，仍然占着位置 —— 直接删掉会让对方以为消息丢了 */
@Composable
private fun RecalledRow(mine: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            if (mine) "你撤回了一条消息" else "对方撤回了一条消息",
            style = TlType.statLabel,
            color = InkFaint,
            modifier = Modifier
                .clip(PillShape)
                .background(Color(0x0F202A37))
                .padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

/** 输入框上方的引用条：左边一道蓝线 + 谁说的 + 摘要 + 关闭 */
@Composable
private fun QuoteBar(name: String, preview: String, onClose: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x0F202A37))
            .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(30.dp)
                .clip(PillShape)
                .background(BrandBlue),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = TlType.statLabel, color = BrandBlue, maxLines = 1)
            Text(
                preview,
                style = TlType.secDesc,
                color = InkSoft,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        Icon(
            TlIcons.X,
            contentDescription = "取消引用",
            tint = InkFaint,
            modifier = Modifier
                .size(26.dp)
                .clip(PillShape)
                .tapable(onClose)
                .padding(6.dp),
        )
    }
}

/** 一条消息的摘要：和通知栏同一个口径，语音写成「语音6s」 */
private fun quotePreview(message: ChatMessageDto): String =
    message.preview().replace("\n", " ").take(60)

/** 输入区的小圆钮：未激活玻璃白，激活蓝底白字 */
@Composable
private fun ChatIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    active: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(36.dp)
            .clip(PillShape)
            .then(
                if (active) {
                    Modifier.background(BrandBlue.copy(alpha = 0.12f))
                } else {
                    Modifier
                },
            )
            .tapable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (active) BrandBlue else InkSoft,
            modifier = Modifier.size(19.dp),
        )
    }
}

@Composable
private fun PanelSurface(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 10.dp)
            .clip(RoundedCornerShape(20.dp))
            .glassSurface(
                shape = RoundedCornerShape(20.dp),
                shadowElevation = 6.dp,
                fillTop = 0.9f,
                fillBottom = 0.7f,
            )
            .padding(12.dp),
    ) {
        content()
    }
}

@Composable
private fun PanelAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .tapable(onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Box(
            Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0x12202A37)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = BrandBlue, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.height(6.dp))
        Text(label, style = TlType.statLabel, color = InkSoft)
    }
}

/** 长按菜单：引用 / 复制 / 撤回（撤回只在 60 秒内出现） */
@Composable
private fun MessageActions(
    message: ChatMessageDto,
    canRecall: Boolean,
    canTranscribe: Boolean,
    transcribing: Boolean,
    onTranscribe: () -> Unit,
    onQuote: () -> Unit,
    onCopy: () -> Unit,
    onRecall: () -> Unit,
    onSaveMedia: () -> Unit,
    onSaveSticker: () -> Unit,
    onAddToAlbum: () -> Unit = {},
) {
    val surface = Color(0xF22B2F36)
    val actions = mutableListOf<Triple<androidx.compose.ui.graphics.vector.ImageVector, String, () -> Unit>>()
    actions += Triple(TlIcons.QuoteMark, "引用", onQuote)
    if (message.kind.isEmpty() || message.kind == "text") {
        actions += Triple(TlIcons.Edit, "复制", onCopy)
    }
    // 语音转文字放在这里，而不是录音的时候选手势：
    // 发出去之后才看得清「这条要不要转」，录的时候分心选方向只会让人重录。
    if (canTranscribe) {
        actions += Triple(TlIcons.Info, if (transcribing) "转文字中" else "转文字", onTranscribe)
    }
    if (message.kind == "sticker" || message.kind == "image") {
        val isSticker = message.kind == "sticker"
        actions += Triple(
            if (isSticker) TlIcons.Emoji else TlIcons.Image,
            if (isSticker) "保存表情包" else "保存",
            if (isSticker) onSaveSticker else onSaveMedia,
        )
        // 聊天里的图片可以直接进共享相册（服务端复制一份，原消息不受影响）
        if (!isSticker) {
            actions += Triple(TlIcons.Album, "加入相册", onAddToAlbum)
        }
    }
    if (canRecall) {
        actions += Triple(TlIcons.Trash, "撤回", onRecall)
    }

    /*
     * 卡片宽度跟着实际按钮数走：撤回超时后只剩「引用 / 转文字」，
     * 固定撑满整行会在右侧留一大片空，看起来像缺了按钮。
     * 外层 Column 仍然 fillMaxWidth，负责把卡片和小尖角一起居中。
     */
    val columns = actions.size.coerceIn(1, 4)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier
                .width((70 * columns + 16).dp)
                .clip(RoundedCornerShape(18.dp))
                .background(surface)
                .padding(vertical = 14.dp, horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            actions.chunked(4).forEach { row ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    row.forEach { (icon, label, action) ->
                        ActionCell(icon, label, label == "撤回", action)
                    }
                }
            }
        }
        // 卡片下方的小尖角，指向被长按的那条消息
        Box(
            Modifier
                .offset(y = (-7).dp)
                .size(14.dp)
                .rotate(45f)
                .background(surface),
        )
    }
}

@Composable
private fun ActionCell(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    danger: Boolean,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .width(70.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (danger) Color(0xFFFF9A9A) else Color.White,
            modifier = Modifier.size(23.dp),
        )
        Spacer(Modifier.height(7.dp))
        Text(
            label,
            style = TlType.statUnit.copy(fontSize = 12.sp),
            color = if (danger) Color(0xFFFF9A9A) else Color(0xF2FFFFFF),
            maxLines = 1,
        )
    }
}

private fun copyToClipboard(context: Context, text: String) {
    runCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("chat", text))
    }
}

/**
 * 「正在输入」：三个点依次呼吸。
 * 用无限动画而不是静态文字，是因为静态的「正在输入…」看起来像一条系统提示，
 * 动起来才像「对面有人在敲字」。
 */
@Composable
private fun TypingLine() {
    val transition = rememberInfiniteTransition(label = "typing")
    Row(verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { index ->
            val alpha by transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 520, delayMillis = index * 160),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "typingDot$index",
            )
            Box(
                Modifier
                    .size(5.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(BrandBlue.copy(alpha = alpha)),
            )
            if (index < 2) Spacer(Modifier.width(4.dp))
        }
        Spacer(Modifier.width(6.dp))
        Text(
            "正在输入",
            style = TlType.secDesc,
            color = BrandBlue,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    message: ChatMessageDto,
    myAvatar: String,
    partnerAvatar: String,
    partnerFallback: String,
    myUserId: String,
    partnerName: String,
    resolveMediaUrl: (String) -> String,
    onPartnerAvatarClick: () -> Unit,
    onLongPress: () -> Unit,
    onPreviewImage: (ChatMessageDto) -> Unit = {},
    /** 点引用块 → 跳到原消息并闪烁 */
    onQuoteClick: (String) -> Unit = {},
    /** 这条语音已经转出来的文字（null = 还没转过） */
    transcript: String? = null,
    /** 正在转这一条 */
    transcribing: Boolean = false,
) {
    val mine = message.mine
    val isImage = message.kind == "image"
    val isSticker = message.kind == "sticker"
    val isVoice = message.kind == "voice"
    val plain = !isImage && !isSticker && !isVoice

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
    ) {
        if (!mine) {
            ChatAvatar(
                avatarBase64 = partnerAvatar,
                fallbackText = partnerFallback,
                mine = false,
                onClick = onPartnerAvatarClick,
                size = 30.dp,
            )
            Spacer(Modifier.width(8.dp))
        }
        Column(
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
            modifier = Modifier.fillMaxWidth(if (isSticker) 0.5f else 0.78f),
        ) {
            Box(
                Modifier
                    .then(
                        if (plain) {
                            Modifier
                                .clip(bubbleShape(mine))
                                .then(
                                    if (mine) {
                                        Modifier.background(
                                            Brush.linearGradient(
                                                listOf(
                                                    BrandBlue.copy(alpha = 0.92f),
                                                    BrandSky.copy(alpha = 0.82f),
                                                ),
                                                start = androidx.compose.ui.geometry.Offset.Zero,
                                                end = androidx.compose.ui.geometry.Offset(420f, 220f),
                                            ),
                                        )
                                    } else {
                                        Modifier.glassSurface(
                                            shape = bubbleShape(false),
                                            shadowElevation = 4.dp,
                                            fillTop = 0.88f,
                                            fillBottom = 0.62f,
                                        )
                                    },
                                )
                        } else {
                            Modifier
                        },
                    )
                    .combinedClickable(
                        onClick = {},
                        onLongClick = onLongPress,
                    ),
            ) {
                Column {
                    // 引用块：贴在气泡顶部，一条竖线 + 谁说的 + 一行原文
                    if (message.quoteBody.isNotBlank() || message.quoteId.isNotBlank()) {
                        QuoteBlock(
                            name = if (message.quoteFrom == myUserId) "你" else partnerName.ifBlank { "对方" },
                            text = message.quoteBody.ifBlank { "[原消息] " },
                            mine = mine,
                            onClick = {
                                if (message.quoteId.isNotBlank()) onQuoteClick(message.quoteId)
                            },
                        )
                    }

                    when {
                        isImage -> ChatImageBubble(
                            url = resolveMediaUrl(message.body),
                            onClick = { onPreviewImage(message) },
                            onLongClick = onLongPress,
                        )

                        isVoice -> VoiceBubble(
                            url = resolveMediaUrl(message.body),
                            mine = mine,
                            durationMs = message.durationMs,
                            onLongClick = onLongPress,
                        )

                        isSticker -> RemoteImage(
                            url = resolveMediaUrl(message.body),
                            modifier = Modifier
                                .size(120.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .combinedClickable(
                                    onClick = { onPreviewImage(message) },
                                    onLongClick = onLongPress,
                                ),
                            contentScale = ContentScale.Fit,
                        )

                        else -> Text(
                            message.body,
                            style = TlType.body.copy(lineHeight = 21.sp),
                            color = if (mine) Color.White else Ink,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.5.dp),
                        )
                    }
                }
            }
            /*
             * 转文字结果不塞进语音条的容器里。
             *
             * 之前放在语音条同一个 Column 内，识别文字一旦比语音条宽，
             * 整块 Box 就被撑宽，自己发的语音条会被挤到左边 —— 看着像发错了位置。
             * 现在它是外层 Column 的兄弟节点，跟着消息左右对齐，宽度不反噬气泡。
             * 样式也收小：11sp 细字、窄内边距、贴着气泡下沿，别做成一块大灰牌。
             */
            if (isVoice && (transcribing || !transcript.isNullOrBlank())) {
                Text(
                    if (transcribing) "正在转文字…" else transcript.orEmpty(),
                    style = TlType.secDesc.copy(fontSize = 11.sp, lineHeight = 15.sp),
                    color = if (transcribing) InkFaint else Ink,
                    maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(
                            top = 3.dp,
                            start = if (mine) 0.dp else 2.dp,
                            end = if (mine) 2.dp else 0.dp,
                        )
                        .widthIn(max = 190.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color(0xFFEDF2F7))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
            Spacer(Modifier.height(4.dp))
            // 发送状态随 Room 存档持久化：重进页面也能看出哪条没发出去
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    TimeUtils.timeLabel(message.ts),
                    style = TlType.statUnit,
                    color = InkFaint,
                )
                if (mine) {
                    Spacer(Modifier.width(4.dp))
                    when {
                        message.pending -> Text("发送中", style = TlType.statUnit, color = InkFaint)
                        message.failed -> Text(
                            "未同步",
                            style = TlType.statUnit,
                            color = BrandRed,
                        )
                        else -> Icon(
                            TlIcons.Check,
                            contentDescription = null,
                            tint = InkFaint,
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
            }
        }
        if (mine) {
            Spacer(Modifier.width(8.dp))
            ChatAvatar(avatarBase64 = myAvatar, fallbackText = "我", mine = true, size = 30.dp)
        }
    }
}

/** 气泡里的引用块：不画花哨的卡片，一条竖线 + 两行字就够，别抢正文 */
@Composable
private fun QuoteBlock(name: String, text: String, mine: Boolean, onClick: () -> Unit = {}) {
    Row(
        Modifier
            .padding(
                start = if (mine) 10.dp else 10.dp,
                end = 10.dp,
                top = 9.dp,
            )
            .clip(RoundedCornerShape(8.dp))
            .background(if (mine) Color(0x26FFFFFF) else Color(0x0F202A37))
            .tapable(onClick)
            .padding(start = 8.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
    ) {
        Box(
            Modifier
                .width(2.5.dp)
                .height(28.dp)
                .clip(PillShape)
                .background(if (mine) Color(0xCCFFFFFF) else BrandBlue),
        )
        Spacer(Modifier.width(7.dp))
        Column {
            Text(
                name,
                style = TlType.statUnit,
                color = if (mine) Color(0xE6FFFFFF) else BrandBlue,
                maxLines = 1,
            )
            Text(
                text,
                style = TlType.statUnit.copy(fontSize = 11.sp),
                color = if (mine) Color(0xCCFFFFFF) else InkSoft,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 自动报备的一条系统提示。
 *
 * 不加时间戳：报备的正文里已经带了「到达/离开 + 地点 + 停留时长」，
 * 再叠一行时间会让中间那条缝变宽、把消息流割断。
 */
@Composable
private fun StayReportRow(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
    ) {
        Row(
            modifier = Modifier
                .clip(PillShape)
                .glassSurface(shape = PillShape, shadowElevation = 4.dp, fillTop = 0.72f, fillBottom = 0.44f)
                .padding(horizontal = 15.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                TlIcons.Pin,
                contentDescription = null,
                tint = BrandSky,
                modifier = Modifier.size(12.dp),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text,
                style = TlType.secDesc,
                color = InkSoft,
            )
        }
    }
}

/**
 * 聊天列表的行模型：要么是一天的分隔条，要么是一条消息。
 */
private sealed interface ChatRow {
    data class Day(val key: String, val label: String) : ChatRow
    data class Msg(val message: ChatMessageDto) : ChatRow
}

/**
 * 按日期切段。规则见 [com.todaylink.app.core.TimeUtils.chatDayLabel]：
 * 今天 / 昨天 / 当年 M月D日 / 往年 YYYY年M月D日。
 */
private fun buildChatRows(
    items: List<ChatMessageDto>,
    now: Long,
): List<ChatRow> {
    if (items.isEmpty()) return emptyList()
    val out = ArrayList<ChatRow>(items.size + 4)
    var lastDay = ""
    for (m in items) {
        val day = TimeUtils.chatDayKey(m.ts)
        if (day != lastDay) {
            out += ChatRow.Day(day, TimeUtils.chatDayLabel(m.ts, now))
            lastDay = day
        }
        out += ChatRow.Msg(m)
    }
    return out
}

/** 日期分隔条：两侧细线 + 中间文案，压到最小高度，不打断消息流 */
@Composable
private fun ChatDayDivider(label: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = LineSoft,
        )
        Text(
            label,
            style = TlType.statLabel,
            color = InkFaint,
            modifier = Modifier.padding(horizontal = 10.dp),
        )
        androidx.compose.material3.HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = LineSoft,
        )
    }
}

/** 右上角的「同步」按钮（规范 .tl-iconbtn：34dp 玻璃圆钮 + 自绘 sync 图标） */
@Composable
private fun ChatSyncEntry(onClick: () -> Unit) {
    Box(
        Modifier
            .size(34.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .glassSurface(
                shape = androidx.compose.foundation.shape.CircleShape,
                shadowElevation = 4.dp,
                fillTop = 0.72f,
                fillBottom = 0.46f,
            )
            .tapable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            TlIcons.Sync,
            contentDescription = "聊天同步",
            tint = InkSoft,
            modifier = Modifier.size(16.dp),
        )
    }
}

/** 右上角汉堡菜单按钮，沿用同一套玻璃圆钮 */
@Composable
private fun ChatHeaderMenuButton(onClick: () -> Unit) {
    Box(
        Modifier
            .size(34.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .glassSurface(
                shape = androidx.compose.foundation.shape.CircleShape,
                shadowElevation = 4.dp,
                fillTop = 0.72f,
                fillBottom = 0.46f,
            )
            .tapable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            TlIcons.Menu,
            contentDescription = "聊天菜单",
            tint = InkSoft,
            modifier = Modifier.size(17.dp),
        )
    }
}

/**
 * 聊天图片气泡：按原图宽高比缩放，限制在 220×280dp 内。
 * 之前固定 200×200 + ContentScale.Crop，竖图/截图会被裁掉一大块。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatImageBubble(
    url: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url) {
        bitmap = withContext(Dispatchers.IO) {
            com.todaylink.app.core.RemoteImageStore.load(url)
        }
    }

    val bmp = bitmap
    if (bmp == null) {
        Box(
            Modifier
                .size(160.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0x14000000)),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = Color(0x66000000),
                strokeWidth = 2.dp,
            )
        }
        return
    }

    val ratio = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
    val width = minOf(220.dp, 280.dp * ratio)
    val height = width / ratio
    Image(
        bitmap = bmp.asImageBitmap(),
        contentDescription = "图片",
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .size(width, height)
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    )
}

/**
 * 选图/拍照后的确认页：先看大图，点「发送」才真正上传。
 * 系统相册的「发送」只是把 Uri 交给 App，这里再给一次微信式的确认。
 */
@Composable
private fun ImageSendConfirmDialog(
    uri: Uri,
    onDismiss: () -> Unit,
    onSend: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var bitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var original by remember(uri) { mutableStateOf(false) }
    LaunchedEffect(uri) {
        bitmap = withContext(Dispatchers.IO) { decodePreviewBitmap(context, uri) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0B0F14))
                .padding(horizontal = 16.dp, vertical = 24.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "取消",
                    color = Color.White,
                    style = TlType.body,
                    modifier = Modifier
                        .clickable(onClick = onDismiss)
                        .padding(8.dp),
                )
                Text("预览", color = Color(0xB3FFFFFF), style = TlType.body)
                Spacer(Modifier.width(48.dp))
            }

            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = bitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "待发送图片",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    CircularProgressIndicator(color = Color.White)
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (original) Color(0xFF07C160) else Color(0x33FFFFFF))
                        .clickable { original = !original }
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                ) {
                    Text(
                        if (original) "原图 ✓" else "原图",
                        color = Color.White,
                        style = TlType.body,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "取消",
                        color = Color.White,
                        style = TlType.body,
                        modifier = Modifier
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(24.dp))
                            .background(Color(0xFF07C160))
                            .clickable { onSend(original) }
                            .padding(horizontal = 28.dp, vertical = 12.dp),
                    ) {
                        Text("发送", color = Color.White, style = TlType.body)
                    }
                }
            }
        }
    }
}

/** 预览解码：先读尺寸，再按 1600px 上限采样，避免大图 OOM。 */
private fun decodePreviewBitmap(context: Context, uri: Uri, maxDim: Int = 1600): Bitmap? {
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDim) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }.getOrNull()
}

/** 聊天内容搜索：关键词、结果、点结果跳转并闪烁。 */
@Composable
private fun ChatSearchDialog(
    messages: List<ChatMessageDto>,
    myUserId: String,
    partnerName: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val results = remember(query, messages) {
        val q = query.trim()
        if (q.isEmpty()) {
            emptyList()
        } else {
            messages.filter { m ->
                m.recalledAt <= 0L &&
                    (m.kind.isEmpty() || m.kind == "stay") &&
                    m.body.contains(q, ignoreCase = true)
            }.takeLast(80).reversed()
        }
    }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xFFF6F8FC))
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("查询聊天内容", style = TlType.head, color = Ink)
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier
                        .size(34.dp)
                        .clip(PillShape)
                        .tapable(onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        TlIcons.Close,
                        contentDescription = "关闭",
                        tint = InkSoft,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            TlField(
                value = query,
                onValueChange = { query = it },
                placeholder = "输入关键词",
                height = 44.dp,
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))

            when {
                query.trim().isEmpty() -> {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text("输入关键词搜索聊天记录", style = TlType.secDesc, color = InkSoft)
                    }
                }

                results.isEmpty() -> {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text("没有找到相关消息", style = TlType.secDesc, color = InkSoft)
                    }
                }

                else -> {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        items(results, key = { it.id }) { msg ->
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .tapable { onPick(msg.id) }
                                    .padding(vertical = 10.dp),
                            ) {
                                Text(
                                    "${if (msg.mine) "你" else partnerName.ifBlank { "对方" }} · ${fmt.format(Date(msg.ts))}",
                                    style = TlType.statUnit,
                                    color = InkSoft,
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    msg.body.replace("\n", " ").take(140),
                                    style = TlType.body,
                                    color = Ink,
                                    maxLines = 2,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 自定义聊天背景：复制到 filesDir 后按 1600px 上限解码，避免大图 OOM。 */
private fun saveChatBackground(context: Context, uri: Uri): File? {
    return runCatching {
        val dst = File(context.filesDir, "chat_bg.dat")
        val input = context.contentResolver.openInputStream(uri) ?: return@runCatching null
        input.use { source ->
            dst.outputStream().use { out -> source.copyTo(out) }
        }
        dst
    }.getOrNull()
}

private fun decodeChatBackground(file: File): Bitmap? {
    if (!file.isFile) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeFile(file.absolutePath, options)
    }.getOrNull()
}

/* ════════════════════════════════════════════════════════════════
 * 相册库引用（设计规范第 5 条）
 *
 * 聊天框里打 @ 唤起相册库 → 多选 → 发一条 kind=album_ref 的消息，
 * 气泡只显示封面和数量；点开是半屏预览（背景压暗，Compose 的 Dialog
 * 拿不到下层内容做真模糊，这里用深色 scrim 代替）。
 * ════════════════════════════════════════════════════════════════ */

/** 从 album_ref 的 body JSON 里取 photoIds / 封面 / 数量；解析不了就当空引用 */
private fun parseAlbumRef(body: String): Triple<List<String>, String, Int>? {
    val obj = runCatching { org.json.JSONObject(body) }.getOrNull() ?: return null
    val arr = obj.optJSONArray("photoIds") ?: return null
    val ids = buildList {
        for (i in 0 until arr.length()) {
            val id = arr.optString(i, "")
            if (id.isNotBlank()) add(id)
        }
    }
    if (ids.isEmpty()) return null
    val cover = obj.optString("coverUrl", "")
    val count = obj.optInt("count", ids.size).takeIf { it > 0 } ?: ids.size
    return Triple(ids, cover, count)
}

/** 引用气泡：封面 + 「相册库引用 · N 张」 */
@Composable
private fun AlbumRefBubble(
    message: ChatMessageDto,
    resolveMediaUrl: (String) -> String,
    onOpen: () -> Unit,
) {
    val ref = remember(message.body) { parseAlbumRef(message.body) }
    if (ref == null) {
        // 解析不了（老数据 / 手工塞的 body）：退化成一行文字，不崩
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
            horizontalArrangement = if (message.mine) Arrangement.End else Arrangement.Start,
        ) {
            Text("相册库引用（内容已失效）", style = TlType.bodySm, color = com.todaylink.app.ui.theme.InkFaint)
        }
        return
    }
    val (ids, cover, count) = ref
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
        horizontalArrangement = if (message.mine) Arrangement.End else Arrangement.Start,
    ) {
        Row(
            Modifier
                .widthIn(max = 250.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(if (message.mine) com.todaylink.app.ui.theme.BrandBlueSoft else Color.White)
                .clickable(onClick = onOpen)
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AlbumImage(
                url = resolveMediaUrl(cover),
                target = com.todaylink.app.core.AlbumThumbStore.TARGET_GRID,
                modifier = Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)),
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text("相册库引用", style = com.todaylink.app.ui.theme.TlType.rowTitle, color = com.todaylink.app.ui.theme.Ink)
                Spacer(Modifier.height(2.dp))
                Text(
                    "$count 张照片 · 点开看看",
                    style = com.todaylink.app.ui.theme.TlType.secDesc,
                    color = com.todaylink.app.ui.theme.InkSoft,
                )
            }
        }
    }
    // ids 只在解析成功时用于预览，这里保留引用避免被误删
    if (ids.isEmpty()) return
}

/** @ 唤起的相册多选（半屏面板） */
@Composable
private fun AlbumChatPicker(
    photos: List<com.todaylink.app.net.AlbumPhotoDto>,
    resolveMediaUrl: (String) -> String,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x990B0F14))
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                ) { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.78f)
                    .padding(horizontal = 14.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xFF121821))
                    // 面板自己吃掉点击，别让外层 scrim 把面板点击当成「关闭」
                    .clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null,
                    ) {}
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "相册库引用",
                            style = com.todaylink.app.ui.theme.TlType.panelTitle,
                            color = Color.White,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            if (selected.isEmpty()) "选几张发给对方" else "已选 ${selected.size} 张",
                            style = com.todaylink.app.ui.theme.TlType.panelSub,
                            color = Color(0x99FFFFFF),
                        )
                    }
                    Text(
                        if (photos.isNotEmpty() && selected.size == photos.size) "取消全选" else "全选",
                        style = com.todaylink.app.ui.theme.TlType.secAction,
                        color = Color(0xFF93C5FD),
                        modifier = Modifier
                            .clip(com.todaylink.app.ui.theme.PillShape)
                            .clickable {
                                selected = if (photos.isNotEmpty() && selected.size == photos.size) {
                                    emptySet()
                                } else {
                                    photos.mapTo(LinkedHashSet()) { it.id }
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }

                Spacer(Modifier.height(10.dp))

                if (photos.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text("相册还是空的，先去相册页加几张", style = com.todaylink.app.ui.theme.TlType.bodySm, color = Color(0x99FFFFFF))
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(photos, key = { _, p -> p.id }) { _, photo ->
                            val checked = photo.id in selected
                            Box(
                                Modifier
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        selected = if (checked) selected - photo.id else selected + photo.id
                                    },
                            ) {
                                AlbumImage(
                                    url = resolveMediaUrl(photo.url),
                                    target = com.todaylink.app.core.AlbumThumbStore.TARGET_GRID,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                if (checked) {
                                    Box(Modifier.fillMaxSize().background(Color(0x332563EB)))
                                }
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(4.dp)
                                        .size(20.dp)
                                        .clip(androidx.compose.foundation.shape.CircleShape)
                                        .background(if (checked) Color(0xFF2563EB) else Color(0x66000000)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (checked) {
                                        Icon(
                                            com.todaylink.app.ui.glass.TlIcons.Check,
                                            contentDescription = "已选中",
                                            tint = Color.White,
                                            modifier = Modifier.size(12.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "取消",
                        style = com.todaylink.app.ui.theme.TlType.button,
                        color = Color(0x99FFFFFF),
                        modifier = Modifier
                            .clip(com.todaylink.app.ui.theme.PillShape)
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                    Spacer(Modifier.weight(1f))
                    val canSend = selected.isNotEmpty()
                    Box(
                        Modifier
                            .clip(com.todaylink.app.ui.theme.PillShape)
                            .background(if (canSend) Color(0xFF2563EB) else Color(0x26FFFFFF))
                            .clickable(enabled = canSend) { onConfirm(selected.toList()) }
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                    ) {
                        Text(
                            if (canSend) "发送 ${selected.size} 张" else "发送",
                            style = com.todaylink.app.ui.theme.TlType.button,
                            color = if (canSend) Color.White else Color(0x66FFFFFF),
                        )
                    }
                }
            }
        }
    }
}

/** 点引用气泡：半屏预览相册内容；找不到的照片显示「已删除」占位 */
@Composable
private fun AlbumRefPreview(
    message: ChatMessageDto,
    photos: List<com.todaylink.app.net.AlbumPhotoDto>,
    resolveMediaUrl: (String) -> String,
    onDismiss: () -> Unit,
) {
    val ref = remember(message.body) { parseAlbumRef(message.body) }
    val ids = ref?.first ?: emptyList()
    val byId = remember(photos) { photos.associateBy { it.id } }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xB30B0F14))
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                ) { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.66f)
                    .padding(horizontal = 18.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xFF121821))
                    .clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null,
                    ) {}
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "相册库引用",
                            style = com.todaylink.app.ui.theme.TlType.panelTitle,
                            color = Color.White,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "${ref?.third ?: ids.size} 张照片",
                            style = com.todaylink.app.ui.theme.TlType.panelSub,
                            color = Color(0x99FFFFFF),
                        )
                    }
                    Text(
                        "关闭",
                        style = com.todaylink.app.ui.theme.TlType.secAction,
                        color = Color(0xFF93C5FD),
                        modifier = Modifier
                            .clip(com.todaylink.app.ui.theme.PillShape)
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(ids, key = { _, id -> id }) { _, id ->
                        val photo = byId[id]
                        Box(
                            Modifier
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0x1FFFFFFF)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (photo == null || photo.isDeleted) {
                                Text(
                                    "已删除",
                                    style = com.todaylink.app.ui.theme.TlType.secDesc,
                                    color = Color(0x80FFFFFF),
                                )
                            } else {
                                AlbumImage(
                                    url = resolveMediaUrl(photo.url),
                                    target = com.todaylink.app.core.AlbumThumbStore.TARGET_GRID,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}