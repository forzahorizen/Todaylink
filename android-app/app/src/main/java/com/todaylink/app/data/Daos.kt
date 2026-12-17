package com.todaylink.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface LocationDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(point: LocationPoint)

    @Query("SELECT * FROM location_points WHERE localDate = :date ORDER BY ts ASC")
    suspend fun listByDate(date: String): List<LocationPoint>

    @Query("SELECT * FROM location_points WHERE ts BETWEEN :start AND :end ORDER BY ts ASC")
    suspend fun listBetween(start: Long, end: Long): List<LocationPoint>

    @Query("SELECT * FROM location_points WHERE uploaded = 0 ORDER BY ts ASC LIMIT :limit")
    suspend fun unuploaded(limit: Int): List<LocationPoint>

    @Query("UPDATE location_points SET uploaded = 1 WHERE id IN (:ids)")
    suspend fun markUploaded(ids: List<String>)

    @Query("SELECT * FROM location_points ORDER BY ts DESC LIMIT 1")
    suspend fun latest(): LocationPoint?

    @Query("SELECT COUNT(*) FROM location_points WHERE localDate = :date")
    suspend fun countByDate(date: String): Int

    @Query("DELETE FROM location_points WHERE ts < :before")
    suspend fun deleteBefore(before: Long)

    @Query("DELETE FROM location_points")
    suspend fun deleteAll()
}

@Dao
interface TripDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<TripEntity>)

    @Query("DELETE FROM trips WHERE localDate = :date")
    suspend fun deleteByDate(date: String)

    @Query("SELECT * FROM trips WHERE localDate = :date ORDER BY startTs ASC")
    suspend fun listByDate(date: String): List<TripEntity>

    @Query("SELECT * FROM trips WHERE uploaded = 0 ORDER BY startTs ASC LIMIT :limit")
    suspend fun unuploaded(limit: Int): List<TripEntity>

    @Query("UPDATE trips SET uploaded = 1 WHERE id IN (:ids)")
    suspend fun markUploaded(ids: List<String>)

    @Query("DELETE FROM trips WHERE endTs < :before")
    suspend fun deleteBefore(before: Long)

    @Query("DELETE FROM trips")
    suspend fun deleteAll()
}

@Dao
interface StayDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<StayEntity>)

    @Query("DELETE FROM stays WHERE localDate = :date")
    suspend fun deleteByDate(date: String)

    @Query("SELECT * FROM stays WHERE localDate = :date ORDER BY arrivalTs ASC")
    suspend fun listByDate(date: String): List<StayEntity>

    @Query("SELECT * FROM stays WHERE uploaded = 0 ORDER BY arrivalTs ASC LIMIT :limit")
    suspend fun unuploaded(limit: Int): List<StayEntity>

    @Query("UPDATE stays SET uploaded = 1 WHERE id IN (:ids)")
    suspend fun markUploaded(ids: List<String>)

    @Query("DELETE FROM stays WHERE departureTs < :before")
    suspend fun deleteBefore(before: Long)

    @Query("DELETE FROM stays")
    suspend fun deleteAll()
}

@Dao
interface DeviceStatusDao {
    @Insert
    suspend fun insert(entity: DeviceStatusEntity): Long

    @Query("SELECT * FROM device_status ORDER BY ts DESC LIMIT 1")
    suspend fun latest(): DeviceStatusEntity?

    @Query("SELECT * FROM device_status WHERE uploaded = 0 ORDER BY ts ASC LIMIT :limit")
    suspend fun unuploaded(limit: Int): List<DeviceStatusEntity>

    @Query("UPDATE device_status SET uploaded = 1 WHERE id IN (:ids)")
    suspend fun markUploaded(ids: List<Long>)

    @Query("DELETE FROM device_status WHERE ts < :before")
    suspend fun deleteBefore(before: Long)

    @Query("DELETE FROM device_status")
    suspend fun deleteAll()
}

@Dao
interface UsageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDaily(entity: DailyUsageEntity)

    @Query("SELECT * FROM daily_usage WHERE date = :date")
    suspend fun getDaily(date: String): DailyUsageEntity?

    @Query("SELECT * FROM daily_usage WHERE uploaded = 0 ORDER BY date ASC LIMIT :limit")
    suspend fun unuploadedDaily(limit: Int): List<DailyUsageEntity>

    @Query("UPDATE daily_usage SET uploaded = 1 WHERE date IN (:dates)")
    suspend fun markUploaded(dates: List<String>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertApps(items: List<AppUsageEntity>)

    @Query("DELETE FROM app_usage_daily WHERE date = :date")
    suspend fun deleteAppsByDate(date: String)

    @Query("SELECT * FROM app_usage_daily WHERE date = :date ORDER BY totalMs DESC")
    suspend fun listApps(date: String): List<AppUsageEntity>

    @Query("DELETE FROM daily_usage WHERE date < :date")
    suspend fun deleteDailyBefore(date: String)

    @Query("DELETE FROM app_usage_daily WHERE date < :date")
    suspend fun deleteAppsBefore(date: String)

    @Query("DELETE FROM daily_usage")
    suspend fun deleteAllDaily()

    @Query("DELETE FROM app_usage_daily")
    suspend fun deleteAllApps()
}

@Dao
interface CallStatsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CallStatsEntity)

    @Query("SELECT * FROM call_stats_daily WHERE date = :date")
    suspend fun get(date: String): CallStatsEntity?

    @Query("SELECT * FROM call_stats_daily WHERE uploaded = 0 ORDER BY date ASC LIMIT :limit")
    suspend fun unuploaded(limit: Int): List<CallStatsEntity>

    @Query("UPDATE call_stats_daily SET uploaded = 1 WHERE date IN (:dates)")
    suspend fun markUploaded(dates: List<String>)

    @Query("DELETE FROM call_stats_daily")
    suspend fun deleteAll()

    /** retentionDays 清理：按日期删旧通话统计 */
    @Query("DELETE FROM call_stats_daily WHERE date < :date")
    suspend fun deleteBefore(date: String)
}

@Dao
interface StayEventDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: StayEventEntity)

    @Query("SELECT * FROM stay_events WHERE uploaded = 0 ORDER BY ts ASC LIMIT :limit")
    suspend fun unuploaded(limit: Int): List<StayEventEntity>

    @Query("UPDATE stay_events SET uploaded = 1 WHERE id IN (:ids)")
    suspend fun markUploaded(ids: List<String>)

    /** 已经报备过的就不重复报（重传/补传时用） */
    @Query("UPDATE stay_events SET reported = 1 WHERE id = :id")
    suspend fun markReported(id: String)

    @Query("SELECT * FROM stay_events WHERE localDate = :date ORDER BY ts ASC")
    suspend fun listByDate(date: String): List<StayEventEntity>

    @Query("SELECT * FROM stay_events WHERE ts <= :ts ORDER BY ts DESC LIMIT 1")
    suspend fun latestBefore(ts: Long): StayEventEntity?

    @Query("DELETE FROM stay_events WHERE ts < :before")
    suspend fun deleteBefore(before: Long)

    @Query("DELETE FROM stay_events")
    suspend fun deleteAll()
}

@Dao
interface ChatMessageDao {
    /*
     * IGNORE（1.0.16 起）：同 id 只保留首次写入。
     * 用 REPLACE 时，发送回执 / WS 回环 / 心跳补拉 / 云同步并发写同一条，
     「后落地者」会把 uploaded 从 true 覆盖回 false，导致消息被反复补发。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun upsertAll(items: List<ChatMessageEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun upsert(item: ChatMessageEntity)

    /** UI 的唯一数据源：任何写入都会自动推给聊天页，不需要再等一次网络回包 */
    @Query("SELECT * FROM chat_messages WHERE pairId = :pairId ORDER BY ts ASC")
    fun observeAll(pairId: String): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE pairId = :pairId ORDER BY ts ASC")
    suspend fun listAll(pairId: String): List<ChatMessageEntity>

    /**
     * 待补发队列。按 pairId 隔离，否则换账号/重新配对后会把发给旧对象的私聊推给新对象；
     * 排除「发送中」的，避免补发与正在进行的发送撞车造成重复。
     */
    @Query(
        "SELECT * FROM chat_messages WHERE pairId = :pairId AND uploaded = 0 " +
            "AND status != 1 ORDER BY ts ASC LIMIT :limit",
    )
    suspend fun unuploaded(pairId: String, limit: Int): List<ChatMessageEntity>

    /**
     * uploaded 只前进，**不动 status**：
     * WS 回环 / 心跳补拉可能在发送回执之前把同 id 消息写回来，
     * 若顺手把「发送中」清成正常，随后超时回调又会标失败，状态就自相矛盾。
     */
    @Query("UPDATE chat_messages SET uploaded = 1 WHERE id IN (:ids)")
    suspend fun markUploaded(ids: List<String>)

    @Query("UPDATE chat_messages SET status = :status WHERE id IN (:ids)")
    suspend fun markStatus(ids: List<String>, status: Int)

    @Query("SELECT uploaded FROM chat_messages WHERE id = :id LIMIT 1")
    suspend fun uploadedOf(id: String): Boolean?

    /**
     * 进程在发送回执前被杀，Room 里会永久留下 status=1（发送中），
     * 而 `unuploaded` 又刻意排除它 —— 三条补发路径都选不到，消息就卡死了。
     * 每次进聊天页把残留的「发送中」收敛成「失败待补发」。
     */
    @Query("UPDATE chat_messages SET status = 2 WHERE status = 1")
    suspend fun recoverPending()

    /** 带会话隔离：只收敛当前会话残留的「发送中」，换账号后不动旧会话（E-A30） */
    @Query("UPDATE chat_messages SET status = 2 WHERE status = 1 AND pairId = :pairId")
    suspend fun recoverPending(pairId: String)

    /** 老版本 from/to 为空的本地消息 pairId 是 'pair:'，按会话隔离后读不到，归位 */
    @Query("UPDATE chat_messages SET pairId = :pairId WHERE pairId = 'pair:'")
    suspend fun repairLegacyPair(pairId: String)

    /**
     * 带会话隔离的归位：旧 pairId 也作为参数，调用方只归位本账号那批旧消息，
     * 不会把其它会话 / 旧账号遗留的 'pair:' 一并划进当前会话（E-A30）。
     * 调用方在 vm/、core/（本任务文件范围外），故保留上面的旧签名以兼容编译。
     */
    @Query("UPDATE chat_messages SET pairId = :pairId WHERE pairId = :legacyPairId")
    suspend fun repairLegacyPair(pairId: String, legacyPairId: String)

    @Query("SELECT COUNT(*) FROM chat_messages WHERE pairId = :pairId")
    suspend fun count(pairId: String): Int

    @Query("SELECT MAX(ts) FROM chat_messages WHERE pairId = :pairId")
    suspend fun latestTs(pairId: String): Long?

    /** 撤回标记：不删行，只把 recalledAt 打上，界面才能显示「已撤回」占位 */
    @Query("UPDATE chat_messages SET recalledAt = :at WHERE id = :id")
    suspend fun markRecalled(id: String, at: Long)

    /** 只清当前会话，换配对后另一边的记录还在 */
    @Query("DELETE FROM chat_messages WHERE pairId = :pairId")
    suspend fun deleteAll(pairId: String)

    /** 「清空本机数据」：所有会话一起清 */
    @Query("DELETE FROM chat_messages")
    suspend fun deleteAll()

    /** retentionDays 清理：按点的时间戳删旧消息 */
    @Query("DELETE FROM chat_messages WHERE ts < :before")
    suspend fun deleteBefore(before: Long)
}

/**
 * 备忘录。读的时候一律排除墓碑，写入用 REPLACE（同 id 后写覆盖先写）。
 */
@Dao
interface MemoDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<MemoEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: MemoEntity)

    /** UI 数据源：墓碑不出现，置顶靠前，其余按更新时间倒序 */
    @Query("SELECT * FROM memos WHERE deleted = 0 ORDER BY pinned DESC, updatedAt DESC")
    fun observeAll(): Flow<List<MemoEntity>>

    @Query("SELECT * FROM memos WHERE deleted = 0 ORDER BY pinned DESC, updatedAt DESC")
    suspend fun listAll(): List<MemoEntity>

    @Query("SELECT * FROM memos")
    suspend fun listAllWithDeleted(): List<MemoEntity>

    @Query("SELECT * FROM memos WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): MemoEntity?

    /** 真删（本地清理用）；正常删除走墓碑 */
    @Query("UPDATE memos SET deleted = 1, updatedAt = :at WHERE id = :id")
    suspend fun softDelete(id: String, at: Long)

    @Query("DELETE FROM memos WHERE id = :id")
    suspend fun hardDelete(id: String)

    @Query("DELETE FROM memos")
    suspend fun deleteAll()
}

/**
 * App 自身使用时长：按天一行，只累加不覆盖。
 */
@Dao
interface SelfUsageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SelfUsageEntity)

    @Query("SELECT * FROM self_usage_daily WHERE date = :date LIMIT 1")
    suspend fun byDate(date: String): SelfUsageEntity?

    @Query("SELECT * FROM self_usage_daily WHERE date >= :fromDate ORDER BY date ASC")
    suspend fun listSince(fromDate: String): List<SelfUsageEntity>

    @Query("DELETE FROM self_usage_daily")
    suspend fun deleteAll()

    /** retentionDays 清理：按日期删旧的 App 自身使用时长 */
    @Query("DELETE FROM self_usage_daily WHERE date < :date")
    suspend fun deleteBefore(date: String)
}

/** 自定义表情：本地副本优先，uri 兜底 */
@Dao
interface StickerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: StickerFavEntity)

    @Query("SELECT * FROM sticker_favs ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<StickerFavEntity>>

    @Query("SELECT * FROM sticker_favs ORDER BY createdAt ASC")
    suspend fun listAll(): List<StickerFavEntity>

    @Query("DELETE FROM sticker_favs WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM sticker_favs")
    suspend fun deleteAll()
}
