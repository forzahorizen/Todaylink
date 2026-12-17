/* ============================================================
   TodayLink 管理后台 · 演示数据与图标
   数据形状对齐服务端真实表：users / pairs / device_sessions /
   device_requests / location_points / messages / app_config
   ============================================================ */

const ICON = {
  grid: '<rect x="3" y="3" width="7.5" height="7.5" rx="1.8"/><rect x="13.5" y="3" width="7.5" height="7.5" rx="1.8"/><rect x="3" y="13.5" width="7.5" height="7.5" rx="1.8"/><rect x="13.5" y="13.5" width="7.5" height="7.5" rx="1.8"/>',
  users: '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
  phone: '<rect x="5" y="2" width="14" height="20" rx="3.2"/><path d="M12 18h.01"/>',
  link: '<path d="M10.5 13.5a5 5 0 0 0 7.1 0l3-3a5 5 0 0 0-7.1-7.1l-1.7 1.7"/><path d="M13.5 10.5a5 5 0 0 0-7.1 0l-3 3a5 5 0 0 0 7.1 7.1l1.7-1.7"/>',
  shield: '<path d="M12 22s8-4 8-10V5.5L12 2.5 4 5.5V12c0 6 8 10 8 10z"/><path d="m9 12 2 2 4-4"/>',
  sliders: '<path d="M4 21v-7"/><path d="M4 10V3"/><path d="M12 21v-9"/><path d="M12 8V3"/><path d="M20 21v-5"/><path d="M20 12V3"/><path d="M1.5 14h5"/><path d="M9.5 8h5"/><path d="M17.5 16h5"/>',
  tag: '<path d="M20.6 13.4 12 22l-9-9V3h10l7.6 7.6a2 2 0 0 1 0 2.8z"/><circle cx="7.6" cy="7.6" r="1.2"/>',
  archive: '<rect x="3" y="4" width="18" height="4" rx="1"/><path d="M5 8v12a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1V8"/><path d="M10 12h4"/>',
  bell: '<path d="M18 8a6 6 0 1 0-12 0c0 7-3 9-3 9h18s-3-2-3-9"/><path d="M13.7 21a2 2 0 0 1-3.4 0"/>',
  info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v5"/><path d="M12 8h.01"/>',
  logout: '<path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><path d="m16 17 5-5-5-5"/><path d="M21 12H9"/>',
  search: '<circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5"/>',
  refresh: '<path d="M21 12a9 9 0 1 1-3-6.7"/><path d="M21 3v6h-6"/>',
  check: '<path d="m20 6-11 11-5-5"/>',
  checkCircle: '<circle cx="12" cy="12" r="9"/><path d="m8.5 12 2.5 2.5 4.5-5"/>',
  alert: '<path d="M10.3 3.9 1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z"/><path d="M12 9v4"/><path d="M12 17h.01"/>',
  x: '<path d="M18 6 6 18"/><path d="m6 6 12 12"/>',
  chevron: '<path d="m9 18 6-6-6-6"/>',
  activity: '<path d="M22 12h-4l-3 9L9 3l-3 9H2"/>',
  database: '<ellipse cx="12" cy="5" rx="8" ry="3"/><path d="M4 5v14c0 1.7 3.6 3 8 3s8-1.3 8-3V5"/><path d="M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
  server: '<rect x="3" y="3" width="18" height="7" rx="2"/><rect x="3" y="14" width="18" height="7" rx="2"/><path d="M7 6.5h.01"/><path d="M7 17.5h.01"/>',
  key: '<circle cx="7.5" cy="15.5" r="4.5"/><path d="m10.6 12.4 9.4-9.4"/><path d="m16 7 2 2"/><path d="m13 10 2 2"/>',
  clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
  download: '<path d="M12 3v12"/><path d="m7 10 5 5 5-5"/><path d="M5 21h14"/>',
  filter: '<path d="M3 5h18"/><path d="M7 12h10"/><path d="M10 19h4"/>',
  eye: '<path d="M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z"/><circle cx="12" cy="12" r="3"/>',
  ban: '<circle cx="12" cy="12" r="9"/><path d="m5.6 5.6 12.8 12.8"/>',
  trash: '<path d="M3 6h18"/><path d="M8 6V4h8v2"/><path d="M19 6l-1 14H6L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/>',
  spark: '<path d="M12 3v4"/><path d="M12 17v4"/><path d="M3 12h4"/><path d="M17 12h4"/><path d="m5.6 5.6 2.8 2.8"/><path d="m15.6 15.6 2.8 2.8"/><path d="m18.4 5.6-2.8 2.8"/><path d="m8.4 15.6-2.8 2.8"/>',
  wifi: '<path d="M5 12.5a10 10 0 0 1 14 0"/><path d="M8.5 16a5.5 5.5 0 0 1 7 0"/><path d="M12 19.5h.01"/>',
  device: '<rect x="4" y="2.5" width="16" height="19" rx="3"/><path d="M9.5 18.5h5"/>',
  lock: '<rect x="4.5" y="10" width="15" height="11" rx="2.5"/><path d="M8 10V7a4 4 0 0 1 8 0v3"/>',
  list: '<path d="M8 6h13"/><path d="M8 12h13"/><path d="M8 18h13"/><path d="M3 6h.01"/><path d="M3 12h.01"/><path d="M3 18h.01"/>',
  arrowUp: '<path d="M12 19V5"/><path d="m5 12 7-7 7 7"/>',
  arrowDown: '<path d="M12 5v14"/><path d="m5 12 7 7 7-7"/>',
};

/** 面板唯一账号 */
const ADMIN = {
  id: 'admin',
  account: 'admin',
  name: '超级管理员',
  roleLabel: '超级管理员 · 唯一账号',
  lastLogin: '2026-11-11 16:12',
  lastIp: '192.0.2.42',
  twofa: true,
};

const DATA = {
  server: {
    version: '1.0.18', proto: 1, uptime: '6 小时 12 分', minClient: '1.0.6',
    distribution: false, forceUpgrade: false, health: 99.98,
    dbMB: 61.2, ws: { clients: 6, users: 4 }, fivexx: 0.04, certDays: 11,
  },

  stats: {
    onlineDevices: 5, totalDevices: 9,
    activePairs: 2, totalPairs: 3,
    pointsToday: 12480, pointsDelta: 8.4,
    messagesToday: 386, messagesDelta: -3.2,
    deletionQueue: 1,
  },

  /** 24 小时上报趋势（位置点 / 消息） */
  series: {
    labels: ['00','02','04','06','08','10','12','14','16','18','20','22'],
    points: [180, 120, 90, 160, 640, 980, 1120, 860, 1240, 980, 620, 410],
    messages: [8, 4, 2, 6, 34, 52, 66, 38, 74, 55, 26, 18],
  },

  users: [
    {
      id: 'u1', account: 'demo-a@example.com', name: 'Demo User A', created: '2026-09-12 21:38',
      status: 'normal', lastActive: '2 分钟前', pair: 'p1', devices: ['d1', 'd2'],
      consents: { location: '2026-09-14', device: '2026-09-14', usage: '2026-09-20', calls: '' },
      points: 4210, messages: 186, storageMB: 38.4, note: '',
    },
    {
      id: 'u2', account: 'demo-b@example.com', name: 'Demo User B', created: '2026-09-14 09:12',
      status: 'normal', lastActive: '刚刚', pair: 'p1', devices: ['d3'],
      consents: { location: '2026-09-14', device: '2026-09-14', usage: '2026-09-14', calls: '' },
      points: 1980, messages: 152, storageMB: 21.7, note: '',
    },
    {
      id: 'u3', account: 'demo-c@example.com', name: 'Demo User C', created: '2026-10-02 18:20',
      status: 'normal', lastActive: '3 小时前', pair: 'p2', devices: ['d4'],
      consents: { location: '2026-10-03', device: '2026-10-03', usage: '', calls: '' },
      points: 640, messages: 22, storageMB: 5.2, note: '',
    },
    {
      id: 'u4', account: 'demo-d@example.com', name: 'Demo User D', created: '2026-10-06 08:41',
      status: 'deleting', lastActive: '5 天前', pair: 'p2', devices: ['d5'],
      consents: { location: '2026-10-06', device: '', usage: '', calls: '' },
      points: 310, messages: 14, storageMB: 2.8, note: '用户申请注销 · 待执行',
    },
    {
      id: 'u5', account: 'demo-e@example.com', name: 'Demo User E', created: '2026-10-18 22:07',
      status: 'banned', lastActive: '12 天前', pair: '', devices: ['d6'],
      consents: { location: '', device: '', usage: '', calls: '' },
      points: 88, messages: 0, storageMB: 0.6, note: '异常配对码尝试 32 次',
    },
    {
      id: 'u6', account: 'demo-f@example.com', name: 'Demo User F', created: '2026-10-26 14:55',
      status: 'normal', lastActive: '21 分钟前', pair: 'p3', devices: ['d7', 'd8'],
      consents: { location: '2026-10-26', device: '2026-10-26', usage: '2026-11-01', calls: '' },
      points: 760, messages: 48, storageMB: 7.9, note: '',
    },
  ],

  devices: [
    {
      id: 'd1', did: 'u9a6213194783b3eababfb089d8d9bb', name: 'Demo Phone A', uid: 'u1',
      role: 'owner', status: 'online', lastSeen: '16:14', ver: '1.0.18', proto: 1,
      migratedFrom: '114d5483a5a44129', created: '2026-09-12', share: false,
    },
    {
      id: 'd2', did: '6a4e66b749f74159', name: 'HUAWEI NOP-AN00', uid: 'u1',
      role: 'companion', status: 'online', lastSeen: '16:12', ver: '1.0.17', proto: 1,
      migratedFrom: '', created: '2026-09-20', share: true,
    },
    {
      id: 'd3', did: 'hm_1794275710858_663006819', name: 'Demo Phone B', uid: 'u2',
      role: 'owner', status: 'online', lastSeen: '16:13', ver: '1.0.18', proto: 1,
      migratedFrom: '', created: '2026-09-14', share: false,
    },
    {
      id: 'd4', did: '7c1d9a02b6f34e58', name: 'Xiaomi 14', uid: 'u3',
      role: 'owner', status: 'offline', lastSeen: '13:02', ver: '1.0.16', proto: 1,
      migratedFrom: '', created: '2026-10-02', share: false,
    },
    {
      id: 'd5', did: 'a3f0c81e5b7d2a44', name: 'Demo Phone C', uid: 'u4',
      role: 'owner', status: 'offline', lastSeen: '5 天前', ver: '1.0.18', proto: 1,
      migratedFrom: '', created: '2026-10-06', share: false,
    },
    {
      id: 'd6', did: 'e91b7740cc2f8d13', name: 'OPPO Find X7', uid: 'u5',
      role: 'owner', status: 'revoked', lastSeen: '12 天前', ver: '1.0.15', proto: 1,
      migratedFrom: '', created: '2026-10-18', share: false,
    },
    {
      id: 'd7', did: 'u4b8e2f1c9a03d76', name: 'vivo X100', uid: 'u6',
      role: 'owner', status: 'online', lastSeen: '16:10', ver: '1.0.18', proto: 1,
      migratedFrom: 'd7f21b9c0a4e6f38', created: '2026-10-26', share: false,
    },
    {
      id: 'd8', did: '5b2c9e7a1f804d63', name: 'Redmi K70', uid: 'u6',
      role: 'companion', status: 'online', lastSeen: '16:05', ver: '1.0.18', proto: 1,
      migratedFrom: '', created: '2026-11-01', share: true,
    },
    {
      id: 'd9', did: 'audit-probe', name: 'audit', uid: 'u1',
      role: 'companion', status: 'revoked', lastSeen: '11:20', ver: '—', proto: 0,
      migratedFrom: '', created: '2026-11-11', share: false,
    },
  ],

  pairs: [
    {
      id: 'p1', a: 'u1', b: 'u2', status: 'active', created: '2026-09-14 10:02',
      code: 'TL-8F2K', consents: ['位置', '设备', '使用'], lastMsg: '16:11',
    },
    {
      id: 'p2', a: 'u3', b: 'u4', status: 'paused', created: '2026-10-03 19:40',
      code: 'TL-2M7Q', consents: ['位置'], lastMsg: '5 天前',
    },
    {
      id: 'p3', a: 'u6', b: '', status: 'waiting', created: '2026-11-11 15:48',
      code: 'TL-9X4D', consents: [], lastMsg: '—',
    },
  ],

  audits: [
    { ts: '2026-11-11 16:12:18', actor: 'admin', action: '查看账号', target: 'u1 · demo-a@example.com', reason: '客服工单 #2481', ip: '192.0.2.42', ok: true },
    { ts: '2026-11-11 16:05:41', actor: 'admin', action: '撤销会话', target: 'd9 · audit-probe', reason: '异常探测会话，非用户设备', ip: '192.0.2.42', ok: true },
    { ts: '2026-11-11 15:58:03', actor: 'admin', action: '修改配置', target: 'stay.minStayMs → 300000', reason: '按 1.0.17 基线校准', ip: '192.0.2.42', ok: true },
    { ts: '2026-11-11 15:31:22', actor: 'admin', action: '查看设备', target: 'd1 · Demo Phone A', reason: '核对设备标识迁移', ip: '192.0.2.42', ok: true },
    { ts: '2026-11-11 11:20:09', actor: 'admin', action: '禁用账号', target: 'u5 · demo-e@example.com', reason: '异常配对码尝试 32 次', ip: '192.0.2.42', ok: true },
    { ts: '2026-11-10 22:14:36', actor: 'admin', action: '导出聚合报表', target: '2026-11-10 · 设备在线率', reason: '周报', ip: '192.0.2.42', ok: true },
    { ts: '2026-11-10 20:02:51', actor: 'admin', action: '登录', target: 'admin', reason: '—', ip: '192.0.2.42', ok: true },
  ],

  config: [
    { group: '在线判定', key: 'presence.offlineAfterMs', label: '判定离线阈值', value: 12, unit: '分钟', desc: '主设备超过这个时间没有心跳 / 定位点 → 判为已断开' },
    { group: '在线判定', key: 'presence.staleAfterMs', label: '软提示阈值', value: 5, unit: '分钟', desc: '超过这个时间先显示「网络不稳」，还没到断开' },
    { group: '在线判定', key: 'session.ownerStaleDays', label: '主设备失联接管', value: 7, unit: '天', desc: '主设备超过这个时间无活动，新设备输对密码可直接成为主设备' },
    { group: '设备绑定', key: 'device.requestTtlMs', label: '绑定申请有效期', value: 10, unit: '分钟', desc: '超过后申请自动作废，需要重新登录' },
    { group: '停留与报备', key: 'stay.maxAccuracyM', label: '最大定位精度', value: 120, unit: '米', desc: '精度差于这个值的点不参与停留判定' },
    { group: '停留与报备', key: 'stay.stayRadiusM', label: '停留半径', value: 120, unit: '米', desc: '停留判定的聚类半径' },
    { group: '停留与报备', key: 'stay.leaveRadiusM', label: '离开半径', value: 200, unit: '米', desc: '超过这个距离判为离开（带滞回，避免边界抖动）' },
    { group: '停留与报备', key: 'stay.minStayMs', label: '最短停留', value: 5, unit: '分钟', desc: '短于这个时长的停留不生成报备' },
    { group: '停留与报备', key: 'stay.autoReportStayMs', label: '自动报备时长', value: 30, unit: '分钟', desc: '停留超过这个时长才自动发一条到达报备' },
    { group: '数据留存', key: 'retention.days', label: '定位留存天数', value: 15, unit: '天', desc: '上限 30 天；到期由清理任务删除' },
    { group: '数据留存', key: 'retention.userCapMB', label: '单账号存储上限', value: 500, unit: 'MB', desc: '超过后停止写入并提示用户清理' },
    { group: '数据留存', key: 'chat.retentionDefault', label: '聊天默认留存', value: 1, unit: '开关', desc: '1 = 默认留存；用户可在 App 里单独关闭' },
  ],

  versions: [
    { ver: '1.0.18', code: 16, devices: 5, pct: 56, latest: true },
    { ver: '1.0.17', code: 15, devices: 2, pct: 22, latest: false },
    { ver: '1.0.16', code: 14, devices: 1, pct: 11, latest: false },
    { ver: '1.0.15', code: 13, devices: 1, pct: 11, latest: false },
  ],

  tables: [
    { name: 'location_points', rows: 7611, mb: 42.6, note: '位置点 · 主设备写入' },
    { name: 'messages', rows: 1428, mb: 8.4, note: '聊天正文（后台不可读）' },
    { name: 'device_status', rows: 964, mb: 5.1, note: '手机状态快照' },
    { name: 'usage_device_daily', rows: 412, mb: 3.2, note: '应用使用日聚合' },
    { name: 'audit_log', rows: 186, mb: 0.3, note: '本后台审计（只追加）' },
  ],

  deletions: [
    { id: 'dq1', uid: 'u4', requested: '2026-11-11 13:40', scope: '位置 / 消息 / 手机状态 / 账号', status: 'pending', reason: '用户主动申请' },
    { id: 'dq2', uid: 'u3', requested: '2026-11-09 09:12', scope: '位置点', status: 'done', reason: '用户主动申请' },
  ],

  alerts: [
    { id: 'a1', name: '服务 5xx 比例', cond: '5 分钟 > 1%', channel: '邮件', on: true, fired: false, last: '从未' },
    { id: 'a2', name: '数据库体积', cond: '> 200 MB', channel: 'Webhook', on: true, fired: false, last: '从未' },
    { id: 'a3', name: '证书到期', cond: '< 14 天', channel: '邮件', on: true, fired: true, last: '今天 09:00' },
    { id: 'a4', name: '备份失败', cond: '任一失败', channel: '邮件', on: true, fired: false, last: '从未' },
    { id: 'a5', name: '主设备在线率', cond: '< 50% 持续 30 分钟', channel: 'Webhook', on: false, fired: false, last: '—' },
  ],

  sms: {
    enabled: false, templateCode: '', apiBase: 'https://push.spug.cc',
    timeoutMs: 8000, validMinutes: '10', loginAvailable: false,
  },
};
