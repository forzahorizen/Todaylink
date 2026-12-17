package com.todaylink.app.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.todaylink.app.core.AlbumThumbStore
import com.todaylink.app.net.AlbumPhotoDto
import com.todaylink.app.net.AlbumRecordDto
import com.todaylink.app.net.AlbumViewsDto
import com.todaylink.app.ui.glass.GlassNavBarBottomSpace
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandAmber
import com.todaylink.app.ui.theme.BrandAmberSoft
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandBlueSoft
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.AlbumDetailUiState
import com.todaylink.app.vm.AlbumUiState
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 相册库（M2 列表/上传/多选 + M3 双方确认删除 + M5 信封记录 + M6 浏览记录）。
 *
 * 交互对应设计规范：
 * - 长按进多选（`已选择 N 项 / 全选 / 关闭`），底部动作栏：引用到聊天 / 删除 / 更多；
 * - 删除必须对方同意，发起方在对方确认前可以撤销；
 * - 大图左上是半透明信封，点一下照片顺时针转到背后：
 *   背面是「浏览记录」（谁第几次看）+「记录」（TA说 / 你说）+ 输入框；
 * - 相册照片只存在服务器，查看器**不提供「保存到系统相册」**。
 */
@Composable
fun AlbumScreen(
    state: AlbumUiState,
    /** 相对地址 → 完整 URL（页面自己拼 serverUrl，换域名后老照片不裂） */
    resolveUrl: (String) -> String,
    myUserId: String,
    onUpload: (List<Uri>) -> Unit,
    onRetryFailed: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onEnterSelection: (String) -> Unit,
    onToggleSelection: (String) -> Unit,
    onToggleAll: () -> Unit,
    onExitSelection: () -> Unit,
    onConsumeToast: () -> Unit,
    onDeleteSelected: () -> Unit,
    onSendRef: (List<AlbumPhotoDto>) -> Unit,
    onOpenPhoto: (String) -> Unit,
    onClosePhoto: () -> Unit,
    onAddRecord: (String) -> Unit,
    onDeleteRecord: (String) -> Unit,
    onRespondDelete: (String, Boolean) -> Unit,
    onCancelDelete: (String) -> Unit,
) {
    /*
     * 系统照片选择器（PickMultipleVisualMedia）而不是 READ_MEDIA_IMAGES：
     * 只拿到用户手选的那几张，不申请读整个相册的权限 —— 也更省电更快。
     */
    val pickImages = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris -> if (uris.isNotEmpty()) onUpload(uris) }

    /** 只选图片（不要视频）；`PickMultipleVisualMedia` 支持多选，不需要读整个相册的权限 */
    val launchPicker = { pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }

    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }

    // 每次进页面、以及从后台回来都拉一次：对方刚传的照片不该等到手动刷新才出现
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) onRefresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            AlbumHeader(
                state = state,
                onPick = launchPicker,
                onRefresh = onRefresh,
                onToggleAll = onToggleAll,
                onExitSelection = onExitSelection,
            )

            AlbumBanner(
                state = state,
                onRetryFailed = onRetryFailed,
                onConsumeToast = onConsumeToast,
            )

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    // 首屏加载：整页转圈。刷新时列表还在，不要把它撤掉换成一个圈
                    state.loading && state.photos.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = BrandBlue, strokeWidth = 2.4.dp)
                        }
                    }

                    state.error != null && state.photos.isEmpty() -> {
                        AlbumErrorState(message = state.error, onRetry = onRefresh)
                    }

                    state.photos.isEmpty() -> {
                        AlbumEmptyState(onPick = launchPicker)
                    }

                    else -> {
                        AlbumGrid(
                            state = state,
                            resolveUrl = resolveUrl,
                            myUserId = myUserId,
                            onEnterSelection = onEnterSelection,
                            onToggleSelection = onToggleSelection,
                            onOpen = { _, photo -> onOpenPhoto(photo.id) },
                            onLoadMore = onLoadMore,
                        )
                    }
                }
            }

            // 多选动作栏：长按之后要能「继续操作」，这里是设计规范里那条底栏
            if (state.selectionMode) {
                AlbumSelectionBar(
                    state = state,
                    onSendRef = {
                        onSendRef(state.photos.filter { it.id in state.selected })
                        onExitSelection()
                    },
                    onDelete = { showDeleteConfirm = true },
                    onMore = { showMore = true },
                )
            }
        }
    }

    if (showDeleteConfirm) {
        TlDialog(
            icon = TlIcons.Trash,
            title = "删除 ${state.selectedCount} 张照片？",
            iconGradient = listOf(Color(0xFFEF4444), Color(0xFFF43F5E)),
            onDismiss = { showDeleteConfirm = false },
            content = {
                Text(
                    "删除后需要对方确认，同意之后照片才会真正删除。\n在对方确认之前，你可以撤销。",
                    style = TlType.secDesc,
                    color = InkSoft,
                    textAlign = TextAlign.Center,
                )
            },
            buttons = {
                TlDialogButton(text = "取消", onClick = { showDeleteConfirm = false })
                TlDialogButton(
                    text = "发起删除",
                    danger = true,
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteSelected()
                    },
                )
            },
        )
    }

    if (showMore) {
        val pendingCount = state.selected.count { id -> state.pendingDeletes.any { it.photoId == id } }
        TlDialog(
            icon = TlIcons.Dots,
            title = "已选择 ${state.selectedCount} 张",
            onDismiss = { showMore = false },
            content = {
                Text(
                    if (pendingCount > 0) {
                        "其中 $pendingCount 张已经在等对方确认，这次不会重复发起。"
                    } else {
                        "照片只存在服务器上，不会出现在手机的系统相册里。"
                    },
                    style = TlType.secDesc,
                    color = InkSoft,
                    textAlign = TextAlign.Center,
                )
            },
            buttons = {
                TlDialogButton(
                    text = "取消选择",
                    onClick = {
                        showMore = false
                        onExitSelection()
                    },
                )
                TlDialogButton(
                    text = "继续选",
                    primary = true,
                    onClick = { showMore = false },
                )
            },
        )
    }
}

/* ==================== 页头 ==================== */

@Composable
private fun AlbumHeader(
    state: AlbumUiState,
    onPick: () -> Unit,
    onRefresh: () -> Unit,
    onToggleAll: () -> Unit,
    onExitSelection: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = if (state.selectionMode) "已选择 ${state.selectedCount} 项" else "相册库",
                style = TlType.head,
                color = Ink,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (state.selectionMode) {
                    if (state.allSelected) "已全选，可以引用、删除或查看更多" else "长按继续选，或点右上角全选"
                } else if (state.photos.isEmpty()) {
                    "只对你们两个人可见"
                } else if (state.waitingForMe > 0) {
                    "${state.photos.size} 张照片 · 有 ${state.waitingForMe} 张等你确认删除"
                } else {
                    "${state.photos.size} 张照片 · 只对你们两个人可见"
                },
                style = TlType.headSub,
                color = if (!state.selectionMode && state.waitingForMe > 0) BrandAmber else InkSoft,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (state.selectionMode) {
            Text(
                text = if (state.allSelected) "取消全选" else "全选",
                style = TlType.secAction,
                color = BrandBlue,
                modifier = Modifier
                    .clip(PillShape)
                    .clickable(onClick = onToggleAll)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )
            Spacer(Modifier.width(6.dp))
            TlIconButton(icon = TlIcons.X, contentDescription = "退出选择", onClick = onExitSelection)
        } else {
            TlIconButton(
                icon = TlIcons.Refresh,
                contentDescription = "刷新",
                onClick = onRefresh,
                enabled = !state.loading,
            )
            Spacer(Modifier.width(8.dp))
            // 主操作：添加照片。胶囊底而不是图标钮 —— 它是这个页面唯一要用户动手的事
            Row(
                Modifier
                    .clip(PillShape)
                    .background(BrandBlueSoft)
                    .clickable(enabled = !state.uploadingNow, onClick = onPick)
                    .padding(start = 11.dp, end = 13.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    TlIcons.Plus,
                    contentDescription = null,
                    tint = BrandBlue,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text("添加", style = TlType.secAction, color = BrandBlue)
            }
        }
    }
}

/* ==================== 状态条 ==================== */

/**
 * 页头下面的一条状态：上传进度 / 上传失败重试 / 一次性提示。
 * 同一时刻只显示一条，优先级：进行中 > 失败 > 提示 —— 正在发生的事比刚才发生过的事重要。
 */
@Composable
private fun AlbumBanner(
    state: AlbumUiState,
    onRetryFailed: () -> Unit,
    onConsumeToast: () -> Unit,
) {
    LaunchedEffect(state.toast) {
        if (state.toast == null) return@LaunchedEffect
        delay(2600)
        onConsumeToast()
    }

    val content: @Composable () -> Unit = when {
        state.uploadingNow -> {
            {
                AlbumPill(background = BrandBlueSoft) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.6.dp,
                        color = BrandBlue,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "正在上传 ${state.uploading}/${state.uploadTotal}",
                        style = TlType.secAction,
                        color = BrandBlue,
                    )
                }
            }
        }

        state.uploadFailed > 0 -> {
            {
                AlbumPill(background = BrandAmberSoft) {
                    Text("${state.uploadFailed} 张没传上去", style = TlType.secAction, color = BrandAmber)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "重试",
                        style = TlType.secAction,
                        color = BrandAmber,
                        modifier = Modifier
                            .clip(PillShape)
                            .clickable(onClick = onRetryFailed)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }

        state.toast != null -> {
            {
                AlbumPill(background = Color(0x1A0F172A)) {
                    Text(state.toast, style = TlType.secAction, color = Ink)
                }
            }
        }

        else -> null
    } ?: return

    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 4.dp)) {
        content()
    }
}

@Composable
private fun AlbumPill(background: Color, content: @Composable () -> Unit) {
    Row(
        Modifier
            .clip(PillShape)
            .background(background)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
    }
}

/* ==================== 多选动作栏 ==================== */

/**
 * 长按进入多选后，底部这条栏才是「继续操作」的入口。
 * 只放**真的能用**的动作：引用到聊天（M4）、发起删除（M3）、更多。
 * 设计规范中的「分享 / 创作」还没有落地的实现，不挂空按钮。
 */
@Composable
private fun AlbumSelectionBar(
    state: AlbumUiState,
    onSendRef: () -> Unit,
    onDelete: () -> Unit,
    onMore: () -> Unit,
) {
    val empty = state.selectedCount == 0
    Row(
        Modifier
            .fillMaxWidth()
            .padding(
                start = 14.dp,
                end = 14.dp,
                bottom = GlassNavBarBottomSpace() + 10.dp,
            )
            .glassSurface(RoundedCornerShape(24.dp), shadowElevation = 16.dp, soft = true, fillTop = 0.97f, fillBottom = 0.9f)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AlbumBarAction(
            icon = TlIcons.Send,
            label = "引用到聊天",
            enabled = !empty,
            onClick = onSendRef,
            modifier = Modifier.weight(1f),
        )
        AlbumBarAction(
            icon = TlIcons.Trash,
            label = "删除",
            enabled = !empty && !state.deleteBusy,
            tint = Color(0xFFEF4444),
            onClick = onDelete,
            modifier = Modifier.weight(1f),
        )
        AlbumBarAction(
            icon = TlIcons.Dots,
            label = "更多",
            enabled = true,
            onClick = onMore,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun AlbumBarAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Ink,
) {
    val color = if (enabled) tint else InkFaint.copy(alpha = 0.4f)
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = label, tint = color, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(3.dp))
        Text(label, style = TlType.pill, color = color)
    }
}

/* ==================== 网格 ==================== */

@Composable
private fun AlbumGrid(
    state: AlbumUiState,
    resolveUrl: (String) -> String,
    myUserId: String,
    onEnterSelection: (String) -> Unit,
    onToggleSelection: (String) -> Unit,
    onOpen: (Int, AlbumPhotoDto) -> Unit,
    onLoadMore: () -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        // 底部留出导航栏高度：照片要能从玻璃栏底下滚过去，模糊才有东西可糊
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 6.dp,
            bottom = GlassNavBarBottomSpace() + 16.dp,
        ),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(state.photos, key = { _, photo -> photo.id }) { index, photo ->
            AlbumCell(
                photo = photo,
                url = resolveUrl(photo.url),
                selectionMode = state.selectionMode,
                selected = photo.id in state.selected,
                myUserId = myUserId,
                onClick = {
                    if (state.selectionMode) onToggleSelection(photo.id) else onOpen(index, photo)
                },
                onLongClick = {
                    if (state.selectionMode) onToggleSelection(photo.id) else onEnterSelection(photo.id)
                },
            )
        }

        // 末尾的「加载更多」：滚到它才触发，不预取整页 —— 弱网下预取会把首屏也拖慢
        if (state.hasMore) {
            item(key = "album-more") {
                LaunchedEffect(Unit) { onLoadMore() }
                Box(
                    Modifier.fillMaxWidth().height(56.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.loadingMore) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = BrandBlue,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumCell(
    photo: AlbumPhotoDto,
    url: String,
    selectionMode: Boolean,
    selected: Boolean,
    myUserId: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(shape)
            .then(if (selected) Modifier.border(2.dp, BrandBlue, shape) else Modifier)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        AlbumImage(
            url = url,
            target = AlbumThumbStore.TARGET_GRID,
            modifier = Modifier.fillMaxSize(),
        )

        if (selectionMode) {
            if (selected) {
                Box(Modifier.fillMaxSize().background(BrandBlue.copy(alpha = 0.12f)))
            }
            SelectionMark(
                selected = selected,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
            )
        }

        // 待确认删除：我发起的显示「等确认」，对方发起的显示「待你确认」（颜色不同）
        val pending = photo.pendingDelete
        if (pending != null) {
            val mine = pending.requesterId == myUserId
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .clip(PillShape)
                    .background(if (mine) Color(0xCC64748B) else Color(0xCCF59E0B))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (mine) "等确认" else "待你确认", style = TlType.pill, color = Color.White)
            }
        }
    }
}

@Composable
private fun SelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(if (selected) BrandBlue else Color(0x80FFFFFF))
            .border(
                width = if (selected) 0.dp else 1.dp,
                color = if (selected) Color.Transparent else Color(0xE6FFFFFF),
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                TlIcons.Check,
                contentDescription = "已选中",
                tint = Color.White,
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

/* ==================== 空态 / 错误态 ==================== */

@Composable
private fun AlbumEmptyState(onPick: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 40.dp),
        ) {
            Box(
                Modifier
                    .size(96.dp)
                    .clip(CircleShape)
                    .glassSurface(
                        shape = CircleShape,
                        shadowElevation = 6.dp,
                        fillTop = 0.9f,
                        fillBottom = 0.7f,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    TlIcons.Album,
                    contentDescription = null,
                    tint = InkFaint,
                    modifier = Modifier.size(38.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text("相册还是空的", style = TlType.secTitle, color = Ink)
            Spacer(Modifier.height(6.dp))
            Text(
                "从手机相册选几张，它们只存在服务器上，\n不会同步进对方的系统相册",
                style = TlType.secDesc,
                color = InkSoft,
            )
            Spacer(Modifier.height(20.dp))
            PrimaryButton(
                text = "从手机相册添加",
                onClick = onPick,
                modifier = Modifier.widthIn(max = 240.dp),
            )
        }
    }
}

@Composable
private fun AlbumErrorState(message: String, onRetry: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 40.dp),
        ) {
            EmptyState(
                title = message,
                hint = "网络恢复后再试一次就好",
                icon = TlIcons.Alert,
            )
            PrimaryButton(
                text = "重新加载",
                onClick = onRetry,
                modifier = Modifier.widthIn(max = 240.dp),
            )
        }
    }
}

/* ==================== 大图 + 信封 ==================== */

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AlbumViewerOverlay(
    photos: List<AlbumPhotoDto>,
    /** 当前打开的照片 id（由 ViewModel 状态驱动，返回键/关闭都走 onDismiss） */
    viewerId: String,
    resolveUrl: (String) -> String,
    myUserId: String,
    detail: AlbumDetailUiState?,
    onDismiss: () -> Unit,
    onPageChange: (AlbumPhotoDto) -> Unit,
    onAddRecord: (String) -> Unit,
    onDeleteRecord: (String) -> Unit,
    onRespondDelete: (String, Boolean) -> Unit,
    onCancelDelete: (String) -> Unit,
) {
    val initialIndex = remember(photos, viewerId) {
        photos.indexOfFirst { it.id == viewerId }.coerceAtLeast(0)
    }
    val pager = rememberPagerState(initialPage = initialIndex) { photos.size }
    // 当前这张是不是翻到了背面（每页独立，滑走再滑回来还是正面）
    var flippedPage by remember { mutableStateOf<Int?>(null) }

    // 系统返回键：先退出查看器，而不是退出相册页
    BackHandler(onBack = onDismiss)

    /*
     * 沉浸式：隐藏系统栏。
     *
     * 这一版**不再是 Dialog**：vivo / Android 16 上 Dialog 窗口会按状态栏留一条缝
     * （顶部露出下面的相册页），试过 decorFitsSystemWindows / setLayout / FLAG_LAYOUT_NO_LIMITS 都无效。
     * 改成 Activity 内的全屏 overlay（由 AppNav 在最外层渲染）后，画布就是整块屏幕，缝自然没了。
     */
    val context = LocalContext.current
    val activityWindow = (context as? android.app.Activity)?.window
    DisposableEffect(activityWindow) {
        val controller = activityWindow?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val previous = controller?.systemBarsBehavior
        if (controller != null) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (controller != null) {
                controller.show(WindowInsetsCompat.Type.systemBars())
                if (previous != null) controller.systemBarsBehavior = previous
            }
        }
    }

    // 头部按钮要避开状态栏：overlay 铺满整屏，所以这里手动加上 inset
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0F14)),
    ) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { index ->
            val photo = photos[index]
            val flipped = flippedPage == index && detail?.photoId == photo.id
            FlipCard(
                flipped = flipped,
                modifier = Modifier.fillMaxSize(),
                front = {
                    AlbumImage(
                        url = resolveUrl(photo.url),
                        target = AlbumThumbStore.TARGET_FULL,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                },
                back = {
                    AlbumEnvelopeBack(
                        photo = photo,
                        detail = detail,
                        myUserId = myUserId,
                        onAddRecord = onAddRecord,
                        onDeleteRecord = onDeleteRecord,
                        onRespondDelete = onRespondDelete,
                        onCancelDelete = onCancelDelete,
                    )
                },
            )
        }

        val page = pager.currentPage

        // 滑到哪一张就加载哪一张的详情（记录 + 浏览上报）
        LaunchedEffect(page) {
            photos.getOrNull(page)?.let(onPageChange)
        }

        // 顶部：关闭 + 页码
        Box(
            Modifier
                .align(Alignment.TopStart)
                .padding(start = 16.dp, top = 20.dp + statusBarTop)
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

        if (photos.size > 1) {
            Text(
                "${page + 1} / ${photos.size}",
                style = TlType.statUnit,
                color = Color(0xB3FFFFFF),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 30.dp + statusBarTop),
            )
        }

        // 信封标记：点一下翻到背面（设计规范：左上角半透明信封，照片顺时针转到背后）
        val current = photos[page]
        val isFlipped = flippedPage == page
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(end = 16.dp, top = 20.dp + statusBarTop)
                .size(40.dp)
                .clip(CircleShape)
                .background(if (isFlipped) Color(0xCCFFFFFF) else Color(0x33FFFFFF))
                .border(1.dp, Color(0x66FFFFFF), CircleShape)
                .clickable { flippedPage = if (isFlipped) null else page },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                TlIcons.Mail,
                contentDescription = if (current.recordCount > 0) "有 ${current.recordCount} 条记录" else "信封",
                tint = if (isFlipped) Color(0xFF0B0F14) else Color(0xE6FFFFFF),
                modifier = Modifier.size(19.dp),
            )
        }

        // 待我确认的删除请求：直接在这里给「同意 / 拒绝 / 撤销」
        val pending = current.pendingDelete
        if (pending != null && !isFlipped) {
            val mine = pending.requesterId == myUserId
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 16.dp, bottom = 32.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xE6141A22))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (mine) "已在等对方确认" else "TA 想删除这张照片",
                    style = TlType.secAction,
                    color = Color(0xE6FFFFFF),
                    modifier = Modifier.weight(1f),
                )
                if (mine) {
                    Text(
                        "撤销",
                        style = TlType.secAction,
                        color = Color(0xFF93C5FD),
                        modifier = Modifier
                            .clip(PillShape)
                            .clickable { onCancelDelete(pending.requestId) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                } else {
                    Text(
                        "拒绝",
                        style = TlType.secAction,
                        color = Color(0xCCFFFFFF),
                        modifier = Modifier
                            .clip(PillShape)
                            .clickable { onRespondDelete(pending.requestId, false) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                    Text(
                        "同意删除",
                        style = TlType.secAction,
                        color = Color(0xFFFCA5A5),
                        modifier = Modifier
                            .clip(PillShape)
                            .clickable { onRespondDelete(pending.requestId, true) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
}
/**
 * 3D 翻面：绕 Y 轴转 180°，超过 90° 换成背面内容。
 *
 * 关键两点：
 * 1. 背面要再绕一次 180°，否则内容会左右镜像；
 * 2. cameraDistance 必须放大，默认透视下卡片会“凸”出屏幕边缘。
 */
@Composable
private fun FlipCard(
    flipped: Boolean,
    modifier: Modifier = Modifier,
    front: @Composable () -> Unit,
    back: @Composable () -> Unit,
) {
    val rotation by animateFloatAsState(
        targetValue = if (flipped) 180f else 0f,
        animationSpec = tween(420, easing = FastOutSlowInEasing),
        label = "albumFlip",
    )
    Box(
        modifier.graphicsLayer {
            rotationY = rotation
            cameraDistance = 16f * density
        },
    ) {
        if (rotation <= 90f) {
            front()
        } else {
            Box(Modifier.fillMaxSize().graphicsLayer { rotationY = 180f }) {
                back()
            }
        }
    }
}

/**
 * 信封背面：浏览记录（谁第几次看）+ 记录（TA说 / 你说）+ 写记录的输入框。
 *
 * 设计规范里「无记录显示一个大加号，点击进入记录面板」—— 这里把面板直接铺在背面：
 * 空白时是一个大 + 加一句「还没有记录哦」，点一下聚焦输入框，等于进面板。
 */
@Composable
private fun AlbumEnvelopeBack(
    photo: AlbumPhotoDto,
    detail: AlbumDetailUiState?,
    myUserId: String,
    onAddRecord: (String) -> Unit,
    onDeleteRecord: (String) -> Unit,
    onRespondDelete: (String, Boolean) -> Unit,
    onCancelDelete: (String) -> Unit,
) {
    val loading = detail == null || detail.loading || detail.photoId != photo.id
    val myDetail = detail?.takeIf { it.photoId == photo.id }
    val records = myDetail?.records ?: emptyList()
    val views = myDetail?.views

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 56.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(Color(0xF2141A22))
            .padding(horizontal = 18.dp, vertical = 16.dp)
            .imePadding(),
    ) {
        Text("背后", style = TlType.panelSub, color = Color(0x99FFFFFF))
        Spacer(Modifier.height(6.dp))

        // ── 浏览记录：设计规范要求「默认先显示 TA」「时间准确到秒」──
        ViewSummary(views = views)

        Spacer(Modifier.height(12.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0x1FFFFFFF)))
        Spacer(Modifier.height(12.dp))

        if (loading) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color(0x99FFFFFF))
            }
        } else if (records.isEmpty()) {
            // 无记录：大 + 号（点一下聚焦输入框）
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(Color(0x1FFFFFFF))
                            .border(1.dp, Color(0x33FFFFFF), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(TlIcons.Plus, contentDescription = "写记录", tint = Color(0xCCFFFFFF), modifier = Modifier.size(26.dp))
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("还没有记录哦", style = TlType.bodySm, color = Color(0x99FFFFFF))
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(records, key = { it.id }) { record ->
                    RecordRow(
                        record = record,
                        mine = record.authorId == myUserId,
                        onDelete = { onDeleteRecord(record.id) },
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        RecordInput(
            enabled = !loading,
            sending = myDetail?.sending == true,
            onSend = onAddRecord,
        )

        // 删除结果提示条（背面也能处理）
        val pending = photo.pendingDelete
        if (pending != null) {
            Spacer(Modifier.height(10.dp))
            val mine = pending.requesterId == myUserId
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (mine) "已发起删除，等 TA 确认" else "TA 想删除这张照片",
                    style = TlType.secDesc,
                    color = Color(0x99FFFFFF),
                    modifier = Modifier.weight(1f),
                )
                if (mine) {
                    Text(
                        "撤销",
                        style = TlType.secAction,
                        color = Color(0xFF93C5FD),
                        modifier = Modifier
                            .clip(PillShape)
                            .clickable { onCancelDelete(pending.requestId) }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                } else {
                    Text(
                        "拒绝",
                        style = TlType.secAction,
                        color = Color(0xCCFFFFFF),
                        modifier = Modifier
                            .clip(PillShape)
                            .clickable { onRespondDelete(pending.requestId, false) }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Text(
                        "同意",
                        style = TlType.secAction,
                        color = Color(0xFFFCA5A5),
                        modifier = Modifier
                            .clip(PillShape)
                            .clickable { onRespondDelete(pending.requestId, true) }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

/** 「TA 看了 3 次 · 我看了 1 次」+ 最近一次精确到秒 */
@Composable
private fun ViewSummary(views: AlbumViewsDto?) {
    if (views == null) {
        Text("浏览记录加载中…", style = TlType.secDesc, color = Color(0x66FFFFFF))
        return
    }
    val latestPartner = views.recent.firstOrNull { !it.mine }
    val latestMine = views.recent.firstOrNull { it.mine }

    // 设计规范：默认先显示 TA
    val head = when {
        latestPartner != null -> "TA 看了第 ${latestPartner.ordinal} 次"
        latestMine != null -> "我看过 ${latestMine.ordinal} 次"
        else -> "还没有人看过"
    }
    val timeText = latestPartner?.let { formatSecond(it.at) }
        ?: latestMine?.let { formatSecond(it.at) }
        ?: ""

    Column {
        Text(head, style = TlType.secTitle, color = Color(0xE6FFFFFF))
        if (timeText.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(timeText, style = TlType.secDesc, color = Color(0x80FFFFFF))
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "TA ${views.partner} 次 · 我 ${views.mine} 次",
            style = TlType.secDesc,
            color = Color(0x80FFFFFF),
        )
    }
}

@Composable
private fun RecordRow(record: AlbumRecordDto, mine: Boolean, onDelete: () -> Unit) {
    var confirm by remember(record.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (mine) "你说" else "TA说",
                style = TlType.pill,
                color = if (mine) Color(0xFF93C5FD) else Color(0xFFF9A8D4),
            )
            Spacer(Modifier.width(8.dp))
            Text(formatSecond(record.createdAt), style = TlType.pill, color = Color(0x66FFFFFF))
            Spacer(Modifier.weight(1f))
            if (mine) {
                Text(
                    if (confirm) "确认删除" else "删除",
                    style = TlType.pill,
                    color = if (confirm) Color(0xFFFCA5A5) else Color(0x66FFFFFF),
                    modifier = Modifier
                        .clip(PillShape)
                        .clickable { if (confirm) onDelete() else confirm = true }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(record.body, style = TlType.body, color = Color(0xE6FFFFFF))
    }
}

@Composable
private fun RecordInput(
    enabled: Boolean,
    sending: Boolean,
    onSend: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0x1FFFFFFF))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (text.isEmpty()) {
                Text("在记录下…", style = TlType.body, color = Color(0x66FFFFFF))
            }
            BasicTextField(
                value = text,
                onValueChange = { if (it.length <= 500) text = it },
                enabled = enabled,
                textStyle = TlType.body.copy(color = Color.White),
                cursorBrush = SolidColor(Color.White),
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.width(8.dp))
        val canSend = text.isNotBlank() && !sending && enabled
        Box(
            Modifier
                .clip(PillShape)
                .background(if (canSend) Color(0xFF2563EB) else Color(0x26FFFFFF))
                .clickable(enabled = canSend) {
                    onSend(text)
                    text = ""
                }
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            if (sending) {
                CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.6.dp, color = Color.White)
            } else {
                Text("写下", style = TlType.secAction, color = if (canSend) Color.White else Color(0x66FFFFFF))
            }
        }
    }
}

/* ==================== 工具 ==================== */

private fun formatSecond(ts: Long): String = runCatching {
    SimpleDateFormat("M月d日 HH:mm:ss", Locale.getDefault()).format(Date(ts))
}.getOrDefault("")

/**
 * 相册图片：内存命中直接画，否则走 [AlbumThumbStore]（磁盘缓存 + EXIF 转正）。
 *
 * 加载中画一块深色底而不是留白：白块在深色查看器里非常刺眼。
 */
@Composable
fun AlbumImage(
    url: String,
    target: Int,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
) {
    var bitmap by remember(url, target) {
        mutableStateOf(AlbumThumbStore.peek(url, target)?.asImageBitmap())
    }

    LaunchedEffect(url, target) {
        if (bitmap == null && url.isNotBlank()) {
            bitmap = AlbumThumbStore.load(url, target)?.asImageBitmap()
        }
    }

    Box(modifier.background(Color(0x14202A37))) {
        val current = bitmap
        if (current != null) {
            Image(
                bitmap = current,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
            )
        }
    }
}
