package com.todaylink.app.ui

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.BuildConfig
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandGreenInk
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.BrandViolet
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.LineSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.Radius
import com.todaylink.app.ui.theme.TlType
import kotlinx.coroutines.delay
import com.todaylink.app.vm.AuthUiState

/**
 * 配对页（规范 `PairScreen`）。
 *
 * 版式：页头（users 图标 + 说明）→ 配对卡（我的配对码 / 输入对方配对码 分段 + 6 位码块）
 * → 共享范围卡（4 条授权行 + 保存）→ 对方授权摘要 → 退出登录。
 */
@Composable
fun PairScreen(
    state: AuthUiState,
    onGenerate: () -> Unit,
    onRedeem: (String) -> Unit,
    onSaveConsent: (Boolean, Boolean, Boolean, Boolean) -> Unit,
    /** 等对方输入配对码时定时静默检查：绑定一成立，界面自己切到「已配对」 */
    onWatch: () -> Unit,
    onLogout: () -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var showInput by remember { mutableStateOf(false) }

    // 无地图 Key 轻量包不包含定位权限/定位能力：位置授权固定关闭且不展示该行
    var consentLocation by remember { mutableStateOf(BuildConfig.HAS_MAP && state.myConsent.location) }
    var consentDevice by remember { mutableStateOf(state.myConsent.device) }
    var consentUsage by remember { mutableStateOf(state.myConsent.usage) }
    var consentCalls by remember { mutableStateOf(state.myConsent.calls) }

    LaunchedEffect(state.myConsent) {
        consentLocation = BuildConfig.HAS_MAP && state.myConsent.location
        consentDevice = state.myConsent.device
        consentUsage = state.myConsent.usage
        consentCalls = state.myConsent.calls
    }

    /*
     * 对方在另一台手机兑换配对码时，服务端不会推消息给「生成码」的这一台。
     * 原来它只能一直停在配对界面，直到退出 App 重进（bootstrap 才会 loadPairs）。
     * 界面还在就每 2.5 秒静默查一次；10 分钟后自动停，码那时也过期了。
     */
    LaunchedEffect(state.pairCode, state.pairId) {
        if (state.pairCode.isBlank() || state.pairId.isNotBlank()) return@LaunchedEffect
        repeat(240) {
            delay(2500L)
            onWatch()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- 页头 ----
        Column(Modifier.padding(top = 8.dp)) {
            Text("配对", style = TlType.head, color = Ink)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(TlIcons.Users, contentDescription = null, tint = InkSoft, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(5.dp))
                Text("两个账号互相绑定 · 各自授权共享范围", style = TlType.headSub, color = InkSoft)
            }
        }

        if (state.pairId.isBlank()) {
            // ---- 配对码卡 ----
            TodayCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PairModeChip("我的配对码", !showInput) { showInput = false }
                    Spacer(Modifier.width(6.dp))
                    PairModeChip("输入对方配对码", showInput) { showInput = true }
                    Spacer(Modifier.weight(1f))
                    Pill(if (state.pairId.isBlank()) "待绑定" else "已绑定", tone = PillTone.Amber, dot = true)
                }
                Spacer(Modifier.height(14.dp))

                if (!showInput) {
                    // 六位码块
                    if (state.pairCode.isBlank()) {
                        PrimaryButton(
                            text = "生成配对码",
                            onClick = onGenerate,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !state.busy,
                            loading = state.busy,
                        )
                    } else {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        ) {
                            state.pairCode.forEachIndexed { i, ch ->
                                Box(
                                    Modifier
                                        .width(44.dp)
                                        .height(56.dp)
                                        .glassSurface(RoundedCornerShape(15.dp), shadowElevation = 4.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        ch.toString(),
                                        style = TextStyle(
                                            fontSize = 26.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.5.sp,
                                        ),
                                        color = Ink,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
                        ) {
                            LinkText("刷新配对码", TlIcons.Refresh, onClick = onGenerate)
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "让对方在 TA 的手机上输入这 6 位数字 · 10 分钟内有效",
                            style = TlType.foot,
                            color = InkFaint,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    // 6 位输入：一个隐藏字段 + 6 个展示块，避免 6 个焦点来回抢
                    BasicTextField(
                        value = code,
                        onValueChange = { raw -> code = raw.filter { it.isDigit() }.take(6) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
                        cursorBrush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent)),
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                        decorationBox = {
                            Row(
                                Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                repeat(6) { i ->
                                    val ch = code.getOrNull(i)?.toString().orEmpty()
                                    val active = i == code.length
                                    Box(
                                        Modifier
                                            .width(44.dp)
                                            .height(56.dp)
                                            .clip(RoundedCornerShape(15.dp))
                                            .background(
                                                if (active) Color(0xCCFFFFFF) else Color(0x80FFFFFF),
                                            )
                                            .then(
                                                if (active) Modifier
                                                    .background(
                                                        Brush.linearGradient(
                                                            listOf(Color(0x222563EB), Color(0x220EA5E9)),
                                                        ),
                                                    )
                                                else Modifier,
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(ch, style = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Bold), color = Ink)
                                    }
                                }
                            }
                        },
                    )
                    Spacer(Modifier.height(14.dp))
                    PrimaryButton(
                        text = "绑定对方的账号",
                        onClick = { onRedeem(code) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !state.busy && code.length == 6,
                        loading = state.busy,
                    )
                }
            }
        } else {
            TodayCard {
                SectionTitle("已绑定", "对方：${state.partnerName.ifBlank { "未命名" }}")
                InfoRow("我的身份", if (state.role == "guardian") "守护方（发起绑定）" else "被守护方（加入）", icon = TlIcons.User, textual = true)
                InfoRow("配对 ID", state.pairId, icon = TlIcons.Link, textual = true, last = true)
            }
        }

        // ---- 共享范围 ----
        TodayCard {
            SectionTitle(
                "我共享给对方的范围",
                if (BuildConfig.HAS_MAP) "四类授权独立生效 · 不勾选就完全看不到"
                else "三类授权独立生效 · 不勾选就完全看不到",
            )
            if (BuildConfig.HAS_MAP) {
                ConsentRow("实时位置与历史足迹", "位置共享与轨迹", TlIcons.Place, BrandBlue, Color(0xE6DBEAFE), consentLocation) {
                    consentLocation = it
                }
            }
            ConsentRow("设备状态", "电量 / 网络 / 流量 / 存储", TlIcons.Battery, BrandGreenInk, BrandGreen.copy(alpha = 0.16f), consentDevice) {
                consentDevice = it
            }
            ConsentRow("屏幕使用报告", "时长 / 解锁 / 分应用", TlIcons.Report, BrandViolet, Color(0x148B5CF6), consentUsage) {
                consentUsage = it
            }
            ConsentRow("通话统计", "次数 / 总时长，不含号码", TlIcons.Phone, BrandSky, Color(0x140EA5E9), consentCalls, last = true) {
                consentCalls = it
            }
            Spacer(Modifier.height(12.dp))
            PrimaryButton(
                text = "保存共享范围",
                onClick = { onSaveConsent(BuildConfig.HAS_MAP && consentLocation, consentDevice, consentUsage, consentCalls) },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy,
                loading = state.busy,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "对方授权给你的范围：" +
                    listOfNotNull(
                        "位置".takeIf { BuildConfig.HAS_MAP && state.partnerConsent.location },
                        "设备".takeIf { state.partnerConsent.device },
                        "使用".takeIf { state.partnerConsent.usage },
                        "通话".takeIf { state.partnerConsent.calls },
                    ).joinToString("、").ifBlank { "暂未授权" },
                style = TlType.secDesc,
                color = InkSoft,
            )
        }

        state.message?.let { Text(it, style = TlType.secDesc, color = BrandGreenInk) }
        state.error?.let { Text(it, style = TlType.secDesc, color = BrandRed) }

        if (!state.busy && state.pairId.isBlank()) {
            Text(
                "退出登录",
                style = TlType.button,
                color = InkSoft,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PillShape)
                    .glassSurface(PillShape, soft = true, shadowElevation = 2.dp)
                    .tapable(onLogout)
                    .padding(vertical = 12.dp),
            )
        }

        if (state.busy) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TlSpinner()
                Spacer(Modifier.width(8.dp))
                Text("处理中…", style = TlType.secDesc, color = InkSoft)
            }
        }
    }
}

/** 规范 `.tl-chip`：分段用胶囊，选中蓝青渐变白字 */
@Composable
private fun PairModeChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text,
        style = TlType.pill,
        color = if (selected) Color.White else InkSoft,
        modifier = Modifier
            .clip(PillShape)
            .then(
                if (selected) Modifier.background(Brush.linearGradient(listOf(BrandBlue, BrandSky)))
                else Modifier.glassSurface(PillShape, soft = true, shadowElevation = 2.dp),
            )
            .tapable(onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

/** 规范 `.tl-linkbtn`：蓝字小按钮 */
@Composable
private fun LinkText(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.clip(PillShape).tapable(onClick).padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = BrandBlue, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, style = TlType.pill, color = BrandBlue)
    }
}

/** 规范 `.tl-consent-row`：36dp 图标块 + 标题/说明 + 渐变开关 */
@Composable
private fun ConsentRow(
    title: String,
    desc: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    bg: Color,
    checked: Boolean,
    last: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(bg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(17.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = TlType.rowTitle, color = Ink, maxLines = 1)
            Spacer(Modifier.height(2.dp))
            Text(desc, style = TlType.secDesc, color = InkSoft, maxLines = 1)
        }
        Spacer(Modifier.width(10.dp))
        TlSwitch(checked = checked, onCheckedChange = onChange, mini = true)
    }
    if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(LineSoft))
}
