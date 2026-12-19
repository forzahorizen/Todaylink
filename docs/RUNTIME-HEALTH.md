# 后台运行稳定性（2026-12 实现说明）

> 目标：把「后台到底稳不稳」做成可核对的数据：手机端只看精简状态，完整规则、口径与逐小时排查证据留在管理后台。

## 分工

| 端 | 文件 | 内容 |
| --- | --- | --- |
| 手机端 | `android-app/.../ui/RuntimeHealthScreen.kt` | 设置 → 权限 →「后台运行排查」。只保留：我 / 对方的今日稳定率、24 小时色条、四项图例、点按后三项数值。不放大段规则说明、不放演示控件。 |
| 管理后台 | `admin/admin.js` → `pageRuntime` | 「后台稳定性」页：三条红线与完整口径、稳定率公式、数据来源说明、全账号 24 小时条、筛选、逐小时抽屉（指标、判定依据、建议、设备信息）。 |
| 服务端 | `server/src/runtimeRules.ts` / `runtimehealth.ts` | 纯规则内核、小时桶表 `runtime_health_hourly`、上报/读取接口、失联补推、后台汇总。 |
| 手机端采集 | `core/RuntimeStability.kt` / `RuntimeHealthRecorder.kt` | 聚合计数、心跳间隔切桶、上报快照。 |

## 固定阈值（规则边界取等号）

- 明确断开 ≥ 1 次 → 红
- 上传失败 ≥ 30 次 → 红
- 未响应秒数 × 2 ≥ 已观测秒数（≥ 50%）→ 红
- 未达红线，但上传失败 > 0 或未响应 > 0 → 琥珀（提醒）
- 三项均正常 → 绿；尚未开始 → 灰（future）；已过去但未上报 → 灰（gray）
- 今日稳定率 = 绿色已结束小时数 ÷ 已结束且有判定结果的小时数；当前小时不进入分子分母。

服务端与 Android 各有一份同一口径的规则内核，各自带边界单测。

## 服务端接口

均只在已登录用户自己的会话/配对范围内工作：

- `POST /api/runtime-health/report`
  - 设备通过 `Authorization: Bearer <token>` 上报 `{ buckets: [...], tzOffsetMinutes, platform, appVersion }`。
  - 服务端用会话绑定的 `device_id`（不信任请求体里的用户/设备）；每项 clamp 到合法范围；同一小时用 `MAX` 幂等合并，迟到旧快照不会倒推。当前小时/未来小时强制 `finalized=0`。
  - `runtime_health_hourly` 只存聚合计数、时区、平台/版本与同步时间；不存位置、聊天内容、原始日志。清理任务保留最近 7 天，账号注销时一并删除。
- `GET /api/runtime-health?date=YYYY-MM-DD&tzOffsetMinutes=480`
  - 返回 `{ self, peer }` 两套 24 小时 DTO。`peer` 来自唯一 active 配对对方的主设备；未配对为 `null`；没上报的设备 `available=false`。
- `GET /api/admin/runtime-health`（以及 `/api/admin/bootstrap` 的 `runtimeHealth` 字段）
  - 仅管理员鉴权后可用，返回所有未注销账号的主设备汇总与 `rules`。

### 失联补推

设备端健康摘要一般每 3 分钟随心跳上报。若对方设备被系统冻结、关机或断网导致摘要停止：

- 服务端以该设备最后一次健康同步时间、数据库会话 `last_seen_at` 与进程内 `presence` 的较大值作为「最后有效信号」；
- 最后信号后超过宽限期（6 分钟）仍未恢复，超出部分实时计入未响应，并按本地小时切桶，因此当前小时会及时从绿转红；第二天跨零点也仍然成立（按设备最近一次同步判断）；
- 设备恢复后补传真实聚合，`MAX` 合并与临时推算自然对齐；
- 用户主动关闭后台守护/退出登录时客户端不再产生新的观测，但仍会同步快照刷新同步时间，不会把主动暂停误算成未响应。从未上报过健康摘要的老版本客户端不会被伪装成绿色（`available=false`）。

## Android 采集口径

- **观测/未响应**：`RuntimeHealthRecorder.onAlive` 在每轮心跳至少有一条网络调用成功（`presence` 成功或 `Uploader.uploadPending()` 返回 true）时调用。相邻两次成功之间的单调时长按本地整点切桶，超过 6 分钟宽限期的尾部计未响应；`onMonitoringInactive` 在关闭后台采集/退出登录时清掉上次存活点，暂停间隔不计入。当前小时读取快照时会带上「上次成功 → 现在」的暂定间隔，但不写回本地，等下一次成功才入账，避免重复累计。
- **上传尝试/失败**：`Uploader.uploadPending()` 里每个独立后台业务请求（位置批次、到离事件、设备状态、使用、通话、运动汇总、操作记录）结束各记一次；HTTP 异常、非 2xx、`ok:false` 都算失败，`onFailure` 也算失败。图片/相册/聊天等前台业务不计入「后台运行」这一页。
- **明确断开**：`RealtimeClient` 在连接已处于 `Online` 后收到非预期 `onFailure` 或非正常 `onClosed` 记一次；握手阶段失败、主动 `disconnect()`、1000 正常关闭、4001–4003 被撤销/被接手、401/403 都排除；同一次断线靠 listener 内 `unexpectedDropNoted` 防重。
- **同步**：`HeartbeatReceiver` 每轮心跳末尾调用 `RuntimeHealthRecorder.reportSnapshot`；打开手机页面时 `RuntimeHealthViewModel` 先 `onAlive`（若后台守护开启）并补报一次，再读服务端；无网络时显示按账号隔离的上次缓存，并标注不是最新。

## 设置入口

- Settings 页新增入口「后台运行排查」，位于「权限」卡片中；服务端 `/api/health` 的 `features.runtimeHealth != true` 时隐藏，避免旧服务端点进去报 404。
- 手机端不包含管理后台那种规则解释、账号列表、演示场景与原型控制条。

## 测试

在 `server/` 下：

```bash
npm run build
npm run test:runtime        # 规则边界 + 小时桶合并/读取 + 失联补推 + 后台汇总，13 项
npm run test:runtime:e2e    # 隔离服务端：注册/配对/上报/读取/管理后台登录与接口，3 项
npm run check:wording
```

Android：

```bash
./gradlew testDebugUnitTest     # 新增 RuntimeStabilityTest 6 项边界；全部单测通过
./gradlew assembleDebug         # debug APK 可构建
```

管理后台通过真实隔离服务端 + 浏览器登录完成了页面校验（3 个账号、72 格、筛选、抽屉、无 undefined/NaN、无脚本报错）。

## 当前限制 / 尚未做

- 只做了「今天」24 小时，没有做历史日期回看 UI；服务端数据保留 7 天。
- 上传尝试计数只覆盖 `Uploader` 的后台业务上传，不包含前台相册/聊天媒体上传。
- 「明确断开」只记实时 WebSocket 非预期断开；没有实时连接可用时，冻结/断网主要通过心跳未响应判定。
- 未响应宽限固定为 6 分钟（约两个 3 分钟心跳周期）；后续可做成服务端配置下发。
- 已于 2026-12-19 上线：服务端 / 管理后台 v1.5.8 部署到 `8.137.169.60`（部署前备份 `/opt/todaylink.bak-rh-20261219172128`，回滚脚本 `/root/rollback-todaylink-rh.sh`）；Android v1.6.7.20261219（code 81）正式签名包已发布到 `push.dfwce.cn`（`175.178.157.55` 推送台），下载 `https://dfwce.cn/dl/android/todaylink-v1.6.7.20261219.apk`，SHA-256 `9aaefe0e0a63e82fa3ad7078d4e8fd1249f5978d41d1f2435a4c8bc5445c73cd`。
