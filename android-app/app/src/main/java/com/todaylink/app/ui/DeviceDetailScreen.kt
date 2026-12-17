package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.BuildConfig
import com.todaylink.app.core.GeoUtils
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.net.DeviceStatusDto
import com.todaylink.app.net.DisplayLocationDto
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandGreenInk
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.BrandSky
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.Radius
import com.todaylink.app.ui.theme.TlType

/**
 * 「手机状态」详情页（规范 `DevicePanel`）。
 *
 * 版式：设备 chips → 设备头卡 → 硬件 / 存储（进度条）/ 电池 / 网络 / 蜂窝 五张分组卡
 * → 共享设备专属「当前定位」→ 页脚说明。
 * 未授权 / 未上报的类别整块不显示，不拿 0 冒充数据。
 */
@Composable
fun DeviceDetailScreen(
    partnerName: String,
    device: DeviceStatusDto?,
    /** 同一账号可能有多台手机在上报，这里可切换查看 */
    devices: List<DeviceStatusDto> = emptyList(),
    loading: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
) {
    // 默认看最近上报的那台；用户点了切换就固定看他选的那台
    var selectedId by remember { mutableStateOf("") }
    val list = devices.ifEmpty { listOfNotNull(device) }
    val current = list.firstOrNull { it.deviceId == selectedId }
        ?: list.firstOrNull { it.deviceId == device?.deviceId }
        ?: device
        ?: list.firstOrNull()

    Scaffold(
        topBar = {
            TlPanelHead(
                title = "手机状态",
                sub = "${partnerName.ifBlank { "对方" }} 的设备 · 实时上报",
                onBack = onBack,
            ) {
                if (loading) TlSpinner() else TlIconButton(TlIcons.Refresh, "刷新", onClick = onRefresh)
            }
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp, top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (current == null) {
                TodayCard {
                    EmptyState(
                        if (loading) "读取中…" else "对方还没有上报设备状态",
                        "对方开启设备状态共享后，这里会显示机型、电量与网络",
                        TlIcons.Phone,
                    )
                }
                return@Column
            }

            // ---- 设备切换 chips（规范 .tl-chips：圆点 + 机型） ----
            if (list.size > 1) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    list.forEach { item ->
                        val selected = item.deviceId == current.deviceId
                        Row(
                            Modifier
                                .clip(PillShape)
                                .then(
                                    if (selected) Modifier
                                        .background(Brush.linearGradient(listOf(BrandBlue, BrandSky)))
                                    else Modifier.glassSurface(PillShape, soft = true, shadowElevation = 2.dp),
                                )
                                .tapable { selectedId = item.deviceId }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .clip(PillShape)
                                    .background(
                                        if (selected) Color.White
                                        else if (item.role == "owner") BrandGreen else BrandSky,
                                    ),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                item.modelLabel.ifBlank { "未知设备" },
                                style = TlType.pill,
                                color = if (selected) Color.White else Ink,
                            )
                        }
                    }
                }
            }

            // ---- 设备头卡（规范 44dp 图标块 + 名称 + 角色胶囊） ----
            TodayCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(15.dp))
                            .background(Color(0xE6DBEAFE)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (current.modelLabel.contains("Pad", true)) TlIcons.Screen else TlIcons.Phone,
                            contentDescription = null,
                            tint = BrandBlue,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                current.modelLabel.ifBlank { "对方设备" },
                                style = TlType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold),
                                color = Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Spacer(Modifier.width(8.dp))
                            Pill(
                                if (current.role == "owner") "主设备" else "共享设备",
                                tone = if (current.role == "owner") PillTone.Green else PillTone.Gray,
                                dot = true,
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "${current.cpuName.ifBlank { "Android" }} · 最后上报 ${TimeUtils.dateTimeLabel(current.ts)}",
                            style = TlType.secDesc,
                            color = InkSoft,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // ---- 硬件 ----
            TodayCard {
                SectionTitle("硬件")
                InfoRow("型号", current.modelLabel.ifBlank { "—" }, icon = TlIcons.Phone, textual = true)
                InfoRow(
                    "处理器",
                    buildString {
                        append(current.cpuName.ifBlank { current.soc.ifBlank { "—" } })
                        if (current.cpuCores > 0) append(" · ${current.cpuCores} 核")
                    },
                    icon = TlIcons.Cpu,
                    textual = true,
                )
                if (current.soc.isNotBlank()) InfoRow("SoC", current.soc, textual = true)
                InfoRow("屏幕", resolutionLabel(current.screenW, current.screenH), icon = TlIcons.Screen)
                InfoRow("开机时长", uptimeLabel(current.uptimeMs), icon = TlIcons.Clock, textual = true, last = true)
            }

            // ---- 存储（规范 .tl-storebar 进度条） ----
            val total = current.storageTotalBytes
            val free = current.storageFreeBytes
            val used = (total - free).coerceAtLeast(0L)
            val usedPct = if (total > 0) ((used * 100) / total).toInt() else 0
            TodayCard {
                SectionTitle("存储", if (total > 0) "已用 $usedPct%" else null)
                StoreBar(usedPct / 100f)
                Spacer(Modifier.height(4.dp))
                InfoRow("剩余空间", if (total > 0) gb(free) else "—", icon = TlIcons.Storage)
                InfoRow("总容量", if (total > 0) gb(total) else "—")
                InfoRow("今日流量", GeoUtils.formatBytes(current.dataTodayBytes), icon = TlIcons.Activity)
                InfoRow("本月流量", GeoUtils.formatBytes(current.dataMonthBytes), last = true)
            }

            // ---- 电池 ----
            TodayCard {
                SectionTitle("电池")
                InfoRow(
                    "电量",
                    if (current.battery in 0..100) "${current.battery}%${if (current.charging) " ⚡" else ""}" else "—",
                    icon = TlIcons.Battery,
                    last = false,
                    valueColor = batteryColor(current.battery),
                )
                InfoRow("充电状态", if (current.charging) "充电中" else "未充电", icon = TlIcons.Bolt, textual = true)
                InfoRow(
                    "电池温度",
                    if (current.batteryTemp > 0f) "%.1f °C".format(current.batteryTemp) else "—",
                    valueColor = heatColor(current.batteryTemp),
                )
                InfoRow("省电模式", if (current.powerSave) "已开启" else "关闭", textual = true, last = true)
            }

            // ---- 网络 ----
            TodayCard {
                SectionTitle("网络")
                InfoRow("连接类型", GeoUtils.networkLabel(current.network), icon = TlIcons.Wifi, textual = true)
                // 两个 IP 分开写：内网地址只能说明连着蜂窝还是 WiFi，公网地址才看得出在哪个网络出口
                InfoRow("内网 IP", current.ipAddress.ifBlank { "—" }, icon = TlIcons.Link)
                InfoRow(
                    "公网 IP",
                    current.publicIp.ifBlank { "未获取" },
                    icon = TlIcons.Link,
                    textual = true,
                )
                InfoRow("蓝牙", if (current.bluetooth) "开启" else "关闭", icon = TlIcons.Link, textual = true)
                InfoRow(
                    "屏幕亮度",
                    percent(current.screenBrightness),
                    icon = TlIcons.Screen,
                    last = true,
                )
            }

            // ---- 蜂窝网络（只在真的有蜂窝字段时出现，不刷一整块「—」） ----
            if (current.cellularActive || current.cellularOperator.isNotBlank() ||
                current.cellularPlmn.isNotBlank()
            ) {
                TodayCard {
                    SectionTitle("蜂窝网络", "仅四项核心字段")
                    InfoRow("运营商", current.cellularOperator.ifBlank { "—" }, icon = TlIcons.Signal, textual = true)
                    if (current.cellularPlmn.isNotBlank()) InfoRow("PLMN", current.cellularPlmn)
                    if (current.cellularNetworkType.isNotBlank()) {
                        InfoRow("网络类型", current.cellularNetworkType, icon = TlIcons.Cellular, textual = true)
                    }
                    InfoRow(
                        "信号",
                        buildString {
                            if (current.cellularSignalLevel >= 0) append("${current.cellularSignalLevel}/4 格")
                            if (current.cellularSignalDbm > -1) {
                                if (isNotEmpty()) append(" · ")
                                append("${current.cellularSignalDbm} dBm")
                            }
                            if (isEmpty()) append("—")
                        },
                        icon = TlIcons.Signal,
                        textual = true,
                    )
                    InfoRow("漫游", if (current.cellularRoaming) "是" else "否", textual = true)
                    if (current.cellularSimState.isNotBlank()) {
                        InfoRow("SIM 状态", current.cellularSimState, textual = true)
                    }
                    // 漫游时 SIM 归属与当前注册网络可能不同，两个值不一样才额外列出来
                    if (current.cellularSimOperator.isNotBlank() &&
                        current.cellularSimOperator != current.cellularOperator
                    ) {
                        InfoRow("SIM 归属", current.cellularSimOperator, textual = true)
                    }
                }
            }

            /*
             * 「当前定位」只给主动开启展示的共享设备加这一栏。
             * 主设备 role=owner 恒不显示；数据来自独立展示表，仅作展示。
             */
            if (BuildConfig.HAS_MAP && current.role == "companion" && current.shareLocation) {
                DisplayLocationCard(current.displayLocation)
            }

            Text(
                // 状态每分钟一跳，满电充电时电量不变也有兜底
                "更新于 ${TimeUtils.dateTimeLabel(current.ts)} · 每分钟自动刷新\n数据由对方手机上报 · 未授权的类别整块隐藏，不会显示为 0",
                style = TlType.foot,
                color = InkFaint,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 规范 `.tl-storebar`：8dp 圆角轨道 + 蓝青渐变已用段 */
@Composable
private fun StoreBar(fraction: Float) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(PillShape)
            .background(Color(0x141F2937)),
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(8.dp)
                .clip(PillShape)
                .background(Brush.horizontalGradient(listOf(BrandBlue, BrandSky))),
        )
    }
}

/**
 * 共享设备专属的「当前定位」栏。
 * 用最低定位精度档采集，只显示坐标 / 精度 / 更新时间，不画地图、不进轨迹。
 */
@Composable
private fun DisplayLocationCard(point: DisplayLocationDto?) {
    TodayCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("当前定位", style = TlType.secTitle, color = Ink)
            Spacer(Modifier.width(7.dp))
            Pill("共享设备", tone = PillTone.Blue)
            Spacer(Modifier.weight(1f))
            Text("仅展示", style = TlType.secDesc, color = InkFaint)
        }
        Spacer(Modifier.height(2.dp))
        if (point == null) {
            InfoRow("状态", "暂未上报", last = true)
        } else {
            InfoRow("上报时间", TimeUtils.dateTimeLabel(point.ts), icon = TlIcons.Clock, last = false)
            InfoRow("纬度", "%.5f".format(point.lat), icon = TlIcons.Place)
            InfoRow("经度", "%.5f".format(point.lon))
            InfoRow(
                "精度",
                if (point.accuracy > 0) "±%.0f m".format(point.accuracy) else "—",
                icon = TlIcons.Target,
            )
            InfoRow("定位来源", if (point.provider.contains("gps", true)) "GPS" else "网络定位", textual = true, last = true)
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(Radius.chipShape)
                .background(BrandBlue.copy(alpha = 0.07f))
                .padding(horizontal = 11.dp, vertical = 9.dp),
        ) {
            Text(
                "共享设备的位置只作展示，不参与定位仲裁；主设备永远不会出现此卡片。",
                style = TlType.secDesc,
                color = InkSoft,
            )
        }
    }
}

private fun batteryColor(level: Int): Color = when {
    level < 0 -> InkSoft
    level <= 20 -> BrandRed
    level <= 50 -> Color(0xFFF59E0B)
    else -> BrandGreenInk
}

private fun percent(value: Int): String = if (value in 0..100) "$value%" else "—"

private fun gb(bytes: Long): String = "%.1f GB".format(bytes / 1_073_741_824.0)

/** 对方设备上报的开机时长；没上报就显示「—」，不再拿本机数据占位 */
private fun uptimeLabel(ms: Long): String {
    if (ms <= 0L) return "—"
    val totalMinutes = ms / 60_000L
    val days = totalMinutes / 1440
    val hours = (totalMinutes % 1440) / 60
    val minutes = totalMinutes % 60
    return when {
        days > 0 -> "${days}天${hours}小时"
        hours > 0 -> "${hours}小时${minutes}分"
        else -> "${minutes}分钟"
    }
}

/** 对方设备上报的屏幕分辨率 */
private fun resolutionLabel(w: Int, h: Int): String =
    if (w > 0 && h > 0) "$w × $h" else "—"

/** 电池温度：35℃ 以下正常，40℃ 以上偏热 */
private fun heatColor(temp: Float): Color = when {
    temp <= 0f -> InkSoft
    temp >= 42f -> BrandRed
    temp >= 38f -> Color(0xFFF59E0B)
    else -> BrandGreenInk
}
