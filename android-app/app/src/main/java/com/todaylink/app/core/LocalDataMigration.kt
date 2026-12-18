package com.todaylink.app.core

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 旧版本本地数据迁移：linkup_* -> todaylink_*。
 *
 * 开源整理时把 DataStore、Room 数据库、SharedPreferences 的名字从 linkup_* 改成了
 * todaylink_*。没有迁移的话，覆盖安装后新版本会读写一套全新的空存储，看起来就像
 * “升级后数据被清空”。这里在 Application.onCreate 的最早期（任何 DataStore / Room
 * 访问之前）把旧文件复制到新名字，并把旧文件和已存在的新文件保留为备份。
 *
 * 幂等：完成后在 todaylink_local_migration 里记标记，后续启动不再重复复制。
 */
object LocalDataMigration {
    private const val TAG = "LocalDataMigration"
    private const val MIGRATION_PREFS = "todaylink_local_migration"
    private const val KEY_V1_DONE = "legacy_linkup_migrated_v1"
    private const val BACKUP_SUFFIX = ".bak-v162"

    @JvmStatic
    fun migrateIfNeeded(context: Context) {
        val guard = context.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE)
        if (guard.getBoolean(KEY_V1_DONE, false)) return

        var changed = false
        var failed = false
        try {
            // 1) DataStore preferences: files/datastore/linkup_settings.preferences_pb
            val dsDir = File(context.filesDir, "datastore")
            val oldDs = File(dsDir, "linkup_settings.preferences_pb")
            if (oldDs.exists()) {
                val newDs = File(dsDir, "todaylink_settings.preferences_pb")
                backupOnce(newDs)
                copyFile(oldDs, newDs)
                changed = true
            }

            // 2) Room database: databases/linkup.db（连同 -wal / -shm / -journal）
            val oldDb = context.getDatabasePath("linkup.db")
            if (oldDb.exists()) {
                val dbDir = oldDb.parentFile
                val newDb = context.getDatabasePath("todaylink.db")
                if (dbDir != null) {
                    val oldWal = File(dbDir, "linkup.db-wal")
                    val oldShm = File(dbDir, "linkup.db-shm")
                    val oldJournal = File(dbDir, "linkup.db-journal")
                    val newWal = File(dbDir, "todaylink.db-wal")
                    val newShm = File(dbDir, "todaylink.db-shm")
                    val newJournal = File(dbDir, "todaylink.db-journal")

                    backupOnce(newDb)
                    // 目标侧的 WAL/SHM 不属于旧库，必须清掉，否则拼接可能损坏数据库
                    newWal.delete()
                    newShm.delete()
                    newJournal.delete()

                    copyFile(oldDb, newDb)
                    if (oldWal.exists()) copyFile(oldWal, newWal)
                    if (oldShm.exists()) copyFile(oldShm, newShm)
                    if (oldJournal.exists()) copyFile(oldJournal, newJournal)
                    changed = true
                }
            }

            // 3) SharedPreferences：逐项按类型复制到新名字，保留新文件里旧文件没有的键
            if (copySharedPreferences(context, "linkup_kv", "todaylink_kv")) changed = true
            if (copySharedPreferences(context, "linkup_events", "todaylink_events")) changed = true
        } catch (t: Throwable) {
            failed = true
            Log.w(TAG, "legacy local data migration failed", t)
        }

        if (!failed) {
            guard.edit().putBoolean(KEY_V1_DONE, true).apply()
        }
        if (changed) Log.i(TAG, "legacy linkup_* local data migrated to todaylink_*")
    }

    private fun backupOnce(file: File) {
        if (!file.exists()) return
        val backup = File(file.parentFile, file.name + BACKUP_SUFFIX)
        if (!backup.exists()) {
            runCatching { file.copyTo(backup, overwrite = false) }
        }
    }

    private fun copyFile(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        src.copyTo(dst, overwrite = true)
    }

    private fun copySharedPreferences(context: Context, oldName: String, newName: String): Boolean {
        val old = context.getSharedPreferences(oldName, Context.MODE_PRIVATE)
        val all = old.all
        if (all.isEmpty()) return false
        val target = context.getSharedPreferences(newName, Context.MODE_PRIVATE)
        val editor = target.edit()
        for ((key, value) in all) {
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, (value as Set<String>).toSet())
                }
                else -> Unit
            }
        }
        return editor.commit()
    }
}
