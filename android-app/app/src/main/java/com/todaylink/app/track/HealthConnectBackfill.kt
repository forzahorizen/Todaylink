package com.todaylink.app.track

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 升包后「今日移动」精确回溯：从系统健康 App（Health Connect）读「今天 0 点以来」的步数，
 * 回灌进 DailySteps 的基线，使首页数字立刻等于升包前已走的步数，而不是从 App 启动那刻算起。
 *
 * 前置：设备必须带 Health Connect（Android 14+ 系统模块；Android 9-13 需装 Health Connect App）。
 * 中国定制 ROM 可能没预置 —— getSdkStatus 会返回 SDK_UNAVAILABLE，此时整条链路优雅降级：
 * 不崩溃，首页仍按「App 启动后计步」显示（诚实结果，只是升包当天少了启动前的那段）。
 */
object HealthConnectBackfill {
    /** 要申请的权限集合：只读今日步数 */
    val PERMISSIONS: Set<String> = setOf(HealthPermission.getReadPermission(StepsRecord::class))

    /** Health Connect 是否可用（设备带框架且已就绪） */
    fun isAvailable(context: Context): Boolean =
        runCatching { HealthConnectClient.getSdkStatus(context) }
            .getOrDefault(HealthConnectClient.SDK_UNAVAILABLE) == HealthConnectClient.SDK_AVAILABLE

    /**
     * 是否已授予读步数权限。
     *
     * 实测 vivo / Android16 的坑：用户在授权弹窗点「允许」只写进 PackageManager，
     * Health Connect 模块自己的授权存储是空的 —— getGrantedPermissions() 恒返回空集，
     * 只信它就会陷入「每次进 App 都要再授权一次」的死循环。
     * 所以这里查两层：HC 存储没有就查 PM 运行时权限，PM 已授即视为已授权，
     * 直接放行去读数据（读取成败由 readRecords 的 runCatching 兜底）。
     */
    suspend fun isGranted(context: Context): Boolean {
        if (!isAvailable(context)) return false
        val client = runCatching { HealthConnectClient.getOrCreate(context) }.getOrNull() ?: return false
        val hc = runCatching { client.permissionController.getGrantedPermissions() }.getOrDefault(emptySet())
        if (hc.containsAll(PERMISSIONS)) return true
        val pm = PERMISSIONS.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        android.util.Log.i("TodayLinkHC", "isGranted hc=$hc pm=$pm")
        return pm
    }

    /**
     * 读「今天 0 点 ~ 现在」的步数总和。
     * 未授权/不可用/出错一律返回 null（调用方据此降级，不抛异常）。
     */
    suspend fun readTodaySteps(context: Context): Int? {
        if (!isGranted(context)) return null
        val client = runCatching { HealthConnectClient.getOrCreate(context) }.getOrNull() ?: return null
        val zone = ZoneId.systemDefault()
        val start = LocalDateTime.now(zone).toLocalDate().atStartOfDay(zone).toInstant()
        val end = Instant.now()
        return runCatching {
            val resp = client.readRecords(
                ReadRecordsRequest(
                    recordType = StepsRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                ),
            )
            val sum = resp.records.sumOf { it.count }
            android.util.Log.i("TodayLinkHC", "readTodaySteps records=${resp.records.size} sum=$sum range=$start..$end")
            sum.toInt()
        }.onFailure { android.util.Log.i("TodayLinkHC", "readTodaySteps FAILED: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull()
    }
}
