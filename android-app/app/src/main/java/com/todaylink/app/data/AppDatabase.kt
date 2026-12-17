package com.todaylink.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * 迁移里执行一条 SQL。
 *
 * 只有「列已存在」这类老库手工修过表留下的重复可以安全忽略；磁盘满 / 语法错 /
 * 表被锁等一律抛出，绝不能静默吞掉 —— build() 已经去掉了
 * fallbackToDestructiveMigration()，吞异常等于骗 Room 迁移成功、带着残缺的表结构
 * 继续跑，甚至把用户数据搞坏。宁可让升级失败，也不能清库或半迁移（E-A29）。
 */
private fun execMigration(db: androidx.sqlite.db.SupportSQLiteDatabase, sql: String) {
    try {
        db.execSQL(sql)
    } catch (e: Exception) {
        val ignorable = e.message?.let { msg ->
            msg.contains("duplicate column", ignoreCase = true) ||
                msg.contains("already exists", ignoreCase = true)
        } == true
        if (!ignorable) {
            android.util.Log.e("AppDatabase", "migration failed: $sql", e)
            throw e
        }
        android.util.Log.w("AppDatabase", "migration skipped (already applied): $sql")
    }
}

/** 1.0.3：location_points 增加 steps / moving 两列 */
val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE location_points ADD COLUMN steps INTEGER NOT NULL DEFAULT -1")
        db.execSQL("ALTER TABLE location_points ADD COLUMN moving INTEGER NOT NULL DEFAULT 1")
    }
}

/** 1.0.4：device_status 增加手机状态详情字段 */
val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        val cols = listOf(
            "ALTER TABLE device_status ADD COLUMN screenBrightness INTEGER NOT NULL DEFAULT -1",
            "ALTER TABLE device_status ADD COLUMN volume INTEGER NOT NULL DEFAULT -1",
            "ALTER TABLE device_status ADD COLUMN bluetooth INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE device_status ADD COLUMN powerSave INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE device_status ADD COLUMN cpuName TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE device_status ADD COLUMN cpuCores INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE device_status ADD COLUMN storageTotalBytes INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE device_status ADD COLUMN ipAddress TEXT NOT NULL DEFAULT ''",
        )
        cols.forEach { execMigration(db, it) }
    }
}

/** 1.0.6：device_status 增加机型 / 芯片 / 开机时长 / 分辨率 / 电池温度 */
val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        val cols = listOf(
            "ALTER TABLE device_status ADD COLUMN brand TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE device_status ADD COLUMN model TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE device_status ADD COLUMN soc TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE device_status ADD COLUMN uptimeMs INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE device_status ADD COLUMN screenW INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE device_status ADD COLUMN screenH INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE device_status ADD COLUMN batteryTemp REAL NOT NULL DEFAULT 0",
        )
        cols.forEach { execMigration(db, it) }
    }
}

/** 1.0.12：在线到达/离开判定的事件表 */
val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `stay_events` (
                `id` TEXT NOT NULL,
                `ts` INTEGER NOT NULL,
                `localDate` TEXT NOT NULL,
                `kind` TEXT NOT NULL,
                `stayKey` TEXT NOT NULL,
                `lat` REAL NOT NULL,
                `lon` REAL NOT NULL,
                `radiusM` REAL NOT NULL,
                `address` TEXT NOT NULL,
                `durationMs` INTEGER NOT NULL,
                `reason` TEXT NOT NULL,
                `reported` INTEGER NOT NULL,
                `uploaded` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS index_stay_events_ts ON stay_events(ts)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_stay_events_uploaded ON stay_events(uploaded)")
    }
}

/** 1.0.12：本地聊天存档（本地⇄服务器双向同步的载体） */
val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `chat_messages` (
                `id` TEXT NOT NULL,
                `pairId` TEXT NOT NULL,
                `from` TEXT NOT NULL,
                `to` TEXT NOT NULL,
                `body` TEXT NOT NULL,
                `ts` INTEGER NOT NULL,
                `kind` TEXT NOT NULL,
                `uploaded` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS index_chat_messages_ts ON chat_messages(ts)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_chat_messages_uploaded ON chat_messages(uploaded)")
    }
}

/**
 * 1.0.15：device_status 补 9 列蜂窝网络详情。
 * 全部带默认值，老数据不用回填，也不影响 wifi 侧 network 字段。
 */
val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        val columns = listOf(
            "cellularActive INTEGER NOT NULL DEFAULT 0",
            "cellularOperator TEXT NOT NULL DEFAULT ''",
            "cellularPlmn TEXT NOT NULL DEFAULT ''",
            "cellularNetworkType TEXT NOT NULL DEFAULT ''",
            "cellularSignalDbm INTEGER NOT NULL DEFAULT -1",
            "cellularSignalLevel INTEGER NOT NULL DEFAULT -1",
            "cellularRoaming INTEGER NOT NULL DEFAULT 0",
            "cellularSimState TEXT NOT NULL DEFAULT ''",
            "cellularSimOperator TEXT NOT NULL DEFAULT ''",
        )
        columns.forEach { column ->
            // 老软件升级兜底：部分 v7 修正版库已经手工加过其中几列（忽略重复），
            // 其它异常一律交给 execMigration 抛出，绝不静默吞掉。
            execMigration(db, "ALTER TABLE device_status ADD COLUMN $column")
        }
    }
}

/**
 * 1.0.16：chat_messages 增加发送状态列 + 会话索引。
 * 带默认值，老消息一律视为「正常」，不需要回填。
 */
val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        execMigration(db, "ALTER TABLE chat_messages ADD COLUMN status INTEGER NOT NULL DEFAULT 0")
        execMigration(db, "CREATE INDEX IF NOT EXISTS index_chat_messages_pairId ON chat_messages(pairId)")
    }
}

/**
 * 1.1.0：聊天引用 / 撤回 + 备忘录 + App 自身使用时长 + 自定义表情。
 *
 * 全部带默认值，老消息一律视为「没引用、没撤回」。
 * 每条 SQL 都走 execMigration：列/表已存在可忽略，其它异常一律抛出，
 * 不再用 fallbackToDestructiveMigration 兜底清库。
 */
val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        listOf(
            "ALTER TABLE chat_messages ADD COLUMN quoteId TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE chat_messages ADD COLUMN quoteBody TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE chat_messages ADD COLUMN quoteFrom TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE chat_messages ADD COLUMN recalledAt INTEGER NOT NULL DEFAULT 0",
        ).forEach { execMigration(db, it) }

        execMigration(
            db,
            """
            CREATE TABLE IF NOT EXISTS `memos` (
                `id` TEXT NOT NULL,
                `title` TEXT NOT NULL,
                `content` TEXT NOT NULL,
                `kind` TEXT NOT NULL,
                `planDate` TEXT NOT NULL,
                `done` INTEGER NOT NULL,
                `pinned` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                `deleted` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        execMigration(db, "CREATE INDEX IF NOT EXISTS index_memos_updatedAt ON memos(updatedAt)")
        execMigration(db, "CREATE INDEX IF NOT EXISTS index_memos_planDate ON memos(planDate)")

        execMigration(
            db,
            """
            CREATE TABLE IF NOT EXISTS `self_usage_daily` (
                `date` TEXT NOT NULL,
                `foregroundMs` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`date`)
            )
            """.trimIndent(),
        )

        execMigration(
            db,
            """
            CREATE TABLE IF NOT EXISTS `sticker_favs` (
                `id` TEXT NOT NULL,
                `localPath` TEXT NOT NULL,
                `url` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
    }
}

/**
 * 1.1.0 第二批：语音消息时长。
 * 只有新加的语音条会用，老消息一律 0，气泡按默认宽度画。
 */
val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        execMigration(db, "ALTER TABLE chat_messages ADD COLUMN durationMs INTEGER NOT NULL DEFAULT 0")
    }
}

@Database(
    entities = [
        LocationPoint::class,
        TripEntity::class,
        StayEntity::class,
        DeviceStatusEntity::class,
        AppUsageEntity::class,
        DailyUsageEntity::class,
        CallStatsEntity::class,
        StayEventEntity::class,
        ChatMessageEntity::class,
        MemoEntity::class,
        SelfUsageEntity::class,
        StickerFavEntity::class,
    ],
    version = 10,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun locationDao(): LocationDao
    abstract fun tripDao(): TripDao
    abstract fun stayDao(): StayDao
    abstract fun deviceStatusDao(): DeviceStatusDao
    abstract fun usageDao(): UsageDao
    abstract fun callStatsDao(): CallStatsDao
    abstract fun stayEventDao(): StayEventDao
    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun memoDao(): MemoDao
    abstract fun selfUsageDao(): SelfUsageDao
    abstract fun stickerDao(): StickerDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "todaylink.db",
                )
                    // 绝不启用 destructive fallback：升级失败宁可报错，也不能把
                    // 用户的聊天记录 / 轨迹一键清掉（E-A29 防清库关键）。
                    .addMigrations(
                        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4,
                        MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8,
                        MIGRATION_8_9, MIGRATION_9_10,
                    )
                    .build()
                    .also { instance = it }
            }
    }
}
