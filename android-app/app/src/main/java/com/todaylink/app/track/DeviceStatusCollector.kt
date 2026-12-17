package com.todaylink.app.track

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import android.os.Process
import android.os.StatFs
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.DeviceStatusEntity
import java.time.LocalDate
import java.time.ZoneId

class DeviceStatusCollector(private val context: Context) {

    fun collect(): DeviceStatusEntity {
        val now = System.currentTimeMillis()

        val battery = runCatching {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        }.getOrDefault(-1)

        val charging = runCatching {
            @Suppress("DEPRECATION")
            val intent: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        }.getOrDefault(false)

        val network = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            when {
                caps == null -> "离线"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
                else -> "其他"
            }
        }.getOrDefault("未知")

        val storageFree = runCatching {
            StatFs(Environment.getDataDirectory().absolutePath).availableBytes
        }.getOrDefault(0L)

        val traffic = collectTraffic()

        // 手机状态详情页要用的字段
        val screenBrightness = runCatching {
            android.provider.Settings.System.getInt(
                context.contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
            )
        }.getOrDefault(-1)

        val volume = runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) * 100 / max
        }.getOrDefault(-1)

        val bluetooth = runCatching {
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            adapter?.isEnabled == true
        }.getOrDefault(false)

        val powerSave = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.isPowerSaveMode
        }.getOrDefault(false)

        val cpuCores = runCatching { Runtime.getRuntime().availableProcessors() }.getOrDefault(0)
        // 机型 / 芯片：上一版读 /proc/cpuinfo 的 Hardware 行，ARM64 上这行不存在，
        // 所以 CPU 一直显示「未知」。改用 Build 官方字段（见 DeviceInfo）。
        val cpuName = DeviceInfo.soc()
        val brand = DeviceInfo.brand()
        val model = DeviceInfo.model()
        val uptimeMs = DeviceInfo.uptimeMs()
        val (screenW, screenH) = DeviceInfo.screenSize(context)
        val batteryTemp = DeviceInfo.batteryTemp(context)

        val storageTotal = runCatching {
            StatFs(Environment.getDataDirectory().absolutePath).totalBytes
        }.getOrDefault(0L)

        val ip = runCatching {
            val interfaces = java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
            interfaces.asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses?.toList()?.asSequence() ?: emptySequence() }
                .firstOrNull { !it.isLoopbackAddress && it.hostAddress?.contains('.') == true }
                ?.hostAddress.orEmpty()
        }.getOrDefault("")

        // 1.0.15：蜂窝网络详情走独立通道。上面 network 那一列（WiFi / 移动网络 / 离线）
        // 和它的脱敏、展示映射保持原样，这里不参与、不覆盖、不改写。
        val cellular = runCatching { CellularInfo.collect(context) }
            .getOrDefault(CellularInfo.Snapshot())

        return DeviceStatusEntity(
            ts = now,
            battery = battery,
            charging = charging,
            network = network,
            dataTodayBytes = traffic.today,
            dataMonthBytes = traffic.month,
            storageFreeBytes = storageFree,
            dataAvailable = traffic.available,
            screenBrightness = screenBrightness,
            volume = volume,
            bluetooth = bluetooth,
            powerSave = powerSave,
            cpuName = cpuName,
            cpuCores = cpuCores,
            storageTotalBytes = storageTotal,
            ipAddress = ip,
            brand = brand,
            model = model,
            soc = cpuName,
            uptimeMs = uptimeMs,
            screenW = screenW,
            screenH = screenH,
            batteryTemp = batteryTemp,
            cellularActive = cellular.active,
            cellularOperator = cellular.operator,
            cellularPlmn = cellular.plmn,
            cellularNetworkType = cellular.networkType,
            cellularSignalDbm = cellular.signalDbm,
            cellularSignalLevel = cellular.signalLevel,
            cellularRoaming = cellular.roaming,
            cellularSimState = cellular.simState,
            cellularSimOperator = cellular.simOperator,
        )
    }

    private data class Traffic(val today: Long, val month: Long, val available: Boolean)

    /** 不可变缓存快照：值和采样时刻一次写入，避免并发读到「新时间戳 + 旧值」 */
    private data class TrafficCache(val traffic: Traffic, val at: Long)

    private fun collectTraffic(): Traffic {
        // 流量要走 NetworkStatsManager 查系统历史桶，是这一堆采集里最贵的一项。
        // 状态刷新已经从 15 分钟一次提到 1 分钟一次，这里不缓存的话等于把
        // 系统统计接口的调用量放大 15 倍，而流量数字 5 分钟内根本看不出变化。
        val now = System.currentTimeMillis()
        cachedTraffic?.let { snapshot ->
            if (now - snapshot.at < TRAFFIC_TTL_MS) return snapshot.traffic
        }
        if (!hasUsageAccess()) return Traffic(0L, 0L, false)
        return try {
            val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            val zone = ZoneId.of("Asia/Shanghai")
            val todayStart = TimeUtils.startOfDay(TimeUtils.today())
            val monthStart = LocalDate.now(zone).withDayOfMonth(1)
                .atStartOfDay(zone).toInstant().toEpochMilli()

            val today = sumTraffic(nsm, todayStart, now)
            val month = sumTraffic(nsm, monthStart, now)
            val traffic = Traffic(today, month, true)
            // 单个不可变对象一次写入：多处 new DeviceStatusCollector 并发调用时
            // 不会再把「新时间戳」和「旧值」拼在一起读出来（E-A25）
            cachedTraffic = TrafficCache(traffic, now)
            traffic
        } catch (_: Exception) {
            Traffic(0L, 0L, false)
        }
    }

    @Suppress("DEPRECATION")
    private fun sumTraffic(nsm: NetworkStatsManager, start: Long, end: Long): Long {
        var total = 0L
        for (type in listOf(ConnectivityManager.TYPE_MOBILE, ConnectivityManager.TYPE_WIFI)) {
            val bucket: NetworkStats.Bucket = nsm.querySummaryForDevice(type, null, start, end)
            total += bucket.rxBytes + bucket.txBytes
        }
        return total
    }

    private fun hasUsageAccess(): Boolean = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    private companion object {
        /** 流量统计缓存有效期：数字 5 分钟内看不出变化，没必要每分钟重算 */
        const val TRAFFIC_TTL_MS = 5 * 60_000L

        @Volatile private var cachedTraffic: TrafficCache? = null
    }
}
