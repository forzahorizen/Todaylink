package com.todaylink.app.core

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "todaylink_settings")

data class AppSettings(
    val serverUrl: String = "",
    val token: String = "",
    val userId: String = "",
    val userName: String = "",
    val account: String = "",
    val pairId: String = "",
    val partnerId: String = "",
    val partnerName: String = "",
    val role: String = "",
    val trackingEnabled: Boolean = false,
    /** saver / balanced / high —— 轻量化默认 balanced */
    val locationMode: String = "balanced",
    val retentionDays: Int = 15,
    /** 地图默认是否卫星图（全屏地图里切换后会记住） */
    val mapSatellite: Boolean = false,
    val deviceId: String = "",
    val deviceName: String = "",
    val myConsentLocation: Boolean = false,
    val myConsentDevice: Boolean = false,
    val myConsentUsage: Boolean = false,
    val myConsentCalls: Boolean = false,
    val partnerConsentLocation: Boolean = false,
    val partnerConsentDevice: Boolean = false,
    val partnerConsentUsage: Boolean = false,
    val partnerConsentCalls: Boolean = false,
    /** 聊天记录是否允许留存服务器（关 = 只实时转发） */
    val chatRetention: Boolean = true,
    /** 给对方打的备注，只在你自己手机生效 */
    val partnerAlias: String = "",
    /** 自己的头像 data URL 本地缓存，启动时不必等接口就能画出来 */
    val myAvatar: String = "",
    /** owner = 主设备（全部权限）；companion = 共享查看设备（只读 + 发消息） */
    val deviceRole: String = "owner",
    /**
     * 服务端下发的停留/离开判定阈值（JSON，原样缓存）。
     * 空串 = 还没拿到过，用 [com.todaylink.app.track.StayConfig] 的默认值。
     * 缓存成字符串而不是拆成十几个字段：以后服务端加阈值不用再改 AppSettings。
     */
    val stayConfigJson: String = "",
    /** 聊天自动同步：进聊天页时自动「拉服务端 → 推本地未同步」，默认开 */
    val chatAutoSync: Boolean = true,
    /**
     * 精准寻找对方：临时把定位提到最高精度（5 秒一次、GPS）。
     * 开启方 3 分钟没移动就自动关掉，见 TrackingService 的 seekWatchdog。
     */
    val seekPrecision: Boolean = false,
) {
    /**
     * 后台服务是否应该运行：
     * - 完整地图包：只有用户打开「共享位置」才跑定位采集；
     * - 无地图 Key 轻量包：没有定位功能，但设备状态/使用统计/心跳/消息推送仍由后台服务负责，
     *   登录后即运行（不申请也不使用任何定位权限）。
     */
    val backgroundCollectionEnabled: Boolean
        get() = trackingEnabled || !com.todaylink.app.BuildConfig.HAS_MAP
}

class AppPrefs(private val context: Context) {

    private object K {
        val serverUrl = stringPreferencesKey("server_url")
        val token = stringPreferencesKey("token")
        val userId = stringPreferencesKey("user_id")
        val userName = stringPreferencesKey("user_name")
        val account = stringPreferencesKey("account")
        val pairId = stringPreferencesKey("pair_id")
        val partnerId = stringPreferencesKey("partner_id")
        val partnerName = stringPreferencesKey("partner_name")
        val role = stringPreferencesKey("role")
        val trackingEnabled = booleanPreferencesKey("tracking_enabled")
        val locationMode = stringPreferencesKey("location_mode")
        val retentionDays = intPreferencesKey("retention_days")
        val mapSatellite = booleanPreferencesKey("map_satellite")
        val deviceId = stringPreferencesKey("device_id")
        val legacyDeviceId = stringPreferencesKey("device_id_legacy")
        val deviceName = stringPreferencesKey("device_name")
        val myLocation = booleanPreferencesKey("my_consent_location")
        val myDevice = booleanPreferencesKey("my_consent_device")
        val myUsage = booleanPreferencesKey("my_consent_usage")
        val myCalls = booleanPreferencesKey("my_consent_calls")
        val partnerLocation = booleanPreferencesKey("partner_consent_location")
        val partnerDevice = booleanPreferencesKey("partner_consent_device")
        val partnerUsage = booleanPreferencesKey("partner_consent_usage")
        val partnerCalls = booleanPreferencesKey("partner_consent_calls")
        val chatRetention = booleanPreferencesKey("chat_retention")
        val partnerAlias = stringPreferencesKey("partner_alias")
        val myAvatar = stringPreferencesKey("my_avatar")
        /** 头像缓存属于哪个账号。不同账号绝不共用，否则换号后首页还挂着上一个人的脸 */
        val myAvatarOwner = stringPreferencesKey("my_avatar_owner")
        val deviceRole = stringPreferencesKey("device_role")
        val stayConfigJson = stringPreferencesKey("stay_config_json")
        val chatAutoSync = booleanPreferencesKey("chat_auto_sync")
        val seekPrecision = booleanPreferencesKey("seek_precision")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { p ->
        val userId = p[K.userId] ?: ""
        /*
         * 头像本地缓存按账号隔离。
         * 原来是「一个全局 my_avatar」：A 换头像 → 缓存 → 退出 → 登录 B（没头像），
         * 首页就把 A 的脸画出来了。owner 对不上就当没有缓存，宁可显示首字也不能串号。
         */
        val avatar = if (userId.isNotBlank() && p[K.myAvatarOwner].orEmpty() == userId) {
            p[K.myAvatar].orEmpty()
        } else {
            ""
        }
        AppSettings(
            // 服务器地址已内置：老版本存过地址就沿用（同一台服务器），没有就用 APK 里的常量
            serverUrl = p[K.serverUrl]?.takeIf { it.isNotBlank() } ?: ServerConfig.BASE_URL,
            token = SecureTokenStore.decrypt(p[K.token] ?: ""),
            userId = userId,
            userName = p[K.userName] ?: "",
            account = p[K.account] ?: "",
            pairId = p[K.pairId] ?: "",
            partnerId = p[K.partnerId] ?: "",
            partnerName = p[K.partnerName] ?: "",
            role = p[K.role] ?: "",
            trackingEnabled = p[K.trackingEnabled] ?: false,
            locationMode = p[K.locationMode] ?: "balanced",
            retentionDays = p[K.retentionDays] ?: 15,
            mapSatellite = p[K.mapSatellite] ?: false,
            deviceId = p[K.deviceId] ?: "",
            deviceName = p[K.deviceName] ?: "",
            myConsentLocation = p[K.myLocation] ?: false,
            myConsentDevice = p[K.myDevice] ?: false,
            myConsentUsage = p[K.myUsage] ?: false,
            myConsentCalls = p[K.myCalls] ?: false,
            partnerConsentLocation = p[K.partnerLocation] ?: false,
            partnerConsentDevice = p[K.partnerDevice] ?: false,
            partnerConsentUsage = p[K.partnerUsage] ?: false,
            partnerConsentCalls = p[K.partnerCalls] ?: false,
            chatRetention = p[K.chatRetention] ?: true,
            partnerAlias = p[K.partnerAlias] ?: "",
            myAvatar = avatar,
            deviceRole = p[K.deviceRole] ?: "owner",
            stayConfigJson = p[K.stayConfigJson] ?: "",
            chatAutoSync = p[K.chatAutoSync] ?: true,
            seekPrecision = p[K.seekPrecision] ?: false,
        )
    }

    suspend fun current(): AppSettings = settings.first()

    suspend fun setServerUrl(value: String) = edit { it[K.serverUrl] = value.trim() }
    suspend fun setTrackingEnabled(value: Boolean) = edit { it[K.trackingEnabled] = value }
    suspend fun setLocationMode(value: String) = edit { it[K.locationMode] = value }
    suspend fun setRetentionDays(value: Int) = edit { it[K.retentionDays] = value }
    suspend fun setMapSatellite(value: Boolean) = edit { it[K.mapSatellite] = value }
    suspend fun setChatRetention(value: Boolean) = edit { it[K.chatRetention] = value }
    suspend fun setStayConfigJson(value: String) = edit { it[K.stayConfigJson] = value }
    suspend fun setChatAutoSync(value: Boolean) = edit { it[K.chatAutoSync] = value }
    suspend fun setSeekPrecision(value: Boolean) = edit { it[K.seekPrecision] = value }
    suspend fun setPartnerAlias(value: String) = edit { it[K.partnerAlias] = value.trim().take(24) }
    /** 写头像缓存时一并记下归属账号；传空串 = 清掉（服务端说这人没头像） */
    suspend fun setMyAvatar(value: String) = edit {
        val owner = it[K.userId].orEmpty()
        if (value.isBlank() || owner.isBlank()) {
            it.remove(K.myAvatar)
            it.remove(K.myAvatarOwner)
        } else {
            it[K.myAvatar] = value
            it[K.myAvatarOwner] = owner
        }
    }

    /** @return false 表示 Keystore 不可用，令牌没有被写盘（调用方应提示登录失败） */
    suspend fun saveAuth(
        serverUrl: String,
        token: String,
        userId: String,
        userName: String,
        account: String,
        deviceRole: String = "owner",
    ): Boolean {
        // 宁可登录失败也不把令牌明文落盘
        val encryptedToken = SecureTokenStore.encrypt(token)
        if (encryptedToken.isBlank()) return false
        edit {
            // 换账号登录（含「切换主设备」接手）时，上一个账号留在本地的东西全部失效：
            // 头像、配对对象、备注 —— 不然新账号首页会显示旧账号的脸和旧配对人。
            val previousUser = it[K.userId].orEmpty()
            if (previousUser.isNotBlank() && previousUser != userId) {
                it.remove(K.myAvatar)
                it.remove(K.myAvatarOwner)
                clearPairKeys(it)
            }
            it[K.serverUrl] = serverUrl.trim().ifBlank { ServerConfig.BASE_URL }
            it[K.token] = encryptedToken
            it[K.userId] = userId
            it[K.userName] = userName
            it[K.account] = account
            it[K.deviceRole] = deviceRole
        }
        return true
    }

    /** 共享查看设备：只能看 + 发消息，账号级设置全部只读 */
    suspend fun setDeviceRole(role: String) = edit { it[K.deviceRole] = role }

    /** 老版本把 token 明文写在 DataStore 里，启动时静默转成 Keystore 密文 */
    suspend fun migrateTokenEncryption() {
        val raw = context.dataStore.data.first()[K.token] ?: return
        if (raw.isBlank() || SecureTokenStore.isEncrypted(raw)) return
        val encrypted = SecureTokenStore.encrypt(raw)
        if (encrypted.isNotBlank()) edit { it[K.token] = encrypted }
    }

    suspend fun clearAuth() {
        edit {
            it.remove(K.token)
            it.remove(K.userId)
            it.remove(K.userName)
            it.remove(K.account)
            it.remove(K.myAvatar)
            it.remove(K.myAvatarOwner)
            it.remove(K.deviceRole)
            it[K.trackingEnabled] = false
            clearPairKeys(it)
        }
    }

    suspend fun savePair(pairId: String, partnerId: String, partnerName: String, role: String) {
        edit {
            it[K.pairId] = pairId
            it[K.partnerId] = partnerId
            it[K.partnerName] = partnerName
            it[K.role] = role
        }
    }

    suspend fun clearPair() {
        edit { clearPairKeys(it) }
    }

    suspend fun saveMyConsent(location: Boolean, device: Boolean, usage: Boolean, calls: Boolean) {
        edit {
            it[K.myLocation] = location
            it[K.myDevice] = device
            it[K.myUsage] = usage
            it[K.myCalls] = calls
        }
    }

    suspend fun savePartnerConsent(location: Boolean, device: Boolean, usage: Boolean, calls: Boolean) {
        edit {
            it[K.partnerLocation] = location
            it[K.partnerDevice] = device
            it[K.partnerUsage] = usage
            it[K.partnerCalls] = calls
        }
    }

    /**
     * 本机设备标识。
     *
     * 新装：直接用硬件稳定 ID（见 [HardwareIdentity]），重装/清数据都不变。
     * 已装老版本：保留原来的随机 UUID —— 服务端把 device_id 当作会话主键，
     * 本地单方面换掉会让「同一条会话」对不上号，登录时被当成新设备要求审批。
     * 迁移由 MainViewModel.syncDeviceIdentity() 完成：先请求服务端改会话，**服务端确认后**
     * 才在本地落新值；服务端还是旧版本就不动，下次启动再试。
     */
    suspend fun ensureDeviceId(): String {
        val existing = current().deviceId
        if (existing.isNotBlank()) return existing
        val id = HardwareIdentity.stableId(context)
            ?: UUID.randomUUID().toString().replace("-", "").take(16)
        edit { it[K.deviceId] = id }
        return id
    }

    /** 服务端已接受设备标识迁移后，把本机也切到新 ID（旧的留档备查） */
    suspend fun setDeviceId(id: String) {
        if (id.isBlank()) return
        val old = current().deviceId
        edit {
            if (old.isNotBlank() && old != id) it[K.legacyDeviceId] = old
            it[K.deviceId] = id
        }
    }

    /** 硬件稳定 ID；拿不到返回 null（定制 ROM / 老设备） */
    fun stableDeviceId(): String? = HardwareIdentity.stableId(context)

    /**
     * 设备名落盘前先脱敏：真实机型（"HUAWEI NOP-AN00"）只留在本机，
     * 上传/展示统一用按 deviceId 派生的别名（"设备 A1B2"）。
     */
    suspend fun ensureDeviceName(fallback: String): String {
        val existing = current().deviceName
        if (existing.isNotBlank()) return existing
        val deviceId = ensureDeviceId()
        edit { it[K.deviceName] = com.todaylink.app.track.Sanitizer.deviceName(deviceId, fallback) }
        return current().deviceName
    }

    private fun clearPairKeys(p: androidx.datastore.preferences.core.MutablePreferences) {
        p.remove(K.pairId)
        p.remove(K.partnerId)
        p.remove(K.partnerName)
        p.remove(K.role)
        p.remove(K.partnerAlias)
        p[K.partnerLocation] = false
        p[K.partnerDevice] = false
        p[K.partnerUsage] = false
        p[K.partnerCalls] = false
    }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.dataStore.edit(block)
    }

    // ---------- 连接记录等小型 JSON（SharedPreferences，同步读写） ----------

    private val kv by lazy {
        context.getSharedPreferences("todaylink_kv", Context.MODE_PRIVATE)
    }

    fun kvGet(key: String): String? = kv.getString(key, null)

    fun kvPut(key: String, value: String) {
        kv.edit().putString(key, value).apply()
    }
}
