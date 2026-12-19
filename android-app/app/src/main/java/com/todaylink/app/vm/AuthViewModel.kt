package com.todaylink.app.vm

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.todaylink.app.core.AppPrefs
import com.todaylink.app.core.ServerConfig
import com.todaylink.app.core.ServerEndpoint
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.ApiException
import com.todaylink.app.net.AuthResponse
import com.todaylink.app.net.ConsentDto
import com.todaylink.app.track.TrackingService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 「测试连接」的结果。null 表示还没测过，界面不要假装已连接 */
data class ServerCheck(
    val ok: Boolean,
    val title: String,
    val detail: String = "",
)

data class AuthUiState(
    /** 当前生效的服务器地址（登录页可改，改完持久化；默认取 APK 内置值） */
    val serverUrl: String = ServerConfig.BASE_URL,
    /** 是否展开地址编辑区；收起时只显示连接状态，避免地址出现在截图里 */
    val serverEditing: Boolean = false,
    val serverChecking: Boolean = false,
    val serverCheck: ServerCheck? = null,
    val account: String = "",
    val password: String = "",
    val name: String = "",
    /** 1.3.0：true = 验证码登录（手机号 + 短信码），false = 密码登录 */
    val smsLogin: Boolean = false,
    /*
     * 1.5.0：两段式启动。
     * serverReady=false 时只显示「填写服务器地址」页，不进登录页 ——
     * 安装包里不再内置任何地址，这一步必须由使用者自己完成。
     */
    val serverReady: Boolean = false,
    /**
     * 服务端是否支持短信验证码登录（读 /api/health 的 features.smsLogin）。
     * 不支持就在登录页隐藏验证码入口，而不是让用户点了才发现发不出去。
     */
    val smsSupported: Boolean = false,
    /**
     * 服务端是否支持相册库（M1 起为 true）。
     * null = 还没探活（先按支持处理，避免 tab 一闪出来又消失）；
     * false = 服务端明确不支持 → 底部导航里不出现「相册」。
     */
    val albumSupported: Boolean? = null,
    /** 服务端是否支持后台稳定性小时桶（features.runtimeHealth）；老服务端隐藏入口 */
    val runtimeHealthSupported: Boolean? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val message: String? = null,
    val loggedIn: Boolean = false,
    val userName: String = "",
    val pairId: String = "",
    val partnerId: String = "",
    val partnerName: String = "",
    val role: String = "",
    val myConsent: ConsentDto = ConsentDto(),
    val partnerConsent: ConsentDto = ConsentDto(),
    val pairCode: String = "",
    val pairCodeExpiresAt: Long = 0L,
    val busy: Boolean = false,
    val bootstrapped: Boolean = false,
    /** owner = 主设备（全部权限）；companion = 共享查看设备（只读 + 发消息） */
    val deviceRole: String = "owner",
    /** 已向原手机发出绑定申请，等对方同意 */
    val pendingApproval: Boolean = false,
    val pendingOwnerName: String = "",
    val pendingExpiresAt: Long = 0L,
    /*
     * 1.1.0：单设备在线。
     * 账号正在另一台手机上用时，登录会停在「答一道算术题」这一步，
     * 答对才签令牌，签完立刻把原来那台踢下线（不再有等对方点同意的审批）。
     */
    val needVerify: Boolean = false,
    val challengeId: String = "",
    val challengeQuestion: String = "",
    val onlineDeviceName: String = "",
    val verifyAnswer: String = "",
    /* ── 1.2.0：注册短信验证码 ── */
    val smsCode: String = "",
    /** 发送中：按钮转圈，避免连点 */
    val smsSending: Boolean = false,
    /** 倒计时剩余秒数，由服务端返回的 cooldownSec 起算；0 = 可以点 */
    val smsCooldown: Int = 0,
) {
    val readOnlyDevice: Boolean get() = deviceRole == "companion"
}

class AuthViewModel(app: Application) : AndroidViewModel(app) {

    private companion object {
        /** 与 Service 端、sms.ts 同一口径：1 开头、第二位 3-9、共 11 位 */
        val PHONE_RE = Regex("^1[3-9][0-9]{9}$")
    }

    private val prefs = AppPrefs(app)
    private val api = ApiClient(app)

    val state = MutableStateFlow(AuthUiState())

    /** 等待审批的轮询任务 */
    private var pollJob: Job? = null

    /** 验证码倒计时：连点或切模式时先取消，避免两个协程同时改 smsCooldown */
    private var cooldownJob: Job? = null

    init {
        bootstrap()
    }

    private fun bootstrap() {
        viewModelScope.launch {
            val settings = prefs.current()
            val savedBase = settings.serverUrl.ifBlank { ServerConfig.BASE_URL }
            state.update {
                it.copy(
                    serverUrl = savedBase,
                    /*
                     * 有地址就先放行到登录页，同时后台探活补齐能力位；
                     * 没地址就停在「填写服务器」页 —— 这是 1.5.0 之后的新装默认状态。
                     */
                    serverReady = savedBase.isNotBlank(),
                    account = settings.account,
                    userName = settings.userName,
                    loggedIn = settings.token.isNotBlank(),
                    pairId = settings.pairId,
                    partnerId = settings.partnerId,
                    partnerName = settings.partnerName,
                    role = settings.role,
                    deviceRole = settings.deviceRole,
                    myConsent = ConsentDto(
                        settings.myConsentLocation,
                        settings.myConsentDevice,
                        settings.myConsentUsage,
                        settings.myConsentCalls,
                    ),
                    partnerConsent = ConsentDto(
                        settings.partnerConsentLocation,
                        settings.partnerConsentDevice,
                        settings.partnerConsentUsage,
                        settings.partnerConsentCalls,
                    ),
                )
            }

            if (savedBase.isNotBlank()) {
                // 能力位探活：不阻塞界面，失败也不影响已有登录态
                api.health(savedBase).onSuccess { h -> applyServerCapabilities(h) }
            }

            if (settings.token.isNotBlank()) {
                api.me().onSuccess { me ->
                    // 老令牌（1.0.5 签发，没有会话 ID）→ 静默升级成带会话的令牌。
                    // 不做这一步的话：设备列表永远是空的（服务端不知道是哪台手机），
                    // 多设备审批也认不出主设备。
                    if (me.device == null) {
                        upgradeLegacyToken(me, savedBase)
                        return@onSuccess
                    }
                    // 服务端是唯一权威：主设备被降级/被撤销时以服务端为准
                    val role = me.deviceRole.ifBlank { "owner" }
                    if (role != settings.deviceRole) {
                        prefs.setDeviceRole(role)
                        state.update { s -> s.copy(deviceRole = role) }
                    }
                }.onFailure { e ->
                    // 用真实 HTTP code + 服务端 code 判定登录失效，不再靠中文文案猜
                    if ((e as? ApiException)?.authInvalid == true) {
                        prefs.clearAuth()
                        state.update { s -> s.copy(loggedIn = false, error = "登录已过期，请重新登录") }
                    } else {
                        // 网络不可达时保留登录态，避免离线被强制退出
                        val message = e.message.orEmpty()
                        state.update { s -> s.copy(error = "无法连接服务器：$message") }
                    }
                }
            }

            if (state.value.loggedIn) {
                loadPairs()
            }
            state.update { it.copy(bootstrapped = true) }
        }
    }

    /**
     * 老令牌升级：报上本机 deviceId，服务端补一条 owner 会话并换发新令牌。
     * 失败（比如账号已在另一台手机上登录 → 409）不阻断使用，界面会提示退出重登。
     */
    private suspend fun upgradeLegacyToken(me: com.todaylink.app.net.MeResponse, base: String) {
        val user = me.user ?: return
        val deviceId = prefs.ensureDeviceId()
        val deviceName = buildString {
            append(Build.MANUFACTURER.orEmpty())
            append(' ')
            append(Build.MODEL.orEmpty())
        }.trim().ifBlank { "安卓手机" }

        api.registerDevice(deviceId, deviceName).onSuccess { res ->
            if (res.token.isBlank()) return@onSuccess
            if (prefs.saveAuth(
                    base,
                    res.token,
                    user.id,
                    user.name,
                    user.account,
                    res.deviceRole.ifBlank { "owner" },
                )
            ) {
                state.update { s -> s.copy(deviceRole = res.deviceRole.ifBlank { "owner" }) }
            }
        }
    }

    fun setAccount(value: String) = state.update { it.copy(account = value) }
    fun setPassword(value: String) = state.update { it.copy(password = value) }
    fun setName(value: String) = state.update { it.copy(name = value) }
    fun setSmsCode(value: String) = state.update { it.copy(smsCode = value.filter { it.isLetterOrDigit() }.take(6)) }

    /**
     * 1.2.0：发送注册验证码。
     *
     * 本地只做「手机号长得对不对」这一道预检，其余全交给服务端 ——
     * 频控、已注册判断、通道是否可用都在服务端，客户端另写一套只会两边打架。
     * 倒计时按服务端返回的 cooldownSec 起算，它说等多久就等多久。
     */
    fun sendSmsCode() {
        val s = state.value
        if (s.smsSending || s.smsCooldown > 0) return
        val phone = s.account.trim()
        if (!PHONE_RE.matches(phone)) {
            state.update { it.copy(error = "请先填 11 位手机号") }
            return
        }
        val base = resolveBaseOrError() ?: return
        viewModelScope.launch {
            state.update { it.copy(smsSending = true, error = null, message = null) }
            api.sendSmsCode(base, phone)
                .onSuccess { res ->
                    val wait = res.cooldownSec.coerceIn(30, 600)
                    state.update {
                        it.copy(
                            smsSending = false,
                            message = "验证码已发送，${res.expiresInSec / 60} 分钟内有效",
                            smsCooldown = wait,
                        )
                    }
                    startCooldown(wait)
                }
                .onFailure { e ->
                    // 服务端已经给了可直接展示的中文文案（含「请 N 秒后再试」）
                    state.update { it.copy(smsSending = false, error = e.message ?: "验证码发送失败") }
                }
        }
    }

    private fun startCooldown(seconds: Int) {
        cooldownJob?.cancel()
        cooldownJob = viewModelScope.launch {
            var left = seconds
            while (left > 0) {
                state.update { it.copy(smsCooldown = left) }
                delay(1000)
                left -= 1
            }
            state.update { it.copy(smsCooldown = 0) }
        }
    }
    fun toggleMode() = state.update {
        it.copy(smsLogin = !it.smsLogin, error = null, message = null, smsCooldown = 0)
    }
    fun clearError() = state.update { it.copy(error = null, message = null) }

    // ---------- 服务器地址（登录页可配） ----------

    fun toggleServerEditing() = state.update {
        it.copy(serverEditing = !it.serverEditing, error = null)
    }

    /** 改地址就让上一次的测连结果失效——否则界面会显示「已连接」，但连的是上一个地址 */
    fun setServerUrl(value: String) = state.update {
        it.copy(serverUrl = value, serverCheck = null, error = null)
    }

    /**
     * 1.5.0：服务器页的「测试连接并继续」。
     *
     * 只有探活通过才落盘地址 —— 不留下一台连不上的服务器，避免下次启动卡在这里。
     * 成功后同时记下两个能力：短信登录是否可用、安装包分发地址。
     */
    fun confirmServer() {
        if (state.value.loading) return
        val base = resolveBaseOrError() ?: return
        viewModelScope.launch {
            state.update { it.copy(loading = true, error = null, message = null) }
            api.health(base)
                .onSuccess { h ->
                    prefs.setServerUrl(base)
                    applyServerCapabilities(h)
                    state.update {
                        it.copy(
                            loading = false,
                            serverReady = true,
                            serverUrl = base,
                            serverCheck = ServerCheck(
                                ok = true,
                                title = "连接正常",
                                detail = "服务端 ${h.version.ifBlank { "未知版本" }} · 协议 ${h.proto}",
                            ),
                            error = null,
                        )
                    }
                }
                .onFailure { e ->
                    state.update {
                        it.copy(loading = false, error = friendlyNetworkError(e), serverCheck = null)
                    }
                }
        }
    }

    /** 把服务端下发的能力落到全局：短信登录开关、相册开关、安装包分发地址 */
    private fun applyServerCapabilities(h: com.todaylink.app.net.HealthResponse) {
        ServerConfig.updateBase = h.updateBase.trim()
        state.update {
            it.copy(
                smsSupported = h.features?.smsLogin == true,
                // 老服务端没有 features.album 这个字段 → false → 底部导航不出现「相册」
                albumSupported = h.features?.album == true,
                runtimeHealthSupported = h.features?.runtimeHealth == true,
            )
        }
    }

    /**
     * 测试连接：只打 /api/health（无鉴权），拿到版本与协议号。
     * 这一步既验证地址可达，也验证证书/端口是否正确——比登录失败后再猜原因省事得多。
     */
    fun testServer() {
        val normalized = when (val r = ServerEndpoint.normalize(state.value.serverUrl)) {
            is ServerEndpoint.Result.Ok -> r.url
            is ServerEndpoint.Result.Error -> {
                state.update {
                    it.copy(
                        serverCheck = ServerCheck(false, "地址不合法", r.message),
                        serverChecking = false,
                    )
                }
                return
            }
        }
        viewModelScope.launch {
            state.update { it.copy(serverChecking = true, serverCheck = null, error = null) }
            val started = System.currentTimeMillis()
            val result = api.health(base = normalized)
            val cost = System.currentTimeMillis() - started
            result.onSuccess { h ->
                // 测通了就落盘：用户看到的地址 = 下次启动用的地址，不留「改了没生效」的坑
                runCatching { prefs.setServerUrl(normalized) }
                val title = if (h.ok || h.version.isNotBlank()) "已连接 · v${h.version}" else "服务端响应异常"
                state.update {
                    it.copy(
                        serverUrl = normalized, // 回填规范化结果，用户能看清最终连的是哪里
                        serverChecking = false,
                        serverCheck = ServerCheck(
                            ok = h.ok || h.version.isNotBlank(),
                            title = title,
                            detail = buildString {
                                append("延迟 ${cost}ms")
                                if (h.proto > 0) append(" · 协议 ${h.proto}")
                                if (com.todaylink.app.core.VersionCompat.evaluate(h.version, com.todaylink.app.BuildConfig.VERSION_NAME, h.proto)
                                        is com.todaylink.app.core.VersionCompat.Status.Incompatible
                                ) {
                                    append(" · 与本机协议不兼容")
                                }
                            },
                        ),
                    )
                }
            }.onFailure { e ->
                state.update {
                    it.copy(
                        serverChecking = false,
                        serverCheck = ServerCheck(false, "连接失败", friendlyNetworkError(e)),
                    )
                }
            }
        }
    }

    // ---------- 1.1.0 换设备登录：人机验证 ----------

    fun onVerifyAnswer(value: String) {
        // 只留数字和负号：题目答案不可能是别的字符
        state.update { it.copy(verifyAnswer = value.filter { ch -> ch.isDigit() || ch == '-' }.take(6)) }
    }

    /** 放弃接手，退回账号密码页 */
    fun cancelVerify() {
        state.update {
            it.copy(
                needVerify = false,
                challengeId = "",
                challengeQuestion = "",
                verifyAnswer = "",
                onlineDeviceName = "",
                error = null,
            )
        }
    }

    /**
     * 提交验证码答案。
     *
     * 答错不退出这一步：服务端允许错 3 次，界面只需要把输入框清空再提示。
     * 答对之后走的是和普通登录完全一样的落盘流程 —— 保存 token、记录角色、拉起心跳。
     */
    fun submitVerify() {
        val s = state.value
        if (s.challengeId.isBlank()) return
        val answer = s.verifyAnswer.trim().toIntOrNull()
        if (answer == null) {
            state.update { it.copy(error = "先算一下答案") }
            return
        }

        val base = resolveBaseOrError() ?: return

        viewModelScope.launch {
            state.update { it.copy(loading = true, error = null) }

            val deviceId = prefs.ensureDeviceId()
            val deviceName = buildString {
                append(Build.MANUFACTURER.orEmpty())
                append(' ')
                append(Build.MODEL.orEmpty())
            }.trim().ifBlank { "安卓手机" }

            api.verifyLogin(
                account = s.account,
                password = s.password,
                deviceId = deviceId,
                deviceName = deviceName,
                challengeId = s.challengeId,
                answer = answer,
                base = base,
            ).onSuccess { res ->
                val user = res.user
                if (user == null || res.token.isBlank()) {
                    state.update { it.copy(loading = false, error = "服务器返回异常") }
                    return@onSuccess
                }
                if (!prefs.saveAuth(
                        base,
                        res.token,
                        user.id,
                        user.name,
                        user.account,
                        res.deviceRole.ifBlank { "owner" },
                    )
                ) {
                    state.update {
                        it.copy(loading = false, error = "系统安全存储不可用，无法安全保存登录状态")
                    }
                    return@onSuccess
                }

                state.update {
                    it.copy(
                        loading = false,
                        loggedIn = true,
                        userName = user.name,
                        account = user.account,
                        password = "",
                        error = null,
                        deviceRole = res.deviceRole.ifBlank { "owner" },
                        needVerify = false,
                        challengeId = "",
                        challengeQuestion = "",
                        verifyAnswer = "",
                        message = if (res.kicked.isNotEmpty()) {
                            "已接手，${res.kicked.joinToString("、")} 已下线"
                        } else {
                            null
                        },
                    )
                }
                loadPairs()
                runCatching {
                    com.todaylink.app.track.HeartbeatReceiver.scheduleNext(getApplication())
                    com.todaylink.app.track.KeepAliveJobService.schedule(getApplication())
                }
            }.onFailure { e ->
                // 用服务端结构化 code 判断：失效/过期/锁定才退回密码页，答案错保留题目重试
                val serverCode = (e as? ApiException)?.serverCode.orEmpty()
                val reset = serverCode in setOf("CHALLENGE_INVALID", "CHALLENGE_EXPIRED", "CHALLENGE_LOCKED")
                state.update {
                    it.copy(
                        loading = false,
                        error = friendlyNetworkError(e),
                        verifyAnswer = "",
                        needVerify = if (reset) false else it.needVerify,
                        challengeId = if (reset) "" else it.challengeId,
                    )
                }
            }
        }
    }

    /**
     * 把 OkHttp 的英文异常翻成人话。
     * 真机上「填错端口」会直接甩出
     * "failed to connect to /1.2.3.4 (port 8443) ... after 15000ms"，
     * 用户看不出是地址问题还是网络问题。服务端返回的业务错误（如「账号或密码错误」）原样透传。
     */
    private fun friendlyNetworkError(e: Throwable): String {
        val message = e.message.orEmpty()
        return when {
            message.contains("Certificate", true) || message.contains("SSL", true) ||
                message.contains("Trust", true) -> "证书不受信任或与域名不匹配"
            message.contains("Unable to resolve host", true) -> "域名解析失败，地址可能写错了"
            message.contains("timeout", true) || message.contains("timed out", true) ->
                "连接超时，检查网络或端口"
            message.contains("Failed to connect", true) || message.contains("refused", true) ->
                "端口不通，确认服务器地址和端口"
            else -> message.ifBlank { "网络请求失败" }
        }
    }

    /** 登录/注册真正使用的地址：必须先规范化；不合法就不发请求 */
    private fun resolveBaseOrError(): String? {
        return when (val r = ServerEndpoint.normalize(state.value.serverUrl)) {
            is ServerEndpoint.Result.Ok -> r.url
            is ServerEndpoint.Result.Error -> {
                state.update { it.copy(error = r.message, serverEditing = true) }
                null
            }
        }
    }

    /** 本机型号名：登录时带到服务端，设备列表里显示的也是它 */
    private fun deviceLabel(): String = buildString {
        append(Build.MANUFACTURER.orEmpty())
        append(' ')
        append(Build.MODEL.orEmpty())
    }.trim().ifBlank { "安卓手机" }

    fun submit() {
        val s = state.value
        val base = resolveBaseOrError() ?: return

        /*
         * 1.3.0：两种登录方式，没有注册分支。
         *  - 验证码登录：手机号 + 短信码，服务端校验通过直接接手（不再答算术题）；
         *  - 密码登录：沿用原逻辑，换设备时仍然要答一道算术题。
         * 注册已经关闭，账号只能由后台开通，所以这里不该再出现 register 调用。
         */
        if (s.smsLogin) {
            val phone = s.account.trim()
            if (!PHONE_RE.matches(phone)) {
                state.update { it.copy(error = "请输入 11 位手机号") }
                return
            }
            if (s.smsCode.length < 4) {
                state.update { it.copy(error = "请填写短信验证码") }
                return
            }
            viewModelScope.launch {
                val deviceId = prefs.ensureDeviceId()
                val deviceName = deviceLabel()
                state.update { it.copy(loading = true, error = null, message = null, serverUrl = base) }
                api.loginSms(base, phone, s.smsCode, deviceId, deviceName)
                    .onSuccess { res -> finishLogin(res, base) }
                    .onFailure { e ->
                        state.update { it.copy(loading = false, error = friendlyNetworkError(e)) }
                    }
            }
            return
        }

        if (s.account.isBlank() || s.password.length < 6) {
            state.update { it.copy(error = "账号不能为空，密码至少 6 位") }
            return
        }

        viewModelScope.launch {
            state.update { it.copy(loading = true, error = null, message = null, serverUrl = base) }
            // 地址只在登录成功后由 saveAuth 落盘，登录/校验没成功时不留下一台连不上的服务器
            val deviceId = prefs.ensureDeviceId()
            val deviceName = deviceLabel()

            api.login(s.account, s.password, deviceId, deviceName, base = base)
                .onSuccess { res ->
                    /*
                     * 1.1.0：账号正在另一台手机上用 → 进入人机验证，不再等对方审批。
                     * 现在只密码登录走这里；验证码登录由服务端直接接手。
                     */
                    if (res.needVerify && res.challenge != null) {
                        state.update {
                            it.copy(
                                loading = false,
                                error = null,
                                message = null,
                                needVerify = true,
                                challengeId = res.challenge.id,
                                challengeQuestion = res.challenge.question,
                                onlineDeviceName = res.onlineDevice?.name.orEmpty().ifBlank { "另一台手机" },
                                verifyAnswer = "",
                            )
                        }
                        return@onSuccess
                    }

                    // 账号已在别的手机上：等服务端给的那条绑定申请被原手机同意
                    if (res.pending) {
                        state.update {
                            it.copy(
                                loading = false,
                                error = null,
                                pendingApproval = true,
                                pendingOwnerName = res.ownerDeviceName,
                                pendingExpiresAt = res.expiresAt,
                                message = res.message,
                            )
                        }
                        startPolling(res.requestId, res.requestSecret, res.expiresAt, base)
                        return@onSuccess
                    }

                    finishLogin(res, base)
                }
                .onFailure { e ->
                    state.update { it.copy(loading = false, error = friendlyNetworkError(e)) }
                }
        }
    }

    /** 登录成功后的落盘与收尾：两条登录路径共用，避免只改一处导致行为分叉 */
    private suspend fun finishLogin(res: AuthResponse, base: String) {
        val user = res.user
        if (user == null || res.token.isBlank()) {
            state.update { it.copy(loading = false, error = "服务器返回异常") }
            return
        }
        if (!prefs.saveAuth(
                base,
                res.token,
                user.id,
                user.name,
                user.account,
                res.deviceRole.ifBlank { "owner" },
            )
        ) {
            state.update { it.copy(loading = false, error = "系统安全存储不可用，无法安全保存登录状态") }
            return
        }
        state.update {
            it.copy(
                loading = false,
                loggedIn = true,
                userName = user.name,
                account = user.account,
                password = "",
                smsCode = "",
                error = null,
                message = null,
                deviceRole = res.deviceRole.ifBlank { "owner" },
                pendingApproval = false,
            )
        }
        loadPairs()
        // 登录成功立刻把 3 分钟心跳排上：消息推送兜底和对方失联提醒都挂在这条闹钟上。
        // 只靠 Application.onCreate 排的话，刚登录的用户在下次冷启动前是没有兜底的。
        runCatching {
            com.todaylink.app.track.HeartbeatReceiver.scheduleNext(getApplication())
            com.todaylink.app.track.KeepAliveJobService.schedule(getApplication())
        }
    }

    /**
     * 每 3 秒问一次审批结果；10 分钟没结果就自己停。
     * 用轮询而不是长连接：申请方还没登录态，开 WebSocket 反而要额外鉴权通道。
     */
    private fun startPolling(requestId: String, secret: String, expiresAt: Long, base: String) {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (true) {
                delay(3_000L)
                if (System.currentTimeMillis() > expiresAt) {
                    state.update {
                        it.copy(
                            pendingApproval = false,
                            error = "申请已过期，请重新登录",
                        )
                    }
                    return@launch
                }
                val res = api.deviceRequestStatus(requestId, secret, base = base).getOrNull() ?: continue
                when (res.status) {
                    "approved" -> {
                        val user = res.user
                        if (user == null || res.token.isBlank()) {
                            state.update { it.copy(pendingApproval = false, error = "服务器返回异常") }
                            return@launch
                        }
                        if (!prefs.saveAuth(
                                base,
                                res.token,
                                user.id,
                                user.name,
                                user.account,
                                res.deviceRole.ifBlank { "companion" },
                            )
                        ) {
                            state.update { it.copy(pendingApproval = false, error = "系统安全存储不可用") }
                            return@launch
                        }
                        state.update {
                            it.copy(
                                pendingApproval = false,
                                loggedIn = true,
                                userName = user.name,
                                account = user.account,
                                password = "",
                                error = null,
                                message = null,
                                deviceRole = res.deviceRole.ifBlank { "companion" },
                            )
                        }
                        loadPairs()
                        return@launch
                    }
                    "rejected" -> {
                        state.update {
                            it.copy(pendingApproval = false, error = "原手机拒绝了这次共享申请")
                        }
                        return@launch
                    }
                    "expired" -> {
                        state.update { it.copy(pendingApproval = false, error = "申请已过期，请重新登录") }
                        return@launch
                    }
                }
            }
        }
    }

    /** 用户自己取消等待（原手机那边仍会看到一条待处理申请，10 分钟后自动过期） */
    fun cancelPending() {
        pollJob?.cancel()
        pollJob = null
        state.update { it.copy(pendingApproval = false, message = null, error = null) }
    }

    fun loadPairs() {
        viewModelScope.launch {
            api.pairs().onSuccess { res ->
                val pair = res.pairs.firstOrNull()
                if (pair == null) {
                    prefs.clearPair()
                    state.update {
                        it.copy(
                            pairId = "",
                            partnerId = "",
                            partnerName = "",
                            role = "",
                            myConsent = ConsentDto(),
                            partnerConsent = ConsentDto(),
                        )
                    }
                } else {
                    val partnerName = pair.partner?.name.orEmpty()
                    prefs.savePair(pair.id, pair.partner?.id.orEmpty(), partnerName, pair.role)
                    prefs.saveMyConsent(
                        pair.myConsent.location,
                        pair.myConsent.device,
                        pair.myConsent.usage,
                        pair.myConsent.calls,
                    )
                    prefs.savePartnerConsent(
                        pair.partnerConsent.location,
                        pair.partnerConsent.device,
                        pair.partnerConsent.usage,
                        pair.partnerConsent.calls,
                    )
                    state.update {
                        it.copy(
                            pairId = pair.id,
                            partnerId = pair.partner?.id.orEmpty(),
                            partnerName = partnerName,
                            role = pair.role,
                            myConsent = pair.myConsent,
                            partnerConsent = pair.partnerConsent,
                        )
                    }
                }
            }.onFailure { e ->
                state.update { it.copy(error = e.message ?: "读取配对失败") }
            }
        }
    }

    /**
     * 生成配对码的一方停在「等对方输入」的界面上，服务端没有任何推送告诉它码被用了。
     * 原来只能退出 App 重进（bootstrap 会 loadPairs）才看得见已绑定 —— 这里改成界面在时静默查。
     *
     * 静默 = 失败不弹红字：弱网时每隔几秒闪一条「读取配对失败」比不刷新更烦人。
     */
    fun watchPair() {
        if (state.value.pairId.isNotBlank() || state.value.pairCode.isBlank()) return
        viewModelScope.launch {
            val res = api.pairs().getOrNull() ?: return@launch
            if (res.pairs.isEmpty()) return@launch
            loadPairs()
            state.update {
                it.copy(pairCode = "", pairCodeExpiresAt = 0L, message = "配对成功")
            }
        }
    }

    fun createPairCode() {
        if (state.value.readOnlyDevice) {
            state.update { it.copy(error = "这台手机是共享查看设备，不能发起配对") }
            return
        }
        viewModelScope.launch {
            state.update { it.copy(busy = true, error = null, message = null) }
            api.createPairCode().onSuccess { res ->
                state.update {
                    it.copy(
                        busy = false,
                        pairCode = res.code,
                        pairCodeExpiresAt = res.expiresAt,
                        message = "配对码 10 分钟内有效",
                    )
                }
            }.onFailure { e ->
                state.update { it.copy(busy = false, error = e.message ?: "生成配对码失败") }
            }
        }
    }

    fun redeemCode(code: String) {
        if (state.value.readOnlyDevice) {
            state.update { it.copy(error = "这台手机是共享查看设备，不能进行配对操作") }
            return
        }
        if (code.isBlank()) {
            state.update { it.copy(error = "请输入 6 位配对码") }
            return
        }
        viewModelScope.launch {
            state.update { it.copy(busy = true, error = null, message = null) }
            api.redeemCode(code).onSuccess {
                state.update { it.copy(busy = false, pairCode = "", message = "配对成功") }
                loadPairs()
            }.onFailure { e ->
                state.update { it.copy(busy = false, error = e.message ?: "配对失败") }
            }
        }
    }

    fun saveConsent(location: Boolean, device: Boolean, usage: Boolean, calls: Boolean) {
        val pairId = state.value.pairId
        if (pairId.isBlank()) return
        if (state.value.readOnlyDevice) {
            state.update { it.copy(error = "这台手机是共享查看设备，不能修改共享范围") }
            return
        }
        viewModelScope.launch {
            state.update { it.copy(busy = true, error = null, message = null) }
            val consent = ConsentDto(location, device, usage, calls)
            api.saveConsent(pairId, consent).onSuccess {
                prefs.saveMyConsent(location, device, usage, calls)
                state.update { it.copy(busy = false, myConsent = consent, message = "共享范围已更新") }
            }.onFailure { e ->
                state.update { it.copy(busy = false, error = e.message ?: "保存失败") }
            }
        }
    }

    fun unbind() {
        val pairId = state.value.pairId
        if (pairId.isBlank()) return
        if (state.value.readOnlyDevice) {
            state.update { it.copy(error = "这台手机是共享查看设备，不能解除绑定") }
            return
        }
        viewModelScope.launch {
            state.update { it.copy(busy = true, error = null) }
            api.unbind(pairId).onSuccess {
                val context = getApplication<Application>()
                prefs.clearPair()
                TrackingService.stop(context)
                state.update {
                    it.copy(
                        busy = false,
                        pairId = "",
                        partnerId = "",
                        partnerName = "",
                        role = "",
                        myConsent = ConsentDto(),
                        partnerConsent = ConsentDto(),
                        message = "已解除绑定",
                    )
                }
            }.onFailure { e ->
                state.update { it.copy(busy = false, error = e.message ?: "解绑失败") }
            }
        }
    }

    fun logout() {
        viewModelScope.launch {
            val context = getApplication<Application>()
            // clearAuth 不动 serverUrl，退出后仍保留用户自建的服务器地址
            val serverUrl = prefs.current().serverUrl
            // 先告诉服务端作废本机会话，否则新手机登录会被要求向一台已经退出的手机申请绑定
            runCatching { api.logout() }
            pollJob?.cancel()
            prefs.clearAuth()
            TrackingService.stop(context)
            // 退出登录是唯一该关掉保活链的时机：闹钟和周期任务一起撤，否则会一直空转
            runCatching {
                com.todaylink.app.track.HeartbeatReceiver.cancel(context)
                com.todaylink.app.track.KeepAliveJobService.cancel(context)
            }
            state.value = AuthUiState(bootstrapped = true, serverUrl = serverUrl)
        }
    }
}
