/* ============================================================
   TodayLink 管理后台 · 交互与渲染
   单文件渲染：hash 路由 + 事件委托 + 服务端真数据
   登录态、CSRF、审计全部由 /api/admin/* 负责，前端不保存凭据。
   ============================================================ */
(function () {
  'use strict';

  const $ = (sel, el) => (el || document).querySelector(sel);
  const $$ = (sel, el) => Array.from((el || document).querySelectorAll(sel));
  const esc = (s) => String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

  const icon = (name, size) => {
    const p = ICON[name] || ICON.info;
    const s = size || 16;
    return `<svg class="i" viewBox="0 0 24 24" width="${s}" height="${s}" aria-hidden="true">${p}</svg>`;
  };

  const num = (n) => Number(n).toLocaleString('zh-CN');
  /** 服务端没接监控埋点时返回 null：统一显示「—」，不把 null / NaN 摆到页面上 */
  const metric = (v, unit) => {
    const n = Number(v);
    return v == null || v === '' || !isFinite(n) ? '—' : `${esc(n)}${unit || ''}`;
  };
  const uidOf = (id) => DATA.users.find((u) => u.id === id);
  const devOf = (id) => DATA.devices.find((d) => d.id === id);
  const pairOf = (id) => DATA.pairs.find((p) => p.id === id);

  // 统一按北京时间（UTC+8）展示，不受浏览器所在时区影响
  const BJ_TZ = 'Asia/Shanghai';
  const bjDateTime = new Intl.DateTimeFormat('sv-SE', {
    timeZone: BJ_TZ, year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false,
  });
  function nowStr() {
    return bjDateTime.format(new Date());
  }
  function clock() {
    return bjDateTime.format(new Date()).slice(11, 16);
  }
  function fmtBj(ts) {
    return ts ? bjDateTime.format(new Date(ts)).slice(0, 16) : '—';
  }

  /* ---------------- 状态 ---------------- */
  const state = {
    page: 'dashboard',
    q: '',
    userFilter: 'all',
    deviceFilter: 'all',
    auditFilter: 'all',
    pUsers: 1,
    pDevices: 1,
    pAudits: 1,
    runtimeFilter: 'all',
    toastTimer: null,
  };

  const NAV = [
    { group: '运行', items: [
      { id: 'dashboard', label: '总览', icon: 'grid' },
      { id: 'runtime', label: '后台稳定性', icon: 'activity' },
      { id: 'users', label: '账号', icon: 'users' },
      { id: 'devices', label: '设备与会话', icon: 'phone' },
      { id: 'pairs', label: '配对与授权', icon: 'link' },
    ] },
    { group: '治理', items: [
      { id: 'audits', label: '审计日志', icon: 'shield' },
      { id: 'config', label: '配置中心', icon: 'sliders' },
      { id: 'retention', label: '留存与注销', icon: 'archive' },
    ] },
    { group: '发布', items: [
      { id: 'versions', label: '版本与协议', icon: 'tag' },
      { id: 'alerts', label: '告警', icon: 'bell', badge: 1 },
      { id: 'about', label: '管理员', icon: 'info' },
    ] },
  ];

  const TITLES = {
    dashboard: ['总览', '服务状态、上报量与待处理事项'],
    runtime: ['后台稳定性', '设备按小时上报的断开、上传失败与未响应聚合，不包含位置或聊天内容'],
    users: ['账号', '查询、禁用、强制下线与注销'],
    devices: ['设备与会话', '主设备 / 共享设备、会话撤销、标识迁移'],
    pairs: ['配对与授权', '配对关系与四项授权范围（后台不代审批）'],
    audits: ['审计日志', '所有敏感操作与数据查看，只追加不可改删'],
    config: ['配置中心', '阈值、停留规则与留存策略'],
    retention: ['留存与注销', '存储占用、清理任务与删除请求'],
    versions: ['版本与协议', '客户端分布、最低支持版本与分发开关'],
    alerts: ['告警', '阈值规则与通知通道'],
    about: ['管理员', '唯一超级管理员账号与安全设置'],
  };

  /* ---------------- 服务端数据 ---------------- */
  const api = window.AdminApi;
  let adminInfo = null;
  /** 后台稳定性当前查看的日期数据；null = 显示 bootstrap 里的今天 */
  let runtimeView = null;

  /** 用服务端真数据覆盖 DATA（data.js 只保留结构与图标，登录成功后不再出现演示值） */
  async function loadData() {
    const r = await api.bootstrap();
    if (!r || !r.data) return;
    Object.keys(r.data).forEach((k) => { DATA[k] = r.data[k]; });
    runtimeView = null;
  }

  /** 统一写操作：理由 + CSRF 由 auth.js 带上，成功后重新拉数据，审计由服务端落库 */
  async function runWrite(path, body, msg) {
    try {
      const r = await api.post(path, body || {});
      await loadData();
      closeDrawer();
      closeModal();
      render();
      toast(msg || '操作已完成');
      return r;
    } catch (e) {
      toast(e.message || '操作失败', true);
      return null;
    }
  }

  function updateAdminInfo(info) {
    if (!info) return;
    ADMIN.name = info.username || 'admin';
    ADMIN.account = info.username || 'admin';
    ADMIN.lastLogin = info.lastLoginAt ? fmtBj(info.lastLoginAt) : '—';
    ADMIN.lastIp = info.lastIp || '当前会话';
  }

  /* ---------------- 登录 ---------------- */

  function showLogin() {
    $('#login').hidden = false;
    $('#app').hidden = true;
    // 上一次会话过期留下的提示不能带进下一次登录
    const err = $('#login-err');
    if (err) err.textContent = '';
    const el = $('#login-logo');
    if (el) el.innerHTML = icon('link');
    setTimeout(() => $('#login-password').focus(), 60);
  }

  function showApp() {
    $('#login').hidden = true;
    $('#app').hidden = false;
    render();
  }

  function initLogin() {
    $('#login-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      const pwd = $('#login-password').value.trim();
      const code = $('#login-code').value.trim();
      const err = $('#login-err');
      const btn = $('#login-form button[type="submit"]');
      if (!pwd || !/^\d{6}$/.test(code)) {
        err.textContent = '请输入密码与验证器上的 6 位动态码';
        return;
      }
      err.textContent = '';
      btn.disabled = true;
      btn.textContent = '验证中…';
      try {
        const r = await api.login(pwd, code);
        adminInfo = r.admin || null;
        updateAdminInfo(adminInfo);
        $('#login-password').value = '';
        $('#login-code').value = '';
        await loadData();
        showApp();
        syncRoute();
      } catch (ex) {
        err.textContent = ex.retryAfter
          ? `${ex.message}（${ex.retryAfter} 秒后可重试）`
          : (ex.message || '登录失败');
      } finally {
        btn.disabled = false;
        btn.textContent = '进入控制台';
      }
    });
  }

  /* ---------------- 通用组件 ---------------- */
  function pill(text, tone, dot) {
    return `<span class="pill ${tone || 'gray'}">${dot ? '<i class="dot"></i>' : ''}${esc(text)}</span>`;
  }

  const USER_STATUS = {
    normal: ['正常', 'green'],
    banned: ['已禁用', 'red'],
    deleting: ['待注销', 'amber'],
    deleted: ['已注销', 'gray'],
  };
  const DEV_STATUS = {
    online: ['在线', 'green'],
    offline: ['离线', 'gray'],
    revoked: ['已撤销', 'red'],
  };
  const PAIR_STATUS = {
    active: ['生效中', 'green'],
    paused: ['已暂停', 'amber'],
    waiting: ['等待对方', 'gray'],
  };

  function statCard(label, value, unit, foot, trend, ico) {
    const t = trend == null ? '' : `<span class="trend ${trend > 0 ? 'up' : trend < 0 ? 'down' : 'flat'}">${trend > 0 ? '+' : ''}${trend}%</span>`;
    return `<div class="card stat">
      <div class="sl">${icon(ico)}${esc(label)}</div>
      <div class="sv"><b>${value}</b>${unit ? `<u>${esc(unit)}</u>` : ''}</div>
      <div class="sf">${t}${esc(foot || '')}</div>
    </div>`;
  }

  /** 环比标签：正涨红、负跌绿（与国内行情习惯一致），0 灰 */
  function deltaTag(v) {
    if (v == null || !isFinite(Number(v))) return '<span class="faint">—</span>';
    const n = Number(v);
    const cls = n > 0 ? 'up' : n < 0 ? 'down' : 'flat';
    return `<span class="trend ${cls}">${n > 0 ? '+' : ''}${n}%</span>`;
  }

  function emptyBox(text, hint) {
    return `<div class="empty">${icon('search')}<b>${esc(text)}</b><span>${esc(hint || '')}</span></div>`;
  }

  /* ---------------- 图表 ---------------- */
  // hover 时要把鼠标位置反算回数据点，坐标函数与数据一起留在模块内
  let chartData = null;
  function lineChart(labels, points, messages) {
    const W = 640, H = 190, L = 42, R = 12, T = 14, B = 26;
    const pm = points.length ? Math.max.apply(null, points) : 0;
    const mm = messages.length ? Math.max.apply(null, messages) : 0;
    const max = Math.max(100, Math.ceil((pm * 1.12) / 100) * 100);
    const maxM = Math.max(1, mm * 1.2);
    const n = Math.max(1, points.length - 1);
    const x = (i) => L + (W - L - R) * (i / n);
    const y = (v) => T + (H - T - B) * (1 - v / max);
    const ym = (v) => T + (H - T - B) * (1 - v / maxM);
    chartData = { labels, points, messages, W, H, L, R, T, B, n, x, y, ym };

    const grid = [0, 0.25, 0.5, 0.75, 1].map((p) => {
      const yy = T + (H - T - B) * p;
      const val = Math.round(max * (1 - p));
      return `<line class="grid-l" x1="${L}" y1="${yy.toFixed(1)}" x2="${W - R}" y2="${yy.toFixed(1)}"/>
              <text class="axis" x="${L - 7}" y="${(yy + 3).toFixed(1)}" text-anchor="end">${val}</text>`;
    }).join('');

    const lastI = Math.max(0, points.length - 1);
    const lastV = points.length ? points[lastI] : 0;
    const line = points.map((v, i) => `${i === 0 ? 'M' : 'L'}${x(i).toFixed(1)},${y(v).toFixed(1)}`).join(' ');
    const area = `${line} L${x(lastI).toFixed(1)},${(H - B).toFixed(1)} L${L},${(H - B).toFixed(1)} Z`;
    const msgLine = messages.map((v, i) => `${i === 0 ? 'M' : 'L'}${x(i).toFixed(1)},${ym(v).toFixed(1)}`).join(' ');

    const xLabels = labels.map((lb, i) => `<text class="axis" x="${x(i).toFixed(1)}" y="${H - 8}" text-anchor="middle">${esc(lb)}</text>`).join('');

    return `<div class="chart-box"><svg class="chart" viewBox="0 0 ${W} ${H}" preserveAspectRatio="none" role="img" aria-label="24 小时上报趋势">
      <defs>
        <linearGradient id="areaBlue" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stop-color="#2563EB" stop-opacity=".26"/>
          <stop offset="100%" stop-color="#0EA5E9" stop-opacity="0"/>
        </linearGradient>
        <linearGradient id="lineBlue" x1="0" y1="0" x2="1" y2="0">
          <stop offset="0%" stop-color="#1D4ED8"/><stop offset="100%" stop-color="#0EA5E9"/>
        </linearGradient>
      </defs>
      ${grid}
      <path d="${area}" fill="url(#areaBlue)"/>
      <path d="${line}" fill="none" stroke="url(#lineBlue)" stroke-width="2.2" stroke-linejoin="round" stroke-linecap="round"/>
      <path d="${msgLine}" fill="none" stroke="#10B981" stroke-width="1.6" stroke-dasharray="4 4" opacity=".85"/>
      <circle cx="${x(lastI).toFixed(1)}" cy="${y(lastV).toFixed(1)}" r="3.4" fill="#0EA5E9" stroke="#fff" stroke-width="2"/>
      <g class="hover-layer" style="display:none">
        <line class="hover-line" x1="0" y1="${T}" x2="0" y2="${H - B}"/>
        <circle class="hover-dot" cx="0" cy="0" r="4" fill="#2563EB"/>
        <circle class="hover-dot" cx="0" cy="0" r="3.5" fill="#10B981"/>
      </g>
      ${xLabels}
    </svg><div class="chart-tip"></div></div>`;
  }

  function barRow(label, value, max, suffix) {
    const pct = max ? Math.max(2, Math.round((value / max) * 100)) : 0;
    return `<div class="bar-row"><span>${esc(label)}</span>
      <div class="track"><div class="fill" style="width:${pct}%"></div></div>
      <span class="val">${esc(value)}${esc(suffix || '')}</span></div>`;
  }

  /* ---------------- 侧栏 / 顶栏 ---------------- */
  function renderSidebar() {
    const runtimeAlerts = Number((DATA.runtimeHealth && DATA.runtimeHealth.summary && DATA.runtimeHealth.summary.currentRed) || 0);
    const nav = NAV.map((g) => `
      <div class="nav-group">${esc(g.group)}</div>
      <nav class="nav">
        ${g.items.map((it) => {
          const badge = it.id === 'runtime' ? runtimeAlerts : it.badge;
          return `
          <a class="nav-item ${state.page === it.id ? 'active' : ''}" href="#/${it.id}" data-act="nav" data-page="${it.id}">
            ${icon(it.icon)}<span>${esc(it.label)}</span>
            ${badge ? `<i class="badge">${badge}</i>` : ''}
          </a>`;
        }).join('')}
      </nav>`).join('');

    $('#sidebar').innerHTML = `
      <div class="brand">
        <span class="logo-mark">${icon('link')}</span>
        <div><b>TodayLink</b><span>管理后台</span></div>
      </div>
      <div class="side-scroll">
        ${nav}
      </div>
      <div class="side-foot">
        <div class="admin-card">
          <span class="avatar">管</span>
          <div class="ac-main"><b>${esc(ADMIN.name)}</b><span>唯一账号 · 2FA</span></div>
          <button class="icon-btn" data-act="logout" title="退出登录" aria-label="退出登录">${icon('logout')}</button>
        </div>
      </div>`;
  }

  function renderTopbar() {
    const t = TITLES[state.page] || TITLES.dashboard;
    $('#topbar').innerHTML = `
      <div class="tb-title"><h1>${esc(t[0])}</h1><p>${esc(t[1])}</p></div>
      <div class="tb-right">
        <label class="search">${icon('search')}
          <input id="global-search" placeholder="搜索账号 / 设备…" value="${esc(state.q)}" />
        </label>
        <span class="status-pill"><i class="dot green"></i>服务正常</span>
        <span class="tb-time" id="tb-time">${clock()}</span>
      </div>`;
  }

  /* ---------------- 页面：总览 ---------------- */
  function pageDashboard() {
    const s = DATA.stats;
    const onlinePct = s.totalDevices > 0
      ? ` · ${Math.round((s.onlineDevices / s.totalDevices) * 100)}%`
      : '';
    // 没配 TLS 证书时服务端给 null：不显示「证书将在 null 天后到期」这种假告警
    const cd = Number(DATA.server.certDays);
    const certWarn = DATA.server.certDays != null && isFinite(cd) && cd < 30
      ? `<div class="sec-note warn">${icon('alert')}<div><b>证书将在 ${cd} 天后到期</b> · 自动续签未确认，请在「告警」里核对通知通道。</div></div><div class="mt8"></div>`
      : '';

    return `
      <div class="grid g4">
        ${statCard('在线设备', `${s.onlineDevices}<u> / ${s.totalDevices}</u>`, '', `按主设备口径${onlinePct}`, null, 'phone')}
        ${statCard('活跃配对', s.activePairs, '对', `${s.totalPairs - s.activePairs} 对等待或暂停`, null, 'link')}
        ${statCard('今日位置点', num(s.pointsToday), '点', `较昨日 · ${num(s.uploadedAccounts)} 个账号上传`, s.pointsDeltaPct, 'activity')}
        ${statCard('今日消息', num(s.messagesToday), '条', `较昨日 · ${num(s.msgPairsToday)} 对配对`, s.messagesDeltaPct, 'users')}
      </div>

      <section class="card mt">
        <div class="card-head"><h2>定位推送质量</h2><span class="sub">今日 · 上传 → 送达</span></div>
        <div class="card-body">
          <div class="grid g4">
            <div class="kv"><span class="k">批次推送成功率</span><span class="v num">${s.batchesToday ? s.pushSuccessRate + '%' : '—'}</span>
              <span class="sub2" style="display:block;margin-top:2px">${num(s.pushedToday)} 推 / ${num(s.batchesToday)} 批 · 主指标</span></div>
            <div class="kv"><span class="k">有效上传批次</span><span class="v num">${num(s.batchesToday)} 批</span>
              <span class="sub2" style="display:block;margin-top:2px">有新点入库即计一批</span></div>
            <div class="kv"><span class="k">点位送达率</span><span class="v num">${s.pushRate == null ? '—' : s.pushRate + '%'}</span>
              <span class="sub2" style="display:block;margin-top:2px">${num(s.pushedToday)} 推 / ${num(s.pointsToday)} 点 · 参考</span></div>
            <div class="kv"><span class="k">账号覆盖</span><span class="v num">${num(s.pushedAccounts)} <u>/ ${num(s.pushScopeAccounts)}</u></span>
              <span class="sub2" style="display:block;margin-top:2px">送达 / 有上传且有位置授权${s.accountsNoScope ? ` · 另 ${num(s.accountsNoScope)} 个未授权` : ''}</span></div>
          </div>
          <div class="sec-note">${icon('info')}<div><b>两种比率别再混着看：</b>批次推送成功率 = 推送次数 / 有效上传批次，正常应接近 100%，明显偏低才是链路故障；点位送达率 = 推送次数 / 上传点数，一次批量上传只推最新一点，补传离线点必然把它压得很低，它反映「多少点换来一次对方可见的更新」，不等于定位精度，也不含对方是否真的收到（无客户端 ACK）。账号覆盖的分母只算有 active 配对且给了位置授权的账号——没配对/没授权本来就不可能推送，不参与考核。</div></div>
          ${s.pushTrackingPartial ? `<div class="sec-note warn">${icon('alert')}<div><b>推送埋点 ${esc(s.pushTrackingSinceText)} 才启用。</b> 在这之前上传的点没有推送记录，所以今天的成功率/覆盖率会偏低，明天起才完整——别把今天的数字当故障依据。</div></div>` : ''}
          ${(() => {
            const rows = DATA.users
              .filter((u) => (u.uploadedToday || 0) > 0 || (u.uploadedYesterday || 0) > 0 || (u.pushedToday || 0) > 0)
              .sort((a, b) => (b.uploadedToday || 0) - (a.uploadedToday || 0));
            if (!rows.length) return emptyBox('今日还没有定位上传', '客户端上报后会按账号出现在这里');
            return `<div class="table-wrap" style="margin-top:12px">
              <table>
                <thead><tr>
                  <th>账号</th><th class="right">今日上传</th><th class="right">昨日上传</th><th class="right">较昨日</th>
                  <th class="right">今日推送</th><th class="right">批次成功率</th><th class="right">点位送达率</th>
                </tr></thead>
                <tbody>
                  ${rows.map((u) => `<tr>
                    <td><div class="cell-main"><span class="cell-ava">${esc(u.name.slice(0, 1))}</span>
                      <div><b>${esc(u.name)}</b><span>${esc(u.account)}</span></div></div></td>
                    <td class="right num">${num(u.uploadedToday)}</td>
                    <td class="right num">${num(u.uploadedYesterday)}</td>
                    <td class="right">${deltaTag(u.uploadDeltaPct)}</td>
                    <td class="right num">${num(u.pushedToday)}</td>
                    <td class="right num">${u.batchesToday ? u.pushSuccessRate + '%' : (u.hasLocScope === false ? '未授权' : '—')}<span class="sub2">${num(u.pushedToday)} / ${num(u.batchesToday)} 批</span></td>
                    <td class="right num">${u.uploadedToday ? u.pushRate + '%' : '—'}</td>
                  </tr>`).join('')}
                </tbody>
              </table>
            </div>`;
          })()}
        </div>
      </section>

      <section class="card mt">
        <div class="card-head"><h2>数据上传健康</h2>
          <span class="sub">每个维度最后一次入库时间 · 心跳在而数据停 = 采集/上传异常</span>
        </div>
        <div class="card-body">
          ${(() => {
            const uh = DATA.uploadHealth || { rows: [], summary: {} };
            const rows = uh.rows || [];
            if (!rows.length) return emptyBox('还没有配对中的账号', '配对生效后这里会按人列出四个维度的最后更新时间');
            const V = {
              ok: ['正常', 'green'],
              degraded: ['变慢', 'amber'],
              silent: ['已断', 'red'],
              idle: ['设备离线', 'gray'],
              no_data: ['无数据', 'gray'],
              unsupported: ['系统不支持', 'gray'],
            };
            const ago = (ts) => {
              if (!ts) return '—';
              const sec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
              if (sec < 60) return sec + ' 秒前';
              if (sec < 3600) return Math.floor(sec / 60) + ' 分钟前';
              if (sec < 86400) return Math.floor(sec / 3600) + ' 小时前';
              return Math.floor(sec / 86400) + ' 天前';
            };
            const cell = (d) => {
              if (!d) return '<td class="right faint">—</td>';
              const [label, tone] = V[d.verdict] || ['—', 'gray'];
              const extra = d.reason === 'GAP' && d.maxGapMs
                ? `<span class="sub2" style="display:block;margin-top:2px">白天断 ${Math.round(d.maxGapMs / 60000)} 分钟</span>`
                : '';
              return `<td class="right"><b class="num">${esc(ago(d.lastTs))}</b><span class="sub2" style="display:block;margin-top:2px">${pill(label, tone)}</span>${extra}</td>`;
            };
            const bad = rows.filter((r) => r.worst === 'degraded' || r.worst === 'silent').length;
            return `<div class="sec-note ${bad ? 'warn' : ''}">${icon(bad ? 'alert' : 'info')}<div>
              ${bad
                ? `<b>${bad} 个账号存在维度停更。</b> 判定口径：心跳 15 分钟内还在、但该维度超过阈值没有新数据 → 变慢/已断；心跳也没有 → 设备离线，不算故障。`
                : '<b>四个维度都在正常入库。</b> 阈值：定位 30 分钟 / 设备状态 15 分钟 / 使用与通话 26 小时。'}
              </div></div>
            <div class="table-wrap" style="margin-top:12px">
              <table>
                <thead><tr>
                  <th>账号</th><th>综合</th><th class="right">定位</th><th class="right">设备状态</th>
                  <th class="right">屏幕使用</th><th class="right">通话统计</th><th class="right">心跳</th>
                </tr></thead>
                <tbody>
                  ${rows.map((r) => {
                    const [wl, wt] = V[r.worst] || ['—', 'gray'];
                    const dm = {};
                    (r.dims || []).forEach((d) => { dm[d.dim] = d; });
                    return `<tr>
                      <td><div class="cell-main"><span class="cell-ava">${esc((r.name || '?').slice(0, 1))}</span>
                        <div><b>${esc(r.name || r.userId.slice(0, 8))}</b><span>${esc(r.account || r.userId.slice(0, 12))}</span></div></div></td>
                      <td>${pill(wl, wt, true)}</td>
                      ${cell(dm.location)}${cell(dm.device)}${cell(dm.usage)}${cell(dm.calls)}
                      <td class="right"><b class="num">${esc(ago(r.heartbeatTs))}</b><span class="sub2" style="display:block;margin-top:2px">${r.online ? '在线' : '离线'}</span></td>
                    </tr>`;
                  }).join('')}
                </tbody>
              </table>
            </div>`;
          })()}
        </div>
      </section>

      <div class="grid g21 mt">
        <section class="card">
          <div class="card-head">
            <h2>24 小时上报趋势</h2><span class="sub">按小时聚合</span>
            <div class="right legend">
              <span><i style="background:#2563EB"></i>位置点</span>
              <span><i style="background:#10B981"></i>消息</span>
            </div>
          </div>
          <div class="card-body">${lineChart(DATA.series.labels, DATA.series.points, DATA.series.messages)}</div>
        </section>

        <section class="card">
          <div class="card-head"><h2>服务健康</h2><span class="sub">实时</span></div>
          <div class="card-body">
            <div class="kv"><span class="k">服务端版本</span><span class="v num">${esc(DATA.server.version)} <span class="pill green" style="margin-left:4px">proto ${DATA.server.proto}</span></span></div>
            <div class="kv"><span class="k">运行时长</span><span class="v num">${esc(DATA.server.uptime)}</span></div>
            <div class="kv"><span class="k">WebSocket</span><span class="v num">${DATA.server.ws.clients} 连接 · ${DATA.server.ws.users} 用户</span></div>
            <div class="kv"><span class="k">数据库</span><span class="v num">${DATA.server.dbMB} MB</span></div>
            <div class="kv"><span class="k">5xx 比例（5 分钟）</span><span class="v num">${metric(DATA.server.fivexx, '%')}</span></div>
            <div class="kv"><span class="k">证书剩余</span><span class="v num" style="color:#B45309">${metric(DATA.server.certDays, ' 天')}</span></div>
          </div>
        </section>
      </div>

      <div class="grid g2 mt">
        <section class="card">
          <div class="card-head"><h2>最近敏感操作</h2><span class="sub">只追加审计</span>
            <div class="right"><a class="link" href="#/audits" data-act="nav" data-page="audits">全部</a></div>
          </div>
          <div class="card-body">
            <div class="list">
              ${DATA.audits.slice(0, 5).map((a) => `
                <div class="li">
                  <span class="ico ${a.action === '撤销会话' || a.action === '禁用账号' ? 'amber' : ''}">${icon(a.action === '登录' ? 'key' : a.action.indexOf('查看') === 0 ? 'eye' : 'shield')}</span>
                  <div class="main2"><b>${esc(a.action)} · ${esc(a.target)}</b><span>${esc(a.ts)} · ${esc(a.reason)}</span></div>
                  ${pill(a.ok ? '成功' : '失败', a.ok ? 'green' : 'red')}
                </div>`).join('')}
            </div>
          </div>
        </section>

        <section class="card">
          <div class="card-head"><h2>需要处理</h2><span class="sub">待办与边界</span></div>
          <div class="card-body">
            ${certWarn}
            <div class="sec-note">${icon('archive')}<div><b>${s.deletionQueue} 条注销请求待执行</b> · 位置、消息、手机状态与账号将被删除，需二次确认。</div></div>
            <div class="mt8"></div>
            <div class="sec-note">${icon('info')}<div><b>后台不提供位置与聊天正文浏览</b> · 排障走用户主动生成的一次性诊断码。</div></div>
            <div class="d-actions">
              <a class="btn ghost xs" href="#/retention" data-act="nav" data-page="retention">去处理注销</a>
              <a class="btn ghost xs" href="#/alerts" data-act="nav" data-page="alerts">查看告警</a>
            </div>
          </div>
        </section>
      </div>

      <section class="card mt">
        <div class="card-head"><h2>客户端版本分布</h2><span class="sub">共 ${DATA.devices.length} 台设备</span>
          <div class="right"><a class="link" href="#/versions" data-act="nav" data-page="versions">版本与协议</a></div>
        </div>
        <div class="card-body">
          <div class="bars">
            ${DATA.versions.map((v) => barRow(v.ver + (v.latest ? '（最新）' : ''), v.devices, DATA.devices.length, ' 台')).join('')}
          </div>
        </div>
      </section>`;
  }

  /* ---------------- 页面：账号 ---------------- */
  function filteredUsers() {
    const q = state.q.trim().toLowerCase();
    return DATA.users.filter((u) => {
      if (state.userFilter === 'normal' && u.status !== 'normal') return false;
      if (state.userFilter === 'banned' && u.status !== 'banned') return false;
      if (state.userFilter === 'deleting' && u.status !== 'deleting') return false;
      if (!q) return true;
      return (u.name + ' ' + u.account + ' ' + u.id).toLowerCase().indexOf(q) >= 0;
    });
  }

  function pageUsers() {
    const list = filteredUsers();
    const size = 6;
    const pages = Math.max(1, Math.ceil(list.length / size));
    const page = Math.min(state.pUsers, pages);
    const rows = list.slice((page - 1) * size, page * size);

    return `
      <section class="card">
        <div class="toolbar">
          <div class="chipbar" style="padding:0">
            ${[['all', '全部'], ['normal', '正常'], ['deleting', '待注销'], ['banned', '已禁用']].map(([k, l]) =>
              `<button class="chip ${state.userFilter === k ? 'active' : ''}" data-act="user-filter" data-v="${k}">${l}</button>`).join('')}
          </div>
          <span class="grow"></span>
          <button class="btn primary xs" data-act="user-create">＋ 新增账号</button>
          <button class="btn ghost xs" data-act="refresh">${icon('refresh')}刷新</button>
        </div>
        <div class="table-wrap">
          <table>
            <thead><tr>
              <th>账号</th><th>状态</th><th>配对</th><th>设备</th><th class="right">定位点</th>
              <th class="right">存储</th><th>最近活跃</th><th class="right">操作</th>
            </tr></thead>
            <tbody>
              ${rows.map((u) => {
                const st = USER_STATUS[u.status] || USER_STATUS.normal;
                const p = u.pair ? pairOf(u.pair) : null;
                const partner = p ? (p.a === u.id ? uidOf(p.b) : uidOf(p.a)) : null;
                const waiting = p && !p.b;
                return `<tr>
                  <td><div class="cell-main"><span class="cell-ava">${esc(u.name.slice(0, 1))}</span>
                    <div><b>${esc(u.name)}</b><span>${esc(u.account)} · ${esc(u.id)}</span></div></div></td>
                  <td>${pill(st[0], st[1], true)}</td>
                  <td>${partner ? `${pill('已配对', 'blue')}<span class="sub2">与 ${esc(partner.name)}</span>`
                    : waiting ? `${pill('等待对方', 'gray')}<span class="sub2">配对码 ${esc(p.code)}</span>`
                    : '<span class="faint">未配对</span>'}</td>
                  <td class="num">${u.devices.length} 台</td>
                  <td class="right num">${num(u.points)}<span class="sub2">今日 ${num(u.uploadedToday)} · 昨日 ${num(u.uploadedYesterday)} · 推 ${num(u.pushedToday)}</span></td>
                  <td class="right num">${u.storageMB} MB</td>
                  <td class="nowrap">${esc(u.lastActive)}<span class="sub2">注册 ${esc(u.created.slice(0, 10))}</span></td>
                  <td><div class="row-actions">
                    <button data-act="user-open" data-id="${u.id}">详情</button>
                    ${u.status === 'banned'
                      ? `<button data-act="user-unban" data-id="${u.id}">解禁</button>`
                      : `<button class="danger" data-act="user-ban" data-id="${u.id}">禁用</button>`}
                  </div></td>
                </tr>`;
              }).join('')}
            </tbody>
          </table>
          ${rows.length ? '' : emptyBox('没有匹配的账号', '换个关键词或清除筛选')}
        </div>
        <div class="pager"><span>共 ${list.length} 个账号 · 每页 ${size}</span><span class="grow"></span>
          <button data-act="user-page" data-v="${page - 1}" ${page <= 1 ? 'disabled' : ''}>‹</button>
          <span class="num">${page} / ${pages}</span>
          <button data-act="user-page" data-v="${page + 1}" ${page >= pages ? 'disabled' : ''}>›</button>
        </div>
      </section>`;
  }

  /* ---------------- 页面：设备 ---------------- */
  function filteredDevices() {
    const q = state.q.trim().toLowerCase();
    return DATA.devices.filter((d) => {
      if (state.deviceFilter === 'owner' && d.role !== 'owner') return false;
      if (state.deviceFilter === 'companion' && d.role !== 'companion') return false;
      if (state.deviceFilter === 'revoked' && d.status !== 'revoked') return false;
      if (!q) return true;
      return (d.name + ' ' + d.did + ' ' + d.id).toLowerCase().indexOf(q) >= 0;
    });
  }

  function pageDevices() {
    const list = filteredDevices();
    const size = 8;
    const pages = Math.max(1, Math.ceil(list.length / size));
    const page = Math.min(state.pDevices, pages);
    const rows = list.slice((page - 1) * size, page * size);

    return `
      <div class="sec-note">${icon('info')}<div><b>设备标识 = 客户端当前正在用的 ID</b> · <span class="mono">u…</span> 开头（31 位）是 1.0.18 起的硬件稳定 ID；其余是升级前的旧随机 ID，客户端用新版重新登录并完成会话迁移后会自动换成稳定 ID。角色与权限不变，点标识可复制完整值。<br><b>列表按活跃度排序：</b>在线设备在最上面，其次是在用但当前离线、已撤销沉底；「最后活跃」带日期，跨天可直接分辨。</div></div>
      <section class="card mt">
        <div class="toolbar">
          <div class="chipbar" style="padding:0">
            ${[['all', '全部'], ['owner', '主设备'], ['companion', '共享设备'], ['revoked', '已撤销']].map(([k, l]) =>
              `<button class="chip ${state.deviceFilter === k ? 'active' : ''}" data-act="device-filter" data-v="${k}">${l}</button>`).join('')}
          </div>
          <span class="grow"></span>
          <button class="btn ghost xs" data-act="refresh">${icon('refresh')}刷新</button>
        </div>
        <div class="table-wrap">
          <table>
            <thead><tr>
              <th>设备</th><th>归属账号</th><th>角色</th><th>状态</th><th>最后活跃</th>
              <th>客户端</th><th>设备标识</th><th class="right">操作</th>
            </tr></thead>
            <tbody>
              ${rows.map((d) => {
                const u = uidOf(d.uid);
                const st = DEV_STATUS[d.status] || DEV_STATUS.offline;
                return `<tr>
                  <td><div class="cell-main"><span class="cell-ava">${icon(d.role === 'owner' ? 'phone' : 'device')}</span>
                    <div><b>${esc(d.name)}</b><span>${esc(String(d.did).slice(0, 18))}${String(d.did).length > 18 ? '…' : ''} · ${esc(d.created)} 登记</span></div></div></td>
                  <td>${u ? `${esc(u.name)}<span class="sub2">${esc(u.account)}</span>` : '<span class="faint">—</span>'}</td>
                  <td>${d.role === 'owner' ? pill('主设备', 'green', true) : pill('共享', 'gray', true)}</td>
                  <td>${pill(st[0], st[1], true)}</td>
                  <td class="num nowrap">${esc(d.lastSeen)}<span class="sub2">${esc(d.lastSeenAgo || '')}</span></td>
                  <td class="num">${esc(d.ver)}</td>
                  <td><div class="did-cell">
                    <div>${d.idKind === 'stable' ? pill('硬件稳定 ID', 'green', true) : pill('旧随机 ID · 待迁移', 'amber', true)}</div>
                    <span class="mono did-full" data-act="copy" data-v="${esc(d.did)}" title="点击复制完整设备标识">${esc(d.did)}</span>
                  </div></td>
                  <td><div class="row-actions">
                    <button data-act="device-open" data-id="${d.id}">详情</button>
                    ${d.status === 'revoked' ? '' : `<button class="danger" data-act="device-revoke" data-id="${d.id}">撤销</button>`}
                  </div></td>
                </tr>`;
              }).join('')}
            </tbody>
          </table>
          ${rows.length ? '' : emptyBox('没有匹配的设备', '换个筛选条件')}
        </div>
        <div class="pager"><span>共 ${list.length} 台设备</span><span class="grow"></span>
          <button data-act="device-page" data-v="${page - 1}" ${page <= 1 ? 'disabled' : ''}>‹</button>
          <span class="num">${page} / ${pages}</span>
          <button data-act="device-page" data-v="${page + 1}" ${page >= pages ? 'disabled' : ''}>›</button>
        </div>
      </section>`;
  }

  /* ---------------- 页面：配对 ---------------- */
  function pagePairs() {
    return `
      <div class="sec-note warn">${icon('alert')}<div><b>后台不代替用户同意设备审批，也不能修改共享范围。</b> 这里只做关系查询与「强制解绑」，解绑必须填写理由并写入审计。</div></div>
      <section class="card mt">
        <div class="card-head"><h2>配对关系</h2><span class="sub">${DATA.pairs.length} 条</span>
          <div class="right"><button class="btn ghost xs" data-act="refresh">${icon('refresh')}刷新</button></div>
        </div>
        <div class="table-wrap">
          <table>
            <thead><tr><th>关系</th><th>双方</th><th>授权范围</th><th>今日推送（A→B / B→A）</th><th>今日消息</th><th>状态</th><th>建立时间</th><th class="right">操作</th></tr></thead>
            <tbody>
              ${DATA.pairs.map((p) => {
                const a = uidOf(p.a), b = p.b ? uidOf(p.b) : null;
                const st = PAIR_STATUS[p.status] || PAIR_STATUS.paused;
                const pu = p.push || { aToB: 0, bToA: 0, aBatches: 0, bBatches: 0, aSuccess: 0, bSuccess: 0, aRate: 0, bRate: 0 };
                const mg = p.msg || { today: 0, yesterday: 0, deltaPct: 0 };
                return `<tr>
                  <td><span class="mono">${esc(p.id)}</span><span class="sub2">${esc(p.code)}</span></td>
                  <td><div class="cell-main"><span class="cell-ava">${a ? esc(a.name.slice(0, 1)) : '?'}</span>
                    <div><b>${a ? esc(a.name) : '—'} ${b ? '↔ ' + esc(b.name) : '· 等待对方'}</b>
                    <span>${b ? esc(b.account) : '配对码 24 小时后过期'}</span></div></div></td>
                  <td>${p.consents.length ? p.consents.map((c) => pill(c, 'sky')).join(' ') : '<span class="faint">尚未授权</span>'}</td>
                  <td class="num nowrap">${pu.aToB} / ${pu.bToA} 次<span class="sub2">${pu.aBatches || pu.bBatches ? `成功率 ${pu.aSuccess}% · ${pu.bSuccess}%` : '成功率 —'}</span></td>
                  <td class="num nowrap">${num(mg.today)} 条<span class="sub2">昨日 ${num(mg.yesterday)} · ${deltaTag(mg.deltaPct)}</span></td>
                  <td>${pill(st[0], st[1], true)}</td>
                  <td class="num nowrap">${esc(p.created)}</td>
                  <td><div class="row-actions">
                    <button data-act="pair-open" data-id="${p.id}">详情</button>
                    ${p.status === 'waiting' ? '' : `<button class="danger" data-act="pair-unbind" data-id="${p.id}">强制解绑</button>`}
                  </div></td>
                </tr>`;
              }).join('')}
            </tbody>
          </table>
        </div>
      </section>`;
  }

  /* ---------------- 页面：审计 ---------------- */
  function pageAudits() {
    const filtered = DATA.audits.filter((a) => {
      if (state.auditFilter === 'all') return true;
      if (state.auditFilter === 'view') return a.action.indexOf('查看') === 0;
      if (state.auditFilter === 'write') return ['修改配置', '禁用账号', '撤销会话', '导出聚合报表'].indexOf(a.action) >= 0;
      if (state.auditFilter === 'login') return a.action === '登录';
      return true;
    });
    const size = 8;
    const pages = Math.max(1, Math.ceil(filtered.length / size));
    const page = Math.min(state.pAudits, pages);
    const rows = filtered.slice((page - 1) * size, page * size);

    return `
      <div class="sec-note">${icon('shield')}<div><b>审计只追加，不可修改或删除。</b> 任何一次查看用户数据、改配置、撤销会话都会留痕；保留期 180 天。</div></div>
      <section class="card mt">
        <div class="toolbar">
          <div class="chipbar" style="padding:0">
            ${[['all', '全部'], ['view', '数据查看'], ['write', '写操作'], ['login', '登录']].map(([k, l]) =>
              `<button class="chip ${state.auditFilter === k ? 'active' : ''}" data-act="audit-filter" data-v="${k}">${l}</button>`).join('')}
          </div>
          <span class="grow"></span>
          <button class="btn ghost xs" data-act="refresh">${icon('refresh')}刷新</button>
        </div>
        <div class="table-wrap">
          <table>
            <thead><tr><th>时间</th><th>操作人</th><th>动作</th><th>对象</th><th>理由</th><th>IP</th><th class="right">结果</th></tr></thead>
            <tbody>
              ${rows.map((a) => `<tr>
                <td class="num nowrap">${esc(a.ts)}</td>
                <td>${pill(a.actor, 'blue')}</td>
                <td><b>${esc(a.action)}</b></td>
                <td>${esc(a.target)}</td>
                <td class="muted">${esc(a.reason)}</td>
                <td class="num">${esc(a.ip)}</td>
                <td class="right">${pill(a.ok ? '成功' : '失败', a.ok ? 'green' : 'red')}</td>
              </tr>`).join('')}
            </tbody>
          </table>
          ${rows.length ? '' : emptyBox('这段时间没有记录', '换个筛选条件')}
        </div>
        <div class="pager"><span>共 ${filtered.length} 条 · 服务端审计记录</span><span class="grow"></span>
          <button data-act="audit-page" data-v="${page - 1}" ${page <= 1 ? 'disabled' : ''}>‹</button>
          <span class="num">${page} / ${pages}</span>
          <button data-act="audit-page" data-v="${page + 1}" ${page >= pages ? 'disabled' : ''}>›</button>
        </div>
      </section>`;
  }

  /* ---------------- 页面：配置 ---------------- */
  function pageConfig() {
    const groups = {};
    DATA.config.forEach((c) => { (groups[c.group] = groups[c.group] || []).push(c); });
    const sms = DATA.sms || {
      enabled: false, templateCode: '', apiBase: 'https://push.spug.cc',
      timeoutMs: 8000, validMinutes: '10', loginAvailable: false,
    };

    return `
      <div class="sec-note warn">${icon('sliders')}<div><b>配置改动立即影响线上判定。</b> 每次保存都要填理由，写入审计；改动只允许白名单键，不暴露数据库连接与密钥。</div></div>

      <section class="card mt">
        <div class="card-head">
          <h2>短信验证码登录</h2>
          <span class="sub">App 登录页「手机号 + 短信验证码」· 保存后立即生效，无需重启</span>
          <div class="right">${pill(sms.loginAvailable ? '已启用' : '未启用', sms.loginAvailable ? 'green' : 'gray', true)}</div>
        </div>
        <div class="card-body">
          <div class="cfg">
            <div><b>当前短信通道</b><span>后台设置优先于 .env 的 SMS_* 变量</span></div>
            <div class="ctl"><button class="btn ghost xs" data-act="sms-config-edit">修改短信配置</button></div>
          </div>
          <div class="kv"><span class="k">短信模板编码</span><span class="v mono">${esc(sms.templateCode || '未配置')}</span></div>
          <div class="kv"><span class="k">短信接口地址</span><span class="v mono">${esc(sms.apiBase)}</span></div>
          <div class="kv"><span class="k">验证码有效期</span><span class="v num">${esc(sms.validMinutes)} 分钟 · 接口超时 ${esc(sms.timeoutMs)} ms</span></div>
          <div class="faint mt8" style="font-size:11px">开启后，App 登录页会自动出现「用短信验证码登录」入口；关闭后入口隐藏，用户仍可用账号密码登录。</div>
        </div>
      </section>

      <div class="cfg-grid mt">
        ${Object.keys(groups).map((g) => `
          <section class="card">
            <div class="card-head"><h2>${esc(g)}</h2><span class="sub">${groups[g].length} 项</span></div>
            <div class="card-body">
              ${groups[g].map((c) => `
                <div class="cfg">
                  <div><b>${esc(c.label)}</b><span>${esc(c.key)} · ${esc(c.desc)}</span></div>
                  <div class="ctl">
                    <input value="${esc(c.value)}" readonly aria-label="${esc(c.label)}" />
                    <span class="unit">${esc(c.unit)}</span>
                    <button class="btn ghost xs" data-act="config-edit" data-key="${esc(c.key)}">修改</button>
                  </div>
                </div>`).join('')}
            </div>
          </section>`).join('')}
      </div>`;
  }

  /* ---------------- 页面：留存与注销 ---------------- */
  function pageRetention() {
    const max = DATA.tables.length ? Math.max.apply(null, DATA.tables.map((t) => t.mb)) : 1;
    return `
      <div class="grid g21">
        <section class="card">
          <div class="card-head"><h2>存储占用</h2><span class="sub">合计 ${DATA.server.dbMB} MB</span>
            <div class="right"><button class="btn ghost xs" data-act="refresh">${icon('refresh')}刷新</button></div>
          </div>
          <div class="card-body">
            <div class="bars">
              ${DATA.tables.map((t) => `
                <div class="bar-row" style="grid-template-columns:130px minmax(0,1fr) 64px">
                  <span>${esc(t.name)}</span>
                  <div class="track"><div class="fill" style="width:${Math.max(3, Math.round((t.mb / max) * 100))}%"></div></div>
                  <span class="val">${t.mb} MB</span>
                </div>`).join('')}
            </div>
            <div class="mt"></div>
            <table>
              <thead><tr><th>表</th><th class="right">行数</th><th>说明</th></tr></thead>
              <tbody>${DATA.tables.map((t) => `<tr><td class="mono">${esc(t.name)}</td><td class="right num">${num(t.rows)}</td><td class="muted">${esc(t.note)}</td></tr>`).join('')}</tbody>
            </table>
          </div>
        </section>

        <section class="card">
          <div class="card-head"><h2>清理任务</h2></div>
          <div class="card-body">
            <div class="kv"><span class="k">上次执行</span><span class="v num">2026-11-11 03:10</span></div>
            <div class="kv"><span class="k">下次执行</span><span class="v num">2026-11-12 03:10</span></div>
            <div class="kv"><span class="k">清理规则</span><span class="v">超过 ${DATA.config.find((c) => c.key === 'retention.days').value} 天的定位点</span></div>
            <div class="kv"><span class="k">上次清理</span><span class="v num">删除 412 行 · 2.1 MB</span></div>
            <div class="kv"><span class="k">状态</span><span class="v">${pill('正常', 'green', true)}</span></div>
            <div class="d-actions"><button class="btn ghost xs" data-act="cleanup-run">${icon('refresh')}立即执行一次</button></div>
          </div>
        </section>
      </div>

      <section class="card mt">
        <div class="card-head"><h2>注销请求</h2><span class="sub">删除位置 / 消息 / 手机状态 / 账号，不可撤销</span></div>
        <div class="table-wrap">
          <table>
            <thead><tr><th>用户</th><th>申请时间</th><th>删除范围</th><th>理由</th><th>状态</th><th class="right">操作</th></tr></thead>
            <tbody>
              ${DATA.deletions.map((d) => {
                const u = uidOf(d.uid);
                return `<tr>
                  <td>${u ? `<div class="cell-main"><span class="cell-ava">${esc(u.name.slice(0, 1))}</span><div><b>${esc(u.name)}</b><span>${esc(u.account)}</span></div></div>` : '—'}</td>
                  <td class="num nowrap">${esc(d.requested)}</td>
                  <td>${esc(d.scope)}</td>
                  <td class="muted">${esc(d.reason)}</td>
                  <td>${d.status === 'pending' ? pill('待执行', 'amber', true) : pill('已完成', 'green', true)}</td>
                  <td><div class="row-actions">${d.status === 'pending'
                    ? `<button class="danger" data-act="deletion-approve" data-id="${d.id}">执行删除</button>`
                    : '<span class="faint">—</span>'}</div></td>
                </tr>`;
              }).join('')}
            </tbody>
          </table>
        </div>
      </section>`;
  }

  /* ---------------- 页面：版本 ---------------- */
  function pageVersions() {
    const s = DATA.server;
    return `
      <div class="grid g2">
        <section class="card">
          <div class="card-head"><h2>当前版本</h2><span class="sub">服务端与协议</span></div>
          <div class="card-body">
            <div class="kv"><span class="k">服务端</span><span class="v num">${esc(s.version)}</span></div>
            <div class="kv"><span class="k">协议号</span><span class="v num">proto ${s.proto} ${pill('兼容', 'green')}</span></div>
            <div class="kv"><span class="k">最低支持客户端</span><span class="v num">${esc(s.minClient)}</span></div>
            <div class="kv"><span class="k">APK 分发</span><span class="v">${pill(s.distribution ? '开启' : '关闭', s.distribution ? 'amber' : 'green', true)}</span></div>
            <div class="kv"><span class="k">强制升级</span><span class="v">${pill(s.forceUpgrade ? '已开启' : '未开启', s.forceUpgrade ? 'amber' : 'gray', true)}</span></div>
            <div class="d-actions">
              <button class="btn ghost xs" data-act="toggle-dist">${s.distribution ? '关闭分发' : '开启分发'}</button>
              <button class="btn ghost xs" data-act="toggle-force">${s.forceUpgrade ? '取消强制升级' : '设置强制升级'}</button>
            </div>
          </div>
        </section>

        <section class="card">
          <div class="card-head"><h2>客户端分布</h2><span class="sub">${DATA.devices.length} 台设备</span></div>
          <div class="card-body">
            <div class="bars">
              ${DATA.versions.map((v) => barRow(v.ver, v.devices, DATA.devices.length, ' 台')).join('')}
            </div>
            <div class="mt"></div>
            <div class="sec-note">${icon('info')}<div><b>线上不分发安装包。</b> <span class="mono">/pub</span> 直链固定 404，安装包只在发布目录里人工交付。</div></div>
          </div>
        </section>
      </div>

      <section class="card mt">
        <div class="card-head"><h2>发布记录</h2><span class="sub">最近两次</span></div>
        <div class="table-wrap">
          <table>
            <thead><tr><th>版本</th><th>versionCode</th><th>状态</th><th>发布时间</th><th>说明</th></tr></thead>
            <tbody>
              <tr><td class="mono">1.0.18</td><td class="num">16</td><td>${pill('线上', 'green', true)}</td><td class="num">2026-11-11 16:07</td><td class="muted">设备身份稳定 ID · 在线只看主设备 · 审批只推主设备</td></tr>
              <tr><td class="mono">1.0.17</td><td class="num">15</td><td>${pill('历史', 'gray')}</td><td class="num">2026-11-11 00:45</td><td class="muted">定位质量旁路 /api/locations/quality</td></tr>
            </tbody>
          </table>
        </div>
      </section>`;
  }

  /* ---------------- 页面：告警 ---------------- */
  function pageAlerts() {
    return `
      <div class="sec-note">${icon('bell')}<div><b>告警只发到管理员自己的邮箱与 Webhook。</b> 触发后 30 分钟内不重复，恢复时补一条「已恢复」。</div></div>
      <section class="card mt">
        <div class="card-head"><h2>规则</h2><span class="sub">${DATA.alerts.length} 条</span></div>
        <div class="table-wrap">
          <table>
            <thead><tr><th>规则</th><th>条件</th><th>通道</th><th>最近触发</th><th>状态</th><th class="right">启用</th></tr></thead>
            <tbody>
              ${DATA.alerts.map((a) => `<tr>
                <td><b>${esc(a.name)}</b>${a.fired ? '<span class="sub2" style="color:#B45309">当前触发中</span>' : ''}</td>
                <td class="mono">${esc(a.cond)}</td>
                <td>${pill(a.channel, 'sky')}</td>
                <td class="num nowrap">${esc(a.last)}</td>
                <td>${a.fired ? pill('触发', 'amber', true) : pill('正常', 'green', true)}</td>
                <td class="right"><button class="chip ${a.on ? 'active' : ''}" data-act="alert-toggle" data-id="${a.id}">${a.on ? '已启用' : '已停用'}</button></td>
              </tr>`).join('')}
            </tbody>
          </table>
        </div>
      </section>`;
  }

  /* ---------------- 页面：管理员 ---------------- */
  function pageAbout() {
    return `
      <div class="grid g21">
        <section class="card">
          <div class="card-head"><h2>唯一管理员</h2><span class="sub">系统设计为单账号，没有角色体系</span></div>
          <div class="card-body">
            <div class="cell-main" style="gap:12px">
              <span class="avatar" style="width:44px;height:44px;border-radius:14px;font-size:16px">管</span>
              <div><b style="font-size:15px">${esc(ADMIN.name)}</b><span>${esc(ADMIN.account)} · ${esc(ADMIN.roleLabel)}</span></div>
            </div>
            <div class="mt"></div>
            <div class="kv"><span class="k">最近登录</span><span class="v num">${esc(ADMIN.lastLogin)}</span></div>
            <div class="kv"><span class="k">来源 IP</span><span class="v num">${esc(ADMIN.lastIp)}</span></div>
            <div class="kv"><span class="k">二次验证</span><span class="v">${pill('TOTP 已开启', 'green', true)}</span></div>
            <div class="kv"><span class="k">会话超时</span><span class="v num">30 分钟</span></div>
            <div class="kv"><span class="k">新增管理员</span><span class="v">${pill('不支持', 'gray')}</span></div>
            <div class="sec-note mt">${icon('lock')}<div><b>没有「邀请管理员 / 分配角色」。</b> 需要换人时，在服务器上轮换账号密钥并重启；后台不提供网页端建号。</div></div>
          </div>
        </section>

        <section class="card">
          <div class="card-head"><h2>访问控制</h2></div>
          <div class="card-body">
            <div class="kv"><span class="k">IP 白名单</span><span class="v num">1 个地址段</span></div>
            <div class="kv"><span class="k">登录失败锁定</span><span class="v num">5 次 / 10 分钟</span></div>
            <div class="kv"><span class="k">审计保留</span><span class="v num">180 天</span></div>
            <div class="kv"><span class="k">数据导出</span><span class="v">${pill('仅聚合', 'sky')}</span></div>
            <div class="d-actions">
              <button class="btn ghost xs" data-act="pw-rotate">轮换登录密码</button>
              <button class="btn ghost xs" data-act="logout">退出登录</button>
            </div>
            <div class="sec-note mt">${icon('shield')}<div><b>后台不缓存用户数据，也不保存位置与聊天正文。</b> 查看类操作全部写审计。</div></div>
          </div>
        </section>
      </div>`;
  }

  /* ---------------- 页面：后台稳定性 ---------------- */
  const RT_STATUS = {
    green: ['稳定', 'green'],
    amber: ['提醒', 'amber'],
    red: ['不稳定', 'red'],
    gray: ['未上报', 'gray'],
    future: ['未开始', 'gray'],
  };

  function rtDuration(sec) {
    const total = Math.max(0, Math.round(Number(sec) || 0));
    if (total === 0) return '0 秒';
    if (total < 60) return `${total} 秒`;
    const m = Math.floor(total / 60);
    const s = total % 60;
    return s ? `${m} 分 ${s} 秒` : `${m} 分钟`;
  }

  function rtPct(value) {
    return `${(Math.max(0, Number(value) || 0) * 100).toFixed(1)}%`;
  }

  function rtReason(h) {
    if (h.status === 'green') return '三项检查均未触发红线';
    if (h.status === 'future') return '尚未开始记录';
    if (h.status === 'gray') return '尚未收到设备上报';
    const parts = [];
    if (h.triggers && h.triggers.disconnect) parts.push(`发生 ${h.disconnectCount} 次明确断开`);
    if (h.triggers && h.triggers.upload) parts.push(`上传失败 ${h.uploadFailed} 次`);
    if (h.triggers && h.triggers.unresponsive) parts.push(`未响应 ${rtDuration(h.unresponsiveSec)}（占已观测 ${rtPct(h.ratio)}）`);
    if (h.status === 'amber') {
      if (h.uploadFailed > 0) parts.push(`上传失败 ${h.uploadFailed} 次`);
      if (h.unresponsiveSec > 0) parts.push(`未响应 ${rtDuration(h.unresponsiveSec)}（占已观测 ${rtPct(h.ratio)}）`);
    }
    return parts.join('；') || '—';
  }

  function rtAdvice(h) {
    if (h.status === 'green') return '此时段没有需要处理的异常。';
    if (h.status === 'future') return '该小时尚未开始，不计入稳定率。';
    if (h.status === 'gray') return '尚未收到该小时的上报。无数据不等于正常，也不进入稳定率分母；请检查设备是否在运行新版本客户端、是否开启后台守护以及网络是否可达。';
    if (h.status === 'amber') {
      if (h.uploadFailed > 0 && h.unresponsiveSec > 0) return '目前未达红线，可先观察下一小时；若上传失败或未响应继续扩大，再检查网络、服务器响应与系统后台保活。';
      if (h.uploadFailed > 0) return '上传失败次数尚未达到 30 次，可先观察；同时留意设备上传队列是否继续积压以及服务端响应是否变慢。';
      return '未响应时长尚未达到已观测时长的 50%，可先观察；若继续扩大，优先检查设备电池优化、自启动与后台高耗电权限。';
    }
    if (h.triggers && h.triggers.disconnect) return '出现明确断开。先确认设备网络切换（Wi-Fi / 移动数据）、服务器可达性与后台进程是否被系统冻结。';
    if (h.triggers && h.triggers.upload) return '上传失败达到上限。先检查设备网络质量、服务端响应与上传队列积压情况，并确认失败数据保留在本地等待重试。';
    return '未响应达到已观测时长的 50%。优先检查设备电池优化、自启动、后台高耗电权限与厂商清理策略，确认系统没有冻结应用。';
  }

  function rtTooltip(h) {
    const [label] = RT_STATUS[h.status] || ['—'];
    const prefix = `${h.label}${h.isCurrent ? '（进行中）' : ''} · ${label}`;
    if (h.status === 'future') return `${prefix}，尚未开始`;
    if (h.status === 'gray') return `${prefix}，尚未收到上报`;
    if (h.status === 'green') return `${prefix}，三项检查通过`;
    return `${prefix}：${rtReason(h)}`;
  }

  function rtBar(u, h) {
    const [label, tone] = RT_STATUS[h.status] || ['无数据', 'gray'];
    const fill = h.status === 'future' || h.status === 'gray' ? 0 : Math.min(100, (Number(h.observedSec) || 0) / 3600 * 100);
    const aria = `${u.name} ${h.label}${h.isCurrent ? ' 进行中' : ''} ${label}${h.status === 'green' || h.status === 'future' || h.status === 'gray' ? '' : '，' + rtReason(h)}`;
    return `<button type="button" class="rt-bar-btn" data-act="runtime-open" data-key="${esc(u.uid)}|${h.hour}" title="${esc(rtTooltip(h))}" aria-label="${esc(aria)}">
      <span class="rt-bar ${tone}" data-current="${h.isCurrent ? '1' : '0'}"><i style="height:${fill.toFixed(2)}%"></i></span>
    </button>`;
  }

  function rtLegend() {
    return `<div class="rt-legend" aria-label="颜色图例">
      <span><i class="rt-sw green"></i>稳定</span>
      <span><i class="rt-sw amber"></i>提醒</span>
      <span><i class="rt-sw red"></i>不稳定</span>
      <span><i class="rt-sw gray"></i>未上报 / 未开始</span>
    </div>`;
  }

  function pageRuntime() {
    const rt = runtimeView || DATA.runtimeHealth || { date: '', today: '', dates: [], generatedAt: 0, rules: {}, summary: {}, users: [] };
    const rules = rt.rules || {};
    const s = rt.summary || {};
    const all = Array.isArray(rt.users) ? rt.users : [];
    const today = rt.today || rt.date || '';
    const dates = Array.isArray(rt.dates) && rt.dates.length ? rt.dates : (rt.date ? [rt.date] : []);
    const isToday = rt.date === today;
    const dateWord = isToday ? '今日' : '当日';
    const q = state.q.trim().toLowerCase();
    const hasIssue = (u) => (u.hours || []).some((h) => h.status === 'red' || h.status === 'amber');
    const counts = {
      all: all.length,
      issues: all.filter(hasIssue).length,
      reported: all.filter((u) => u.available).length,
      unreported: all.filter((u) => !u.available).length,
    };
    const filter = state.runtimeFilter || 'all';
    const users = all.filter((u) => {
      if (filter === 'issues' && !hasIssue(u)) return false;
      if (filter === 'reported' && !u.available) return false;
      if (filter === 'unreported' && u.available) return false;
      if (!q) return true;
      return `${u.name || ''} ${u.account || ''} ${u.deviceName || ''} ${u.platform || ''}`.toLowerCase().indexOf(q) >= 0;
    });
    const chips = [
      ['all', '全部', counts.all],
      ['issues', '有异常或提醒', counts.issues],
      ['reported', '已上报', counts.reported],
      ['unreported', '未上报', counts.unreported],
    ];

    const accountRow = (u) => {
      const current = (u.hours || []).find((h) => h.isCurrent);
      let stateLabel = '已有上报';
      let stateTone = 'gray';
      if (!u.available) {
        stateLabel = '未上报'; stateTone = 'gray';
      } else if (current && current.status === 'green') {
        stateLabel = '当前稳定'; stateTone = 'green';
      } else if (current && current.status === 'amber') {
        stateLabel = '当前提醒'; stateTone = 'amber';
      } else if (current && current.status === 'red') {
        stateLabel = '当前异常'; stateTone = 'red';
      }
      const platform = String(u.platform || '').toLowerCase() === 'android' ? 'Android' : (u.platform || '平台未知');
      return `<article class="rt-account ${u.available ? '' : 'is-empty'}">
        <div class="rt-account-main">
          <span class="cell-ava">${esc((u.name || '?').slice(0, 1))}</span>
          <div class="rt-account-text">
            <b>${esc(u.name || '未命名账号')}</b>
            <span>${esc(u.account || '')}</span>
            <span class="rt-device">${esc(u.deviceName || '未绑定设备')} · ${esc(platform)}${u.appVersion ? ' · ' + esc(u.appVersion) : ''}</span>
          </div>
        </div>
        <div class="rt-account-side">
          <div>${pill(stateLabel, stateTone, true)}</div>
          <div class="rt-rate"><b>${u.rate == null ? '—' : Number(u.rate).toFixed(1) + '%'}</b><span>${dateWord}稳定率</span></div>
          <div class="rt-counts">绿 ${Number(u.greenHours) || 0} · 提醒 ${Number(u.amberHours) || 0} · 异常 ${Number(u.redHours) || 0}</div>
        </div>
        <div class="rt-chart">
          <div class="rt-bars" role="group" aria-label="${esc(u.name || '账号')}的 24 小时稳定性">${(u.hours || []).map((h) => rtBar(u, h)).join('')}</div>
          <div class="rt-axis" aria-hidden="true"><span>00:00</span><span>06:00</span><span>12:00</span><span>18:00</span><span>24:00</span></div>
          <div class="rt-chart-foot"><span>每格 1 小时 · 点按查看详情</span><span>${u.updatedAt ? '更新于 ' + esc(fmtBj(u.updatedAt)) : '尚无上报'}</span></div>
        </div>
      </article>`;
    };

    return `
      <div class="grid g4">
        ${statCard('已上报设备', `${Number(s.reported) || 0}<u> / ${Number(s.devices) || 0}</u>`, '台', `覆盖 ${Number(s.accounts) || 0} 个账号 · 统计日 ${rt.date || '—'}`, null, 'phone')}
        ${statCard(isToday ? '当前异常' : '异常时段', Number(isToday ? s.currentRed : s.redHours) || 0, '段', isToday ? (s.currentRed > 0 ? '当前小时已触发红线，需要优先排查' : '当前小时暂无触发红线的设备') : '当日已结束小时中触发红线的时段数', null, 'alert')}
        ${statCard(isToday ? '当前提醒' : '提醒时段', Number(isToday ? s.currentAmber : s.amberHours) || 0, '段', isToday ? (s.currentAmber > 0 ? '当前小时有波动但尚未达到红线' : '当前小时暂无提醒') : '当日已结束小时中未达红线但有波动的时段数', null, 'bell')}
        ${statCard('已结束稳定时段', Number(s.greenHours) || 0, '段', `已结束时段中 提醒 ${Number(s.amberHours) || 0} 段 · 异常 ${Number(s.redHours) || 0} 段`, null, 'activity')}
      </div>

      <section class="card mt rt-rules-card">
        <div class="card-head">
          <h2>判定规则与数据口径</h2>
          <span class="sub">三条红线任意一条成立即红条 · 边界值取等号 · 当前小时不封桶</span>
        </div>
        <div class="card-body">
          <div class="rt-rule-grid">
            <div class="rt-rule red">
              <span class="rt-rule-no">1</span>
              <div><b>出现明确断开 <em>≥ ${Number(rules.disconnectLimit) || 1} 次</em></b>
                <p>实时连接从「已连接」变为「断开」记 1 次。同一段离线持续重试不重复累加；用户主动暂停、退出登录、正常换代不算。</p></div>
            </div>
            <div class="rt-rule red">
              <span class="rt-rule-no">2</span>
              <div><b>上传失败达到上限 <em>≥ ${Number(rules.uploadFailLimit) || 30} 次</em></b>
                <p>本小时后台业务上传的失败尝试累计：网络错误、HTTP 非 2xx、HTTP 2xx 但业务返回 <code>ok:false</code> 都算失败；成功补传不撤销已发生的失败记录。</p></div>
            </div>
            <div class="rt-rule red">
              <span class="rt-rule-no">3</span>
              <div><b>未响应时长达到一半 <em>≥ ${Math.round((Number(rules.unresponsiveRatio) || 0.5) * 100)}%</em></b>
                <p><b>离线/未响应判定：</b>正常心跳约 3 分钟一次，宽限期 6 分钟；超过 6 分钟没有任何成功心跳或后台上传信号，从第 7 分钟起计入未响应，直到恢复。未响应时长 ÷ 本小时已观测时长 ≥ 50% 即触发红线；完整小时即 30 分钟，进行中的小时按当前已观测时长计算（例如已观测 37 分钟，18 分 30 秒即触发）。</p></div>
            </div>
          </div>
          <div class="rt-rule-meta">
            <div class="rt-legend-box">
              <div class="rt-legend-title">其他颜色</div>
              ${rtLegend()}
              <div class="rt-legend-note"><b>琥珀（提醒）</b>：未触发红线，但上传失败 1–${(Number(rules.uploadFailLimit) || 30) - 1} 次或出现未响应（未达 50%）。<b>灰色斜纹</b>：已过去但没有收到上报，不等于稳定；整块浅灰：尚未开始。设备离线恢复后，缺失小时会按离线时长补记为红/琥珀。</div>
            </div>
            <div class="rt-formula-box">
              <div class="rt-legend-title">今日稳定率</div>
              <p><b>绿色已结束小时数 ÷ 已结束且有判定结果的小时数。</b> 提醒和异常小时都不算稳定；当前进行中的小时参与实时状态与「当前异常 / 当前提醒」统计，但不进入稳定率分子分母；未开始、未上报也不进入分母。可查询今天及过去 6 天（共 7 个自然日）。</p>
            </div>
          </div>
          <div class="sec-note rt-source-note">${icon('shield')}<div><b>数据来源与隐私：</b>聚合摘要由设备端在本机累计后上报，服务端按设备 / 日期 / 小时保存；只包含断开、上传尝试与失败、已观测与未响应秒数及版本信息，<b>不接收位置、聊天内容、截图或原始日志</b>。小时桶滚动保留最近 7 个自然日，过期自动清理；时间口径为北京时间，当前小时以服务器时间判定。</div></div>
        </div>
      </section>

      <section class="card mt">
        <div class="card-head">
          <h2>账号设备 · 24 小时</h2>
          <span class="sub">${esc(rt.date || '')} · 每格 1 小时 · 点击任意时段查看判定明细</span>
        </div>
        <div class="chipbar rt-datebar">
          <span class="rt-date-label">最近 7 天</span>
          ${dates.map((d) => `<button class="chip ${rt.date === d ? 'active' : ''}" data-act="runtime-date" data-v="${esc(d)}">${esc(d === today ? '今天 ' + d.slice(5) : d.slice(5))}</button>`).join('')}
        </div>
        <div class="chipbar">
          ${chips.map(([id, label, n]) => `<button class="chip ${filter === id ? 'active' : ''}" data-act="runtime-filter" data-v="${id}">${esc(label)} <b>${n}</b></button>`).join('')}
        </div>
        <div class="rt-list-head">
          ${rtLegend()}
          <span class="rt-list-hint">${icon('search', 12)} 右上角可搜索账号 / 设备</span>
        </div>
        <div class="card-body rt-list-body">
          ${users.length ? users.map(accountRow).join('') : emptyBox('没有符合条件的账号', '调整筛选或搜索关键词；未上报设备不会显示成稳定')}
        </div>
      </section>`;
  }

  function openRuntimeHour(key) {
    const raw = String(key || '');
    const at = raw.lastIndexOf('|');
    const uid = at > 0 ? raw.slice(0, at) : '';
    const hour = Number(at > 0 ? raw.slice(at + 1) : -1);
    const rt = runtimeView || DATA.runtimeHealth || {};
    const u = (rt.users || []).find((x) => x.uid === uid);
    if (!u) return;
    const h = (u.hours || []).find((x) => Number(x.hour) === hour);
    if (!h) return;
    const [label, tone] = RT_STATUS[h.status] || ['—', 'gray'];
    const hasData = h.status !== 'future' && h.status !== 'gray';
    const checks = [];
    if (hasData) {
      checks.push({
        tone: h.triggers && h.triggers.disconnect ? 'hit' : 'ok',
        text: h.triggers && h.triggers.disconnect ? `触发：发生 ${h.disconnectCount} 次明确断开（红线 ≥ 1 次）` : '断开 0 次（未触发）',
      });
      if (Number(h.uploadFailed) >= 30) checks.push({ tone: 'hit', text: `触发：上传失败 ${h.uploadFailed} 次（红线 ≥ 30 次）` });
      else if (Number(h.uploadFailed) > 0) checks.push({ tone: 'warn', text: `未触发：上传失败 ${h.uploadFailed} 次（红线 ≥ 30 次）` });
      else checks.push({ tone: 'ok', text: '上传失败 0 次（未触发）' });
      if (h.triggers && h.triggers.unresponsive) checks.push({ tone: 'hit', text: `触发：未响应 ${rtDuration(h.unresponsiveSec)}，占已观测 ${rtPct(h.ratio)}（红线 ≥ 50%）` });
      else if (Number(h.unresponsiveSec) > 0) checks.push({ tone: 'warn', text: `未触发：未响应 ${rtDuration(h.unresponsiveSec)}，占已观测 ${rtPct(h.ratio)}（红线 ≥ 50%）` });
      else checks.push({ tone: 'ok', text: '未响应 0 秒（未触发）' });
    }
    const metric = (name, val, note, cls) => `<div class="rt-metric ${cls || ''}"><span>${name}</span><b>${val}</b><em>${note}</em></div>`;
    openDrawer(`
      ${drawerHead(u.name || '账号', `${u.account || ''} · ${u.deviceName || '未绑定设备'}`, 'activity', 'blue')}
      <div class="rt-drawer-top">
        ${pill(label, tone, true)}
        ${h.isCurrent ? pill('进行中 · 实时判定', 'sky') : pill(h.finalized ? '已结束 · 已定档' : '未定档', 'gray')}
        <span class="rt-drawer-period">${esc(h.label)}</span>
      </div>
      <p class="rt-drawer-lead">${esc(hasData ? rtReason(h) : (h.status === 'future' ? '这个小时尚未开始记录。' : '该小时尚未收到设备上报，无法判定为正常。'))}</p>
      ${hasData ? `<div class="rt-detail-metrics">
        ${metric('明确断开', `${Number(h.disconnectCount) || 0} 次`, `红线 ≥ 1 次`, h.triggers && h.triggers.disconnect ? 'hit-red' : '')}
        ${metric('上传失败', `${Number(h.uploadFailed) || 0} / ${Number(h.uploadAttempts) || 0} 次`, '红线 ≥ 30 次', h.triggers && h.triggers.upload ? 'hit-red' : Number(h.uploadFailed) > 0 ? 'hit-amber' : '')}
        ${metric('未响应', rtDuration(h.unresponsiveSec), `占已观测 ${rtPct(h.ratio)} · 红线 50%`, h.triggers && h.triggers.unresponsive ? 'hit-red' : Number(h.unresponsiveSec) > 0 ? 'hit-amber' : '')}
      </div>` : `<div class="rt-detail-metrics">${metric('明确断开', '—', '尚无上报')}${metric('上传失败', '—', '尚无上报')}${metric('未响应', '—', '尚无上报')}</div>`}
      <div class="d-group">
        <div class="d-label">判定依据</div>
        ${hasData ? `<ul class="rt-check-list">${checks.map((c) => `<li class="${c.tone}">${icon(c.tone === 'ok' ? 'checkCircle' : 'alert', 14)}<span>${esc(c.text)}</span></li>`).join('')}</ul>`
          : `<div class="sec-note">${icon('info')}<div>${h.status === 'future' ? '尚未开始的小时不计入稳定率。' : '无数据不等于稳定，该小时不进入稳定率分子分母。请检查设备是否在运行支持该功能的客户端、是否开启后台守护、权限与网络是否正常。'}</div></div>`}
      </div>
      <div class="d-group">
        <div class="d-label">排查建议</div>
        <div class="sec-note ${h.status === 'red' ? 'warn' : ''}">${icon(h.status === 'red' ? 'alert' : 'info')}<div>${esc(rtAdvice(h))}</div></div>
      </div>
      <div class="d-group">
        <div class="d-label">设备与数据</div>
        <div class="kv"><span class="k">设备</span><span class="v">${esc(u.deviceName || '—')} · ${esc(u.platform || '—')}${u.appVersion ? ' · ' + esc(u.appVersion) : ''}</span></div>
        <div class="kv"><span class="k">已观测时长</span><span class="v num">${hasData ? esc(rtDuration(h.observedSec)) : '—'}</span></div>
        <div class="kv"><span class="k">上报更新</span><span class="v num">${h.updatedAt ? esc(fmtBj(h.updatedAt)) : '—'}</span></div>
        <div class="kv"><span class="k">数据范围</span><span class="v">仅聚合计数，无位置 / 聊天正文</span></div>
      </div>`);
  }

  /* ---------------- 渲染 ---------------- */
  const PAGES = {
    dashboard: pageDashboard, runtime: pageRuntime, users: pageUsers, devices: pageDevices, pairs: pagePairs,
    audits: pageAudits, config: pageConfig, retention: pageRetention, versions: pageVersions,
    alerts: pageAlerts, about: pageAbout,
  };

  function render() {
    renderSidebar();
    renderTopbar();
    const fn = PAGES[state.page] || pageDashboard;
    $('#page').innerHTML = fn();
  }

  /* ---------------- 抽屉 ---------------- */
  function openDrawer(html) {
    $('#drawer').innerHTML = html;
    $('#drawer').hidden = false;
    $('#overlay').hidden = false;
    document.body.style.overflow = 'hidden';
  }
  function closeDrawer() {
    $('#drawer').hidden = true;
    $('#overlay').hidden = true;
    document.body.style.overflow = '';
  }

  function drawerHead(title, sub, ico, tone) {
    return `<div class="drawer-head">
      <span class="m-ico ${tone || 'blue'}" style="width:42px;height:42px">${icon(ico)}</span>
      <div><h2>${esc(title)}</h2><p>${esc(sub)}</p></div>
      <button class="icon-btn" data-act="close" aria-label="关闭">${icon('x')}</button>
    </div>`;
  }

  function openUser(id) {
    const u = uidOf(id);
    if (!u) return;
    const st = USER_STATUS[u.status] || USER_STATUS.normal;
    const p = u.pair ? pairOf(u.pair) : null;
    const partner = p ? (p.a === u.id ? uidOf(p.b) : uidOf(p.a)) : null;
    const devices = DATA.devices.filter((d) => d.uid === u.id);

    openDrawer(`
      ${drawerHead(u.name, `${u.account} · ${u.id}`, 'users', 'blue')}
      <div>${pill(st[0], st[1], true)} ${u.pair ? pill('已配对', 'blue') : pill('未配对', 'gray')}</div>

      <div class="d-group">
        <div class="d-label">基本信息</div>
        <div class="kv"><span class="k">注册时间</span><span class="v num">${esc(u.created)}</span></div>
        <div class="kv"><span class="k">最近活跃</span><span class="v">${esc(u.lastActive)}</span></div>
        <div class="kv"><span class="k">定位点</span><span class="v num">${num(u.points)}
          <span class="sub2">今日上传 ${num(u.uploadedToday)} · 昨日 ${num(u.uploadedYesterday)} · 较昨日 ${u.uploadDeltaPct > 0 ? '+' : ''}${u.uploadDeltaPct}%</span>
          <span class="sub2">推送 ${num(u.pushedToday)} 次 · 批次成功率 ${u.batchesToday ? u.pushSuccessRate + '%' : '—'} · 点位送达率 ${u.uploadedToday ? u.pushRate + '%' : '—'}</span></span></div>
        <div class="kv"><span class="k">消息</span><span class="v num">${num(u.messages)}</span></div>
        <div class="kv"><span class="k">存储占用</span><span class="v num">${u.storageMB} MB</span></div>
        ${u.note ? `<div class="sec-note warn" style="margin-top:10px">${icon('alert')}<div>${esc(u.note)}</div></div>` : ''}
      </div>

      <div class="d-group">
        <div class="d-label">配对关系</div>
        ${partner ? `<div class="kv"><span class="k">对方</span><span class="v">${esc(partner.name)} · ${esc(partner.account)}</span></div>
          <div class="kv"><span class="k">关系</span><span class="v mono">${esc(p.id)} · ${esc(p.code)}</span></div>
          <div class="kv"><span class="k">授权</span><span class="v">${p.consents.length ? p.consents.map((c) => pill(c, 'sky')).join(' ') : '—'}</span></div>`
          : '<div class="kv"><span class="k">状态</span><span class="v faint">未建立配对</span></div>'}
      </div>

      <div class="d-group">
        <div class="d-label">设备（${devices.length}）</div>
        ${devices.map((d) => `<div class="kv"><span class="k">${icon('phone')}${esc(d.name)}</span>
          <span class="v">${d.role === 'owner' ? pill('主设备', 'green', true) : pill('共享', 'gray', true)} ${DEV_STATUS[d.status][0]}
            <span class="sub2">${esc(d.ver)} · ${esc(d.lastSeen)}</span></span></div>`).join('')}
      </div>

      <div class="d-group">
        <div class="d-label">分项授权（时间）</div>
        ${[['位置', u.consents.location], ['设备状态', u.consents.device], ['使用情况', u.consents.usage], ['通话', u.consents.calls]].map(([k, v]) =>
          `<div class="kv"><span class="k">${k}</span><span class="v">${v ? `<span class="num">${esc(v)}</span>` : '<span class="faint">未授权</span>'}</span></div>`).join('')}
      </div>

      <div class="d-actions">
        ${u.status === 'banned'
          ? `<button class="btn ghost xs" data-act="user-unban" data-id="${u.id}">解除禁用</button>`
          : `<button class="btn ghost xs danger-text" data-act="user-ban" data-id="${u.id}">禁用账号</button>`}
        <button class="btn ghost xs" data-act="user-offline" data-id="${u.id}">强制下线所有设备</button>
        ${u.status !== 'deleted' ? `<button class="btn danger xs" data-act="deletion-by-user" data-id="${u.id}">注销并删除数据</button>` : '<span class="faint">已注销</span>'}
      </div>`);
  }

  function openDevice(id) {
    const d = devOf(id);
    if (!d) return;
    const u = uidOf(d.uid);
    openDrawer(`
      ${drawerHead(d.name, `${d.id} · ${d.role === 'owner' ? '主设备' : '共享设备'}`, 'phone', 'blue')}
      <div>${pill(DEV_STATUS[d.status][0], DEV_STATUS[d.status][1], true)} ${d.role === 'owner' ? pill('owner', 'green') : pill('companion', 'gray')}</div>

      <div class="d-group">
        <div class="d-label">设备标识（客户端当前使用的 ID）</div>
        <div class="kv"><span class="k">类型</span><span class="v">${d.idKind === 'stable' ? pill('硬件稳定 ID', 'green', true) : pill('旧随机 ID · 待迁移', 'amber', true)}</span></div>
        <div class="kv"><span class="k">device_id</span><span class="v mono" style="font-size:11px;word-break:break-all">${esc(d.did)}</span></div>
        ${d.migratedFrom ? `<div class="kv"><span class="k">迁移来源</span><span class="v mono" style="font-size:11px">${esc(d.migratedFrom)}</span></div>
          <div class="kv"><span class="k">迁移说明</span><span class="v" style="font-weight:400;font-size:11px;color:var(--ink-soft)">旧随机 UUID → 硬件稳定 ID，角色不变</span></div>` : ''}
      </div>

      <div class="d-group">
        <div class="d-label">归属与状态</div>
        <div class="kv"><span class="k">归属账号</span><span class="v">${u ? esc(u.name) + ' · ' + esc(u.account) : '—'}</span></div>
        <div class="kv"><span class="k">登记时间</span><span class="v num">${esc(d.created)}</span></div>
        <div class="kv"><span class="k">最后活跃</span><span class="v num">${esc(d.lastSeen)}<span class="sub2">${esc(d.lastSeenAgo || '')}</span></span></div>
        <div class="kv"><span class="k">客户端版本</span><span class="v num">${esc(d.ver)} · proto ${d.proto}</span></div>
        <div class="kv"><span class="k">自身定位展示</span><span class="v">${d.share ? pill('已开启', 'sky') : pill('关闭', 'gray')}</span></div>
      </div>

      <div class="d-actions">
        <button class="btn ghost xs" data-act="copy" data-v="${esc(d.did)}">复制 device_id</button>
        ${d.status === 'revoked' ? '' : `<button class="btn danger xs" data-act="device-revoke" data-id="${d.id}">撤销会话</button>`}
      </div>`);
  }

  function openPair(id) {
    const p = pairOf(id);
    if (!p) return;
    const a = uidOf(p.a), b = p.b ? uidOf(p.b) : null;
    openDrawer(`
      ${drawerHead('配对 ' + p.id, p.code, 'link', 'blue')}
      <div>${pill(PAIR_STATUS[p.status][0], PAIR_STATUS[p.status][1], true)}</div>
      <div class="d-group">
        <div class="d-label">双方</div>
        <div class="kv"><span class="k">发起方</span><span class="v">${a ? esc(a.name) + ' · ' + esc(a.account) : '—'}</span></div>
        <div class="kv"><span class="k">对方</span><span class="v">${b ? esc(b.name) + ' · ' + esc(b.account) : '等待输入配对码'}</span></div>
        <div class="kv"><span class="k">建立时间</span><span class="v num">${esc(p.created)}</span></div>
        <div class="kv"><span class="k">最近消息</span><span class="v num">${esc(p.lastMsg)}</span></div>
      </div>
      <div class="d-group">
        <div class="d-label">授权范围</div>
        ${['位置', '设备状态', '使用情况', '通话'].map((k) =>
          `<div class="kv"><span class="k">${k}</span><span class="v">${p.consents.indexOf(k) >= 0 || (k === '设备状态' && p.consents.indexOf('设备') >= 0) ? pill('已授权', 'green', true) : pill('未授权', 'gray')}</span></div>`).join('')}
      </div>
      <div class="sec-note">${icon('info')}<div>后台不能替任何一方修改授权范围；用户只能在 App 内自行调整。</div></div>
      <div class="d-actions">
        ${p.status === 'waiting' ? '' : `<button class="btn danger xs" data-act="pair-unbind" data-id="${p.id}">强制解绑</button>`}
      </div>`);
  }

  /* ---------------- 弹窗 ---------------- */
  function openModal(html) {
    $('#modal').innerHTML = html;
    $('#modal-wrap').hidden = false;
    setTimeout(() => { const t = $('#modal textarea'); if (t) t.focus(); }, 50);
  }
  function closeModal() {
    $('#modal-wrap').hidden = true;
    $('#modal').innerHTML = '';
    pendingOk = null;
  }
  let pendingOk = null;

  function ask(opts) {
    const { title, sub, body, confirmText, danger, needReason, onOk, ico } = opts;
    pendingOk = (reason) => { onOk(reason); closeModal(); };
    openModal(`
      <div class="m-top">
        <span class="m-ico ${danger ? 'red' : 'amber'}">${icon(ico || 'alert')}</span>
        <div><h3>${esc(title)}</h3><p>${esc(sub || '')}</p></div>
      </div>
      <div class="m-body">${body || ''}
        ${needReason ? `<textarea id="modal-reason" placeholder="填写理由（必填，会写入审计）"></textarea>` : ''}
      </div>
      <div class="m-btns">
        <button class="btn ghost" data-act="modal-cancel">取消</button>
        <button class="btn ${danger ? 'danger' : 'primary'}" data-act="modal-ok">${esc(confirmText || '确认')}</button>
      </div>`);
  }

  function readReason() {
    const el = $('#modal-reason');
    if (!el) return '';
    return el.value.trim();
  }

  /* ---------------- 动作 ---------------- */
  // 审计不再由前端写入：服务端在每个写接口里 INSERT admin_audit，
  // runWrite 成功后重新拉 bootstrap，前端只负责展示。
  function toast(text, err) {
    const wrap = $('#toast-wrap');
    const el = document.createElement('div');
    el.className = 'toast' + (err ? ' err' : '');
    el.innerHTML = `${icon(err ? 'alert' : 'check')}<span>${esc(text)}</span>`;
    wrap.appendChild(el);
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => { el.style.opacity = '0'; el.style.transition = 'opacity .2s'; setTimeout(() => el.remove(), 220); }, 2200);
  }

  function apply(fn) {
    fn();
    render();
  }

  /** 注销 / 删除账号的统一二次确认：理由必填，confirm=DELETE 由这里带 */
  function confirmPurge(uid, name, account) {
    ask({
      title: '执行注销并删除数据？', sub: `${name || ''} · ${account || ''}`, danger: true, needReason: true,
      body: '<b>不可撤销。</b> 立即清除该账号的全部设备会话、位置点、消息正文、手机状态、使用统计与配对关系；实时连接立即断开，账号个人字段清空。审计只保留「谁在什么时候执行了删除」，不保留内容。',
      confirmText: '确认删除',
      onOk(reason) {
        if (!reason) return;
        runWrite(`/users/${encodeURIComponent(uid)}/purge`,
          { reason, confirm: 'DELETE' }, '注销已执行，数据已删除');
      },
    });
    guardReason();
  }

  const ACTIONS = {
    nav(page) { state.page = page; state.q = ''; if (location.hash !== '#/' + page) location.hash = '#/' + page; render(); },

    async logout() {
      try { await api.logout(); } catch { /* 会话本来就可能已失效 */ }
      adminInfo = null;
      closeDrawer();
      closeModal();
      showLogin();
      const err = $('#login-err');
      if (err) err.textContent = '';
    },

    async refresh() {
      try { await loadData(); render(); toast('已刷新'); }
      catch (e) { toast(e.message || '刷新失败', true); }
    },

    'user-filter'(v) { state.userFilter = v; state.pUsers = 1; render(); },
    'device-filter'(v) { state.deviceFilter = v; state.pDevices = 1; render(); },
    'audit-filter'(v) { state.auditFilter = v; state.pAudits = 1; render(); },
    'runtime-filter'(v) { state.runtimeFilter = v; render(); },
    async 'runtime-date'(date) {
      if (!date) return;
      try {
        const r = await api.get('/runtime-health?date=' + encodeURIComponent(date));
        if (r && r.data) {
          runtimeView = r.data;
          render();
        }
      } catch (e) {
        toast(e.message || '加载历史数据失败', true);
      }
    },
    'runtime-open'(key) { openRuntimeHour(key); },
    'user-page'(v) { state.pUsers = Math.max(1, Number(v)); render(); },
    'device-page'(v) { state.pDevices = Math.max(1, Number(v)); render(); },
    'audit-page'(v) { state.pAudits = Math.max(1, Number(v)); render(); },

    'user-create'() {
      pendingOk = null;
      openModal(`
        <div class="m-top"><span class="m-ico blue">${icon('users')}</span>
          <div><h3>新增 App 账号</h3><p>创建后用户可用该账号直接登录 App，不自动登录、不签发令牌</p></div></div>
        <div class="m-body">
          <div class="m-form">
            <label class="field"><span>登录账号 <em>11 位标准手机号，或 3-64 位小写字母 / 数字 / . _ @ + -</em></span>
              <input id="nu-account" autocomplete="off" placeholder="例如 13800138000 或 whale_02" /></label>
            <label class="field"><span>昵称</span>
              <input id="nu-name" autocomplete="off" placeholder="留空则与账号相同" /></label>
            <label class="field"><span>初始密码 <em>6-72 位</em></span>
              <input id="nu-password" type="password" autocomplete="new-password" placeholder="建议 12 位以上" /></label>
            <label class="field"><span>确认密码</span>
              <input id="nu-password2" type="password" autocomplete="new-password" /></label>
            <label class="field" style="margin:0"><span>操作理由 <em>必填，写入审计</em></span>
              <textarea id="modal-reason" placeholder="例如：为新设备开通账号"></textarea></label>
          </div>
        </div>
        <div class="m-btns">
          <button class="btn ghost" data-act="modal-cancel">取消</button>
          <button class="btn primary" data-act="user-create-save">创建账号</button>
        </div>`);
    },

    async 'user-create-save'() {
      const val = (sel) => { const el = $(sel); return el ? el.value.trim() : ''; };
      const account = val('#nu-account');
      const name = val('#nu-name');
      const password = val('#nu-password');
      const password2 = val('#nu-password2');
      const reason = readReason();
      if (!/^[a-z0-9._@+-]{3,64}$/.test(account)) { toast('账号格式不对：3-64 位小写字母 / 数字 / . _ @ + -', true); return; }
      if (/^\d+$/.test(account) && !/^1[3-9]\d{9}$/.test(account)) { toast('手机号账号需为标准 11 位手机号（1[3-9] 开头）', true); return; }
      if (password.length < 6 || password.length > 72) { toast('密码需 6-72 位', true); return; }
      if (password !== password2) { toast('两次密码不一致', true); return; }
      if (reason.length < 4) { toast('请填写操作理由（至少 4 个字）', true); return; }
      await runWrite('/users/create', { account, name, password, reason }, `账号 ${account} 已创建`);
    },

    'user-open'(id) { openUser(id); },
    'device-open'(id) { openDevice(id); },
    'pair-open'(id) { openPair(id); },

    'user-ban'(id) {
      const u = uidOf(id); if (!u) return;
      ask({
        title: '禁用这个账号？', sub: u.name + ' · ' + u.account, danger: true, needReason: true,
        body: '<b>禁用后</b>：该账号所有设备立即掉线，已有令牌作废，无法重新登录。可随时解禁。',
        confirmText: '确认禁用',
        onOk(reason) {
          if (!reason) return;
          runWrite(`/users/${encodeURIComponent(id)}/ban`, { reason }, '账号已禁用，所有设备已掉线');
        },
      });
      guardReason();
    },

    'user-unban'(id) {
      const u = uidOf(id); if (!u) return;
      ask({
        title: '解除禁用？', sub: u.name,
        body: '解禁后该账号可以重新登录，历史数据不受影响。理由会写入审计。',
        needReason: true, confirmText: '解除',
        onOk(reason) {
          if (!reason) return;
          runWrite(`/users/${encodeURIComponent(id)}/unban`, { reason }, '已解除禁用');
        },
      });
      guardReason();
    },

    'user-offline'(id) {
      const u = uidOf(id); if (!u) return;
      ask({
        title: '强制下线所有设备？', sub: u.name + ' · ' + u.devices.length + ' 台', danger: true, needReason: true,
        body: '该账号全部会话会立即撤销并断开实时连接，用户需要重新登录。主设备重新登录可直接进入，共享设备需要主设备审批。',
        confirmText: '强制下线',
        onOk(reason) {
          if (!reason) return;
          runWrite(`/users/${encodeURIComponent(id)}/offline`, { reason }, '已强制下线所有设备');
        },
      });
      guardReason();
    },

    'device-revoke'(id) {
      const d = devOf(id); if (!d) return;
      ask({
        title: '撤销这台设备的会话？', sub: d.name + ' · ' + d.id, danger: true, needReason: true,
        body: '该设备令牌立即失效并断开实时连接，需要重新登录。<b>不会</b>删除它历史上传的数据。',
        confirmText: '撤销会话',
        onOk(reason) {
          if (!reason) return;
          runWrite(`/devices/${encodeURIComponent(id)}/revoke`, { reason }, '会话已撤销');
        },
      });
      guardReason();
    },

    'pair-unbind'(id) {
      const p = pairOf(id); if (!p) return;
      ask({
        title: '强制解绑这段关系？', sub: p.id + ' · ' + p.code, danger: true, needReason: true,
        body: '解绑后双方立即停止位置与状态共享，聊天停止转发；双方可在 App 内重新配对。',
        confirmText: '强制解绑',
        onOk(reason) {
          if (!reason) return;
          runWrite(`/pairs/${encodeURIComponent(id)}/unbind`, { reason }, '已解绑');
        },
      });
      guardReason();
    },

    'deletion-approve'(id) {
      const d = DATA.deletions.find((x) => x.id === id); if (!d) return;
      const u = uidOf(d.uid);
      confirmPurge(d.uid, u ? u.name : '', u ? u.account : '');
    },

    // 账号详情页：无需等 App 提交注销申请，超管可直接对任意未注销账号执行删除
    'deletion-by-user'(id) {
      const u = uidOf(id); if (!u) return;
      if (u.status === 'deleted') { toast('该账号已注销', true); return; }
      confirmPurge(u.id, u.name, u.account);
    },

    'config-edit'(key) {
      const c = DATA.config.find((x) => x.key === key); if (!c) return;
      if (c.readonly) { toast('该项由客户端常量或部署环境决定，后台只读', true); return; }
      pendingOk = null;
      openModal(`
        <div class="m-top"><span class="m-ico blue">${icon('sliders')}</span>
          <div><h3>修改「${esc(c.label)}」</h3><p>${esc(c.key)}</p></div></div>
        <div class="m-body">
          <div class="field" style="margin:0"><span>新值（${esc(c.unit)}）</span>
            <input id="cfg-value" value="${esc(c.value)}" inputmode="decimal" style="width:100%;height:42px;border-radius:12px;border:1px solid var(--line);padding:0 12px;background:#fff" />
          </div>
          <div class="mt8"></div>
          <div class="faint" style="font-size:11px">${esc(c.desc)}</div>
          <textarea id="modal-reason" placeholder="填写修改理由（必填，会写入审计）"></textarea>
        </div>
        <div class="m-btns">
          <button class="btn ghost" data-act="modal-cancel">取消</button>
          <button class="btn primary" data-act="config-save" data-key="${esc(c.key)}">保存</button>
        </div>`);
    },

    'config-save'(key) {
      const c = DATA.config.find((x) => x.key === key); if (!c) return;
      const raw = ($('#cfg-value') || {}).value;
      const v = Number(raw);
      if (!isFinite(v) || raw === '') { toast('请输入数字', true); return; }
      const reason = readReason();
      if (!reason) { toast('请填写修改理由', true); return; }
      if (c.readonly) { toast('只读配置不可修改', true); return; }
      runWrite('/config', { key, value: v, reason }, '配置已保存，服务端已生效');
    },

    'sms-config-edit'() {
      const s = DATA.sms || { enabled: false, templateCode: '', apiBase: 'https://push.spug.cc', timeoutMs: 8000, validMinutes: '10' };
      pendingOk = null;
      openModal(`
        <div class="m-top"><span class="m-ico blue">${icon('bell')}</span>
          <div><h3>短信验证码登录</h3><p>保存后立即生效，App 登录页自动出现「用短信验证码登录」</p></div></div>
        <div class="m-body">
          <div class="m-form">
            <label class="field"><span>启用状态 <em>关闭后验证码登录入口隐藏</em></span>
              <label style="display:flex; align-items:center; gap:8px; height:40px; padding:0 12px; border:1px solid var(--line); border-radius:11px; background:#fff; font-size:12.5px; cursor:pointer">
                <input id="sms-enabled" type="checkbox" ${s.enabled ? 'checked' : ''} style="width:16px; height:16px; padding:0; margin:0; accent-color:#2563EB" />
                <span>允许 App 使用「手机号 + 短信验证码」登录</span>
              </label></label>
            <label class="field"><span>短信模板编码 <em>SMS_TEMPLATE_CODE，启用时必填</em></span>
              <input id="sms-template" autocomplete="off" spellcheck="false" placeholder="短信服务商后台的模板编码" value="${esc(s.templateCode || '')}" /></label>
            <label class="field"><span>短信接口地址 <em>SMS_API_BASE</em></span>
              <input id="sms-base" autocomplete="off" spellcheck="false" placeholder="https://push.spug.cc" value="${esc(s.apiBase || 'https://push.spug.cc')}" /></label>
            <label class="field"><span>验证码有效期 <em>分钟，1-60</em></span>
              <input id="sms-valid" type="number" min="1" max="60" inputmode="numeric" value="${esc(s.validMinutes || '10')}" /></label>
            <label class="field"><span>接口超时 <em>毫秒，1000-30000</em></span>
              <input id="sms-timeout" type="number" min="1000" max="30000" step="500" inputmode="numeric" value="${esc(s.timeoutMs || 8000)}" /></label>
            <label class="field" style="margin:0"><span>操作理由 <em>必填，写入审计</em></span>
              <textarea id="modal-reason" placeholder="例如：开启手机号验证码登录"></textarea></label>
          </div>
        </div>
        <div class="m-btns">
          <button class="btn ghost" data-act="modal-cancel">取消</button>
          <button class="btn primary" data-act="sms-config-save">保存并立即生效</button>
        </div>`);
    },

    'sms-config-save'() {
      const reason = readReason();
      if (!reason) { toast('请填写修改理由', true); return; }
      const enabled = Boolean($('#sms-enabled') && $('#sms-enabled').checked);
      const templateCode = String(($('#sms-template') || {}).value || '').trim();
      const apiBase = String(($('#sms-base') || {}).value || '').trim();
      const validMinutes = Number(($('#sms-valid') || {}).value);
      const timeoutMs = Number(($('#sms-timeout') || {}).value);
      if (enabled && !templateCode) { toast('启用前请填写短信模板编码', true); return; }
      if (!Number.isInteger(validMinutes) || validMinutes < 1 || validMinutes > 60) { toast('验证码有效期需为 1-60 分钟', true); return; }
      if (!Number.isInteger(timeoutMs) || timeoutMs < 1000 || timeoutMs > 30000) { toast('接口超时需为 1000-30000 毫秒', true); return; }
      runWrite('/sms-config', { enabled, templateCode, apiBase, validMinutes, timeoutMs, reason },
        enabled ? '短信验证码登录已开启' : '短信配置已保存（验证码登录关闭）');
    },

    'toggle-dist'() {
      toast('安装包分发由部署环境变量 ENABLE_APK_DISTRIBUTION 控制，后台不可修改', true);
    },

    'toggle-force'() {
      const s = DATA.server;
      ask({
        title: s.forceUpgrade ? '取消强制升级？' : '设置强制升级？', sub: '最低支持 ' + s.minClient,
        danger: !s.forceUpgrade, needReason: true,
        body: s.forceUpgrade ? '取消后旧版本客户端可以继续使用。' : '低于最低支持版本的客户端会被告知升级并停止同步。',
        confirmText: '确认',
        onOk(reason) {
          if (!reason) return;
          runWrite('/settings', { key: 'admin.forceUpgrade', value: s.forceUpgrade ? '0' : '1', reason }, '强制升级开关已更新');
        },
      });
      guardReason();
    },

    'alert-toggle'(id) {
      const a = DATA.alerts.find((x) => x.id === id); if (!a) return;
      runWrite('/settings',
        { key: 'admin.alert.' + id, value: a.on ? '0' : '1', reason: '告警页面操作' },
        a.on ? '告警已停用' : '告警已启用');
    },

    'cleanup-run'() {
      ask({
        title: '立即执行一次清理？', sub: '按当前留存策略', needReason: true,
        body: '会删除超过 ' + DATA.config.find((c) => c.key === 'retention.days').value + ' 天的定位点。任务在服务器上异步执行。',
        confirmText: '执行',
        onOk(reason) {
          if (!reason) return;
          runWrite('/cleanup', { reason }, '清理已执行');
        },
      });
      guardReason();
    },

    'pw-rotate'() {
      ask({
        title: '轮换登录密码？', sub: '唯一管理员账号', needReason: true, danger: true,
        body: '生成新的随机密码写入服务器一次性凭据文件，<b>所有已登录会话立即失效</b>。TOTP 密钥不变。',
        confirmText: '生成新密码',
        onOk(reason) {
          if (!reason) return;
          api.post('/rotate-password', { reason }).then((r) => {
            closeModal();
            openModal(`
              <div class="m-top"><span class="m-ico amber">${icon('key')}</span>
                <div><h3>新密码（只显示这一次）</h3><p>保存到密码管理器后再关闭</p></div></div>
              <div class="m-body">
                <div class="mono" style="font-size:16px;padding:12px;border-radius:12px;background:rgba(37,99,235,.07);word-break:break-all">${esc(r.password)}</div>
                <div class="mt8"></div>
                <button class="btn ghost xs" data-act="copy" data-v="${esc(r.password)}">复制密码</button>
                <div class="faint mt8" style="font-size:11px">动态验证码仍用原来的 TOTP 密钥，不需要重新绑定验证器。</div>
              </div>
              <div class="m-btns"><button class="btn primary" data-act="logout">我已保存，返回登录</button></div>`);
          }).catch((e) => toast(e.message || '轮换失败', true));
        },
      });
      guardReason();
    },

    copy(v) {
      const done = () => toast('已复制');
      if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(v).then(done).catch(done);
      else done();
    },

    close() { closeDrawer(); },
    'modal-cancel'() { closeModal(); },
    'modal-ok'() {
      if (!pendingOk) return;
      const reason = readReason();
      const fn = pendingOk;
      fn(reason);
    },
  };

  /** 需要理由的弹窗：拦截空理由 */
  function guardReason() {
    const btn = $('#modal button[data-act="modal-ok"]');
    if (!btn) return;
    btn.addEventListener('click', (e) => {
      if (!readReason()) {
        e.stopImmediatePropagation();
        e.preventDefault();
        toast('请填写理由', true);
      }
    }, true);
  }

  /* ---------------- 事件委托 ---------------- */
  document.addEventListener('click', (e) => {
    const el = e.target.closest('[data-act]');
    if (!el) return;
    const act = el.getAttribute('data-act');
    const fn = ACTIONS[act];
    if (!fn) return;
    e.preventDefault();
    const id = el.getAttribute('data-id');
    const v = el.getAttribute('data-v');
    const key = el.getAttribute('data-key');
    if (act === 'nav') fn(el.getAttribute('data-page'));
    else if (id != null) fn(id);
    else if (v != null) fn(v);
    else if (key != null) fn(key);
    else fn();
  });

  /* 图表 hover：把鼠标位置换算成 viewBox 坐标，定位到最近的数据点 */
  document.addEventListener('mousemove', (e) => {
    const svg = e.target && e.target.closest ? e.target.closest('svg.chart') : null;
    if (!svg || !chartData || !chartData.points.length) return;
    const box = svg.parentNode;
    const tip = box && box.querySelector('.chart-tip');
    const layer = svg.querySelector('.hover-layer');
    if (!tip || !layer) return;
    const r = svg.getBoundingClientRect();
    if (!r.width) return;
    const vx = ((e.clientX - r.left) / r.width) * chartData.W;
    let i = Math.round(((vx - chartData.L) / (chartData.W - chartData.L - chartData.R)) * chartData.n);
    i = Math.max(0, Math.min(chartData.points.length - 1, i));
    const px = chartData.x(i);
    const py = chartData.y(chartData.points[i]);
    const pmy = chartData.ym(chartData.messages[i] || 0);
    layer.style.display = '';
    const ln = layer.querySelector('line');
    ln.setAttribute('x1', px); ln.setAttribute('x2', px);
    const dots = layer.querySelectorAll('circle');
    dots[0].setAttribute('cx', px); dots[0].setAttribute('cy', py);
    dots[1].setAttribute('cx', px); dots[1].setAttribute('cy', pmy);
    tip.innerHTML = `<b>${esc(chartData.labels[i])} 时</b><br><span class="tk">●</span>位置点 <b>${num(chartData.points[i])}</b><br><span class="tg">●</span>消息 <b>${num(chartData.messages[i] || 0)}</b>`;
    tip.classList.add('on');
    const cssX = (px / chartData.W) * r.width;
    tip.style.left = `${Math.max(72, Math.min(r.width - 72, cssX))}px`;
    tip.style.top = `${Math.max(52, (py / chartData.H) * r.height)}px`;
  });
  document.addEventListener('mouseout', (e) => {
    const svg = e.target && e.target.closest ? e.target.closest('svg.chart') : null;
    if (!svg || (e.relatedTarget && svg.contains(e.relatedTarget))) return;
    const tip = svg.parentNode && svg.parentNode.querySelector('.chart-tip');
    const layer = svg.querySelector('.hover-layer');
    if (tip) tip.classList.remove('on');
    if (layer) layer.style.display = 'none';
  });

  let searchTimer = null;
  document.addEventListener('input', (e) => {
    if (e.target.id !== 'global-search') return;
    state.q = e.target.value;
    // 只重绘内容区：顶栏输入框保持焦点，中文输入法不会被中途打断
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => {
      if (state.q && state.page !== 'users' && state.page !== 'devices' && state.page !== 'pairs' && state.page !== 'runtime') {
        state.page = 'users';
        location.hash = '#/users';
        return;
      }
      const fn = PAGES[state.page] || pageDashboard;
      $('#page').innerHTML = fn();
    }, 160);
  });

  $('#overlay').addEventListener('click', closeDrawer);
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') { closeModal(); closeDrawer(); }
    if (e.key === 'Enter' && !$('#modal-wrap').hidden) {
      const ok = $('#modal button[data-act="modal-ok"], #modal button[data-act="config-save"]');
      if (ok && document.activeElement && document.activeElement.tagName === 'TEXTAREA') ok.click();
    }
  });

  /* ---------------- 路由与启动 ---------------- */
  function syncRoute() {
    const hash = (location.hash || '').replace(/^#\/?/, '');
    const page = PAGES[hash] ? hash : 'dashboard';
    state.page = page;
    if ($('#app').hidden) return;
    render();
  }

  window.addEventListener('hashchange', syncRoute);

  setInterval(() => {
    const el = $('#tb-time');
    if (el) el.textContent = clock();
  }, 20000);

  initLogin();

  // 任何接口返回 401（会话过期 / 被别处登录挤掉）→ 立即退回登录页
  window.addEventListener('admin:unauthorized', () => {
    adminInfo = null;
    closeDrawer();
    closeModal();
    showLogin();
    const err = $('#login-err');
    if (err) err.textContent = '会话已失效，请重新登录';
  });

  (async function boot() {
    try {
      const r = await api.me();
      adminInfo = r.admin || null;
      updateAdminInfo(adminInfo);
      await loadData();
      showApp();
      syncRoute();
    } catch {
      showLogin();
    }
  })();
})();
