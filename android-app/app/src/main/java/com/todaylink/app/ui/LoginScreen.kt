package com.todaylink.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.ui.glass.GlassBackground
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandGreenInk
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.Motion
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.Radius
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.AuthUiState
import com.todaylink.app.vm.ServerCheck

/**
 * 登录页（设计规范 LoginScreen）。
 *
 * 版面：顶部 84dp 玻璃 logo + 产品名 + slogan，底部一组胶囊输入框 + 渐变主按钮。
 * 保留 1.0.17 的「服务器可配」：地址不写死，默认值来自 APK 内置常量，
 * 用户可展开修改并测试连接 —— 收起时只显示一句可达性结论，不显示完整地址
 * （截图或借手机时不会把私有域名带出去）。
 */
@Composable
fun LoginScreen(
    state: AuthUiState,
    onAccount: (String) -> Unit,
    onPassword: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER") onName: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER") onServerUrl: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER") onTestServer: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onToggleServerEditing: () -> Unit,
    onSubmit: () -> Unit,
    onToggleMode: () -> Unit,
    onCancelPending: () -> Unit,
    /* ── 1.1.0：换设备登录的人机验证 ── */
    onVerifyAnswer: (String) -> Unit = {},
    onSubmitVerify: () -> Unit = {},
    onCancelVerify: () -> Unit = {},
    /* ── 1.2.0：注册短信验证码 ── */
    onSmsCode: (String) -> Unit = {},
    onSendSmsCode: () -> Unit = {},
) {
    // 密码默认遮住；点小眼睛才显示，避免在公共场合被旁边的人看到
    var showPassword by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        GlassBackground()
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                /*
                 * imePadding：键盘弹出时把内容顶上去。
                 * 没有它，密码框正好被键盘盖住，用户一边打字一边看不到自己输了什么；
                 * 配合 verticalScroll，键盘弹起后还能继续滚到输入框。
                 */
                .imePadding()
                .padding(start = 26.dp, end = 26.dp, top = 72.dp, bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            /* ── Logo ── */
            Box(
                Modifier
                    .size(84.dp)
                    .glassSurface(shape = RoundedCornerShape(28.dp), shadowElevation = 14.dp, fillTop = 0.92f, fillBottom = 0.68f),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    TlIcons.Link,
                    contentDescription = null,
                    tint = BrandBlue,
                    modifier = Modifier.size(42.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text("TodayLink", style = TlType.loginName, color = Ink)
            Spacer(Modifier.height(8.dp))
            Text(
                "只属于你们两个人的位置",
                style = TlType.loginSlogan,
                color = InkSoft,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(34.dp))

            if (state.needVerify) {
                /*
                 * 1.1.0：账号正在另一台手机上使用。
                 * 不再走「请原手机点同意」的审批流（对方可能已经睡了），
                 * 改成答一道服务端出的算术题，答对直接接手、原设备立刻下线。
                 */
                VerifyCard(
                    question = state.challengeQuestion,
                    onlineDevice = state.onlineDeviceName,
                    answer = state.verifyAnswer,
                    error = state.error,
                    loading = state.loading,
                    onAnswer = onVerifyAnswer,
                    onSubmit = onSubmitVerify,
                    onCancel = onCancelVerify,
                )
            } else if (state.pendingApproval) {
                PendingApprovalCard(ownerName = state.pendingOwnerName, onCancel = onCancelPending)
            } else {
                /*
                 * 1.5.0：服务器地址不在登录页出现。
                 * 地址在上一步（ServerSetupScreen）填过并探活通过，这里只报一句状态，
                 * 不回显完整地址 —— 截图、录屏都不会泄露服务器信息。
                 */
                Row(
                    Modifier.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        TlIcons.Shield,
                        contentDescription = null,
                        tint = BrandGreen,
                        modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (state.serverUrl.startsWith("https://", ignoreCase = true)) "服务器已连接 · HTTPS"
                        else "服务器已连接 · HTTP",
                        style = TlType.secDesc,
                        color = InkSoft,
                    )
                }

                Spacer(Modifier.height(14.dp))

                /* ── 账号 / 密码 ── */
                TlField(
                    value = state.account,
                    onValueChange = onAccount,
                    placeholder = if (state.smsLogin) "手机号" else "手机号 / 邮箱 / TodayLink ID",
                    leading = TlIcons.User,
                    keyboardType = if (state.smsLogin) KeyboardType.Phone else KeyboardType.Text,
                )
                Spacer(Modifier.height(12.dp))
                if (!state.smsLogin) {
                    TlField(
                        value = state.password,
                        onValueChange = onPassword,
                        placeholder = "密码",
                        leading = TlIcons.Lock,
                        keyboardType = KeyboardType.Password,
                        visualTransformation = if (showPassword) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailing = {
                            EyeToggle(visible = showPassword) { showPassword = !showPassword }
                        },
                    )
                }

                /*
                 * 1.3.0：验证码登录只多一个输入框。
                 *
                 * 注册已经关闭（账号由后台开通），所以这里不再有昵称字段；
                 * 「获取验证码」放进输入框右侧，而不是另起一行放一个大按钮 ——
                 * 登录页已经有服务器区、密码、安全说明，再加一行按钮会挤到要滚动。
                 */
                if (state.smsLogin) {
                    val canSendSms = !state.smsSending && state.smsCooldown == 0 && !state.loading
                    TlField(
                        value = state.smsCode,
                        onValueChange = onSmsCode,
                        placeholder = "短信验证码",
                        leading = TlIcons.Shield,
                        keyboardType = KeyboardType.Number,
                        trailing = {
                            Text(
                                text = when {
                                    state.smsSending -> "发送中…"
                                    state.smsCooldown > 0 -> "${state.smsCooldown}s 后重发"
                                    else -> "获取验证码"
                                },
                                style = TlType.secAction,
                                color = if (canSendSms) BrandBlue else InkFaint,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .then(if (canSendSms) Modifier.tapable(onSendSmsCode) else Modifier)
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            )
                        },
                    )
                }

                state.error?.let { error ->
                    Spacer(Modifier.height(10.dp))
                    Text(error, style = TlType.secDesc, color = BrandRed)
                }
                // 发送成功的提示（「验证码已发送，5 分钟内有效」）用绿色，和错误区分开
                state.message?.takeIf { it.isNotBlank() }?.let { msg ->
                    Spacer(Modifier.height(10.dp))
                    Text(msg, style = TlType.secDesc, color = BrandGreen)
                }

                Spacer(Modifier.height(18.dp))
                PrimaryButton(
                    text = if (state.loading) "正在登录…" else "登 录",
                    onClick = onSubmit,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.loading,
                    loading = state.loading,
                )

                Spacer(Modifier.height(18.dp))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    SafeLine(TlIcons.Shield, "账号数据只保存在你们自己的服务器")
                    Spacer(Modifier.height(6.dp))
                    SafeLine(TlIcons.Lock, "支持 HTTP / HTTPS · 不落任何第三方")
                }

                /*
                 * 1.5.0：服务端不支持短信登录时，整个入口不出现。
                 * 判断来自 /api/health 的 features.smsLogin —— 服务端没配模板、
                 * 或通道被关掉时它是 false，用户点了也只会看到「发送失败」。
                 */
                if (state.smsSupported) {
                    Spacer(Modifier.height(14.dp))
                    // 登录方式切换：注册已关闭（账号由后台开通），这里只切「密码 / 验证码」。
                    Text(
                        text = if (state.smsLogin) "用账号密码登录" else "用短信验证码登录",
                        style = TlType.secAction,
                        color = BrandBlue,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .tapable(onToggleMode)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                }
                // 换设备登录说明：两种登录方式都会让原设备下线，提前讲清楚，别让人点完才发现。
                Row(
                    Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(TlIcons.Phone, contentDescription = null, tint = BrandBlue, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "账号已在别的手机登录？直接登录即可接手（原设备会下线）",
                        style = TlType.secAction,
                        color = InkSoft,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SafeLine(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = BrandGreen, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(5.dp))
        Text(text, style = TlType.secDesc, color = InkSoft)
    }
}

/**
 * 服务器连接区。
 *
 * 收起：一行状态（图标 + 结论 + 「修改」）。
 * 展开：URL 输入 + 测试连接按钮 + 规则提示。
 * 地址合法 ≠ 连得上，两者分开显示，测连失败不混进登录错误里。
 */
@Composable
private fun ServerSection(
    state: AuthUiState,
    onServerUrl: (String) -> Unit,
    onTestServer: () -> Unit,
    onToggleEditing: () -> Unit,
) {
    val check: ServerCheck? = state.serverCheck
    val statusColor = when {
        state.serverChecking -> BrandBlue
        check == null -> InkSoft
        check.ok -> BrandGreenInk
        else -> BrandRed
    }
    val summary = when {
        state.serverChecking -> "正在测试连接…"
        check == null -> "服务器连接 · 未测试"
        check.ok -> "服务器连接正常"
        else -> "服务器连接失败"
    }

    /*
     * 编辑区不预填完整地址（登录页最容易被截图/借手机看）。
     * 支持填完整地址（http:// 或 https://）；不写协议默认 https://（与旧版一致），
     * 自建 HTTP 服务端请显式写 http://。
     * 留空 = 继续用当前已保存的服务器。
     */
    var host by remember { mutableStateOf("") }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(Radius.chipShape)
            .background(Color(0x66FFFFFF))
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TlIcons.Link, contentDescription = null, tint = statusColor, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(8.dp))
            Text(summary, style = TlType.secDesc, color = statusColor, modifier = Modifier.weight(1f))
            Row(
                Modifier.clip(PillShape).tapable(onToggleEditing).padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (state.serverEditing) "收起" else "修改",
                    style = TlType.secAction,
                    color = BrandBlue,
                )
                Icon(TlIcons.ChevronDown, contentDescription = null, tint = BrandBlue, modifier = Modifier.size(12.dp))
            }
        }
        if (check != null && check.detail.isNotBlank() && !state.serverEditing) {
            Spacer(Modifier.height(3.dp))
            Text(
                check.detail,
                style = TlType.secDesc,
                color = if (check.ok) InkFaint else statusColor,
            )
        }

        AnimatedVisibility(
            visible = state.serverEditing,
            enter = fadeIn(tween(Motion.DurationFast)) +
                expandVertically(tween(Motion.DurationBase, easing = Motion.EnterEasing)),
            exit = fadeOut(tween(Motion.DurationFast)) +
                shrinkVertically(tween(Motion.DurationFast, easing = Motion.ExitEasing)),
        ) {
            Column {
                Spacer(Modifier.height(10.dp))
                TlField(
                    value = host,
                    onValueChange = { host = it },
                    placeholder = "IP / 域名（默认 HTTPS）或 http://IP:端口",
                    keyboardType = KeyboardType.Uri,
                    height = 44.dp,
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    GhostButton(
                        text = if (state.serverChecking) "测试中…" else "测试连接",
                        onClick = {
                            val clean = host.trim()
                            if (clean.isNotEmpty()) onServerUrl(clean)
                            onTestServer()
                        },
                        enabled = !state.serverChecking && host.isNotBlank(),
                        loading = state.serverChecking,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        check?.detail?.ifBlank { check.title }
                            ?: "填完整地址，不写协议默认 HTTPS；HTTP 请写 http://；留空继续用当前服务器",
                        style = TlType.secDesc,
                        color = if (check?.ok == false) BrandRed else InkFaint,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * 密码可见性切换：默认遮住，点一下显示。
 * 关闭状态在眼睛上画一条斜线 —— 只有「睁眼」一个图标时，用户分不清当前是可看还是不可看。
 */
@Composable
private fun EyeToggle(visible: Boolean, onToggle: () -> Unit) {
    Box(
        Modifier
            .size(28.dp)
            .clip(CircleShape)
            .tapable(onToggle),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            TlIcons.Eye,
            contentDescription = if (visible) "隐藏密码" else "显示密码",
            tint = if (visible) BrandBlue else InkFaint,
            modifier = Modifier.size(17.dp),
        )
        if (!visible) {
            Canvas(Modifier.size(17.dp)) {
                drawLine(
                    color = InkFaint,
                    start = Offset(size.width * 0.14f, size.height * 0.86f),
                    end = Offset(size.width * 0.86f, size.height * 0.14f),
                    strokeWidth = 1.7.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

/**
 * 换设备登录的人机验证（1.1.0）。
 *
 * 题目由服务端出、服务端校验；本地只负责把答案传回去。
 * 文案里明确写「原来的设备会立刻下线」—— 这是接手登录的代价，
 * 不该让用户在点下去之后才发现。
 */
@Composable
private fun VerifyCard(
    question: String,
    onlineDevice: String,
    answer: String,
    error: String?,
    loading: Boolean,
    onAnswer: (String) -> Unit,
    onSubmit: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .glassSurface(
                shape = RoundedCornerShape(22.dp),
                shadowElevation = 10.dp,
                fillTop = 0.95f,
                fillBottom = 0.8f,
            )
            .padding(18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                TlIcons.Lock,
                contentDescription = null,
                tint = BrandBlue,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text("换设备登录", style = TlType.secTitle, color = Ink)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "这个账号正在「${onlineDevice.ifBlank { "另一台手机" }}」上使用。答对下面的题就能接手，原来那台会立刻下线。",
            style = TlType.secDesc,
            color = InkSoft,
        )

        Spacer(Modifier.height(16.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0x0F202A37))
                .padding(vertical = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                question.ifBlank { "正在获取题目…" },
                style = TlType.head.copy(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
                color = Ink,
            )
        }

        Spacer(Modifier.height(12.dp))
        TlField(
            value = answer,
            onValueChange = onAnswer,
            placeholder = "输入答案",
            keyboardType = KeyboardType.Number,
        )

        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = TlType.secDesc, color = BrandRed)
        }

        Spacer(Modifier.height(16.dp))
        PrimaryButton(
            text = if (loading) "正在验证…" else "接手登录",
            onClick = onSubmit,
            modifier = Modifier.fillMaxWidth(),
            enabled = !loading && question.isNotBlank(),
            loading = loading,
        )

        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth().clip(PillShape).tapable(onCancel).padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            Text("返回账号密码", style = TlType.secDesc, color = InkSoft)
        }
    }
}

/** 已发出绑定申请，等原手机点「同意」（规范 BindWait 的简化版：不编造倒计时） */
@Composable
private fun PendingApprovalCard(ownerName: String, onCancel: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .glassSurface(shape = Radius.cardShape, shadowElevation = 12.dp)
            .padding(horizontal = 22.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Pill("绑定申请审批中", tone = PillTone.Amber, dot = true)
        Spacer(Modifier.height(10.dp))
        Text("账号已在别的手机登录", style = TlType.panelTitle, color = Ink)
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier
                .clip(PillShape)
                .background(Color(0xCCF1F5F9))
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(TlIcons.Phone, contentDescription = null, tint = InkSoft, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                ownerName.ifBlank { "另一台手机" },
                style = TlType.info.copy(fontWeight = FontWeight.Medium),
                color = Ink,
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = BrandBlue)
            Spacer(Modifier.width(8.dp))
            Text("等待原手机处理…（10 分钟内有效）", style = TlType.secDesc, color = InkSoft)
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "这台手机将以「共享设备」身份加入：只能查看和发消息，不能修改账号资料、状态、共享范围或解除绑定。",
            style = TlType.secDesc,
            color = InkSoft,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        GhostButton("撤销申请", onCancel, Modifier.fillMaxWidth())
    }
}
