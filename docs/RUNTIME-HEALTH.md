# 后台运行稳定性（2026-12 实现说明）

> 目标：把「后台到底稳不稳」做成可核对的数据：手机端只看最近 7 天的精简状态，完整规则、口径与逐小时排查证据留在管理后台。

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
- **离线/未响应标准**：正常心跳约 3 分钟一次，宽限期 6 分钟（约两个周期）。超过 6 分钟没有任何成功心跳或后台上传信号，从第 7 分钟起计入未响应，直到恢复。设备离线期间缺失的小时在恢复/服务端修复时按离线时长补记，不会一直空白。

服务端与 Android 各有一份同一口径的规则内核，各自带边界单测。

## 服务端接口

均只在已登录用户自己的会话/配对范围内工作：

- `POST /api/runtime-health/report`
  - 设备通过 `Authorization: Bearer <token>` 上报 `{ buckets: [...], tzOffsetMinutes, platform, appVersion }`。
  - 服务端用会话绑定的 `device_id`（不信任请求体里的用户/设备）；每项 clamp 到合法范围；同一小时用 `MAX` 幂等合并，迟到旧快照不会倒推。当前小时/未来小时强制 `finalized=0`。
  - `runtime_health_hourly` 只存聚合计数、时区、平台/版本与同步时间；`runtime_health_devices` 只存设备最近上报时间与 `monitoring_active` 状态。不存位置、聊天内容、原始日志。清理任务滚动保留最近 7 个自然日（今天及过去 6 天），账号注销时一并删除。
- `GET /api/runtime-health?date=YYYY-MM-DD&tzOffsetMinutes=480`
  - 返回 `{ self, peer }` 两套 24 小时 DTO。`peer` 来自唯一 active 配对对方的主设备；未配对为 `null`；没上报的设备 `available=false`。
- `GET /api/admin/runtime-health?date=YYYY-MM-DD`（以及 `/api/admin/bootstrap` 的 `runtimeHealth` 字段）
  - 仅管理员鉴权后可用，返回所有未注销账号的主设备汇总、`rules`、`today`、最近 7 天 `dates` 与 `retentionDays`；非法/过期日期回落到今天。

### 失联补推

设备端健康摘要一般每 3 分钟随心跳上报。若对方设备被系统冻结、关机或断网导致摘要停止：

- 服务端以 `runtime_health_devices.last_report_at`、数据库会话 `last_seen_at` 与进程内 `presence` 的较大值作为「最后有效信号」；
- 最后信号后超过宽限期（6 分钟）仍未恢复，超出部分实时计入未响应，并按本地小时切桶，因此当前小时会及时从绿转红；第二天跨零点也仍然成立（按设备最近一次同步判断）；
- **离线恢复会落库**：设备重新上报时，服务端根据上一轮 `last_report_at` 到本次上报的间隔补写缺失小时（含超过宽限期的未响应），`MAX` 合并后再与真实聚合对齐；因此 1.5.8 时「离线几小时 → 恢复后空白」的问题已修复。
- 兼容修复：1.5.8/1.5.9 旧库没有设备状态记录时，1.5.10 启动会补写两条已上报小时之间缺失的整小时，并按最后小时桶结束点补写尾部离线时段，然后建立设备状态；已有状态的设备不会重复处理。
- 用户主动关闭后台守护/退出登录时客户端上报 `monitoringActive=false`，服务端据此不把暂停时段补成未响应；从未上报过健康摘要的老版本客户端仍不会被伪装成绿色（`available=false`）。

## Android 采集口径

- **观测/未响应**：`RuntimeHealthRecorder.onAlive` 在每轮心跳至少有一条网络调用成功（`presence` 成功或 `Uploader.uploadPending()` 返回 true）时调用。**v1.6.9 起 `TrackingService` 自身每 3 分钟的心跳与上传同样会调用 `onAlive` 并上报小时桶**，与 `HeartbeatReceiver` 系统闹钟形成双通道：任一通道成功都算有响应。此前服务实际在运行并上传，但稳定性只认闹钟通道，导致页面显示长时间未响应、稳定率接近 0，已修复。相邻两次成功之间的单调时长按本地整点切桶，超过 6 分钟宽限期的尾部计未响应；`onMonitoringInactive` 在关闭后台采集/退出登录时清掉上次存活点，暂停间隔不计入。当前小时读取快照时会带上「上次成功 → 现在」的暂定间隔，但不写回本地，等下一次成功才入账，避免重复累计。重启后本机单调时钟归零不再追溯，由服务端按离线时段补记。
- **上传尝试/失败**：`Uploader.uploadPending()` 里每个独立后台业务请求（位置批次、到离事件、设备状态、使用、通话、运动汇总、操作记录）结束各记一次；HTTP 异常、非 2xx、`ok:false` 都算失败，`onFailure` 也算失败。图片/相册/聊天等前台业务不计入「后台运行」这一页。
- **明确断开**：`RealtimeClient` 在连接已处于 `Online` 后收到非预期 `onFailure` 或非正常 `onClosed` 记一次；握手阶段失败、主动 `disconnect()`、1000 正常关闭、4001–4003 被撤销/被接手、401/403 都排除；同一次断线靠 listener 内 `unexpectedDropNoted` 防重。
- **同步**：`HeartbeatReceiver` 每轮心跳末尾调用 `RuntimeHealthRecorder.reportSnapshot`，请求带 `monitoringActive`；打开手机页面时 `RuntimeHealthViewModel` 先 `onAlive`（若后台守护开启）并补报一次，再读服务端；无网络时显示按账号 + 日期隔离的上次缓存，并标注不是最新。

## 设置入口

- Settings 页新增入口「后台运行排查」，位于「权限」卡片中；服务端 `/api/health` 的 `features.runtimeHealth != true` 时隐藏，避免旧服务端点进去报 404。
- 手机端顶部可切换最近 7 天（今天及过去 6 天），只包含稳定率、24 小时色条、图例和点按详情；不包含管理后台那种规则解释、账号列表、演示场景与原型控制条。灰色「未上报」比未来小时的浅灰更深，避免把未上报看成正常。

## 测试

在 `server/` 下：

```bash
npm run build
npm run test:runtime        # 规则边界 + 小时桶合并/读取 + 失联补推 + 离线恢复/暂停/历史/旧数据修复 + 后台汇总，18 项
npm run test:runtime:e2e    # 隔离服务端：注册/配对/上报/读取/管理后台登录与接口，3 项
npm run check:wording
```

Android：

```bash
./gradlew testDebugUnitTest     # 新增 RuntimeStabilityTest 6 项边界；全部单测通过
./gradlew assembleDebug         # debug APK 可构建
```

管理后台通过真实隔离服务端 + 浏览器登录完成了页面校验（3 个账号、72 格、筛选、抽屉、无 undefined/NaN、无脚本报错）；1.5.10 增加了历史日期接口与前端日期切换，服务端 e2e 覆盖了 `date` 参数。

## 当前限制 / 尚未做

- 可回看今天及过去 6 天（7 个自然日）；更早日期按保留策略已清理，管理后台会回落到今天。
- 上传尝试计数只覆盖 `Uploader` 的后台业务上传，不包含前台相册/聊天媒体上传。
- 「明确断开」只记实时 WebSocket 非预期断开；没有实时连接可用时，冻结/断网主要通过心跳未响应判定。
- 未响应宽限固定为 6 分钟（约两个 3 分钟心跳周期）；后续可做成服务端配置下发。
- 2026-12-20 更新：服务端 / 管理后台 v1.5.10 已部署到 `8.137.169.60`（部署前备份 `/opt/todaylink.bak-rh3-20261220135315`，回滚脚本 `/root/rollback-todaylink-rh3.sh`）；启动兼容修复已把生产旧数据中 12-20 00:00–12:59 的离线空白补为未响应红条并建立设备状态。Android v1.6.9.20261220（code 83）正式签名包已发布到 `push.dfwce.cn`（`175.178.157.55` 推送台），下载 `https://dfwce.cn/dl/android/todaylink-v1.6.9.20261220.apk`，SHA-256 `171223615e81fcac9c154e42ffb76de739858222a291c8d8eb3b88d39d7fc737`；该版本修复服务自身心跳未计入稳定性的问题。
- 2026-12-21 更新：Android v1.6.10.20261221（code 84）正式签名包已发布到 `push.dfwce.cn`（`175.178.157.55` 推送台），下载 `https://dfwce.cn/dl/android/todaylink-v1.6.10.20261221.apk`，大小 39,455,448 字节，SHA-256 `fc46f0631de85a53d05a4d7080ea53d2def55781a79930d3e30ed1c22da7d9a1`；该版本新增权限中心精确引导（含 vivo / iQOO 后台高耗电直达与自启动直达）并做后台耗电优化（后台轮询挂起、状态/维护/上报节流、闹钟与服务心跳去重、去掉常驻陀螺仪、WS ping 60 秒）。服务端保持 1.5.10。
