package com.todaylink.app.track

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import androidx.core.content.ContextCompat
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.CallStatsEntity

class CallStatsCollector(private val context: Context) {

    fun hasPermission(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_CALL_LOG,
    ) == PackageManager.PERMISSION_GRANTED

    /**
     * 读取指定日期的通话记录并汇总。默认不保存号码与内容。
     * 返回 null 表示没有权限或系统拒绝（非默认拨号应用在部分 ROM 上会返回空/抛异常）。
     */
    fun collect(date: String = TimeUtils.today()): CallStatsEntity? {
        if (!hasPermission()) return null
        val start = TimeUtils.startOfDay(date)
        val end = minOf(System.currentTimeMillis(), TimeUtils.endOfDay(date))

        return try {
            val cursor = context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.TYPE, CallLog.Calls.DURATION),
                "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} <= ?",
                arrayOf(start.toString(), end.toString()),
                null,
            ) ?: return CallStatsEntity(date, 0, 0, 0, 0L)

            cursor.use { c ->
                var incoming = 0
                var outgoing = 0
                var missed = 0
                var totalMs = 0L
                while (c.moveToNext()) {
                    val type = c.getInt(0)
                    val durationSec = c.getLong(1)
                    when (type) {
                        CallLog.Calls.INCOMING_TYPE -> {
                            incoming += 1
                            totalMs += durationSec * 1000
                        }
                        CallLog.Calls.OUTGOING_TYPE -> {
                            outgoing += 1
                            totalMs += durationSec * 1000
                        }
                        CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> missed += 1
                    }
                }
                CallStatsEntity(date, incoming, outgoing, missed, totalMs, uploaded = false)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }
}
