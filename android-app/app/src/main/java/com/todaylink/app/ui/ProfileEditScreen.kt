package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.todaylink.app.net.ApiClient
import com.todaylink.app.net.UpdateProfileRequest
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType
import kotlinx.coroutines.launch

private val GENDERS = listOf("保密", "男", "女", "其他")

/**
 * 编辑资料（规范 `ProfileEditPanel`）。
 *
 * 版式：面板头（右上小号「保存」）→ 头像行 + 更换提示 → 表单（名字 / 性别 / 地区 / 签名）
 * → 整宽保存按钮 → 页脚。地区仍是省市两级选择器（老数据用 Regions.match 认得出来）。
 */
@Composable
fun ProfileEditScreen(
    state: com.todaylink.app.vm.MainUiState,
    onBack: () -> Unit,
    onProfileSaved: (com.todaylink.app.net.ProfileDto) -> Unit,
) {
    val context = LocalContext.current
    val api = remember { ApiClient(context) }
    val scope = rememberCoroutineScope()

    var name by remember { mutableStateOf("") }
    var gender by remember { mutableStateOf("保密") }
    var region by remember { mutableStateOf("") }
    var bio by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var showRegionPicker by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        api.profile().onSuccess {
            val p = it.user
            if (p != null) {
                name = p.name
                gender = p.gender.ifBlank { "保密" }
                region = p.region
                bio = p.bio
            }
            loading = false
        }.onFailure {
            error = it.message
            loading = false
        }
    }

    fun save() {
        if (loading || saving) return
        saving = true
        scope.launch {
            api.updateProfile(UpdateProfileRequest(name.trim(), gender, region.trim(), bio.trim()))
                .onSuccess { resp ->
                    saving = false
                    resp.user?.let(onProfileSaved)
                    onBack()
                }
                .onFailure { saving = false; error = it.message }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TlPanelHead(
            title = "编辑资料",
            sub = "仅对方可见 · 保存即同步",
            onBack = onBack,
        ) {
            // 设计规范：右上角小号「保存」胶囊
            Text(
                if (saving) "保存中" else "保存",
                style = TlType.pill,
                color = Color.White,
                modifier = Modifier
                    .clip(PillShape)
                    .background(if (saving || loading) Color(0x332563EB) else BrandBlue)
                    .tapable { save() }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }

        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- 头像行 ----
            TodayCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    UserAvatar(
                        avatarBase64 = state.myProfile?.avatar.orEmpty().ifBlank { state.myAvatarCache },
                        fallbackText = name,
                        size = 64.dp,
                    )
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text("头像", style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold), color = Ink)
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "换头像请回「我的」页点头像，这里只改文字资料",
                            style = TlType.secDesc,
                            color = InkSoft,
                        )
                    }
                }
            }

            // ---- 表单 ----
            TodayCard {
                FormLabel("名字 / 昵称")
                TlField(
                    value = name,
                    onValueChange = { if (it.length <= 24) name = it },
                    placeholder = "输入名字",
                    leading = TlIcons.User,
                    modifier = Modifier.fillMaxWidth(),
                )

                FormLabel("性别")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GENDERS.forEach { g ->
                        val selected = gender == g
                        Text(
                            g,
                            style = TlType.pill,
                            color = if (selected) Color.White else InkSoft,
                            modifier = Modifier
                                .clip(PillShape)
                                .then(
                                    if (selected) Modifier.background(BrandBlue)
                                    else Modifier.glassSurface(PillShape, soft = true, shadowElevation = 2.dp),
                                )
                                .tapable { gender = g }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }

                // 地区：只读展示 + 点击进入省市两级选择。
                // 原来是个自由输入框，同一地区能写出七八种样子，对方资料卡上就乱了。
                FormLabel("地区")
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(PillShape)
                        .glassSurface(PillShape, soft = true, shadowElevation = 2.dp)
                        .tapable { showRegionPicker = true }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        region.ifBlank { "未选择" },
                        style = TlType.body,
                        color = if (region.isBlank()) InkFaint else Ink,
                        modifier = Modifier.weight(1f),
                    )
                    Text("选择", style = TlType.pill, color = BrandBlue)
                }

                FormLabel("签名")
                TlField(
                    value = bio,
                    onValueChange = { if (it.length <= 40) bio = it },
                    placeholder = "写一句话介绍自己（40 字以内）",
                    singleLine = false,
                    height = 96.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "${bio.length}/40",
                    style = TlType.foot,
                    color = InkFaint,
                    textAlign = TextAlign.End,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            error?.let {
                Text(it, style = TlType.secDesc, color = Color(0xFFDC2626))
            }

            PrimaryButton(
                text = "保存资料",
                onClick = { save() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !loading,
                loading = saving,
            )

            Text(
                "账号数据只保存在你们自己的服务器 · 支持 HTTP / HTTPS",
                style = TlType.foot,
                color = InkFaint,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (showRegionPicker) {
        RegionPickerDialog(
            current = region,
            onDismiss = { showRegionPicker = false },
            onPick = { province, city ->
                region = Regions.format(province, city)
                showRegionPicker = false
            },
        )
    }
}

/** 规范 `.tl-form-label`：11sp/600 小标签，上留 12dp */
@Composable
private fun FormLabel(text: String) {
    Spacer(Modifier.height(12.dp))
    Text(
        text,
        style = TlType.secDesc.copy(fontWeight = FontWeight.SemiBold),
        color = InkSoft,
        modifier = Modifier.padding(bottom = 6.dp),
    )
}

/**
 * 省市两级选择。
 *
 * 一次只显示一级：先省份，选完自动切到该省的城市列表，顶部标题变成省名。
 * 老数据里存的是自由文本（「四川 攀枝花」），进来先用 [Regions.match] 认一下，
 * 能认出来就直接定位到对应省份，省得用户从头翻。
 */
@Composable
private fun RegionPickerDialog(
    current: String,
    onDismiss: () -> Unit,
    onPick: (province: String, city: String) -> Unit,
) {
    val matched = remember(current) { Regions.match(current) }
    var province by remember { mutableStateOf(matched?.first) }

    val cities = remember(province) {
        province?.let { p -> Regions.provinces.firstOrNull { it.name == p }?.cities.orEmpty() }
            .orEmpty()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                province ?: "选择省份",
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                if (province == null) {
                    items(Regions.provinces) { p ->
                        RegionOption(p.name, p.name == matched?.first) { province = p.name }
                    }
                } else {
                    items(cities) { city ->
                        RegionOption(city, city == matched?.second) { onPick(province!!, city) }
                    }
                }
            }
        },
        confirmButton = {
            if (province == null) {
                TextButton(onClick = onDismiss) { Text("取消") }
            } else {
                TextButton(onClick = { province = null }) { Text("返回省份") }
            }
        },
        dismissButton = if (province != null) {
            { TextButton(onClick = onDismiss) { Text("取消") } }
        } else {
            null
        },
    )
}

@Composable
private fun RegionOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label,
        style = TlType.body,
        color = if (selected) BrandBlue else Ink,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 12.dp),
    )
}
