package com.todaylink.app.data

import com.todaylink.app.core.TimeUtils
import com.todaylink.app.track.TripDetector

class LocationRepository(private val db: AppDatabase) {

    private val locationDao = db.locationDao()
    private val tripDao = db.tripDao()
    private val stayDao = db.stayDao()
    private val deviceDao = db.deviceStatusDao()
    private val usageDao = db.usageDao()
    private val callDao = db.callStatsDao()
    private val stayEventDao = db.stayEventDao()
    private val chatDao = db.chatMessageDao()
    private val memoDao = db.memoDao()
    private val selfUsageDao = db.selfUsageDao()
    private val stickerDao = db.stickerDao()

    // ---------- 位置 ----------

    suspend fun insertPoint(point: LocationPoint) = locationDao.insert(point)

    suspend fun latestOwnPoint(): LocationPoint? = locationDao.latest()

    suspend fun pointsForDate(date: String): List<LocationPoint> = locationDao.listByDate(date)

    suspend fun pointsBetween(start: Long, end: Long): List<LocationPoint> =
        locationDao.listBetween(start, end)

    suspend fun countForDate(date: String): Int = locationDao.countByDate(date)

    // ---------- 到达 / 离开事件（在线判定） ----------

    suspend fun insertStayEvent(event: StayEventEntity) = stayEventDao.insert(event)

    suspend fun stayEventsForDate(date: String): List<StayEventEntity> = stayEventDao.listByDate(date)

    suspend fun latestStayEvent(ts: Long = System.currentTimeMillis()): StayEventEntity? =
        stayEventDao.latestBefore(ts)

    suspend fun unuploadedStayEvents(limit: Int = 100): List<StayEventEntity> =
        stayEventDao.unuploaded(limit)

    suspend fun markStayEventsUploaded(ids: List<String>) {
        if (ids.isNotEmpty()) stayEventDao.markUploaded(ids)
    }

    suspend fun markStayEventReported(id: String) = stayEventDao.markReported(id)

    suspend fun pruneStayEvents(before: Long) = stayEventDao.deleteBefore(before)

    // ---------- 足迹 ----------

    suspend fun tripsForDate(date: String): List<TripEntity> = tripDao.listByDate(date)

    suspend fun staysForDate(date: String): List<StayEntity> = stayDao.listByDate(date)

    /**
     * 用当天的原始点重算行程与停留点。
     * 已上传过的记录按 id 保留 uploaded 标记，避免每次重算都重复上传。
     */
    suspend fun rebuildDay(date: String) {
        val points = locationDao.listByDate(date)
        if (points.size < 2) {
            tripDao.deleteByDate(date)
            stayDao.deleteByDate(date)
            return
        }

        val result = TripDetector.detect(date, points)
        val oldTrips = tripDao.listByDate(date).associateBy { it.id }
        val oldStays = stayDao.listByDate(date).associateBy { it.id }

        tripDao.deleteByDate(date)
        stayDao.deleteByDate(date)

        tripDao.insertAll(result.trips.map { it.copy(uploaded = oldTrips[it.id]?.uploaded ?: false) })
        stayDao.insertAll(result.stays.map { it.copy(uploaded = oldStays[it.id]?.uploaded ?: false) })
    }

    suspend fun summaryForDate(date: String): DaySummary {
        val points = locationDao.listByDate(date)
        val trips = tripDao.listByDate(date)
        val stays = stayDao.listByDate(date)
        return DaySummary(
            date = date,
            distanceM = trips.sumOf { it.distanceM },
            tripCount = trips.size,
            stayCount = stays.size,
            firstTs = points.firstOrNull()?.ts ?: 0L,
            lastTs = points.lastOrNull()?.ts ?: 0L,
        )
    }

    // ---------- 待上传队列 ----------

    suspend fun unuploadedPoints(limit: Int = 300): List<LocationPoint> = locationDao.unuploaded(limit)

    suspend fun markPointsUploaded(ids: List<String>) {
        if (ids.isNotEmpty()) locationDao.markUploaded(ids)
    }

    suspend fun unuploadedTrips(limit: Int = 100): List<TripEntity> = tripDao.unuploaded(limit)

    suspend fun markTripsUploaded(ids: List<String>) {
        if (ids.isNotEmpty()) tripDao.markUploaded(ids)
    }

    suspend fun unuploadedStays(limit: Int = 100): List<StayEntity> = stayDao.unuploaded(limit)

    suspend fun markStaysUploaded(ids: List<String>) {
        if (ids.isNotEmpty()) stayDao.markUploaded(ids)
    }

    // ---------- 设备状态 ----------

    suspend fun insertDeviceStatus(entity: DeviceStatusEntity): Long = deviceDao.insert(entity)

    suspend fun latestDeviceStatus(): DeviceStatusEntity? = deviceDao.latest()

    suspend fun unuploadedDeviceStatus(limit: Int = 20): List<DeviceStatusEntity> =
        deviceDao.unuploaded(limit)

    suspend fun markDeviceUploaded(ids: List<Long>) {
        if (ids.isNotEmpty()) deviceDao.markUploaded(ids)
    }

    // ---------- 屏幕使用 ----------

    suspend fun saveUsage(
        date: String,
        unlockCount: Int,
        screenOnMs: Long,
        apps: List<AppUsageEntity>,
    ) {
        usageDao.upsertDaily(
            DailyUsageEntity(
                date = date,
                unlockCount = unlockCount,
                screenOnMs = screenOnMs,
                uploaded = false,
            ),
        )
        // 空明细不要「先删后写」覆盖已有数据：权限被收回 / 系统返回空流时会得到
        // 一个空 apps，删掉明细就等于把脱敏数据清空（E-A02 的落库侧兜底）。
        if (apps.isEmpty()) return
        usageDao.deleteAppsByDate(date)
        usageDao.upsertApps(apps)
    }

    suspend fun getUsage(date: String): DailyUsageEntity? = usageDao.getDaily(date)

    suspend fun getApps(date: String): List<AppUsageEntity> = usageDao.listApps(date)

    suspend fun unuploadedUsage(limit: Int = 7): List<DailyUsageEntity> =
        usageDao.unuploadedDaily(limit)

    suspend fun markUsageUploaded(dates: List<String>) {
        if (dates.isNotEmpty()) usageDao.markUploaded(dates)
    }

    // ---------- 通话 ----------

    suspend fun saveCalls(entity: CallStatsEntity) = callDao.upsert(entity)

    suspend fun getCalls(date: String): CallStatsEntity? = callDao.get(date)

    suspend fun unuploadedCalls(limit: Int = 7): List<CallStatsEntity> = callDao.unuploaded(limit)

    suspend fun markCallsUploaded(dates: List<String>) {
        if (dates.isNotEmpty()) callDao.markUploaded(dates)
    }

    // ---------- 清理 ----------

    suspend fun cleanup(retentionDays: Int) {
        val days = retentionDays.coerceIn(1, 365)
        val cutoffMs = System.currentTimeMillis() - days * 24L * 3600 * 1000
        val cutoffDate = TimeUtils.dateOf(cutoffMs)
        locationDao.deleteBefore(cutoffMs)
        tripDao.deleteBefore(cutoffMs)
        stayDao.deleteBefore(cutoffMs)
        deviceDao.deleteBefore(cutoffMs)
        usageDao.deleteDailyBefore(cutoffDate)
        usageDao.deleteAppsBefore(cutoffDate)
        // 这几张表以前漏了：通话统计、到达/离开事件、App 自身使用时长。
        // 聊天存档**故意不跟着 retentionDays 删**：本地聊天是事实来源，
        // 服务端只存最近 5000 条且随时可能清空，自动删本地记录等于不可恢复地丢数据。
        callDao.deleteBefore(cutoffDate)
        stayEventDao.deleteBefore(cutoffMs)
        selfUsageDao.deleteBefore(cutoffDate)
    }

    suspend fun clearAll() {
        locationDao.deleteAll()
        tripDao.deleteAll()
        stayDao.deleteAll()
        deviceDao.deleteAll()
        usageDao.deleteAllDaily()
        usageDao.deleteAllApps()
        callDao.deleteAll()
        // 这两张表以前漏了：提示「本机数据已清空」，聊天记录和到达/离开事件却还在
        stayEventDao.deleteAll()
        chatDao.deleteAll()
        // 1.1.0 的三张表以前也漏了：提示「已清空」却还留着备忘录 / 使用时长 / 表情
        memoDao.deleteAll()
        selfUsageDao.deleteAll()
        stickerDao.deleteAll()
    }
}
