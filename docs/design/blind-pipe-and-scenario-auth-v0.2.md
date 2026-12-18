# TodayLink 盲管道（E2EE）与场景化授权改造方案

版本：v0.2（2026-12-18 需求方拍板后更新）
基线：server 1.5.7 / Android 1.6.1 / HarmonyOS 1.5.4（main `9db1a7d5`）

---

## 0. 一句话结论

- 目标：**服务端做盲管道**——客户端生成密钥对，聊天、附件、位置在端上加密后再上传；服务端只存密文、转发密文，**不持有能解开内容的钥匙**。`DATA_KEY` 降级为「服务端自有元数据的辅助密钥」。
- 授权：**废除「配对即四项授权全 1」**，改为默认全关、带时限/粒度/模式的场景化授权。
- 定位是硬约束：**定位数据必须加密传输，链路上不允许出现明文坐标**（客户端加密后上传；即使自建 HTTP 连接，位置负载也是密文，仍推荐 HTTPS/TLS）。
- 位置共享形态全部支持：**持续采集（一直采集）、按需采集（单次）、限时实时共享、大致区域**，由用户显式授权选择。
- 节奏：分 4 步走，每步可独立上线、可回滚：
  **P0 口径 + 止血** → **P1 密钥基础设施 + 场景化授权** → **P2 聊天/附件/备忘录 E2EE** → **P3 位置 E2EE（服务端坐标计算下放客户端，含四种位置形态）**。

---

## 0.1 拍板记录（2026-12-18，已确认）

| 决策项 | 结论 |
|---|---|
| 定位传输/存储 | 必须加密，不允许明文传输；端上加密后再上传，旧明文数据不迁移 |
| 位置采集/共享形态 | 全支持：一直采集、按需采集、实时共享、大致区域；由场景化授权控制（默认关闭，用户显式选择） |
| 服务端坐标计算 | `tripdetect / tripbackfill / trackdisplay / stay-events / reports` 下放客户端 —— 同意 |
| 旧数据 | 到期自然删除（不做客户端重加密迁移） |
| 推送台 | 已在主仓库开源（`push/` 11 个文件，Apache 之外独立 AGPL 同许可）；纳入服务器一键部署（`install.sh --push`、compose `--profile push`、部署包携带 `push/`） |
| 部署形态 | **推荐服务端运行在 Linux 服务器**（Docker / `install.sh`）；不推荐长期本地运行；保留本地运行的一键部署包（`FinalTask-Setup.exe` / `tools/Setup-FinalTask.ps1`）用于试用与调试 |

---

## 1. 先回答你列的问题：逐项核实结果

我在 `FinalTask/` 里按代码实际核对过（非凭印象）。

### 1.1 口径纠正（最高优先级）

**核实结果：仓库内没有「端到端加密 / E2EE / end-to-end」的对外宣称。**

全仓搜索（排除 node_modules / dist / build）命中 3 处，全部不是宣称：

| 位置 | 内容 | 性质 |
|---|---|---|
| `server/src/crypto.ts:6` | 「这是 encryption at rest，不是端到端」 | 注释，明确否认 E2EE |
| `android-app/.../ui/ChatSyncScreen.kt:153` | 「不冒充端到端加密」 | 注释 |
| `android-app/.../net/RealtimeClient.kt:544` | 「端到端延迟」（延迟指标） | 与加密无关 |

`docs/PRIVACY.md:24` 写的是 "may be encrypted at the field level when `DATA_KEY` is configured"，属实；`docs/CONFIGURATION.md:13` 描述为 field-encryption key，属实。所以这条不是"改错"，而是**把口径钉死 + 防回归 + 改易误解文案**：

- 新增 `docs/SECURITY-MODEL.md`，一句话口径固定为：
  **「传输：HTTPS/TLS（也允许 HTTP 自建明文连接）；存储：服务端对消息正文/备忘录/相册备注做 AES-256-GCM 字段级静态加密，密钥在服务端，服务端可解密；当前不是端到端加密；定位明文入库（P3 后改为客户端加密）。」**
- 统一文案：`README.md`、`docs/PRIVACY.md`、`docs/DEPLOYMENT_GUIDE.md`、`docs/CONFIGURATION.md`、Android `UpdateNotesScreen.kt:107`（"服务端…AES-256-GCM 加密" → 加「服务端静态加密（服务端可解密）」）、`SettingsScreen.kt:493`「传输加密」保持（准确）。
- 新增 `server/scripts/check-wording.mjs` 并接入发布/CI：扫描禁止词 `端到端加密|E2EE|end-to-end encryption|end to end`，只允许出现在上述"否认/注释"白名单；`/api/health` 的 `encryption` 字段改名或补充为 `fieldEncryption: 'aes-256-gcm'`（明确是字段级）。
- 仓库外（应用商店描述、宣传页、更新公告）不在仓库里，需要你那边一并核对——这是唯一可能"踩线"的地方。

### 1.2 定位明文（最高暴露面）

**属实，且比你列的还多两处。**

明文坐标/地址落库的表：

| 表 | 字段 | 位置 |
|---|---|---|
| `location_points` | `lat, lon, accuracy, speed, bearing, steps` | `db.ts:59-72` |
| `trips` | `polyline`（整条轨迹） | `db.ts:101-112` |
| `stays` | `lat, lon, address` | `db.ts:114-125` |
| `stay_events` | `lat, lon, address, reason` | `db.ts:240-254` |
| `device_display_locations` | `lat, lon, accuracy` | `db.ts:518-528` |
| `messages`（`kind='stay'`） | 报备正文含地址，仅 `DATA_KEY` 静态加密 | `routes.ts:2244` |

**新发现（本次核对）：**

1. **`retention.ts` 根本没清 `stay_events` 和 `device_display_locations`。** 留存任务只删 `location_points / trips / stays / device_status / 日聚合 / location_push_daily / pair_codes / device_events`（`retention.ts:17-29`）。也就是说带地址的到达/离开事件是**永久保留**的，比点位存得还久。这是 bug，P0 先修。
2. 后台 `/cleanup` 清的表更少（`admin.ts:1200-1208`，没有 `stay_events`、`movement_daily` 等），与留存口径不一致。
3. 服务端大量逻辑**依赖明文坐标**：`tripdetect.ts`、`tripbackfill.ts`、`trackdisplay.ts`（历史轨迹折叠）、`routes.ts` `/locations/*`、`/reports/overview`、`/stay-events` 自动生成报备消息。P3 做位置 E2EE 时这些必须下放客户端或退役——这是位置 E2EE 的主要成本，不是加密本身。
4. 数据库文件在 `server/data/todaylink.db`，备份文档让用户把 `data/` 和 `.env`（含 `DATA_KEY`）一起备——等于备份里同时有锁和钥匙，静态加密对备份泄露的价值要打折。

### 1.3 `/uploads` 无鉴权

**属实。** `index.ts:295-315` 直接 `express.static(UPLOAD_DIR)`，无任何登录校验，`maxAge: 30d`。已做的防护是防 XSS / 目录遍历，不是防未授权读取：

- 扩展名白名单 + `fallthrough:false` + `dotfiles:deny` + `nosniff` + `Content-Security-Policy: sandbox`——基本到位，HTML/SVG 传不进来，遍历也被 `express.static` 挡住。
- 但：文件名 UUID 会随聊天记录、日志、Referer、转发扩散；图片/语音**原文件明文**存在盘上；`/uploads/album/` 相册也走同一个静态目录；撤回消息不删文件；`admin purge` **只删数据库行，不删磁盘文件**。
- 上传入口 `POST /api/upload` 虽要登录（`routes.ts:520`），但无配额/频控，单文件 16MB 可刷盘。

### 1.4 默认同意全开 + 聊天无 TTL

**属实，且注销/清除入口还有缺口。**

- `pairs.ts:198-206`：redeem 配对时给**双方**各插一行 `location=1, device=1, usage=1, calls=1`。没有任何告知，也没有时限、粒度、模式。
- `chat_retention` 默认 1（`db.ts:403`）；关掉后只影响新消息是否落库（`routes.ts:411-412`、`938-940`、`2189-2190`），**已落库历史不清**；`retention.ts` 完全不删 `messages`，所以聊天**没有 TTL**。
- App 端没有任何自助删除接口（`apiRouter` 无 DELETE 路由）：不能清位置历史、不能清聊天、不能注销自己；只有后台 `purge`。
- 后台 `purge`（`admin.ts:1245`）还有遗漏：不删 `memos`、`album_photos / album_records / album_views / album_delete_requests`、`location_push_daily`、`sms_codes`、磁盘上的 `/uploads` 文件；`stay_events` 有删（清单里在）；匿名化 `users` 行但上述表仍在。**"注销后服务器无残留"目前不成立。**

### 1.5 第一优先：`DATA_KEY` / `DATA_KEY_OLD` 轮换核查

**做对的部分：**

- `encField()` 只用 `PRIMARY_KEY`（`crypto.ts:94-103`），新写入永远用新钥；
- `decField()` 依次试 `[PRIMARY_KEY, ...OLD_KEYS]`（`crypto.ts:123-132`），旧钥只解不写——符合预期；
- 生产模式无 `DATA_KEY` 默认拒绝启动（`crypto.ts:65-75`），不会静默退明文。

**风险与缺口：**

1. **没有 re-encrypt 脚本**：`server/scripts/` 里没有 rekey/迁移工具。轮换后旧密文永远依赖 `DATA_KEY_OLD`，`DATA_KEY_OLD` 不能撤，越积越多。需要 `npm run rekey`（v1 密文逐表解→用新钥重加密→校验计数→再允许删旧钥）。
2. **`[无法解密]` 会把「密钥丢了」伪装成「消息坏了」**：`crypto.ts:32-33, 109-135` 对 base64 损坏、长度不足、所有 key 试遍都失败，统一返回 `[无法解密]` 且只有 `console.warn`，无计数、无指标、无区分。建议：密文带 `kid`（key id，格式升到 `enc:v2:<kid>:...`），按 kid 选钥；解不开时 API 返回结构化标记（`decryptError: 'key_missing' | 'corrupt'`）而不是往正文里塞占位符；后台健康页显示"未解密条数"。`decField` 对无前缀值原样返回（兼容历史明文），意味着"明文注入"无法区分，考虑对预期加密字段加严格模式。
3. **泄露路径（实际查到的）**：
   - **部署台把密钥回吐给浏览器**：`deploy/platform/server.mjs:272-298` 的 `configForUi()` 直接把 `dataKey / jwtSecret / adminPassword / adminTotpSecret / initialUserPassword` 返回给 `/api/settings`，前端 `app.js:402` 填进输入框。平台虽绑 `127.0.0.1`，任何本机页面/扩展/进程都能读。**建议立刻改成只写不读**：接口只返回"已配置 + 指纹"，修改时提交新值，生成时只显示一次。
   - `.env` 0600（`install.sh:237`）没问题；但 Docker 环境变量可被 `docker inspect`、`/proc/<pid>/environ` 读；`admin-init.json` 以明文存管理员密码 + TOTP secret（`admin.ts:145-193`，0600）。
   - 启动日志 `[crypto] ... key=${keyFingerprint()}`（`index.ts:240`）打了密钥指纹（sha256 前 8 位）——低风险，但没必要，建议只在后台诊断里给。
   - 管理后台 `/api/health` 只报算法名（`index.ts:211`），无钥，OK。
4. **多实例 / 轮换窗口**：SQLite 单文件，官方部署就是单实例，本来不支持多写者；但 Docker 如果被人 scale 成 2 个容器，同库不同 env 一定出事。方案：文档写明「单实例」，`/api/health` 可加 `keyFingerprint`（仅后台可见）用于核对；轮换操作规程写死：**先全实例把旧钥放进 `DATA_KEY_OLD`、停写 → 换 `DATA_KEY` → 跑 rekey → 验证 → 移除 `DATA_KEY_OLD`**。另外 `DATA_KEY_OLD` 非法值会被静默丢弃（`crypto.ts:54-57`），启动时应 warn。

### 1.6 第二优先：`admin.ts` TOTP / CSRF / 审计

- **CSRF 覆盖 OK**：`requireAdmin` 对所有非 GET/HEAD/OPTIONS 请求做双提交 + 会话内 `csrf_hash` 比对（`admin.ts:267-277`），`adminRouter` 所有写接口（logout、rotate-password、users/create、ban/unban/offline、devices/revoke、pairs/unbind、config、settings、sms-config、cleanup、purge）都挂了 `requireAdmin`（登录接口除外，合理）。Cookie：sid `HttpOnly`、两者 `SameSite=Strict`，`Secure` 仅在检测到 HTTPS 时加（反代需带 `X-Forwarded-Proto`，注意配好）。
- **TOTP 密钥存储**：`admin_users.totp_secret` 明文入库；`admin-init.json` 明文（0600）；env `ADMIN_TOTP_SECRET`。建议用 `DATA_KEY` 加密存库（至少防备份/库文件泄露），并对首启凭据文件提示用完即删。`verifyTotp` 允许 ±1 个 30s 窗口（`admin.ts:134-140`），未记录已用 step，同一码窗口内可重放一次——记 `last_totp_step` 即可。
- **审计可被篡改**：代码层确实只有 INSERT（全仓无 `UPDATE/DELETE admin_audit`），但落的是同一个 SQLite 文件，拿主机权限可改。建议：每行加 `prev_hash + HMAC(DATA_KEY)` 做哈希链，并在 `/api/admin/audits` 提供校验；`writeAudit` 失败目前只 `console.error`，应加告警/落盘。
- **`purge` 的 `confirm=DELETE` 不够**：现在要 reason + confirm + CSRF（还是管理员同一会话），没有二次认证。建议对 purge / 改密 / 轮换密钥 做 TOTP step-up（重新输 6 位码）+ 要求输入目标账号；并补齐 1.4 里列的清理遗漏 + 删磁盘文件。

### 1.7 第三优先：`index.ts` 静态目录与反代识别

- **`TRUST_PROXY=1` 下伪造 `X-Forwarded-Port` 能绕过端口隔离——属实。** `arrivedPortOf()`（`index.ts:156-162`）无条件信任请求头里第一个 `x-forwarded-port`；监听在公网 443/8787 的请求，只要带 `X-Forwarded-Port: 18443`，`onAdminPort` 就为真，`/admin` 与 `/api/admin/*` 在公网端口上可达（仍需后台登录，但隔离层失效，登录限流也一起挨打）。`clientIpOf()` 只在 socket 是内网/回环时才信 XFF（`auth.ts:46+`），`arrivedPortOf` 没做同等校验，不一致。修复：`TRUST_PROXY=1` 时仅当 `req.socket.remoteAddress` 属于可信反代 IP（回环/私网白名单）才读 forwarded 头；更稳的是**不再用 `X-Forwarded-Port` 做 admin 隔离**——admin 本来就监听独立端口 18443，直接以 `req.socket.localPort` 判定；反代必须覆盖 `proxy_set_header X-Forwarded-Port $server_port;`（不能用默认透传客户端值）。
- **`/uploads` 防遍历/防 XSS 基本到位**：扩展名白名单 + `express.static` 规范化路径 + `fallthrough:false` + `dotfiles:deny` + `nosniff` + `CSP sandbox`，SVG/HTML 传不进来。真正的洞是**无鉴权**（1.3）和缓存（30 天公共缓存，撤回/删除后副本仍在）。
- `admin` 静态页 CSP `script-src 'self'`、`frame-ancestors 'none'`——OK。

---

## 2. 目标架构：盲管道（E2EE）

### 2.1 威胁模型（先说清楚防谁、不防谁）

| 防 | 不防 |
|---|---|
| 服务端数据库 / 备份盘 / VPS 快照 / 云主机快照泄露 | 终端本身被入侵、木马、root |
| 运维/管理员/云厂商偷看 | 对方合法解密后自行截图、转发 |
| 服务端进程被拿（「服务器被入侵也只能拿到密文」） | 元数据：谁和谁、消息时间/大小/频率、在线状态、IP、请求记录 |
| 传输链路上被动窃听（配合 TLS） | 配对前已经被服务端读过的旧数据（无法追溯性加密） |

### 2.2 密钥体系

```
账户身份密钥 IK（每用户一对，长期）：ECDH P-256（协商）+ ECDSA P-256（签名）
  私钥：Android Keystore / HarmonyOS HUKS 包裹存储（不落明文、不进日志）
  公钥：上传服务端登记（服务端只是目录，可被替换 → 靠安全码校验）
配对密钥 PK = HKDF( ECDH(IK_A, IK_B), salt=pairId, info="tl-pair-v1" )
  双方设备都能算出来，服务端算不出来
消息密钥 = HKDF( PK, salt=每条消息随机 32B, info="tl-msg-v1" ) → AES-256-GCM
附件密钥 = 每文件随机 32B CEK；字节 AES-256-GCM 加密后再上传
```

- **多设备 / 换机**：账号级 IK 在同一用户的设备间同步——沿用现有「新设备绑定申请（`device_requests`）」流程：旧设备批准时，把 IK 私钥用新设备公钥封装（一次一密）经服务端转发，服务端只见密文。没有任何已批准设备时，提供可选的**口令加密密钥备份**（Argon2id/scrypt 派生 → 加密 IK 上传，服务端不可解）；不做服务端托管，丢钥 = 历史不可读，文档写清楚。
- **防服务端掉包公钥**：配对后显示「安全码」（两侧公钥排序后哈希取 12 位数字 / emoji），双方核对一致；公钥变更时强提醒。
- **向前安全**：v1 不做 Double Ratchet（复杂度对双人 App 不划算），明确文档说明；后续可选升级为按 epoch 轮换 PK（换设备/解绑/年检时触发）。
- **密钥协商落地**：两端都走各自系统 cryptoFramework/JCA 的 ECDH(P-256) + HKDF-SHA256 + AES-256-GCM（均为两端现成能力，不自研密码学；HarmonyOS `cryptoFramework` 支持 ECC 密钥协商与 AES-GCM，Android 用 JCA/Keystore）。写跨端测试向量统一实现。

### 2.3 消息与附件

- 新信封（存 `messages.body` 或新列 `cipher`）：

```
e2ee:v1:<b64( JSON{ v:1, alg:"A256GCM", kid:"<配对密钥id>", salt, iv, ct } )>
```

  - 明文负载放进 `ct`：`{ text, kind, quote:{id,body,from}, media:{id,key,iv,mime,size,w,h,dur,sha256}, albumRef:{photoIds...}, stayEvent:{...} }`。
  - **AAD** 绑定 `pairId|msgId|from|to|ts|kind`，防服务端调包/重放/反射。
  - 服务端：只校验长度和题头，不解密；`kind` 只有客户端知道（通知只发「你有一条新消息」）。
  - `POST /api/messages`、`/messages/sync`、WS `chat:message` 全部原样转发信封。
- 附件（聊天图片/语音、相册照片、头像）：
  - 端上压缩后生成随机 CEK 加密，`POST /api/media`（登录态，原始字节，上限 16MB）→ `mediaId`。
  - 下载走 `GET /api/media/:id`：**登录态 + 属于该配对/本人** 才给（或短时效签名 URL：`exp+sig = HMAC(secret, id|uid|exp)`），`Content-Type: application/octet-stream`、`nosniff`、`Cache-Control: private, no-store`；不再有公开静态目录。
  - 撤回/过期/注销时真正删除磁盘文件 + 记录。
  - 服务端 ASR（`/api/asr` 读明文音频）在 E2EE 下不可用：默认改用端上识别（Android `SpeechRecognizer` / 鸿蒙语音识别），或用户逐条显式同意上传临时明文副本（明确告知，不计入 E2EE）。
- 备忘录：用用户自己 IK 派生的子钥在端上加密，服务端不再 `encField`。

### 2.4 位置（改动最大的一块）

- **加密传输是硬约束**：`lat/lon/address/polyline` 等位置字段在端上加密后才离开设备，**链路上不出现明文坐标**（即使自建 HTTP 连接亦如此；同时仍推荐 HTTPS/TLS）。服务端只存密文。
- **存储**：`location_points / trips / stays / stay_events / device_display_locations` 的坐标、地址、polyline 全部进加密负载（JSON → 信封），服务端只保留 `id, user_id, device_id, ts` 等路由/清理元数据；旧明文列停写、留存到期删除。
- **服务端计算全部下放（已同意）**：`tripdetect.ts / tripbackfill.ts / trackdisplay.ts`、`/locations/latest|history|quality`、`/reports/overview` 的坐标聚合——服务端不再读坐标，改为返回密文列表，**接收端解密后本地计算**（行程/停留检测 Android 端已有 `TripDetector`、`StayDepartureEngine`，鸿蒙端补齐）。
- **到达/离开自动报备**：现在是服务端拿地址拼消息（`routes.ts:2244`）；E2EE 后由**发送端**生成加密消息（`kind='stay'`），服务端只转发。
- **粒度**：精确 / **大致区域**（发送端在加密前做网格归并 + 随机偏移，如 ~1km 网格或 geohash 截断；服务端看不到选择，保证由端实现）。「仅共享大致区域」就是只发粗化后的坐标。
- **四种采集/共享形态全部支持**：持续采集（一直采集）、限时实时共享、按需单次请求、关闭；见 §3.2。
- 服务端 `uploadhealth`、`location_push_daily` 只依赖计数/时间戳，可保留。

### 2.5 服务端与 DATA_KEY 的新定位

- 内容字段（消息、备忘录、相册备注、位置）**不再走 `encField`**；服务端不解密、不搜索、不聚合、不看内容。
- `DATA_KEY` 只留给服务端自己必须可读的元数据：`last_ip_enc`、`sms_codes.code_enc`（验证码服务端必须比对）、后台 TOTP secret（建议加密）、历史 `enc:v1` 遗留密文。文档把语义写死：**「服务端辅助密钥；不保护聊天、位置、附件」**；环境变量名保留兼容，README/CONFIGURATION 改说明即可。
- 旧数据：**不能追溯加密**。方案：配对升级为 E2EE 前冻结旧数据只读；旧消息/旧位置走原有 `enc:v1`/明文路径读到留存到期自然删除（`RETENTION_DAYS`，可临时调短）；给用户「立即清空服务端历史」按钮；不做「服务端解密→客户端重加密」的伪迁移（接触过明文的服务端不因重加密变可信），除非你明确要求保留旧历史。

### 2.6 兼容与协议

- `/api/health` 增加 `features.e2ee`、`e2eeVersion`；配对记录加 `crypto_mode`（`legacy` / `e2ee`）。双端都升级并完成公钥交换后置为 `e2ee`，**之后服务端拒绝该配对的明文正文写入**（防降级攻击）。
- 旧客户端：`crypto_mode=legacy` 时继续明文/旧逻辑，可读旧历史；强制双端升级后切 `e2ee`。两个官方客户端（Android + HarmonyOS）都要实现，这是主要工作量。
- 通知：不预解析内容，只说"有新消息 / 对方请求位置"。

---

## 3. 场景化授权 + 按需位置

### 3.1 授权数据模型（替代 `consents` 四个布尔）

```sql
share_grants (
  id, pair_id, grantor_id, grantee_id,
  scope TEXT,        -- location | device | usage | calls
  mode TEXT,         -- location: continuous | live_window | on_request ; 其他: 'on'（可扩展）
  granularity TEXT,  -- location: exact | coarse
  expires_at INTEGER,-- 0=直到手动撤销；否则到期自动失效（服务端强制）
  created_at, revoked_at
)
```

- `assertScope(viewer, owner, scope)` 改为查有效 grant（未撤销、未过期）；过期即拒绝，字段接口全部自动生效。
- **配对默认零授权**：redeem 不再插 `1,1,1,1`。配对成功页只说"已建立关系，尚未共享任何数据"，双方各自选要共享什么。
- 旧 `consents` 迁移：老配对在升级后先置为全关并在客户端弹「请重新确认共享范围」（隐私优先）；旧客户端兼容可保留旧接口写入映射为无时限 grant，双端升级后下掉。
- 撤销即时生效，页面显示「对方现在可以看到：位置（大致）· 至 22:00 · 剩余 1h20m」且一键停止。

### 3.2 位置共享的四种形态（全部支持，由用户选择）

| 形态 | 行为 | 备注 |
|---|---|---|
| **关闭**（默认） | 不采集、不上传、可以不给定位权限 | 零采集 |
| **持续采集**（一直采集） | 用户显式开启「一直采集」后按策略持续上报加密点位，直到手动关闭或授权到期；首页常驻提示条、可一键停止 | 明确告知耗电与隐私影响 |
| **限时实时共享** | 用户选时长（30 分钟 / 今晚到 22:00 / 24 小时）→ 窗口内按策略上报加密码点 → 到期自动停（端定时器 + 服务端按 `expires_at` 拒收） | 与持续采集共用采集管线，只是自动停止 |
| **按需采集** | 平时完全不动。对方发请求 → 推送/弹窗 →「允许一次 / 拒绝」→ 单次定位 → 加密 → 发一次 | 见 §3.4 |
| 粒度选项 | 精确 / **大致区域**（端侧粗化后再加密，服务端也看不到） | 任何形态均可搭配 |

UI 预设示例：`仅今晚共享`（到次日 08:00 或 22:00）、`1 小时`、`一直采集（直到我关闭）`、`按需请求`；首页常驻「正在共享位置 · 至 22:00」提示条，一键停。**定位负载始终密文上传，不因模式不同而明文传输。**

### 3.3 其它 scope

`device / usage / calls` 同样默认关、显式打开，可选是否加时限；不做成"配对即同意"。每项带用途说明（"用于让你看到对方的电量与网络状态"），对齐"告知—同意—最小必要—可撤回"。

### 3.4 按需请求时序

1. 请求方点「请求一次位置」（选精确/大致）→ `POST /api/location-requests`。
2. 服务端检查：active 配对 + 目标方有 `location/on_request` grant + 限流（同一配对 60s 一条、每日上限、可静音）→ 落 `location_requests(id, pair_id, from, to, mode, expires_at=now+120s, status='pending')`，WS/推送 `location:request` 给目标。
3. 目标设备收到：前台弹卡片 / 通知「XX 想获取你的位置（大致）」→ 允许一次 / 拒绝；可直接拒绝并关闭该功能。
4. 允许 → **单次**定位（不走持续跟踪）→ 端上加密（`kind=location:snapshot`）→ `POST /api/location-requests/:id/respond`。
5. 服务端转发给请求方（默认不落库，或短 TTL 10 分钟后删），标 `done`；请求方解密显示。
6. 目标离线/超时 → 状态 `expired`，请求方看到「未响应」；不补采。

### 3.5 合规对应（非法律意见）

- 位置/行踪属敏感个人信息：**单独同意**、**目的明确**（场景化 UI）、**最小必要**（按需单次 / 粗化）、**存储期限最短**（限时 + 留存）、**可撤回**（一键停）、**可删除**（自助清空/注销）。
- 避免"一揽子同意"：四项拆开、默认关、每次共享带起止时间。
- 配套 P0：自助清空位置历史/聊天/注销账号，注销后真删（含文件）。

---

## 4. 分期路线图

> 原则：每阶段能独立上线、回滚；P0 是"止血 + 口径"，不依赖新协议；P2/P3 是真正的盲管道。

### P0 止血与口径（先做，粗估 2–4 人日）

1. **口径**：`docs/SECURITY-MODEL.md` + 改文案 + `scripts/check-wording.mjs` 禁词检查 + 核对应用商店/宣传文案（仓库外）。
2. **部署台不回显密钥**：`configForUi()` 不出 `dataKey/jwtSecret/adminPassword/adminTotpSecret/initialUserPassword`，只给"已配置 + 指纹"；改密/轮换才写入。启动日志去掉 `keyFingerprint()`。
3. **`/uploads` 鉴权**：去掉公开静态挂载；新增 `media` 表 + `GET /api/media/:id`（登录 + 配对/本人校验）或短时签名 URL；`Cache-Control: private`；撤回/过期/注销删文件；上传加配额/限速。旧消息里的 `/uploads/...` 走同一鉴权入口兼容。
4. **授权默认全关**：`pairs.ts` redeem 不插 1，改插 0（或空行）；客户端首启引导重新确认；老配对弹窗重授。
5. **留存补漏 + TTL + 自助删除**：
   - `retention.ts` 补 `stay_events`、`device_display_locations`、`messages`（按 TTL，建议默认 30 天可配）；`/cleanup` 与留存对齐；
   - `chat_retention=0` 时同时清空服务端已有消息/附件（或弹窗询问后清）；
   - 新增 `DELETE /api/me/locations`、`DELETE /api/me/messages`、`POST /api/me/delete-account`（密码二次确认）+ App 设置入口；
   - `admin purge` 补 `memos`、`album_*`、`sms_codes`、`location_push_daily`、磁盘文件，补 TOTP step-up。
6. **`DATA_KEY` 轮换加固**：密文升级 `enc:v2:<kid>:...`（保留 v1 读取）；`scripts/rekey.mjs`（分批重加密 + 计数校验）；`decryptError` 结构化标记 + 后台指标；`DATA_KEY_OLD` 非法项启动告警；文档写死轮换规程 + 单实例约束。
7. **后台加固**：TOTP secret 用 `DATA_KEY` 加密入库 + 记录已用 step 防重放；审计链式哈希（`prev_hash` + HMAC，可校验）；`admin-init.json` 用完即删提示。
8. **反代隔离**：`arrivedPortOf()` 只信可信来源（socket 回环/私网白名单），否则用 `socket.localPort`；更推荐 admin 隔离完全不看 `X-Forwarded-Port`；文档要求反代覆盖该头；加回归测试（公网端口带伪造头访问 `/api/admin` 必须 404）。

### P1 密钥基础设施 + 场景化授权（粗估 4–7 人日，不依赖位置改造）

- 建 `share_grants` / `location_requests` 表与 API；`assertScope` 切换；旧 `/consents` 做兼容适配；旧配对升级后全关重授。
- 端上密钥基础设施（IK/PK 生成与存储、公钥上传、配对密钥协商、安全码校验）——原 P2 的前半段前移，P1/P2/P3 共用。
- 客户端（Android + Harmony）：配对引导（全关、逐项选择）、授权中心（当前共享 + 倒计时 + 一键停）。
- 定位服务改造：默认不启动定位；持续/限时窗口内启动前台服务、到期自动停；按需单次取点后立即停。大致区域端侧粗化。
- 验收：过期后服务端拒绝返回/拒收上传；按需请求被拒/超时不产生数据；关掉定位权限仍可用其它功能。
- 注：**定位加密传输是硬约束**——位置相关的授权 UI 与位置 E2EE（P3）同批对用户开放；P1 不单独上线「仍明文上传位置」的新模式。若希望更早止血，P0 可先把配对默认授权改为全关并限制旧位置采集（或暂缓位置功能上线）。

### P2 聊天 / 附件 / 备忘录 E2EE（粗估 10–15 人日，双端 + 服务端）

- 端上：IK/PK 生成与存储（Keystore/HUKS）、公钥上传、配对密钥协商、安全码校验与提醒、消息信封加解密、附件加密与解密、加密媒体上传/下载、备忘录端加密、发送队列离线兼容、旧消息只读兼容。
- 服务端：`messages` 接受信封、拒绝 `e2ee` 配对的明文写入、WS/同步原样转发、`/api/media` 鉴权存储、`/api/health` 能力位、`crypto_mode` 字段、旧路径保留；`encField` 对内容停用。
- 迁移：双端升级 → 公钥互换 → 切 `e2ee` → 旧历史冻结到期删除；通知改通用文案；ASR 端上化。
- 验收：`sqlite3 dump` / `strings` 搜不到测试正文；抓包只有密文；服务端日志无正文；篡改 AAD 解不开；安全码不一致有警告。

### P3 位置 E2EE + 计算下放（粗估 10–15 人日，已同意）

- 位置点/行程/停留/停留事件/展示位置全部加密上报；服务端停算坐标（`tripdetect/tripbackfill/trackdisplay`、`/locations/*`、`/reports/overview` 位置聚合、`stay-events` 自动报备消息）。接收端本地解密计算，发送端生成加密报备消息；服务端返回密文列表 + 元数据。
- 位置形态四种一起上线：持续采集 / 限时实时共享 / 按需单次 / 关闭，附粒度精确/大致区域。
- 旧明文位置：留存到期删除（已拍板，不做重加密迁移）+ 用户自助清空；`retention.ts` 已提前补漏。
- 验收：新写入位置全部为信封；服务端日志无坐标；请求与响应抓包均无明文坐标；按需模式在不采集时定位 API 零调用（耗电验证）。

### P4 可选增强

- PK epoch 轮换 / 简化版 ratchet（向前安全）；消息长度填充；`device_status/usage/calls` 也纳入 E2EE；请求审计对用户可见。

---

## 5. 拍板与剩余待定

**已拍板（2026-12-18）**：定位必须加密传输（端上加密，不明文）；位置四种形态全支持（持续采集 / 按需采集 / 实时共享 / 大致区域）；服务端坐标计算下放客户端；旧数据到期删；推送台纳入服务器一键部署；推荐服务端部署在服务器，本地一键包保留。

**仍可按默认推进（不阻塞）**：

1. 老配对授权：默认强制全关 + 弹窗重授（合规优先）。
2. 聊天 TTL 默认值：30 天可配。
3. 多设备：账号级 IK + 旧设备批准时下发密钥。
4. 兼容窗口：倾向要求 Android + HarmonyOS 同时升级后切 `e2ee`。
5. `DATA_KEY` 环境变量名保留，只改文档语义（不阻部署）。

---

## 6. 验收 / 测试清单（P0–P3 共用）

- [ ] 全仓禁词检查通过（仅白名单注释出现 E2EE 字样）
- [ ] 部署台接口不再返回任何密钥明文
- [ ] 未登录/无配对/超时 grant 访问 `/api/media/*`、`/api/locations/*` 均拒绝
- [ ] `retention` 任务后 `stay_events`、`messages`（TTL）、磁盘孤儿文件被清
- [ ] 自助清空/注销后：DB 相关表 + 磁盘文件无残留
- [ ] `TRUST_PROXY=1` 下伪造 `X-Forwarded-Port` 无法命中后台路径
- [ ] `rekey` 后移除 `DATA_KEY_OLD` 仍能解密；`[无法解密]` 能区分 key_missing / corrupt
- [ ] 后台关键操作需 TOTP step-up；审计哈希链校验通过；篡改一条能被发现
- [ ] E2EE 后：DB dump / 备份 / 服务端日志中无明文消息、无坐标、无附件原文
- [ ] 改消息 AAD 任一字段解密失败；换公钥安全码变化有警告
- [ ] 按需请求被拒/超时无数据；限时到期后上传被拒、端停止定位
- [ ] 旧客户端（legacy）在 `e2ee` 配对下被拒绝写明文（防降级）
- [ ] 推送台：`install.sh --push` 后 `curl http://127.0.0.1:18900/health` 返回 `ok:true`，且端口仅绑定 127.0.0.1；`push/` 在部署包内、源码归档内
- [ ] 部署包解压后 `install.sh` 在无推送台场景不受影响；`--push` 在 Docker / 直接运行两种模式均可启动

---

## 7. 推送台与部署形态（2026-12-18 更新）

### 7.1 推送台在仓库里的现状

`push/` **已经开源并在 main 中**：11 个文件（`server.mjs`、`apkverify.mjs`、`apkverify.test.mjs`、`public/*`、`package.json`、`package-lock.json`、`.env.example`、`README.md`），同 AGPL-3.0-only 许可。运行要求 Node ≥ 22.5（内置 `node:sqlite`）、`adbkit-apkreader`；只监听 `127.0.0.1:18900`，认证依赖 nginx 做 mTLS 客户端证书校验并注入 `X-Client-*` 头 + `allowed.json` 指纹白名单。

**此前缺口**：部署包（`FinalTask-Deploy-*.tar.gz`）与 `install.sh` / compose 未包含它，服务器一键部署不会启动推送台。这次补上：

- 部署包打包时携带 `push/`（代码与 `public/`，排除 `node_modules/.env/data/logs/pki`）。
- `install.sh --push`：在服务器上安装并启动推送台（Docker 模式走 compose `--profile push`，直接运行模式走 Node + systemd/nohup），生成 `push-data/` 目录、`push/.env`、空的 `push/allowed.json`，并打印 nginx 反代 + mTLS 配置提示。
- `docker-compose.yml` 增加 `todaylink-push` 服务（`profiles: ["push"]`），端口只发布 `127.0.0.1:18900`；有 `push-image.tar.gz` 时离线加载（打包时本机 Docker 可用则一并导出）。
- `manage.sh status` 显示推送台状态；部署文档 `deploy/linux/DEPLOY.md` 与 `deploy/README.md` 补充说明。

### 7.2 部署形态建议

- **推荐：服务端部署在 Linux 服务器**（`FinalTask-Deploy-*.tar.gz` → `sudo bash install.sh`，Docker 优先、Node 兜底，systemd 常驻）。可持续在线、可让外网设备连入、可配合 HTTPS/反代与防火墙。
- **不推荐：长期把服务端跑在个人电脑上**（关机/休眠/换网即断；内网穿透不是长期方案；本机防火墙与暴露面难管理）。
- **保留：本地运行一键部署包**（`FinalTask-Setup.exe` / `tools/Setup-FinalTask.ps1`、`Deploy-FinalTask.cmd` 部署台本地模式），用于试用、开发调试、局域网体验——但不作为正式部署推荐路径。README 与部署台文案会标明这一建议。
