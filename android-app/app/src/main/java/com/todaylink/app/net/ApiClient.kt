package com.todaylink.app.net

import com.todaylink.app.core.HttpClients
import android.content.Context
import com.todaylink.app.BuildConfig
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.data.AppUsageEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ConnectionSpec
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 服务端业务错误 / HTTP 错误。带上真实 HTTP code 与服务端 code，
 * 上层据此判断是否登录失效，不再靠 message 里的中文文案猜。
 */
class ApiException(
    val httpCode: Int,
    val serverCode: String,
    message: String,
) : IOException(message) {
    /** 登录态已失效（令牌无效 / 会话被撤销 / 账号被禁用），应清登录态退回登录页 */
    val authInvalid: Boolean
        get() = httpCode == 401 || serverCode in setOf(
            "SESSION_REVOKED", "ACCOUNT_DISABLED", "SESSION_EXPIRED",
            "NOT_LOGGED_IN", "DEVICE_SHARING_REMOVED",
            // 1.1.8 服务端：无 sid 的老令牌一律要求重新登录
            "TOKEN_OBSOLETE",
        )
}

class ApiClient(private val context: Context) {

    private val prefs = AppPrefs(context)
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    /** 全进程共用一个连接池：ViewModel、Uploader、Service 各自 new 一套会白白多开线程 */
    private val http: OkHttpClient
        get() = sharedHttp

    // ---------- 基础请求 ----------

    private suspend fun baseUrl(override: String? = null): String {
        // 优先级：调用方显式指定（登录/测连时就是用户刚填的那个地址）> 本地已保存 > 内置默认值。
        // 登录必须用「用户眼前这个地址」，不能用 built-in 常量，否则改服务器等于没改。
        val raw = override?.trim()?.takeIf { it.isNotBlank() }
            ?: prefs.current().serverUrl.takeIf { it.isNotBlank() }
            ?: com.todaylink.app.core.ServerConfig.BASE_URL
        if (raw.isBlank()) throw IOException("服务器地址未配置")
        // 统一走 ServerEndpoint 收敛，避免这里和登录页出现两套规则
        val normalized = when (val r = com.todaylink.app.core.ServerEndpoint.normalize(raw)) {
            is com.todaylink.app.core.ServerEndpoint.Result.Ok -> r.url
            is com.todaylink.app.core.ServerEndpoint.Result.Error -> throw IOException(r.message)
        }
        // 协议兜底：只允许 http / https，避免被其它 scheme 注入
        if (!normalized.startsWith("https://", ignoreCase = true) &&
            !normalized.startsWith("http://", ignoreCase = true)
        ) {
            throw IOException("服务器地址只支持 http:// 或 https://")
        }
        return normalized
    }

    private suspend fun rawRequest(
        path: String,
        method: String = "GET",
        body: String? = null,
        auth: Boolean = true,
        base: String? = null,
    ): String {
        val url = baseUrl(base) + path
        val builder = Request.Builder().url(url)
        if (auth) {
            val token = prefs.current().token
            if (token.isBlank()) throw IOException("未登录")
            builder.addHeader("Authorization", "Bearer $token")
        }
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            else -> builder.method(method, (body ?: "{}").toRequestBody(JSON_MEDIA))
        }
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            val message = runCatching { root?.get("message")?.jsonPrimitive?.contentOrNull }.getOrNull()
            val serverCode = runCatching { root?.get("code")?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()
            val ok = runCatching { root?.get("ok")?.jsonPrimitive?.booleanOrNull }.getOrNull()
            if (!response.isSuccessful) {
                throw ApiException(response.code, serverCode, message ?: "HTTP ${response.code}")
            }
            // 服务端也可能用 200 + {"ok": false} 表达业务失败，不能当成功把 body 交给上层
            if (ok == false) {
                throw ApiException(response.code, serverCode, message ?: "HTTP ${response.code}")
            }
            return text
        }
    }

    private fun <T> parse(text: String, deserializer: DeserializationStrategy<T>): T =
        json.decodeFromString(deserializer, text)

    // ---------- 健康检查 / 版本 ----------

    /** 不带鉴权，用于确认服务端可达并拿到服务端版本号；base 供登录页「测试连接」使用 */
    suspend fun health(base: String? = null): Result<HealthResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/health", auth = false, base = base), HealthResponse.serializer())
        }
    }

    // ---------- 账号 ----------

    suspend fun register(
        base: String,
        account: String,
        password: String,
        name: String,
        smsCode: String = "",
    ): Result<AuthResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(
                RegisterRequest.serializer(),
                RegisterRequest(
                    account.trim(),
                    password,
                    name.trim().ifBlank { account.trim() },
                    smsCode.trim(),
                ),
            )
            parse(
                rawRequest("/api/auth/register", "POST", body, auth = false, base = base),
                AuthResponse.serializer(),
            )
        }
    }

    /**
     * 1.2.0：发送注册验证码。
     *
     * 服务端四层限流（同号 60 秒 / 同号每日 10 条 / 同 IP 每小时 20 条 / 全局每分钟 100 条），
     * 这里不做任何本地放行判断 —— 只照服务端返回的 cooldownSec 起倒计时，
     * 免得两端各有一套口径，用户被本地计数卡住却不知道为什么。
     */
    suspend fun sendSmsCode(
        base: String,
        phone: String,
        purpose: String = "login",
    ): Result<SmsCodeResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(
                SmsCodeRequest.serializer(),
                SmsCodeRequest(phone.trim(), purpose),
            )
            parse(
                rawRequest("/api/auth/sms-code", "POST", body, auth = false, base = base),
                SmsCodeResponse.serializer(),
            )
        }
    }

    /**
     * 1.3.0：验证码登录。
     *
     * 服务端校验通过后会直接建会话并踢掉原设备（不再走算术题）——
     * 能收到短信已经证明了号码归属，再答一道题只是添堵。
     */
    suspend fun loginSms(
        base: String,
        phone: String,
        code: String,
        deviceId: String,
        deviceName: String,
    ): Result<AuthResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(
                LoginSmsRequest.serializer(),
                LoginSmsRequest(
                    phone = phone.trim(),
                    code = code.trim(),
                    deviceId = deviceId,
                    deviceName = deviceName,
                    platform = "android",
                ),
            )
            parse(
                rawRequest("/api/auth/login-sms", "POST", body, auth = false, base = base),
                AuthResponse.serializer(),
            )
        }
    }

    /**
     * 登录：带上本机 deviceId / 机型名。
     * 账号已经在别的手机上登录时，服务端不会挤掉原来那台，而是返回 pending + 一条绑定申请，
     * 由原手机同意后才签发只读令牌。
     */
    suspend fun login(
        account: String,
        password: String,
        deviceId: String,
        deviceName: String,
        base: String? = null,
    ): Result<AuthResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(
                LoginRequest.serializer(),
                LoginRequest(
                    account = account.trim(),
                    password = password,
                    deviceId = deviceId,
                    deviceName = deviceName,
                    platform = "android",
                ),
            )
            parse(
                rawRequest("/api/auth/login", "POST", body, auth = false, base = base),
                AuthResponse.serializer(),
            )
        }
    }

    /**
     * 换设备登录第二段：带上验证码答案。
     *
     * 仍然重新带一次账号密码 —— 验证码 id 是明文返回的，
     * 只凭 id + 答案就能换 token 的话，截获一次响应就能接管账号。
     */
    suspend fun verifyLogin(
        account: String,
        password: String,
        deviceId: String,
        deviceName: String,
        challengeId: String,
        answer: Int,
        base: String? = null,
    ): Result<AuthResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("account", account.trim())
                put("password", password)
                put("deviceId", deviceId)
                put("deviceName", deviceName)
                put("platform", "android")
                put("challengeId", challengeId)
                put("answer", answer)
            }.toString()
            parse(
                rawRequest("/api/auth/login/verify", "POST", payload, auth = false, base = base),
                AuthResponse.serializer(),
            )
        }
    }

    /** 申请方轮询审批结果（无登录态，用 requestId + secret 鉴权；base 必须与登录时一致） */
    suspend fun deviceRequestStatus(
        requestId: String,
        secret: String,
        base: String? = null,
    ): Result<DeviceRequestStatusResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(
                rawRequest(
                    "/api/devices/requests/$requestId/status?secret=${java.net.URLEncoder.encode(secret, "UTF-8")}",
                    auth = false,
                    base = base,
                ),
                DeviceRequestStatusResponse.serializer(),
            )
        }
    }

    /**
     * 把老令牌（1.0.5 时代，没有会话 ID）升级成带会话的令牌。
     * 服务端按 deviceId 补一条 owner 会话，用户不用退出重登。
     */
    suspend fun registerDevice(deviceId: String, deviceName: String): Result<RegisterDeviceResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = buildJsonObject {
                    put("deviceId", deviceId)
                    put("deviceName", deviceName)
                    put("platform", "android")
                }.toString()
                parse(rawRequest("/api/devices/register", "POST", body), RegisterDeviceResponse.serializer())
            }
        }

    /** 本账号登录过的手机 + 待审批的绑定申请 */
    suspend fun devices(): Result<DevicesResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/devices"), DevicesResponse.serializer()) }
    }

    suspend fun approveDevice(requestId: String): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/devices/requests/$requestId/approve", "POST", "{}"), BasicResponse.serializer())
        }
    }

    suspend fun rejectDevice(requestId: String): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/devices/requests/$requestId/reject", "POST", "{}"), BasicResponse.serializer())
        }
    }

    /** 撤销某台共享手机的权限：它的令牌立即失效 */
    suspend fun revokeDevice(sessionId: String): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/devices/$sessionId", "DELETE"), BasicResponse.serializer())
        }
    }

    /** 切换主设备：目标会话升 owner，原主设备降 companion（不踢下线） */
    suspend fun switchPrimary(sessionId: String): Result<PrimarySwitchResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/devices/$sessionId/primary", "POST", "{}"),
                    PrimarySwitchResponse.serializer(),
                )
            }
        }

    /** 主设备开关某台共享设备的「自身定位展示」（默认关闭，主设备不套用） */
    suspend fun setLocationShare(sessionId: String, enabled: Boolean): Result<BasicResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = buildJsonObject { put("enabled", enabled) }.toString()
                parse(
                    rawRequest("/api/devices/$sessionId/location-share", "POST", body),
                    BasicResponse.serializer(),
                )
            }
        }

    /** 按设备取「当前定位」展示点：仅共享设备且开关开启时有点 */
    suspend fun deviceLocation(sessionId: String, userId: String): Result<DeviceLocationResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/devices/$sessionId/location?userId=$userId"),
                    DeviceLocationResponse.serializer(),
                )
            }
        }

    /**
     * 共享设备上报自己的展示点（最低精度档）。
     * 服务端只写独立展示表，绝不写进定位点 / 轨迹 / 停留，服务端另有开关硬闸。
     */
    suspend fun postDisplayLocation(
        lat: Double,
        lon: Double,
        ts: Long,
        accuracy: Float,
        provider: String,
    ): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("lat", lat)
                put("lon", lon)
                put("ts", ts)
                put("accuracy", accuracy.toDouble())
                put("provider", provider)
            }.toString()
            parse(rawRequest("/api/devices/display-location", "POST", body), BasicResponse.serializer())
        }
    }

    /** 退出登录时顺手把本机会话作废，避免新手机登录时被要求向一台已退出的手机申请 */
    suspend fun logout(): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/auth/logout", "POST", "{}"), BasicResponse.serializer()) }
    }

    suspend fun me(): Result<MeResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/auth/me"), MeResponse.serializer()) }
    }

    // ---------- 配对 ----------

    suspend fun createPairCode(): Result<CodeResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/pairs/code", "POST"), CodeResponse.serializer()) }
    }

    suspend fun redeemCode(code: String): Result<RedeemResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(RedeemRequest.serializer(), RedeemRequest(code.trim()))
            parse(rawRequest("/api/pairs/redeem", "POST", body), RedeemResponse.serializer())
        }
    }

    suspend fun pairs(): Result<PairsResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/pairs"), PairsResponse.serializer()) }
    }

    suspend fun saveConsent(pairId: String, consent: ConsentDto): Result<BasicResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(ConsentRequest.serializer(), ConsentRequest(consent))
                parse(
                    rawRequest("/api/pairs/$pairId/consent", "POST", body),
                    BasicResponse.serializer(),
                )
            }
        }

    suspend fun unbind(pairId: String): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/pairs/$pairId", "DELETE"), BasicResponse.serializer())
        }
    }

    // ---------- 位置 / 足迹 ----------

    suspend fun latestPoint(userId: String): Result<LatestPointResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(
                rawRequest("/api/locations/latest?userId=$userId"),
                LatestPointResponse.serializer(),
            )
        }
    }

    suspend fun history(userId: String, start: Long, end: Long): Result<HistoryResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/locations/history?userId=$userId&start=$start&end=$end"),
                    HistoryResponse.serializer(),
                )
            }
        }

    suspend fun trips(userId: String, start: Long, end: Long): Result<TripsResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/trips?userId=$userId&start=$start&end=$end"),
                    TripsResponse.serializer(),
                )
            }
        }

    suspend fun uploadBatch(request: BatchRequest): Result<BasicResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(BatchRequest.serializer(), request)
                parse(rawRequest("/api/locations/batch", "POST", body), BasicResponse.serializer())
            }
        }

    /**
     * 上报到达 / 离开事件。
     *
     * 服务端在收到 arrived 且停留时长够阈值时，会自己给对方发一条 `kind=stay` 的消息。
     * 所以这里**只关心事件本身**，不负责拼文案 —— 文案在服务端拼，改文案不用发版。
     */
    suspend fun uploadStayEvents(request: StayEventsRequest): Result<BasicResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(StayEventsRequest.serializer(), request)
                parse(rawRequest("/api/stay-events", "POST", body), BasicResponse.serializer())
            }
        }

    /** 拉服务端下发的判定阈值（改参数不发版） */
    suspend fun config(): Result<AppConfigResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/config"), AppConfigResponse.serializer())
        }
    }

    /** 后台心跳：让服务端知道本机还在线（静止时没有位置点） */
    suspend fun presence(): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/presence", "POST", "{}"), BasicResponse.serializer())
        }
    }

    /** 查对方最后一次有动静的时间（心跳或位置点） */
    suspend fun partnerPresence(userId: String): Result<PresenceResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(rawRequest("/api/presence?userId=$userId"), PresenceResponse.serializer())
            }
        }

    /** 后台运行稳定性：只上报按小时的聚合计数，不上传日志/位置/聊天内容 */
    suspend fun reportRuntimeHealth(request: RuntimeHealthReportRequest): Result<RuntimeHealthReportResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(RuntimeHealthReportRequest.serializer(), request)
                parse(rawRequest("/api/runtime-health/report", "POST", body), RuntimeHealthReportResponse.serializer())
            }
        }

    /** 读取当天「我 / 对方」24 小时稳定性（精简页面使用） */
    suspend fun runtimeHealth(date: String, tzOffsetMinutes: Int): Result<RuntimeHealthResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/runtime-health?date=$date&tzOffsetMinutes=$tzOffsetMinutes"),
                    RuntimeHealthResponse.serializer(),
                )
            }
        }

    // ---------- 聊天 ----------

    suspend fun sendMessage(
        body: String,
        ephemeral: Boolean = false,
        id: String = "",
        /** '' 文字 / image 图片 / sticker 表情 / voice 语音 */
        kind: String = "",
        quoteId: String = "",
        quoteBody: String = "",
        quoteFrom: String = "",
        /** 语音消息时长（毫秒），其他类型传 0 */
        durationMs: Long = 0L,
    ): Result<SendMessageResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject {
                    put("body", body)
                    if (ephemeral) put("ephemeral", true)
                    // 带上本地 id：服务端原样保存，本地存档就不用在回执后换 key，
                    // 「本地同步至服务器」重推同一条也不会产生两个 id
                    if (id.isNotBlank()) put("id", id)
                    if (kind.isNotBlank()) put("kind", kind)
                    if (kind == "voice" && durationMs > 0L) put("durationMs", durationMs)
                    if (quoteId.isNotBlank()) {
                        put("quoteId", quoteId)
                        put("quoteBody", quoteBody)
                        put("quoteFrom", quoteFrom)
                    }
                }.toString()
                parse(rawRequest("/api/messages", "POST", payload), SendMessageResponse.serializer())
            }
        }

    /**
     * 撤回：服务端只放行「本人 + 60 秒内」，超时会返回 409。
     * 失败原因要能原样显示给用户（「超过 60 秒，撤不回了」比「操作失败」有用）。
     */
    suspend fun recallMessage(id: String): Result<RecallResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/messages/$id/recall", "POST", "{}"), RecallResponse.serializer())
        }
    }

    /**
     * 上传图片：base64 JSON，不走 multipart。
     * 返回相对地址（/uploads/xxx.jpg），显示时自己拼 baseUrl。
     */
    suspend fun uploadImage(dataUrl: String): Result<UploadResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject { put("data", dataUrl) }.toString()
            parse(rawRequest("/api/upload", "POST", payload), UploadResponse.serializer())
        }
    }

    /**
     * 语音转文字：只传音频地址，服务端自己去本地目录读文件。
     *
     * 不在这里把音频再 POST 一遍 —— 上行带宽在弱网下是最贵的，
     * 而且两处各有一份大小限制迟早会打架。
     */
    suspend fun transcribe(url: String): Result<AsrResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject { put("url", url) }.toString()
            parse(rawRequest("/api/asr", "POST", payload), AsrResponse.serializer())
        }
    }

    // ---------- 相册库（M1：上传 / 列表 / 详情） ----------

    /**
     * 相册列表。
     *
     * 游标分页：首次不带 cursor，之后把上一页的 nextCursor 原样带回来。
     * 不用 offset —— 两人同时往里加照片时，offset 翻页会漏图或重复。
     */
    suspend fun albumPhotos(cursor: String? = null, limit: Int = 36): Result<AlbumPhotosResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val query = buildString {
                    append("/api/album/photos?limit=").append(limit.coerceIn(1, 100))
                    if (!cursor.isNullOrBlank()) {
                        append("&cursor=")
                        append(java.net.URLEncoder.encode(cursor, "UTF-8"))
                    }
                }
                parse(rawRequest(query), AlbumPhotosResponse.serializer())
            }
        }

    /** 照片详情（含记录）。已删除的照片返回 200 + state=deleted，而不是 404 */
    suspend fun albumPhoto(id: String): Result<AlbumPhotoResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(
                rawRequest("/api/album/photos/${java.net.URLEncoder.encode(id, "UTF-8")}"),
                AlbumPhotoResponse.serializer(),
            )
        }
    }

    /**
     * 上传一张照片到相册。
     *
     * dataUrl 走和聊天图片同一条 base64 管线（不引 multipart，服务端只依赖 express.json）。
     * 宽高只是给界面排版用，服务端不校验；拿不到就传 0。
     *
     * 重复照片服务端返回 409 + code=ALBUM_DUPLICATE，rawRequest 会抛 ApiException，
     * 调用方按 serverCode 判定「已在相册」而不是「失败」。
     */
    suspend fun albumUpload(dataUrl: String, width: Int = 0, height: Int = 0): Result<AlbumUploadResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject {
                    put("data", dataUrl)
                    if (width > 0) put("width", width)
                    if (height > 0) put("height", height)
                }.toString()
                parse(rawRequest("/api/album/photos", "POST", payload), AlbumUploadResponse.serializer())
            }
        }

    /**
     * 把已上传的聊天图片加入相册（长按聊天图 →「加入相册」）。
     *
     * 不重传字节：只把站内地址给服务端，由它复制一份进 uploads/album。
     * 这样老聊天记录里的原图不会被移走。
     */
    suspend fun albumImport(url: String): Result<AlbumUploadResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject { put("url", url) }.toString()
            parse(rawRequest("/api/album/photos", "POST", payload), AlbumUploadResponse.serializer())
        }
    }

    /* ── 相册：双方确认删除 / 记录 / 浏览 ── */

    /** 发起删除：对方确认后才会真的删 */
    suspend fun albumRequestDelete(photoId: String): Result<AlbumDeleteResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(
                rawRequest("/api/album/photos/${enc(photoId)}/delete-request", "POST", "{}"),
                AlbumDeleteResponse.serializer(),
            )
        }
    }

    /** 同意 / 拒绝对方的删除请求 */
    suspend fun albumRespondDelete(requestId: String, approve: Boolean): Result<AlbumDeleteResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject { put("approve", approve) }.toString()
                parse(
                    rawRequest("/api/album/delete-requests/${enc(requestId)}/respond", "POST", payload),
                    AlbumDeleteResponse.serializer(),
                )
            }
        }

    /** 撤销自己发起的删除请求 */
    suspend fun albumCancelDelete(requestId: String): Result<AlbumDeleteResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(
                rawRequest("/api/album/delete-requests/${enc(requestId)}/cancel", "POST", "{}"),
                AlbumDeleteResponse.serializer(),
            )
        }
    }

    /** 拉待确认的删除请求（离线期间错过的推送靠它对账） */
    suspend fun albumPendingDeletes(): Result<AlbumPendingDeletesResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/album/delete-requests/pending"), AlbumPendingDeletesResponse.serializer())
        }
    }

    /** 写一条记录（信封背面） */
    suspend fun albumAddRecord(photoId: String, body: String): Result<AlbumRecordResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject { put("body", body) }.toString()
                parse(
                    rawRequest("/api/album/photos/${enc(photoId)}/records", "POST", payload),
                    AlbumRecordResponse.serializer(),
                )
            }
        }

    /** 删自己的记录（服务端只放行作者本人） */
    suspend fun albumDeleteRecord(photoId: String, recordId: String): Result<AlbumRecordResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/album/photos/${enc(photoId)}/records/${enc(recordId)}", "DELETE", "{}"),
                    AlbumRecordResponse.serializer(),
                )
            }
        }

    /** 上报一次浏览（服务端 60 秒内只记一次），返回最新汇总 */
    suspend fun albumView(photoId: String): Result<AlbumViewResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/album/photos/${enc(photoId)}/view", "POST", "{}"), AlbumViewResponse.serializer())
        }
    }

    private fun enc(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")
    // ---------- 备忘录 ----------

    suspend fun memos(): Result<MemosResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/memos"), MemosResponse.serializer()) }
    }

    suspend fun syncMemos(request: SyncMemosRequest): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(SyncMemosRequest.serializer(), request)
            parse(rawRequest("/api/memos/sync", "POST", body), BasicResponse.serializer())
        }
    }

    /** 把本地未同步的消息批量推给服务端（幂等：同 id 覆盖） */
    suspend fun syncMessages(request: SyncMessagesRequest): Result<BasicResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(SyncMessagesRequest.serializer(), request)
                parse(rawRequest("/api/messages/sync", "POST", body), BasicResponse.serializer())
            }
        }

    /** 拉服务端全部聊天记录（同步用，不分页） */
    suspend fun allMessages(): Result<MessagesResponse> = withContext(Dispatchers.IO) {
        runCatching {
            parse(rawRequest("/api/messages/sync"), MessagesResponse.serializer())
        }
    }

    /**
     * @param limit 增量窗口上限。老接口默认只回最近 100 条，离线积压时最老那批会被
     *              截掉而水位已前进，消息就再也拉不回来；1.0.16 起客户端显式要 500。
     *              老服务端不认识 limit，忽略即可，行为与以前一致。
     */
    suspend fun messages(since: Long = 0L, limit: Int = 500): Result<MessagesResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val path = if (since > 0) {
                    "/api/messages?since=$since&limit=$limit"
                } else {
                    "/api/messages?limit=$limit"
                }
                parse(rawRequest(path), MessagesResponse.serializer())
            }
        }

    /**
     * 「正在输入」信号：只做一次轻量推送，不落库。
     * 调用方必须节流（见 MainViewModel.onChatDraft），否则每敲一个字就是一次请求。
     * 老服务端没有这个路由，失败直接忽略，不影响发消息。
     */
    suspend fun sendTyping(): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/messages/typing", "POST", "{}"), BasicResponse.serializer()) }
    }

    // ---------- 个人资料 ----------

    suspend fun profile(): Result<ProfileResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/profile"), ProfileResponse.serializer()) }
    }

    suspend fun updateProfile(request: UpdateProfileRequest): Result<ProfileResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(UpdateProfileRequest.serializer(), request)
                parse(rawRequest("/api/profile", "PUT", body), ProfileResponse.serializer())
            }
        }

    /** 上传头像（data URL）；传空串表示清空 */
    suspend fun updateAvatar(dataUrl: String): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject { put("avatar", dataUrl) }.toString()
            parse(rawRequest("/api/profile/avatar", "PUT", body), BasicResponse.serializer())
        }
    }

    /** 上传手机操作记录（开关机 / 应用切换） */
    suspend fun postEvents(events: List<DeviceEventDto>): Result<BasicResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(DeviceEventsRequest.serializer(), DeviceEventsRequest(events))
                parse(rawRequest("/api/events/batch", "POST", body), BasicResponse.serializer())
            }
        }

    /** 读某天的操作记录（看对方需要对方开启「设备状态」授权） */
    suspend fun events(userId: String, date: String): Result<DeviceEventsResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/events?userId=$userId&date=$date"),
                    DeviceEventsResponse.serializer(),
                )
            }
        }

    suspend fun updateStatus(text: String, bg: String, expiresAt: Long): Result<BasicResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(StatusRequest.serializer(), StatusRequest(text, bg, expiresAt))
                parse(rawRequest("/api/profile/status", "PUT", body), BasicResponse.serializer())
            }
        }

    suspend fun setChatRetention(enabled: Boolean): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(ChatRetentionRequest.serializer(), ChatRetentionRequest(enabled))
            parse(rawRequest("/api/profile/chat-retention", "PUT", body), BasicResponse.serializer())
        }
    }

    suspend fun partnerProfile(): Result<PartnerProfileResponse> = withContext(Dispatchers.IO) {
        runCatching { parse(rawRequest("/api/partner/profile"), PartnerProfileResponse.serializer()) }
    }

    // ---------- 设备状态 ----------

    suspend fun postDeviceStatus(request: DeviceStatusRequest): Result<BasicResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = json.encodeToString(DeviceStatusRequest.serializer(), request)
                parse(rawRequest("/api/device/status", "POST", body), BasicResponse.serializer())
            }
        }

    suspend fun deviceStatus(userId: String): Result<DeviceStatusResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/device/status?userId=$userId"),
                    DeviceStatusResponse.serializer(),
                )
            }
        }

    // ---------- 屏幕使用 / 通话 ----------

    suspend fun postUsage(
        date: String,
        unlockCount: Int,
        screenOnMs: Long,
        apps: List<AppUsageEntity>,
        deviceId: String,
        deviceName: String,
    ): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(
                UsageRequest.serializer(),
                UsageRequest(
                    date = date,
                    unlockCount = unlockCount,
                    screenOnMs = screenOnMs,
                    apps = apps.map { AppUsageDto(it.packageName, it.appName, it.totalMs) },
                    deviceId = deviceId,
                    deviceName = deviceName,
                ),
            )
            parse(rawRequest("/api/usage/daily", "POST", body), BasicResponse.serializer())
        }
    }

    suspend fun postCalls(
        date: String,
        incoming: Int,
        outgoing: Int,
        missed: Int,
        totalDurationMs: Long,
    ): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(
                CallsRequest.serializer(),
                CallsRequest(date, incoming, outgoing, missed, totalDurationMs),
            )
            parse(rawRequest("/api/calls/daily", "POST", body), BasicResponse.serializer())
        }
    }

    suspend fun postMovement(
        date: String,
        steps: Int,
        distanceM: Double,
        deviceId: String,
    ): Result<BasicResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(
                MovementRequest.serializer(),
                MovementRequest(date = date, steps = steps, distanceM = distanceM, deviceId = deviceId),
            )
            parse(rawRequest("/api/movement/daily", "POST", body), BasicResponse.serializer())
        }
    }

    // ---------- 报告聚合 ----------

    suspend fun overview(userId: String, date: String): Result<OverviewResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                parse(
                    rawRequest("/api/reports/overview?userId=$userId&date=$date"),
                    OverviewResponse.serializer(),
                )
            }
        }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val sharedHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dispatcher(HttpClients.dispatcher)
                .connectionPool(HttpClients.connectionPool)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                // 支持 HTTPS（TLS 1.2+ 现代套件）与明文 HTTP（自建/LAN 服务端默认 HTTP，需显式包含 CLEARTEXT）
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
                /*
                 * 每个请求都带客户端版本。
                 *
                 * 服务端登录/注册/鉴权都会读这个 header 并写到设备会话上，
                 * 后台「设备与会话」才能显示真实版本，而不是「未上报」。
                 * 放全局 header 而不是只放登录请求：升级后下一次任意请求就会刷新，
                 * 不用等用户重新登录。
                 */
                .addInterceptor(Interceptor { chain ->
                    chain.proceed(
                        chain.request().newBuilder()
                            .header("X-Client-Version", BuildConfig.VERSION_NAME)
                            .build(),
                    )
                })
                .build()
        }
    }
}
