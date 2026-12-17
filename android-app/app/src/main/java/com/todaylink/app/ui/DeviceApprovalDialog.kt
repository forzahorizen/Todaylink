package com.todaylink.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.todaylink.app.net.DeviceRequestDto
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.TlType

/**
 * 原手机上的审批弹窗（规范 `ApprovalDialog`）：另一台手机输对了密码，
 * 但要不要让它共享这个账号，由你决定。同意后对方是「只看 + 发消息」的共享设备。
 */
@Composable
fun DeviceApprovalDialog(
    request: DeviceRequestDto,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    TlDialog(
        icon = TlIcons.Phone,
        title = "新设备登录申请",
        // 规范 .dic.amber：琥珀渐变
        iconGradient = listOf(androidx.compose.ui.graphics.Color(0xFFF59E0B), androidx.compose.ui.graphics.Color(0xFFFBBF24)),
        onDismiss = { /* 必须明确选同意或拒绝，避免误触关掉后不知道怎么处理 */ },
        content = {
            Column {
                Text(
                    "「${request.deviceName.ifBlank { "另一台手机" }}」用你的账号登录了，正在申请共享。",
                    style = TlType.body,
                    color = Ink,
                )
                Spacer(androidx.compose.ui.Modifier.height(6.dp))
                Text(
                    "同意后：这台手机可以查看对方的位置、手机状态与使用报告，也可以发消息；" +
                        "它的位置和手机状态同样会上传。",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
                Spacer(androidx.compose.ui.Modifier.height(6.dp))
                Text(
                    "它不能修改账号资料、状态、共享范围，也不能解除绑定。你随时可以在「设置 → 我的设备」里撤销。",
                    style = TlType.secDesc,
                    color = InkSoft,
                )
            }
        },
        buttons = {
            TlDialogButton("拒绝", onClick = onReject)
            TlDialogButton("同意", onClick = onApprove, primary = true)
        },
    )
}
