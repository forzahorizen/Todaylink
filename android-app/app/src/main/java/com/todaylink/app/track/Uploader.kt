package com.todaylink.app.track

import android.content.Context
import android.util.Log
import com.todaylink.app.BuildConfig
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.RuntimeHealthRecorder
import com.todaylink.app.core.TimeUtils
import com.todaylink.app.data.AppDatabase
import com.todaylink.app.data.LocationRepository
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.BatchRequest
import com.todaylink.app.net.CallsRequest
import com.todaylink.app.net.DeviceStatusRequest
import com.todaylink.app.net.PointDto
import com.todaylink.app.net.StayDto
import com.todaylink.app.net.StayEventDto
import com.todaylink.app.net.StayEventsRequest
import com.todaylink.app.net.TripDto

class Uploader(private val context: Context) {

    private val repo = LocationRepository(AppDatabase.get(context))
    private val api = ApiClient(context)
    private val prefs = AppPrefs(context)

    /** 后台稳定性只统计上传结果，不触碰任何上传内容；每次业务请求结束调用一次。 */
    private fun recordUpload(success: Boolean) {
        RuntimeHealthRecorder.onUploadAttempt(context, success)
    }

    /**
     * 上传所有待同步数据；返回是否全部成功（单条失败保留标记，下轮重试）。
     *
     * 判成功不能只看 Result.success：服务端参数校验 / 配额 / 限流会回 HTTP 2xx +
     * {"ok":false}，rawRequest 只在非 2xx 时抛异常，Result 仍是 success。必须再读一次
     * 响应里的 ok，否则本机点位 / 行程 / 停留 / 事件 / 状态会被永久标记已上传、
     * 再不重传（E-A01）。这里直接基于 ApiClient 已经反序列化好的 BasicResponse.ok
     * 判断，不依赖 ApiClient 侧是否改动。
     */
    suspend fun uploadPending(): Boolean {
        val settings = prefs.current()
        if (settings.token.isBlank() || settings.userId.isBlank()) return false

        var allOk = true

        val points = repo.unuploadedPoints(300)
        val trips = repo.unuploadedTrips(100)
        val stays = repo.unuploadedStays(100)

        if (points.isNotEmpty() || trips.isNotEmpty() || stays.isNotEmpty()) {
            val request = BatchRequest(
                points = points.map {
                    PointDto(
                        id = it.id,
                        ts = it.ts,
                        lat = it.lat,
                        lon = it.lon,
                        accuracy = it.accuracy,
                        speed = it.speed,
                        bearing = it.bearing,
                        provider = it.provider,
                        steps = it.steps,
                        moving = it.moving,
                    )
                },
                trips = trips.map {
                    TripDto(
                        id = it.id,
                        startTs = it.startTs,
                        endTs = it.endTs,
                        distanceM = it.distanceM,
                        durationMs = it.durationMs,
                        mode = it.mode,
                        polyline = it.polyline,
                    )
                },
                stays = stays.map {
                    StayDto(
                        id = it.id,
                        arrivalTs = it.arrivalTs,
                        departureTs = it.departureTs,
                        lat = it.lat,
                        lon = it.lon,
                        radiusM = it.radiusM,
                        address = it.address,
                    )
                },
            )

            api.uploadBatch(request)
                .onSuccess { resp ->
                    recordUpload(resp.ok)
                    if (resp.ok) {
                        repo.markPointsUploaded(points.map { p -> p.id })
                        repo.markTripsUploaded(trips.map { t -> t.id })
                        repo.markStaysUploaded(stays.map { s -> s.id })
                    } else {
                        allOk = false
                        Log.w(TAG, "batch rejected by server (ok=false), keep pending: ${resp.message}")
                    }
                }
                .onFailure { recordUpload(false); allOk = false }
        }

        /*
         * 到达 / 离开事件的补传。
         *
         * 正常路径是 TrackingService 判定完**立刻**调 uploadStayEventsNow()，
         * 这里只是兜底：当时没网、服务端 5xx、或者进程在发送前被杀。
         * 服务端按 id 幂等（INSERT OR IGNORE），重复上报不会产生两条。
         */
        val stayEvents = repo.unuploadedStayEvents(50)
        if (stayEvents.isNotEmpty()) {
            api.uploadStayEvents(
                StayEventsRequest(
                    stayEvents.map {
                        StayEventDto(
                            id = it.id,
                            ts = it.ts,
                            kind = it.kind,
                            stayKey = it.stayKey,
                            lat = it.lat,
                            lon = it.lon,
                            radiusM = it.radiusM,
                            address = it.address,
                            durationMs = it.durationMs,
                            reason = it.reason,
                        )
                    },
                ),
            ).onSuccess { resp ->
                recordUpload(resp.ok)
                if (resp.ok) {
                    repo.markStayEventsUploaded(stayEvents.map { e -> e.id })
                } else {
                    allOk = false
                    Log.w(TAG, "stay events rejected (ok=false): ${resp.message}")
                }
            }.onFailure { recordUpload(false); allOk = false }
        }

        repo.unuploadedDeviceStatus(20).forEach { item ->
            api.postDeviceStatus(
                DeviceStatusRequest(
                    battery = item.battery,
                    charging = item.charging,
                    network = Sanitizer.networkLabel(item.network),
                    dataTodayBytes = item.dataTodayBytes,
                    dataMonthBytes = item.dataMonthBytes,
                    storageFreeBytes = item.storageFreeBytes,
                    screenBrightness = item.screenBrightness,
                    volume = item.volume,
                    bluetooth = item.bluetooth,
                    powerSave = item.powerSave,
                    cpuName = item.cpuName,
                    cpuCores = item.cpuCores,
                    storageTotalBytes = item.storageTotalBytes,
                    ipAddress = item.ipAddress,
                    // 多设备：带上 deviceId，服务端按手机分开存，两台手机不再互相覆盖
                    deviceId = settings.deviceId,
                    deviceName = settings.deviceName.ifBlank { "安卓手机" },
                    brand = item.brand,
                    model = item.model,
                    soc = item.soc,
                    uptimeMs = item.uptimeMs,
                    screenW = item.screenW,
                    screenH = item.screenH,
                    batteryTemp = item.batteryTemp,
                    // 1.0.15：蜂窝详情独立通道随状态一起上行。
                    // network 字段仍走上面的 Sanitizer.networkLabel，不受影响。
                    cellularActive = item.cellularActive,
                    cellularOperator = item.cellularOperator,
                    cellularPlmn = item.cellularPlmn,
                    cellularNetworkType = item.cellularNetworkType,
                    cellularSignalDbm = item.cellularSignalDbm,
                    cellularSignalLevel = item.cellularSignalLevel,
                    cellularRoaming = item.cellularRoaming,
                    cellularSimState = item.cellularSimState,
                    cellularSimOperator = item.cellularSimOperator,
                    // 采集时刻随状态上行：补传旧状态时不让服务端把它当「刚刚」
                    ts = item.ts,
                ),
            ).onSuccess { resp ->
                recordUpload(resp.ok)
                if (resp.ok) {
                    repo.markDeviceUploaded(listOf(item.id))
                } else {
                    allOk = false
                    Log.w(TAG, "device status rejected (ok=false): ${resp.message}")
                }
            }.onFailure {
                recordUpload(false)
                allOk = false
            }
        }

        repo.unuploadedUsage(7).forEach { day ->
            val apps = repo.getApps(day.date)
            api.postUsage(
                day.date, day.unlockCount, day.screenOnMs, apps,
                settings.deviceId,
                // 设备名走脱敏别名（真实机型只在本机的「手机状态」里展示）
                settings.deviceName.ifBlank { "安卓手机" },
            )
                .onSuccess { resp ->
                    recordUpload(resp.ok)
                    if (resp.ok) {
                        repo.markUsageUploaded(listOf(day.date))
                    } else {
                        allOk = false
                        Log.w(TAG, "usage rejected (ok=false): ${resp.message}")
                    }
                }
                .onFailure { recordUpload(false); allOk = false }
        }

        repo.unuploadedCalls(7).forEach { day ->
            api.postCalls(
                date = day.date,
                incoming = day.incoming,
                outgoing = day.outgoing,
                missed = day.missed,
                totalDurationMs = day.totalDurationMs,
            ).onSuccess { resp ->
                recordUpload(resp.ok)
                if (resp.ok) {
                    repo.markCallsUploaded(listOf(day.date))
                } else {
                    allOk = false
                    Log.w(TAG, "calls rejected (ok=false): ${resp.message}")
                }
            }.onFailure {
                recordUpload(false)
                allOk = false
            }
        }

        /*
         * 无定位构建（未配置高德地图 Key）：不采集也不上传任何坐标，
         * 但「移动距离 / 步数」仍由本机计步传感器本地计算后上报成日汇总。
         */
        if (!BuildConfig.HAS_MAP) {
            val steps = DailySteps.getInstance(context).today()
            val date = TimeUtils.today()
            if (steps > 0 && (date != lastMovementDate || steps != lastMovementSteps)) {
                val distM = steps * DailySteps.STEP_LENGTH_M
                api.postMovement(date, steps, distM, settings.deviceId)
                    .onSuccess { resp ->
                        recordUpload(resp.ok)
                        if (resp.ok) {
                            lastMovementDate = date
                            lastMovementSteps = steps
                        } else {
                            allOk = false
                            Log.w(TAG, "movement rejected (ok=false): ${resp.message}")
                        }
                    }
                    .onFailure { recordUpload(false); allOk = false }
            }
        }

        // 手机操作记录（开机 / 关机 / 应用切换）：攒够就传，传完标记
        val pendingEvents = com.todaylink.app.core.DeviceEventStore(context).pending()
        if (pendingEvents.isNotEmpty() && !eventsUnsupported) {
            val batch = pendingEvents.take(200).map { r ->
                com.todaylink.app.net.DeviceEventDto(
                    type = r.type,
                    ts = r.ts,
                    label = r.label,
                    pkg = r.pkg,
                )
            }
            api.postEvents(batch)
                .onSuccess { resp ->
                    recordUpload(resp.ok)
                    if (resp.ok) {
                        com.todaylink.app.core.DeviceEventStore(context)
                            .markUploaded(pendingEvents.map { it.id })
                    } else {
                        allOk = false
                        Log.w(TAG, "events rejected (ok=false): ${resp.message}")
                    }
                }
                .onFailure { e ->
                    recordUpload(false)
                    // 旧服务端没有这个接口：别每 15 分钟再撞一次 404
                    if (e.message?.contains("接口不存在") == true) {
                        eventsUnsupported = true
                        Log.w(TAG, "events endpoint missing, circuit-broken for this process")
                    }
                    allOk = false
                }
        }

        return allOk
    }

    suspend fun refreshDailyReports(date: String) {
        val device = DeviceStatusCollector(context).collect()
        repo.insertDeviceStatus(device)

        val usage = UsageStatsCollector(context).collect(date)
        // 没有「使用情况访问」权限时 collect 返回 permitted=false 的无效快照，
        // 落库会先删明细再写 0，把脱敏数据清掉。跳过整次 saveUsage（E-A02）。
        if (usage.permitted) {
            repo.saveUsage(date, usage.unlockCount, usage.screenOnMs, usage.apps)
        } else {
            Log.w(TAG, "usage access denied, skip saving $date (keep existing details)")
        }

        CallStatsCollector(context).collect(date)?.let { repo.saveCalls(it) }

        val settings = prefs.current()
        repo.cleanup(settings.retentionDays)
    }

    companion object {
        private const val TAG = "TodayLinkUploader"

        /**
         * 进程级熔断：旧服务端没有 /api/events/batch。
         * 心跳每 3 分钟 new 一个 Uploader，标志若放在实例字段上只留在临时实例里，
         * 下一轮又撞一次 404 并全量重发；放到 companion 才跨实例生效（E-A22）。
         */
        @Volatile private var eventsUnsupported = false
        /** 上一次已成功上报的移动日汇总，避免每次状态同步都重复 POST */
        @Volatile private var lastMovementDate = ""
        @Volatile private var lastMovementSteps = -1
    }
}
