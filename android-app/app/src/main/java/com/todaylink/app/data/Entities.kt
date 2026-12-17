package com.todaylink.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "location_points", indices = [Index("ts"), Index("localDate")])
data class LocationPoint(
    @PrimaryKey val id: String,
    val ts: Long,
    val timestamp: String,
    val localDate: String,
    val lat: Double,
    val lon: Double,
    val accuracy: Float,
    val speed: Float,
    val bearing: Float,
    val provider: String,
    /** 这一段新增的步数；-1 表示没有步数传感器 */
    val steps: Int = -1,
    /** 综合位移 + 步数判断是否在移动：false = 原地未动 */
    val moving: Boolean = true,
    val uploaded: Boolean = false,
)

@Entity(tableName = "trips", indices = [Index("localDate"), Index("startTs")])
data class TripEntity(
    @PrimaryKey val id: String,
    val localDate: String,
    val startTs: Long,
    val endTs: Long,
    val startLat: Double,
    val startLon: Double,
    val endLat: Double,
    val endLon: Double,
    val distanceM: Double,
    val durationMs: Long,
    val avgSpeedMs: Double,
    val maxSpeedMs: Double,
    val mode: String,
    val pointCount: Int,
    val polyline: String,
    val uploaded: Boolean = false,
)

@Entity(tableName = "stays", indices = [Index("localDate")])
data class StayEntity(
    @PrimaryKey val id: String,
    val localDate: String,
    val arrivalTs: Long,
    val departureTs: Long,
    val lat: Double,
    val lon: Double,
    val radiusM: Double,
    val address: String = "",
    val uploaded: Boolean = false,
)

@Entity(tableName = "device_status", indices = [Index("ts")])
data class DeviceStatusEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val ts: Long,
    val battery: Int,
    val charging: Boolean,
    val network: String,
    val dataTodayBytes: Long,
    val dataMonthBytes: Long,
    val storageFreeBytes: Long,
    val dataAvailable: Boolean = false,
    /** 以下为「手机状态」详情页字段 */
    val screenBrightness: Int = -1,
    val volume: Int = -1,
    val bluetooth: Boolean = false,
    val powerSave: Boolean = false,
    val cpuName: String = "",
    val cpuCores: Int = 0,
    val storageTotalBytes: Long = 0L,
    val ipAddress: String = "",
    /** 1.0.6：机型 / 芯片 / 开机时长 / 分辨率 / 电池温度（之前这几项要么没采，要么是界面占位） */
    val brand: String = "",
    val model: String = "",
    val soc: String = "",
    val uptimeMs: Long = 0L,
    val screenW: Int = 0,
    val screenH: Int = 0,
    val batteryTemp: Float = 0f,
    /** 1.0.15：详细蜂窝网络信息（独立通道，wifi 侧 network 字段逻辑不变） */
    val cellularActive: Boolean = false,
    /** 精确运营商名称，如「中国移动」 */
    val cellularOperator: String = "",
    val cellularPlmn: String = "",
    val cellularNetworkType: String = "",
    val cellularSignalDbm: Int = -1,
    val cellularSignalLevel: Int = -1,
    val cellularRoaming: Boolean = false,
    val cellularSimState: String = "",
    val cellularSimOperator: String = "",
    val uploaded: Boolean = false,
)

@Entity(tableName = "app_usage_daily", primaryKeys = ["date", "packageName"])
data class AppUsageEntity(
    val date: String,
    val packageName: String,
    val appName: String,
    val totalMs: Long,
)

@Entity(tableName = "daily_usage")
data class DailyUsageEntity(
    @PrimaryKey val date: String,
    val unlockCount: Int,
    val screenOnMs: Long,
    val uploaded: Boolean = false,
)

@Entity(tableName = "call_stats_daily")
data class CallStatsEntity(
    @PrimaryKey val date: String,
    val incoming: Int,
    val outgoing: Int,
    val missed: Int,
    val totalDurationMs: Long,
    val uploaded: Boolean = false,
)

/**
 * 在线判定的「到达 / 离开」事件（[com.todaylink.app.track.StayDepartureEngine] 的产出）。
 *
 * 和 [StayEntity] 的区别：stays 是**离线批量**算出来的日终结果（一天跑一次，事后切分）；
 * 这张表记的是**当时那一刻**判定出来的事件，带判定依据，用来做自动报备和给对方的时间线。
 * 两者会有一部分重叠（同一段停留最终也会出现在 stays 里），这是刻意的：
 * 事件是「实时性」的载体，stay 是「统计口径」的载体，互不替代。
 */
@Entity(tableName = "stay_events", indices = [Index("ts"), Index("uploaded")])
data class StayEventEntity(
    @PrimaryKey val id: String,
    /** 事件发生时间：到达 = 进入时间，离开 = 第一次落在离开半径外的时间 */
    val ts: Long,
    val localDate: String,
    /** arrived / departed */
    val kind: String,
    /** 到达和离开共用同一个 key，用来把两条配成一段 */
    val stayKey: String,
    val lat: Double,
    val lon: Double,
    val radiusM: Double,
    val address: String = "",
    /** 只有 departed 有意义 */
    val durationMs: Long = 0L,
    val reason: String = "",
    /** 是否已经触发过自动报备（本地去重，防止重传时重复发消息） */
    val reported: Boolean = false,
    val uploaded: Boolean = false,
)

data class DaySummary(
    val date: String,
    val distanceM: Double,
    val tripCount: Int,
    val stayCount: Int,
    val firstTs: Long,
    val lastTs: Long,
)

/**
 * 本地聊天存档。
 *
 * 之前聊天消息只在内存里：进聊天页拉一次 /api/messages，退出就没了。
 * 「本地同步至服务器 / 服务器同步至本地」这两个动作要有对象，必须先有本地存档，
 * 所以这张表不是缓存，**是本地的事实来源**：
 * - 收到的、发出的每一条都会写进来，`uploaded` 标记它是否已确认存在于服务端；
 * - 「服务器同步至本地」= 把服务端的消息灌进来（覆盖同 id）；
 * - 「本地同步至服务器」= 把 uploaded=false 的推上去。
 */
@Entity(
    tableName = "chat_messages",
    indices = [Index("ts"), Index("uploaded"), Index("pairId")],
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    /** 两个用户拼出来的会话标识，和客户端无关，只是用来区分账号 */
    val pairId: String,
    val from: String,
    val to: String,
    val body: String,
    val ts: Long,
    /** '' = 普通文字，'stay' = 到达/离开报备 */
    val kind: String = "",
    /** 服务端已存在 = true；本地新发但还没同步成功的 = false */
    val uploaded: Boolean = true,
    /** 0 正常 / 1 发送中 / 2 发送失败（1.0.16：状态要跨进程重启保留） */
    val status: Int = 0,
    /*
     * 1.1.0 引用与撤回。
     *
     * 引用把被引用那条的正文和发送者冗余存一份：原消息可能被撤回、被清理，
     * 只留 quoteId 的话引用块会变成空白，读起来像丢了半句话。
     */
    val quoteId: String = "",
    val quoteBody: String = "",
    val quoteFrom: String = "",
    /** >0 = 已撤回，值是撤回时间；气泡变成一条居中提示 */
    val recalledAt: Long = 0L,
    /** 语音消息时长（毫秒）；只有 kind='voice' 有意义，用来画气泡宽度 */
    val durationMs: Long = 0L,
)

/**
 * 备忘录（1.1.0）。
 *
 * 形态上是「一条记录 / 一条计划」，不是富文本笔记：
 * 首页只露出前两条，写太长反而看不完。
 *
 * `deleted` 是墓碑而不是真删 —— 换机后拉全量时，
 * 本机删掉的条目不能因为服务端还留着又冒回来。
 */
@Entity(tableName = "memos", indices = [Index("updatedAt"), Index("planDate")])
data class MemoEntity(
    @PrimaryKey val id: String,
    val title: String,
    val content: String,
    /** note 记录 / plan 计划 */
    val kind: String = "note",
    /** 计划所属日期 yyyy-MM-dd；记录为空 */
    val planDate: String = "",
    val done: Boolean = false,
    val pinned: Boolean = false,
    val updatedAt: Long,
    val deleted: Boolean = false,
)

/**
 * 自己用这个 App 的时长（1.1.0）。
 *
 * 和 [DailyUsageEntity] 是两件事：那张表是「被守护方手机整体的屏幕使用」，
 * 由系统 UsageStats 采上来给对方看；这张表只统计**本机 App 在前台的时长**，
 * 用来回答「我今天在这个 App 里待了多久」，不给对方看、也不上传。
 */
@Entity(tableName = "self_usage_daily")
data class SelfUsageEntity(
    /** yyyy-MM-dd */
    @PrimaryKey val date: String,
    val foregroundMs: Long,
    val updatedAt: Long,
)

/**
 * 自定义表情（1.1.0）。
 *
 * 存本地副本路径 + 服务端地址：本地文件在就不走网络（快、也不怕服务端换地址），
 * 换了手机后本地没了，退回 url 仍能看到自己收藏过的表情。
 */
@Entity(tableName = "sticker_favs")
data class StickerFavEntity(
    @PrimaryKey val id: String,
    /** 本机文件路径，可能为空（换机后还没下载过） */
    val localPath: String = "",
    /** 服务端相对地址 /uploads/xxx.jpg */
    val url: String = "",
    val createdAt: Long,
)
