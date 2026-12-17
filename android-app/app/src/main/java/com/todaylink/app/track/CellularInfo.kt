package com.todaylink.app.track

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.CellInfo
import android.telephony.CellSignalStrength
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 安卓端蜂窝网络详细信息（1.0.15）。
 *
 * 与原来的 `network` 字段是**两条互不干扰的通道**：
 * - `network` 仍由 DeviceStatusCollector 采集（WiFi / 移动网络 / 离线），上传前经
 *   Sanitizer.networkLabel 归一成 wifi / cellular / none，展示时经 GeoUtils.networkLabel
 *   映射成中文。**这几处逻辑一个字都不改**；
 * - 本文件只负责新增的蜂窝详情：精确运营商、PLMN、制式、信号、漫游、SIM 状态。
 *
 * 精确运营商名称以 PLMN（MCC+MNC）映射为准：getNetworkOperatorName() 在双卡、漫游、
 * 虚拟运营商、无 SIM 时经常返回英文简称、"CHINA MOBILE"、漫游地网络名甚至空串，
 * 直接用它给不出稳定的「中国移动」。映射表未覆盖时再用系统名做兜底归一化。
 *
 * 所有系统调用一律 runCatching：READ_PHONE_STATE 没授权、无 SIM、厂商 ROM 抛
 * SecurityException 时只影响新增字段，绝不能让整条状态采集失败。
 */
object CellularInfo {

    data class Snapshot(
        /** 当前数据是否走蜂窝（不代表有 SIM，也可能只是 WiFi 未连接） */
        val active: Boolean = false,
        /** 精确运营商名称，如「中国移动」 */
        val operator: String = "",
        /** 当前注册网络的 MCC+MNC，如 46000 */
        val plmn: String = "",
        /** 网络制式：5G NR / 4G LTE / 3G HSPA ... */
        val networkType: String = "",
        /** 信号强度 dBm，-1 = 拿不到 */
        val signalDbm: Int = -1,
        /** 0~4 格，-1 = 拿不到 */
        val signalLevel: Int = -1,
        val roaming: Boolean = false,
        /** READY / ABSENT / PIN_REQUIRED ... */
        val simState: String = "",
        /** SIM 归属运营商（漫游时可能与 operator 不同） */
        val simOperator: String = "",
    )

    fun collect(context: Context): Snapshot {
        val active = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        }.getOrDefault(false)

        val tm = runCatching {
            context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        }.getOrNull() ?: return Snapshot(active = active)

        val canReadPhone = ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED

        // PLMN：当前注册网络（漫游时是漫游地网络），getNetworkOperator 不需要权限
        val plmn = runCatching { tm.networkOperator.orEmpty() }.getOrDefault("")
            .filter { it.isDigit() }.take(6)
        val systemName = runCatching { tm.networkOperatorName.orEmpty() }.getOrDefault("")
            .trim().take(32)

        // SIM 归属：漫游时与当前网络不同，单独留一列，便于判断「卡是谁家的」
        val simPlmn = if (canReadPhone) {
            runCatching { tm.simOperator.orEmpty() }.getOrDefault("")
                .filter { it.isDigit() }.take(6)
        } else ""
        val simSystemName = runCatching { tm.simOperatorName.orEmpty() }.getOrDefault("")
            .trim().take(32)

        val dataNetworkType = if (canReadPhone) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    tm.dataNetworkType
                } else {
                    @Suppress("DEPRECATION")
                    tm.networkType
                }
            }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)
        } else TelephonyManager.NETWORK_TYPE_UNKNOWN

        val roaming = if (canReadPhone) {
            runCatching { tm.isNetworkRoaming }.getOrDefault(false)
        } else false

        // SignalStrength.getDbm() 是隐藏 API：真机（vivo Android 16）日志里
        // 「hiddenapi … getDbm() … using reflection: denied」，反射被系统拦下，信号恒为 -1。
        // 改走公开通道：API 29+ 的 getCellSignalStrengths() → CellSignalStrength.getDbm()
        // 是公开 API，不受 hiddenapi 限制；多卡取最强的一路。
        // API 28 及更早仍只取 level，dbm 留 -1（界面显示「—」）。
        var dbm = -1
        var level = -1
        var cellsCount = 0
        var infosCount = 0
        if (canReadPhone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val strength = tm.signalStrength
                if (strength != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val cells = runCatching {
                            @Suppress("UNCHECKED_CAST")
                            strength.cellSignalStrengths as List<CellSignalStrength>
                        }.getOrDefault(emptyList())
                        cellsCount = cells.size
                        for (cell in cells) {
                            val d = runCatching { cell.dbm }.getOrDefault(-1)
                            if (d in -140..-40 && d > dbm) dbm = d
                        }
                    }
                    level = runCatching {
                        strength.javaClass.getMethod("getLevel").invoke(strength) as? Int ?: -1
                    }.getOrDefault(-1)
                }
            }
        }
        // 厂商兜底：vivo Android 16 实测 getCellSignalStrengths() 返回空，
        // 但 dumpsys telephony.registry 里 mCellInfo 有注册小区和真实 ssRsrp。
        // 改从公开的 getAllCellInfo() 取注册小区的 dBm（需 ACCESS_FINE_LOCATION，已授予）。
        if (dbm == -1 && canReadPhone) {
            val infos: List<CellInfo> = runCatching {
                @Suppress("UNCHECKED_CAST")
                tm.allCellInfo as List<CellInfo>
            }.getOrDefault(emptyList())
            infosCount = infos.size
            for (info in infos) {
                if (!runCatching { info.isRegistered }.getOrDefault(false)) continue
                val d = runCatching { info.cellSignalStrength.dbm }.getOrDefault(-1)
                if (d in -140..-40 && d > dbm) dbm = d
            }
        }
        Log.d("CellularInfo", "dbm=$dbm level=$level cells=$cellsCount cellInfos=$infosCount")

        val simState = runCatching { simStateLabel(tm.simState) }.getOrDefault("")

        return Snapshot(
            active = active,
            operator = operatorName(plmn, systemName, simSystemName),
            plmn = plmn,
            networkType = networkTypeLabel(dataNetworkType),
            signalDbm = dbm,
            signalLevel = level,
            roaming = roaming,
            simState = simState,
            simOperator = operatorName(simPlmn, simSystemName, ""),
        )
    }

    /** PLMN 优先，未覆盖时用系统名归一化；都拿不到就返回空串（界面显示「—」） */
    private fun operatorName(plmn: String, systemName: String, fallbackName: String): String {
        val mapped = PLMN_NAMES[plmn]
        if (!mapped.isNullOrBlank()) return mapped
        // 460 开头但表里没有的号段（新号段 / MVNO），按 MNC 大类兜底，
        // 至少能给出「中国移动 / 中国联通 / 中国电信 / 中国广电」这一层的精确归属
        if (plmn.startsWith("460") && plmn.length >= 5) {
            val mnc = plmn.substring(3, 5)
            val byMnc = when (mnc) {
                "00", "02", "04", "07", "08", "13", "18", "20", "28", "31", "38" -> "中国移动"
                "01", "06", "09", "10", "22", "26" -> "中国联通"
                "03", "05", "11", "12", "21" -> "中国电信"
                "15", "16" -> "中国广电"
                else -> ""
            }
            if (byMnc.isNotEmpty()) return byMnc
        }
        return normalizeSystemName(systemName).ifBlank { normalizeSystemName(fallbackName) }
    }

    /** 系统返回的英文名 / 别称 → 统一中文名 */
    private fun normalizeSystemName(raw: String): String {
        if (raw.isBlank()) return ""
        val s = raw.trim()
        return when {
            s.contains("中国移动") || s.contains("CHINA MOBILE", true) ||
                s.contains("CMCC", true) -> "中国移动"
            s.contains("中国联通") || s.contains("CHINA UNICOM", true) ||
                s.contains("UNICOM", true) -> "中国联通"
            s.contains("中国电信") || s.contains("CHINA TELECOM", true) ||
                s.contains("CTNET", true) -> "中国电信"
            s.contains("中国广电") || s.contains("CHINA BROADNET", true) ||
                s.contains("CBNET", true) -> "中国广电"
            else -> s
        }
    }

    /** PLMN → 中文运营商（中国大陆常见号段） */
    private val PLMN_NAMES: Map<String, String> = mapOf(
        // 中国移动
        "46000" to "中国移动", "46002" to "中国移动", "46007" to "中国移动",
        "46008" to "中国移动", "46013" to "中国移动", "46018" to "中国移动",
        "46020" to "中国移动", "46028" to "中国移动", "46031" to "中国移动",
        "46038" to "中国移动", "46004" to "中国移动", "46052" to "中国移动",
        // 中国联通
        "46001" to "中国联通", "46006" to "中国联通", "46009" to "中国联通",
        "46010" to "中国联通", "46022" to "中国联通", "46026" to "中国联通",
        // 中国电信
        "46003" to "中国电信", "46005" to "中国电信", "46011" to "中国电信",
        "46012" to "中国电信", "46021" to "中国电信",
        // 中国广电
        "46015" to "中国广电", "46016" to "中国广电",
        // MVNO 号段（6 位 PLMN：460 + 3 位 MNC）。归属按 MNC 分配段归类，
        // 拿不准时宁可交给系统名兜底，也不要硬猜一个错的运营商名。
        "460170" to "中国移动虚拟运营商", "460171" to "中国联通虚拟运营商",
        "460172" to "中国电信虚拟运营商", "460173" to "中国移动虚拟运营商",
        "460174" to "中国联通虚拟运营商", "460175" to "中国电信虚拟运营商",
    )

    @Suppress("DEPRECATION")
    private fun networkTypeLabel(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
        TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "WiFi 通话 (IWLAN)"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "3G HSPA+"
        TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSDPA -> "3G HSPA"
        TelephonyManager.NETWORK_TYPE_UMTS -> "3G UMTS"
        TelephonyManager.NETWORK_TYPE_EVDO_0,
        TelephonyManager.NETWORK_TYPE_EVDO_A,
        TelephonyManager.NETWORK_TYPE_EVDO_B,
        TelephonyManager.NETWORK_TYPE_EHRPD -> "3G EVDO"
        TelephonyManager.NETWORK_TYPE_CDMA,
        TelephonyManager.NETWORK_TYPE_1xRTT -> "2G CDMA"
        TelephonyManager.NETWORK_TYPE_EDGE -> "2G EDGE"
        TelephonyManager.NETWORK_TYPE_GPRS -> "2G GPRS"
        TelephonyManager.NETWORK_TYPE_GSM -> "2G GSM"
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "3G TD-SCDMA"
        else -> if (type == TelephonyManager.NETWORK_TYPE_UNKNOWN) "未知" else "其他 ($type)"
    }

    private fun simStateLabel(state: Int): String = when (state) {
        TelephonyManager.SIM_STATE_ABSENT -> "ABSENT"
        TelephonyManager.SIM_STATE_PIN_REQUIRED -> "PIN_REQUIRED"
        TelephonyManager.SIM_STATE_PUK_REQUIRED -> "PUK_REQUIRED"
        TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "NETWORK_LOCKED"
        TelephonyManager.SIM_STATE_READY -> "READY"
        TelephonyManager.SIM_STATE_NOT_READY -> "NOT_READY"
        TelephonyManager.SIM_STATE_PERM_DISABLED -> "PERM_DISABLED"
        TelephonyManager.SIM_STATE_CARD_IO_ERROR -> "CARD_IO_ERROR"
        TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "CARD_RESTRICTED"
        else -> "UNKNOWN ($state)"
    }
}
