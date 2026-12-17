package com.todaylink.app.track

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.File

/**
 * 机型 / 芯片 / 开机时长 / 分辨率 / 电池温度。
 *
 * 上一版只读 /proc/cpuinfo 的 "Hardware" 行，ARM64 的 Android 上这行根本不存在
 * （只有 processor / CPU part 之类），所以手机状态页的 CPU 一直显示「未知」。
 * 这里改成以 Build 里的官方字段为主、/proc/cpuinfo 为辅：
 *   - Android 12+（API 31）有 Build.SOC_MODEL / SOC_MANUFACTURER，最准确；
 *   - 老系统退回 Build.HARDWARE（qcom / kirin990 / mt6877…），再退回 Build.BOARD；
 *   - 实在拿不到就用 /proc/cpuinfo 的 CPU part 拼一个「4×A78+4×A55」。
 */
object DeviceInfo {

    /** 厂商名（HUAWEI / vivo / Xiaomi） */
    fun brand(): String = Build.MANUFACTURER.orEmpty().trim().ifBlank {
        Build.BRAND.orEmpty().trim()
    }.take(32)

    /** 具体型号（NOP-AN00 / device-model） */
    fun model(): String = Build.MODEL.orEmpty().trim().take(48)

    /** 品牌 + 型号，用于设备列表里的展示 */
    fun modelLabel(): String = listOf(brand(), model())
        .filter { it.isNotBlank() }
        .joinToString(" ")
        .ifBlank { "安卓手机" }

    /** 芯片型号：SOC_MODEL → HARDWARE → BOARD → cpuinfo 核心组合 */
    fun soc(): String {
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.orEmpty().trim()
        } else {
            ""
        }
        if (socModel.isNotBlank()) return socModel.take(48)

        val hardware = Build.HARDWARE.orEmpty().trim()
        // "qcom"/"mtk"/"exynos" 这类太笼统，配上主板名更有辨识度
        val board = Build.BOARD.orEmpty().trim()
        val combined = when {
            hardware.isBlank() -> board
            board.isBlank() || board.equals(hardware, true) -> hardware
            GENERIC_HARDWARE.any { hardware.equals(it, true) } -> "$hardware ($board)"
            else -> hardware
        }
        if (combined.isNotBlank()) return combined.take(48)

        return cpuCoreSummary().take(48)
    }

    /**
     * 从 /proc/cpuinfo 的 "CPU part" 统计核心构成，例如 "4×A78+4×A55"。
     * 读不到就返回空串（部分 ROM 会限制 /proc 读取）。
     */
    fun cpuCoreSummary(): String {
        val parts = runCatching {
            File("/proc/cpuinfo").readLines()
                .filter { it.startsWith("CPU part") }
                .mapNotNull { line ->
                    val hex = line.substringAfter(':').trim().removePrefix("0x")
                    hex.toIntOrNull(16)
                }
        }.getOrDefault(emptyList())

        if (parts.isEmpty()) return ""

        val names = parts.map { CORE_NAMES[it] ?: "核心" }
        return names.groupingBy { it }.eachCount()
            .entries
            .sortedByDescending { it.value }
            .joinToString("+") { "${it.value}×${it.key}" }
    }

    /** 本次开机到现在的时长（不依赖开机广播，卸载重装也能算对） */
    fun uptimeMs(): Long = SystemClock.elapsedRealtime()

    /** 屏幕物理分辨率（优先取真实分辨率，取不到退回系统 displayMetrics） */
    fun screenSize(context: Context): Pair<Int, Int> {
        val fromWindow = runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }.getOrNull()
        if (fromWindow != null && fromWindow.first > 0 && fromWindow.second > 0) return fromWindow

        val dm = context.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /** 电池温度（℃）：系统给的是 0.1℃ 为单位，取不到返回 0 */
    fun batteryTemp(context: Context): Float = runCatching {
        @Suppress("DEPRECATION")
        val intent: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        if (tenths == Int.MIN_VALUE) 0f else tenths / 10f
    }.getOrDefault(0f)

    private val GENERIC_HARDWARE = listOf("qcom", "mtk", "mt", "exynos", "samsung", "kirin")

    /** /proc/cpuinfo 的 CPU part 编号 → 常见核心名（够覆盖主流 ARM 平台） */
    private val CORE_NAMES = mapOf(
        0xd03 to "A53",
        0xd04 to "A35",
        0xd05 to "A55",
        0xd06 to "A65",
        0xd07 to "A57",
        0xd08 to "A72",
        0xd09 to "A73",
        0xd0a to "A75",
        0xd0b to "A76",
        0xd0c to "N1",
        0xd0d to "A77",
        0xd0e to "A76AE",
        0xd40 to "V8.2",
        0xd41 to "A78",
        0xd42 to "A78AE",
        0xd44 to "X1",
        0xd46 to "A510",
        0xd47 to "A710",
        0xd48 to "X2",
        0xd49 to "N2",
        0xd4a to "E1",
        0xd4b to "A78C",
        0xd4d to "A715",
        0xd4e to "X3",
        0xd4f to "A720",
        0xd80 to "A520",
        0xd81 to "A720",
        0xd82 to "X4",
        0xd84 to "X4",
        0xd85 to "X925",
        0xd87 to "A725",
        0xd88 to "A725",
    )
}
