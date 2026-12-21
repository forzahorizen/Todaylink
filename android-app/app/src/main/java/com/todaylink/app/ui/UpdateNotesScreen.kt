package com.todaylink.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.todaylink.app.ui.glass.TlIcons
import com.todaylink.app.ui.glass.glassSurface
import com.todaylink.app.ui.theme.BrandAmber
import com.todaylink.app.ui.theme.BrandBlue
import com.todaylink.app.ui.theme.BrandGreen
import com.todaylink.app.ui.theme.BrandRed
import com.todaylink.app.ui.theme.Ink
import com.todaylink.app.ui.theme.InkFaint
import com.todaylink.app.ui.theme.InkSoft
import com.todaylink.app.ui.theme.PillShape
import com.todaylink.app.ui.theme.TlType

/**
 * 版本更新说明（1.1.4 改版）。
 *
 * 从「只展示当前版本」改成**版本历史**：高版本在上、低版本在下，整页可滑动。
 * 理由很实际——用户想对照「我上次那个问题改了没有」，得能往回翻；
 * 只看当前一版，等于每次更新都把旧账擦掉。
 *
 * 条目按类型分组（新增 / 修改 / 修复 / 优化），位置和颜色固定，扫一眼就知道是哪类改动。
 */
private data class ReleaseNote(val tag: String, val text: String)

private data class Release(
    val version: String,
    val date: String,
    val title: String,
    val summary: String,
    val notes: List<ReleaseNote>,
)

/** "1.6.0-qa9" / "v1.6.0.20261126" → "1.6"：用来把测试包对到正式版本那一条 */
private fun versionFamily(v: String): String {
    val core = v.trim().removePrefix("v").removePrefix("V")
        .substringBefore('-').substringBefore('+')
    val parts = core.split('.')
    return listOfNotNull(parts.getOrNull(0), parts.getOrNull(1)).joinToString(".")
}

/** 严格按版本号降序排列：高版本在最上面 */
private val RELEASES = listOf(
    Release(
        version = "v1.6.10.20261221",
        date = "2026-12-21",
        title = "权限精确引导与后台省电",
        summary = "权限页改成「先看步骤、再一键直达」的精确引导：后台定位、使用情况访问、自启动都直接跳到对应设置页，vivo / iQOO 还能一键打开「后台高耗电」与「自启动」；同时降低后台耗电，退到后台后不再频繁轮询、重复心跳与常驻传感器。",
        notes = listOf(
            ReleaseNote("新增", "权限页新增「精确引导」弹窗：先列出本机对应的设置路径与步骤，再一键跳转；跳转失败会显示兜底说明"),
            ReleaseNote("新增", "后台定位、使用情况访问、自启动 / 后台管理、权限被永久拒绝均可精确引导"),
            ReleaseNote("新增", "vivo / iQOO 新增「后台高耗电（防冻结）」入口，直达系统后台高耗电页面；自启动优先直达系统自启动管理"),
            ReleaseNote("优化", "退到后台后界面轮询自动挂起；状态刷新、维护循环与上报节流在后台放宽（状态上报前台 30 秒 / 后台 2 分钟，维护循环后台 3 分钟）"),
            ReleaseNote("优化", "系统闹钟与服务心跳去重：服务 4 分钟内刚心跳过时，闹钟不再重复上报、采集与上传"),
            ReleaseNote("优化", "不再常驻监听陀螺仪（仅保留加速度与计步），实时连接心跳从 20 秒放宽到 60 秒"),
            ReleaseNote("说明", "服务端保持 1.5.10，无需升级；vivo 机型请同时把 TodayLink 加入后台高耗电与自启动白名单"),
        ),
    ),
    Release(
        version = "v1.6.9.20261220",
        date = "2026-12-20",
        title = "后台稳定性修复",
        summary = "修复前台服务自身心跳与上传已经成功、却没有被稳定性记录器识别的问题。此前服务实际还在运行，页面却会显示长时间未响应、稳定率接近 0；现在服务内每 3 分钟的心跳也会记录存活并上报，与系统闹钟双通道保活。",
        notes = listOf(
            ReleaseNote("修复", "前台服务每 3 分钟 presence / 上传成功时同步记录稳定性存活并上报小时桶，不再只依赖系统闹钟"),
            ReleaseNote("修复", "服务仍在运行但稳定性页面显示长时间未响应、稳定率接近 0 的问题"),
            ReleaseNote("说明", "系统闹钟与前台服务任一条通道成功都算有响应；两条都失败超过 6 分钟才开始计未响应"),
            ReleaseNote("修改", "保留最近 7 天查询、离线补记与管理后台历史切换；服务端保持 1.5.10"),
        ),
    ),
    Release(
        version = "v1.6.8.20261220",
        date = "2026-12-20",
        title = "七天回看与离线补记",
        summary = "后台运行排查支持查看最近 7 天；设备离线后重新上线，缺失的小时会按离线时长补记为红条或提醒，不再留下空白。明确离线标准：超过 6 分钟没有有效心跳或后台上传信号，从第 7 分钟起计入未响应。",
        notes = listOf(
            ReleaseNote("新增", "后台运行排查可按日期查看最近 7 天（今天及过去 6 天）的我 / 对方状态"),
            ReleaseNote("修复", "设备离线一段时间后恢复上报，离线小时会补记未响应并落库，不再被新上报冲成空白"),
            ReleaseNote("新增", "管理后台「后台稳定性」同步支持最近 7 天切换、灰色斜纹未上报提示与更明确的离线判定说明"),
            ReleaseNote("说明", "离线判定：正常心跳约 3 分钟一次，宽限期 6 分钟；超过 6 分钟无成功心跳或后台上传信号开始计未响应，达到已观测时长 50% 即红条"),
            ReleaseNote("修改", "小时数据滚动保留最近 7 个自然日，过期自动清理；服务端需升级到 1.5.9"),
        ),
    ),
    Release(
        version = "v1.6.7.20261219",
        date = "2026-12-19",
        title = "后台运行排查",
        summary = "设置 → 权限新增「后台运行排查」：按小时查看我与对方的后台稳定性。色条来自真实的断开、上传失败与未响应统计；完整规则与逐小时排查证据放在管理后台「后台稳定性」页。",
        notes = listOf(
            ReleaseNote("新增", "设置 → 权限 → 后台运行排查：查看我 / 对方今日稳定率与 24 小时稳定性色条"),
            ReleaseNote("新增", "每小时记录后台断开、上传失败与未响应；断开 1 次、上传失败 30 次或未响应达到已观测时长 50% 显示红条"),
            ReleaseNote("新增", "点按任一小时查看断开、上传失败、未响应三项数值；当前小时按已观测范围实时判定"),
            ReleaseNote("隐私", "只上报聚合计数，不上传位置、聊天内容、截图或原始日志"),
            ReleaseNote("修改", "管理后台新增「后台稳定性」页，展示规则说明与各账号逐小时排查证据"),
            ReleaseNote("说明", "需要服务端先升级到 1.5.8；旧服务端会自动隐藏入口"),
        ),
    ),
    Release(
        version = "v1.6.6.20261218",
        date = "2026-12-18",
        title = "定位档位显示统一",
        summary = "首页共享状态与设置页定位档位现在共用同一份规格，修复两处显示的间隔/距离不一致；省电档实际采样统一为 60 秒 / 100 米，平衡档为 30 秒 / 15 米，高精度档为 15 秒 / 5 米。",
        notes = listOf(
            ReleaseNote("修复", "首页「正在共享位置」不再写死 1 分钟 / 20 米，改为显示当前定位档位的实际间隔与距离"),
            ReleaseNote("修复", "设置页平衡档说明从 30 秒 / 20 米更正为 30 秒 / 15 米，与实际采样一致"),
            ReleaseNote("修改", "省电档初始采样间隔由 120 秒改为 60 秒 / 100 米，与档位说明和自适应策略一致"),
            ReleaseNote("修改", "精准寻找开启时，首页共享状态显示「精准寻找 · 5 秒 / 3 米」"),
        ),
    ),
    Release(
        version = "v1.6.5.20261218",
        date = "2026-12-18",
        title = "完整地图包恢复",
        summary = "重新启用高德地图 Key，恢复完整地图包：地图底图、定位、轨迹与逆地理地址解析都回来了；同时保留本地数据迁移与默认 HTTPS 修复。",
        notes = listOf(
            ReleaseNote("恢复", "重新打包完整地图包：恢复地图底图、定位、轨迹与逆地理地址解析"),
            ReleaseNote("修复", "升级后本地数据看起来被清空：自动迁移旧版本设置、登录状态、聊天/备忘录与事件记录"),
            ReleaseNote("修复", "服务器地址不写协议时默认 https://，自建 HTTP 服务端仍可显式填写 http://IP:端口"),
            ReleaseNote("修改", "版本号提升到 v1.6.5（code 79），已经安装过 1.6.4 无地图包的设备也能收到这次更新"),
        ),
    ),
    Release(
        version = "v1.6.4.20261218",
        date = "2026-12-18",
        title = "登录地址修复",
        summary = "不写协议的服务器地址恢复为默认 HTTPS（与旧版一致），修复新版在线上 HTTPS 服务器上测试连接失败、无法登录的问题；自建 HTTP 服务端请显式填写 http://。",
        notes = listOf(
            ReleaseNote("修复", "服务器地址不写协议时默认按 https:// 处理，线上服务器可直接填写 IP 或域名登录"),
            ReleaseNote("修改", "仍支持 HTTP：自建 / 局域网服务端请显式写 http://IP:端口"),
            ReleaseNote("修改", "账号正在另一台设备在线时会弹出算术验证题，答对即可接手登录"),
        ),
    ),
    Release(
        version = "v1.6.3.20261218",
        date = "2026-12-18",
        title = "升级数据恢复",
        summary = "修复 1.6.2 覆盖安装后本地设置、聊天记录与备忘录看起来被清空的问题：启动时自动把旧版本的本地数据迁移到新存储，原有登录状态、聊天记录和设置会恢复。",
        notes = listOf(
            ReleaseNote("修复", "升级后本地数据看起来被清空：自动迁移旧版本设置、登录状态、聊天/备忘录数据库与事件记录"),
            ReleaseNote("修复", "迁移前保留旧文件与已存在新文件的备份，重复启动不会覆盖新数据"),
            ReleaseNote("修改", "通知渠道名称同步为 TodayLink（旧通知渠道不影响使用）"),
        ),
    ),
    Release(
        version = "v1.6.2.20261218",
        date = "2026-12-18",
        title = "无地图轻量版与本地计步",
        summary = "没配置高德地图 Key 时自动构建无地图轻量包：不申请定位权限、不含地图与定位页面；移动距离改由本机计步计算，只上报每日步数与距离汇总，不记录也不上传位置。",
        notes = listOf(
            ReleaseNote("新增", "无地图轻量包：不声明任何定位权限、不含地图/定位页面与高德 SDK"),
            ReleaseNote("新增", "移动距离：本机计步（系统计步器 + Health Connect）本地计算，每天只上报步数与距离汇总，不记录也不上传位置"),
            ReleaseNote("修改", "服务器地址同时支持 http:// 与 https://，裸 IP/域名默认 http；REST、WebSocket 与更新检查跟随所选协议"),
            ReleaseNote("优化", "轻量模式下首页与报告页只展示步数与移动距离，不显示定位卡片与行程/停留"),
        ),
    ),
    Release(
        version = "v1.6.1.20261128",
        date = "2026-11-28",
        title = "账号入口与个人主页",
        summary = "设置里的账号行现在直接显示你的头像，点整行或右侧箭头就能进入个人主页；头像支持圆形裁剪，个人主页删掉了多余的「关于 TodayLink」信息块。",
        notes = listOf(
            ReleaseNote("修改", "设置「账号与配对」左侧改为当前账号头像，不再是通用小人图标"),
            ReleaseNote("修改", "点账号整行或右侧箭头进入个人主页（我的资料 / 状态 / 配对）"),
            ReleaseNote("新增", "点头像先打开圆形大图，下方「更换头像」再选照片"),
            ReleaseNote("新增", "头像圆形裁剪：拖动图片或双指缩放，圆内区域就是最终头像"),
            ReleaseNote("修改", "「我的位置」新增「更新时间」，每次定位刷新都能看到最后更新时间"),
            ReleaseNote("优化", "保活链自愈：心跳闹钟被 ROM 清掉时会按原触发时刻补排；充电/断电也顺手补一次；划掉任务后同时重排 JobScheduler"),
            ReleaseNote("修改", "个人主页移除「关于 TodayLink」版本/传输/设备指纹信息块，页面更干净"),
        ),
    ),
    Release(
        version = "v1.6.0.20261126",
        date = "2026-11-26",
        title = "相册库：只给你们两个人看的照片",
        summary = "新增共享相册：照片存在服务器上，两边的系统相册里都不会多出照片；双方都能传、都能在照片背面写记录，删照片要对方同意才真的删。顺手把操作记录的几个数字和空间问题一起修了。",
        notes = listOf(
            ReleaseNote("新增", "相册库：底部导航新增「相册」，照片只存在服务器，不会写进任何一边的系统相册"),
            ReleaseNote("新增", "长按照片进入多选：已选择 N 项 / 全选 / 关闭，底部可「引用到聊天」「删除」「更多」"),
            ReleaseNote("新增", "删除需要双方确认：一方发起、另一方同意才真的删；对方确认前发起人可以撤销"),
            ReleaseNote("新增", "照片信封：大图右上角点信封，照片翻到背面写「记录」，按作者显示「TA说 / 你说」"),
            ReleaseNote("新增", "浏览记录：背面显示「TA 看了第几次」，时间精确到秒"),
            ReleaseNote("新增", "聊天里打 @ 唤起相册库，多选后发一条「相册库引用」，点开是半屏预览"),
            ReleaseNote("新增", "长按聊天里的图片可以直接「加入相册」：服务端复制一份，原来的消息不受影响"),
            ReleaseNote("新增", "报告页「使用软件详情」能看当天全部应用；操作记录的会话也能「查看全部」"),
            ReleaseNote("修改", "操作记录的「屏幕时长」改用系统汇总，与报告页同一个数；另加一行「解锁次数」"),
            ReleaseNote("修复", "操作记录屏幕时长偏大：熄屏后多个应用一直算「正在使用」，8 小时被算成 11 小时"),
            ReleaseNote("修复", "对方离线时首页「操作记录」卡误报「暂时拿不到」，把已有数据也藏了起来"),
            ReleaseNote("修复", "点「操作记录」会卡一下：会话列表改成只画前 15 段，其余进惰性浮层"),
            ReleaseNote("修复", "测试包的「版本更新」一直显示 HTTP 404（改走正式清单回落）"),
            ReleaseNote("修复", "相册大图顶部露出一条页面、使用软件详情浮层底部被切（改全屏覆盖层 + 四角圆角）"),
            ReleaseNote("优化", "服务端同步升到 1.5.7：相册接口上线，照片记录正文走服务端 AES-256-GCM 静态加密（服务端可解密，不是端到端）"),
        ),
    ),
    Release(
        version = "v1.5.3.20261123",
        date = "2026-11-23",
        title = "时长改成「分」，轨迹更干净",
        summary = "时间轴上的 8m 容易被看成 8 米，这一版把停留/步行时长改成 8分 / 1小时5分；同时服务端把静止时的定位漂移折叠，轨迹页不再原地打转。",
        notes = listOf(
            ReleaseNote("修改", "时间轴的停留/步行时长改用「8分 / 1小时5分」，不再和距离的 m 混淆"),
            ReleaseNote("优化", "轨迹页的静止漂移由服务端折叠（服务端 1.5.2）：原地等待时不再画出一团乱线"),
        ),
    ),
    Release(
        version = "v1.5.2.20261123",
        date = "2026-11-23",
        title = "修「协议不兼容」误报",
        summary = "升级到五段式版本号后，设置页把「协议兼容」误判成红色的「协议不兼容」。这一版先看服务端协议号、再看版本号，五段式的 v 前缀也能正确识别。",
        notes = listOf(
            ReleaseNote("修复", "设置页「服务端版本」不再误报「协议不兼容」：五段式版本号的 v 前缀之前解析失败"),
            ReleaseNote("优化", "兼容判断以服务端 /api/health 的 proto 为准，版本号只用来区分「完全一致」与「补丁漂移」"),
        ),
    ),
    Release(
        version = "v1.5.1.20261123",
        date = "2026-11-23",
        title = "版本号改为五段式",
        summary = "版本号改成「前缀.主版本.副版本.修订.日期」五段式，更新检查仍按 versionCode 比较，升级流程不变。",
        notes = listOf(
            ReleaseNote("修改", "版本号统一为五段式：v1.5.1.20261123，前缀固定为 v"),
            ReleaseNote("优化", "更新检查仍以 versionCode 为准，旧版本可以正常收到这次更新"),
        ),
    ),
    Release(
        version = "1.5.0",
        date = "2026-11-23",
        title = "先连服务器，再登录",
        summary = "安装包里不再带任何服务器地址。第一次打开先填地址、测试连接，通过后才进登录页；对方服务器不支持短信登录时，「验证码登录」会自动隐藏。",
        notes = listOf(
            ReleaseNote("修改", "启动流程拆成两屏：先填服务器地址并测试连接，通过后自动进入账号登录"),
            ReleaseNote("安全", "安装包内不再包含任何服务器地址与分发站域名，地址只存在本机"),
            ReleaseNote("新增", "连接成功后由服务端下发能力：不支持短信登录的服务器会自动隐藏验证码入口"),
            ReleaseNote("优化", "登录页不再显示服务器地址，只显示「服务器已连接 · HTTPS」"),
        ),
    ),
    Release(
        version = "1.4.0",
        date = "2026-11-22",
        title = "报告页更准，后台更轻",
        summary = "设备状态只在今天出现，翻历史不再看到一张「今日流量」；鸿蒙设备的应用使用说明改成「抓不到」而不是「没有数据」；同时把 6 套网络客户端合成 1 套。",
        notes = listOf(
            ReleaseNote("修改", "报告页的设备状态只在「今天」展示，往日只留屏幕使用与通话统计"),
            ReleaseNote("修改", "对方是鸿蒙时，屏幕使用明确写「无法抓取数据」，不再显示「这天还没有数据」"),
            ReleaseNote("优化", "6 套独立的网络客户端合并为一套连接池与线程池，后台常驻时少占连接和线程"),
            ReleaseNote("优化", "图片缓存上限改为按可用内存的 1/8（8~48MB），小内存机不再硬扛 24MB"),
            ReleaseNote("安全", "业务接口响应禁止任何中间层缓存；上传目录只放行图片与语音扩展名"),
        ),
    ),
    Release(
        version = "1.3.0",
        date = "2026-11-22",
        title = "验证码登录，注册关闭",
        summary = "账号改成只由管理员开通；登录页多了一种「手机号 + 短信验证码」的登录方式，不想记密码时用它。",
        notes = listOf(
            ReleaseNote("新增", "登录页支持手机号 + 短信验证码登录，和密码登录并列，随时切换"),
            ReleaseNote("修改", "注册入口已关闭，账号只能由管理员开通，登录页不再显示注册表单"),
            ReleaseNote("优化", "室内定位不再被本地直接丢弃：只挡 200 米以上的粗定位，其余上传后由服务端清洗"),
            ReleaseNote("修复", "跳飞点改由服务端判定（超过 70m/s 不入库），本地不再因为「精度回退」误删有效点"),
        ),
    ),
    Release(
        version = "1.2.0",
        date = "2026-11-22",
        title = "注册要短信验证",
        summary = "以前注册只填手机号和密码，知道号码就能拿别人的号注册。这一版起，手机号注册必须先收短信验证码，登录页也终于能直接注册了。",
        notes = listOf(
            ReleaseNote("新增", "登录页可以直接注册：手机号 + 密码 + 昵称 + 短信验证码"),
            ReleaseNote("新增", "验证码 5 分钟有效、一次性使用；同一条码最多试 5 次，错了就作废"),
            ReleaseNote("安全", "同号 60 秒 1 条、每天 10 条，同网络每小时 20 条，防止短信被刷"),
            ReleaseNote("优化", "发送后按钮自动倒计时；已注册的号码直接提示去登录，不浪费一条短信"),
        ),
    ),
    Release(
        version = "1.1.11",
        date = "2026-11-17",
        title = "能看到对方的公网 IP",
        summary = "「设备详情 → 网络」新增一项公网 IP。原来那一行是手机网卡的内网地址，只能说明连着蜂窝还是 WiFi，看不出对方在哪个网络出口。",
        notes = listOf(
            ReleaseNote("新增", "设备详情新增「公网 IP」，由服务端在请求时记录，手机端拿不到也不需要额外权限"),
            ReleaseNote("优化", "原来的「IP 地址」改名为「内网 IP」，两个地址不再混在一起"),
            ReleaseNote("安全", "公网 IP 在服务端加密存储（AES-256-GCM），只下发给对你「设备」维度授权的人"),
            ReleaseNote("说明", "记录的是对方上一次联网时的出口地址，换 WiFi 或切蜂窝后会在下一次请求时更新"),
        ),
    ),
    Release(
        version = "1.1.10",
        date = "2026-11-17",
        title = "位置停更会被发现",
        summary = "11-16 起定位点从每天几百个掉到十几个，而设备状态、聊天全都正常 —— 手机看起来一切在跑，只有位置不更新了。这一版补上定位兜底，服务端也开始自己盯这件事。",
        notes = listOf(
            ReleaseNote("修复", "省电策略冻结定位回调时，心跳每 10 分钟主动补取一次位置，不再整段空掉"),
            ReleaseNote("修复", "补取走的是单次定位，不受「持续监听被系统掐断」影响，静态下耗电与原来同量级"),
            ReleaseNote("新增", "服务端「数据上传健康」巡检：按人记录定位 / 设备状态 / 屏幕使用 / 通话的最后入库时间"),
            ReleaseNote("新增", "心跳还在但某一维度不再更新会判为异常；白天定位中断超过 90 分钟同样算异常"),
            ReleaseNote("优化", "后台总览新增「数据上传健康」，异常账号排最前，不用再靠人工查库发现"),
        ),
    ),
    Release(
        version = "1.1.9",
        date = "2026-11-15",
        title = "把更新日志找回来",
        summary = "版本说明页是写在安装包里的清单，之前停在 1.1.5 —— 后面几版改了什么，装完反而看不到。这一版把三版日志补齐。",
        notes = listOf(
            ReleaseNote("修复", "版本更新说明补回 1.1.6 / 1.1.7 / 1.1.8，不再停在 1.1.5"),
            ReleaseNote("优化", "版本历史继续按版本号从新到旧排，当前版本有标记"),
        ),
    ),
    Release(
        version = "1.1.8",
        date = "2026-11-15",
        title = "不再静默丢数据",
        summary = "按全量代码审计修了一轮。重点不是加功能，是把那些「失败了却当成成功」的地方一个个堵上。",
        notes = listOf(
            ReleaseNote("修复", "上传失败不再被标记成已上传，定位点、行程、停留记录不会悄悄丢掉"),
            ReleaseNote("修复", "没给「使用情况」权限时，不再把当天脱敏数据清空并上传 0"),
            ReleaseNote("修复", "切日期不再串到另一天的轨迹和报告；聊天同步失败不再丢中间消息"),
            ReleaseNote("修复", "授权完返回首页，红色「缺少定位权限」提示不再一直挂着"),
            ReleaseNote("修复", "后台服务启动失败后保活不再永久断掉；心跳不再被亮屏反复顺延"),
            ReleaseNote("修复", "安装包下载地址强制 https，校验值缺失不再当作校验通过"),
            ReleaseNote("优化", "本地数据库升级失败会明确报错，不再悄悄清空聊天记录"),
            ReleaseNote("修改", "登录失效改按服务端状态码判断，配合服务端安全升级"),
        ),
    ),
    Release(
        version = "1.1.7",
        date = "2026-11-15",
        title = "行程不再算两遍",
        summary = "客户端修切段算法、服务端拒假行程并给空白日子补算，两端一起把「同一段路出现两次」收拾干净。",
        notes = listOf(
            ReleaseNote("修复", "行程切段算法修正，同一段路不再重复计算"),
            ReleaseNote("修复", "服务端拒收速度异常（超过 150 m/s）的假行程"),
            ReleaseNote("新增", "客户端一段都没传的日子，服务端自动补算行程；客户端上传真实行程后自动让位"),
        ),
    ),
    Release(
        version = "1.1.6",
        date = "2026-11-14",
        title = "后台能看见客户端版本了",
        summary = "客户端从来没上报过版本号，后台「设备与会话」那一列就一直是「未上报」。这版让每个请求都带版本。",
        notes = listOf(
            ReleaseNote("新增", "每次请求自动上报客户端版本，后台显示真实版本号"),
            ReleaseNote("修复", "后台设备版本长期显示「未上报」"),
            ReleaseNote("优化", "设备列表活跃优先，最后活跃时间带日期"),
        ),
    ),
    Release(
        version = "1.1.5",
        date = "2026-11-13",
        title = "登录与阅读体验整理",
        summary = "这一版集中在「每天都在看的那几个界面」：登录不再泄露服务器地址、密码可以看一眼、更新日志能往回翻。",
        notes = listOf(
            ReleaseNote("新增", "密码框小眼睛：默认遮住，点一下显示明文"),
            ReleaseNote("优化", "登录页不再显示服务器地址，https:// 固定，只填域名或 IP"),
            ReleaseNote("修复", "输入账号密码时软键盘会挡住输入框"),
            ReleaseNote("修改", "定位档位统一为 60 / 30 / 15 秒三档，精准寻找保留"),
            ReleaseNote("新增", "对方是鸿蒙设备时，报告页明确说明「暂拿不到具体使用情况」"),
            ReleaseNote("优化", "版本说明改为可滑动的版本历史，高版本在上"),
            ReleaseNote("优化", "所有可点按钮加按压反馈，点了有回应"),
        ),
    ),
    Release(
        version = "1.1.4",
        date = "2026-11-13",
        title = "华为端也能读到步数了",
        summary = "这一版主要修华为：计步权限给了却读不到、保活闹钟被系统清掉，两个沉默失败都摊到明面上。",
        notes = listOf(
            ReleaseNote("修复", "华为上给了「运动与健身」权限仍然读不到步数（注册失败被当成成功，且只注册一次）"),
            ReleaseNote("新增", "权限页「计步传感器」状态：传感器在不在、注册成没成、多久没吐值"),
            ReleaseNote("优化", "计步器每分钟自检一次，授权后最多 1 分钟自动恢复"),
        ),
    ),
    Release(
        version = "1.1.3",
        date = "2026-11-13",
        title = "保活加固",
        summary = "三分钟心跳闹钟是后台的主发动机，这一版把「它到底有没有在跳」变成看得见的事。",
        notes = listOf(
            ReleaseNote("优化", "精确闹钟改成安装即授予，不用再去「闹钟和提醒」里手动开"),
            ReleaseNote("修复", "快速开机、改系统时间后心跳链会永久断掉"),
            ReleaseNote("新增", "华为/荣耀的「应用启动管理」入口，可一键跳到白名单设置"),
            ReleaseNote("新增", "权限页显示最近一次心跳时间，并可 30 秒自检闹钟"),
            ReleaseNote("优化", "每次回到前台自动重建心跳链，被系统清理后打开 App 即可恢复"),
        ),
    ),
    Release(
        version = "1.1.2",
        date = "2026-11-13",
        title = "设备与轨迹澄清",
        summary = "把「看着像 bug 其实不是」的几处逐个说清楚：删不掉的登录记录、显示成多台的同一部手机、报错的版本号。",
        notes = listOf(
            ReleaseNote("修复", "「移除记录」点了还在列表里 —— 现在是真的删除"),
            ReleaseNote("修复", "同一部手机的多个设备 ID 被显示成多台手机"),
            ReleaseNote("修复", "对方设备页同时出现多台设备"),
            ReleaseNote("修复", "关于页提示「最新版本 1.0.0」，实际已经是 1.1.x"),
            ReleaseNote("新增", "静止时 30 米内的定位漂移不再算作移动"),
            ReleaseNote("新增", "突然跳出去又快速回来的定位点不再记录"),
        ),
    ),
    Release(
        version = "1.1.0",
        date = "2026-11-12",
        title = "更贴近日常的一版",
        summary = "这一版补齐了日常里最常缺的几件事：随手记事、随手拍、说话代替打字，以及一个更清楚的「这段时间我在做什么」。",
        notes = listOf(
            ReleaseNote("新增", "首页备忘录卡片，可记录与计划，一键进入备忘录"),
            ReleaseNote("新增", "我的设备升级为历史登录设备，保留每次登录记录"),
            ReleaseNote("新增", "聊天语音输入，本地识别，录音不上传"),
            ReleaseNote("新增", "聊天图片传输，支持现场拍摄"),
            ReleaseNote("修改", "移除设备共享登录态，同一时间仅一台设备在线"),
            ReleaseNote("新增", "使用时长圆环，按天记录在 App 内的停留"),
            ReleaseNote("新增", "聊天引用，可针对某条消息回复"),
            ReleaseNote("新增", "表情包回复，支持自定义收藏"),
            ReleaseNote("新增", "两分钟内可撤回消息"),
            ReleaseNote("优化", "版本更新说明重新排版，按类型分组"),
        ),
    ),
    Release(
        version = "1.0.18",
        date = "2026-11-10",
        title = "设备身份稳定",
        summary = "重装、清数据不再变成「一台新手机」，登录记录也不再越攒越多。",
        notes = listOf(
            ReleaseNote("优化", "设备 ID 改用硬件稳定标识，重装应用不再刷新设备"),
            ReleaseNote("修复", "在线判定被共享设备的心跳带偏，对方关机也显示在线"),
            ReleaseNote("优化", "绑定申请只推给主设备，共享设备收不到审批提示"),
        ),
    ),
    Release(
        version = "1.0.17",
        date = "2026-11-08",
        title = "定位质量可回溯",
        summary = "每一个定位点为什么被保留、被合并、被判为不可用，都能查得到。",
        notes = listOf(
            ReleaseNote("新增", "定位质量分析：精度分级、跳变识别、驻留合并"),
            ReleaseNote("新增", "空窗标注：设备在线但没定位，和真正失联分开"),
            ReleaseNote("优化", "原始点永不删除，清洗只发生在查询视图里"),
        ),
    ),
)

@Composable
fun UpdateNotesScreen(
    currentVersion: String,
    onBack: () -> Unit,
) {
    val installed = currentVersion.ifBlank { RELEASES.first().version }
    /*
     * 测试包的 VERSION_NAME 形如 1.6.0-qa9，正式版是 v1.6.0.20261126，字符串对不上。
     * 所以先精确匹配，匹配不到再按「主.次」找，保证测试包也能点亮对应那一条的「当前」。
     */
    val currentRelease = RELEASES.firstOrNull { it.version == installed }
        ?: RELEASES.firstOrNull { versionFamily(it.version) == versionFamily(installed) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(TlIcons.ArrowLeft, contentDescription = "返回", tint = Ink, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(6.dp))
            Column(Modifier.weight(1f)) {
                Text("版本更新", style = TlType.head, color = Ink)
                Text(
                    "当前 v${installed.removePrefix("v")} · 共 ${RELEASES.size} 个版本",
                    style = TlType.headSub,
                    color = InkSoft,
                )
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(RELEASES, key = { it.version }) { release ->
                ReleaseCard(
                    release = release,
                    isCurrent = release.version == currentRelease?.version,
                )
            }
            item {
                Text(
                    "只两个人用的软件，改得慢一点也没关系。",
                    style = TlType.statUnit,
                    color = InkFaint,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun ReleaseCard(release: Release, isCurrent: Boolean) {
    val tagOrder = listOf("新增", "修改", "修复", "优化")
    val grouped = tagOrder.map { tag -> tag to release.notes.filter { it.tag == tag } }
        .filter { it.second.isNotEmpty() }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .glassSurface(
                shape = RoundedCornerShape(20.dp),
                shadowElevation = if (isCurrent) 8.dp else 5.dp,
                fillTop = if (isCurrent) 0.96f else 0.9f,
                fillBottom = if (isCurrent) 0.8f else 0.72f,
            )
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                // 版本号里可能已经带了 v（五段式），别再加一层变成 vv1.6.0
                release.version.let { if (it.startsWith("v") || it.startsWith("V")) it else "v$it" },
                style = TlType.head.copy(fontSize = 24.sp, fontWeight = FontWeight.Bold),
                color = if (isCurrent) Ink else InkSoft,
            )
            if (isCurrent) {
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier
                        .clip(PillShape)
                        .background(BrandGreen.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("当前", style = TlType.statUnit, color = BrandGreen)
                }
            }
            Spacer(Modifier.weight(1f))
            Text(release.date, style = TlType.statUnit, color = InkFaint)
        }
        Spacer(Modifier.height(5.dp))
        Text(
            release.title,
            style = TlType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
            color = if (isCurrent) BrandBlue else InkSoft,
        )
        Spacer(Modifier.height(8.dp))
        Text(release.summary, style = TlType.secDesc, color = InkSoft)

        grouped.forEach { (tag, items) ->
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(tagColor(tag).copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(tag, style = TlType.statUnit, color = tagColor(tag))
                }
                Spacer(Modifier.width(8.dp))
                Text("${items.size} 条", style = TlType.statUnit, color = InkFaint)
            }
            Spacer(Modifier.height(8.dp))
            items.forEachIndexed { index, note ->
                Row(Modifier.fillMaxWidth()) {
                    // 左侧竖线 + 圆点：像一条时间轴，条目再多也数得清
                    Column(
                        Modifier.width(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier
                                .padding(top = 6.dp)
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(tagColor(tag)),
                        )
                        if (index != items.lastIndex) {
                            Box(
                                Modifier
                                    .width(1.5.dp)
                                    .height(18.dp)
                                    .background(Color(0x14202A37)),
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        note.text,
                        style = TlType.secDesc.copy(fontSize = 13.sp),
                        color = Ink,
                        modifier = Modifier.padding(bottom = if (index == items.lastIndex) 0.dp else 9.dp),
                    )
                }
            }
        }
    }
}

private fun tagColor(tag: String): Color = when (tag) {
    "修改" -> BrandBlue
    "修复" -> BrandRed
    "优化" -> BrandAmber
    else -> BrandGreen
}
