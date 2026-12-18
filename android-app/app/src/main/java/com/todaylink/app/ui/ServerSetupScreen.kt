package com.todaylink.app.ui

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.todaylink.app.ui.glass.GlassBackground
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.TlType
import com.todaylink.app.vm.AuthUiState

/**
 * 第一屏：填写服务器地址（1.5.0）。
 *
 * 为什么单独做一屏而不是塞回登录页：
 *  1. **安装包里不再内置任何地址**（业务服务器、分发站都不带），新装必然没有地址可连，
 *     塞在登录页会让「账号密码」和「连哪台服务器」两件事混在一起；
 *  2. 只有探活通过才允许往下走 —— 地址写错时用户第一眼就知道，而不是输完密码才报错；
 *  3. 探活顺带拿到两个能力：这支服务端支不支持短信验证码登录、安装包从哪下载。
 *
 * 地址只存在本机 DataStore，不上传、不写日志、不在登录页回显完整地址。
 */
@Composable
fun ServerSetupScreen(
    state: AuthUiState,
    onServerUrl: (String) -> Unit,
    onConnect: () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        GlassBackground()
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(start = 26.dp, end = 26.dp, top = 96.dp, bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .size(84.dp)
                    .glassSurface(
                        shape = RoundedCornerShape(28.dp),
                        shadowElevation = 14.dp,
                        fillTop = 0.92f,
                        fillBottom = 0.68f,
                    ),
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
            Text("连接服务器", style = TlType.loginName, color = Ink)
            Spacer(Modifier.height(8.dp))
            Text(
                "这个 App 不内置任何服务器地址\n请填写你们自己的服务端地址",
                style = TlType.loginSlogan,
                color = InkSoft,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(30.dp))

            TlField(
                value = state.serverUrl,
                onValueChange = onServerUrl,
                placeholder = "IP / 域名（默认 HTTPS）或 http://IP:端口",
                leading = TlIcons.Link,
                keyboardType = KeyboardType.Uri,
            )

            state.error?.let { error ->
                Spacer(Modifier.height(10.dp))
                Text(error, style = TlType.secDesc, color = BrandRed)
            }

            // 探活通过后给一条绿色回执，紧接着由 AppNav 自动切到登录页
            state.serverCheck?.takeIf { it.ok }?.let { ok ->
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        TlIcons.Shield,
                        contentDescription = null,
                        tint = BrandGreen,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "${ok.title} · ${ok.detail}",
                        style = TlType.secDesc,
                        color = BrandGreen,
                    )
                }
            }

            Spacer(Modifier.height(18.dp))
            PrimaryButton(
                text = if (state.loading) "正在连接…" else "测试连接",
                onClick = onConnect,
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading,
                loading = state.loading,
            )

            Spacer(Modifier.height(20.dp))
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SafeLine(TlIcons.Lock, "地址只保存在本机，不上传、不进日志")
                SafeLine(TlIcons.Shield, "支持 HTTP / HTTPS（不写协议默认 HTTPS；HTTP 请写 http://）")
            }
        }
    }
}
