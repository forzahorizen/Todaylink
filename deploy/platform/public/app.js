/* FinalTask / TodayLink 部署台前端（无框架，原生 ES2020） */
(function () {
  'use strict';

  const $ = (sel, root = document) => root.querySelector(sel);
  const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

  const VIEW_META = {
    overview: ['总览', '环境检测与部署进度'],
    server: ['服务端', '配置、构建并启动 TodayLink 服务端'],
    android: ['安卓端', '构建可安装的 TodayLink APK'],
    package: ['一键打包', '生成包含服务端与安卓端的 Linux 部署包'],
    deploy: ['服务器部署', '把部署包上传到 Linux 服务器并一键启动'],
  };

  const state = {
    overview: null,
    view: 'overview',
    job: null,
    selectedMode: '',
    androidVariant: 'debug',
    androidMapMode: 'auto',
    configDirty: false,
    envDirty: false,
    logLines: [],
    finishedHandled: new Set(),
    copyTimers: new Map(),
  };

  const el = {};

  // -------------------------------------------------------------------------
  // 基础
  // -------------------------------------------------------------------------
  function esc(v) {
    return String(v == null ? '' : v).replace(/[&<>"']/g, (c) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
    }[c]));
  }
  function fmtBytes(n) {
    const v = Number(n || 0);
    if (v >= 1073741824) return (v / 1073741824).toFixed(2) + ' GB';
    if (v >= 1048576) return (v / 1048576).toFixed(1) + ' MB';
    if (v >= 1024) return Math.round(v / 1024) + ' KB';
    return v + ' B';
  }
  function fmtTime(ts) {
    if (!ts) return '—';
    const d = new Date(ts);
    if (Number.isNaN(d.getTime())) return '—';
    const p = (x) => String(x).padStart(2, '0');
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
  }
  function shortHash(s) {
    return s ? String(s).slice(0, 12) + '…' : '—';
  }
  function isBusy() {
    return Boolean(state.job && state.job.status === 'running');
  }

  async function api(path, options = {}) {
    const opts = { ...options, headers: { ...(options.headers || {}) } };
    if (opts.body && typeof opts.body !== 'string') {
      opts.headers['Content-Type'] = 'application/json';
      opts.body = JSON.stringify(opts.body);
    }
    const res = await fetch(path, opts);
    let data = null;
    try { data = await res.json(); } catch (_) { /* ignore */ }
    if (!res.ok || (data && data.ok === false)) {
      throw new Error((data && (data.error || data.message)) || `请求失败（${res.status}）`);
    }
    return data;
  }

  let toastTimer = null;
  function toast(msg, type = '') {
    const t = el.toast;
    if (!t) return;
    t.textContent = msg;
    t.className = 'toast show' + (type ? ' ' + type : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { t.className = 'toast' + (type ? ' ' + type : ''); }, 3200);
  }

  async function copyText(text) {
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(text);
        return true;
      }
    } catch (_) { /* fallback */ }
    try {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      const ok = document.execCommand('copy');
      document.body.removeChild(ta);
      return ok;
    } catch (_) {
      return false;
    }
  }

  // -------------------------------------------------------------------------
  // 视图切换
  // -------------------------------------------------------------------------
  function goto(view, pushHash = true) {
    if (!VIEW_META[view]) view = 'overview';
    state.view = view;
    const meta = VIEW_META[view];
    el.pageTitle.textContent = meta[0];
    el.pageSub.textContent = meta[1];
    $$('.nav-item').forEach((b) => b.classList.toggle('active', b.dataset.view === view));
    $$('.view').forEach((v) => { v.hidden = v.dataset.view !== view; });
    if (pushHash && location.hash !== '#' + view) {
      history.replaceState(null, '', '#' + view);
    }
    const main = $('.main');
    if (main) main.scrollTop = 0;
    window.scrollTo(0, 0);
  }

  // -------------------------------------------------------------------------
  // 日志控制台
  // -------------------------------------------------------------------------
  function logClass(line) {
    const t = String(line).trim();
    if (t.startsWith('▶')) return 'step';
    if (t.startsWith('$ ')) return 'cmd';
    if (t.startsWith('✓')) return 'ok';
    if (t.startsWith('[失败]') || t.startsWith('[错误]') || t.includes('失败（退出码') || /^npm ERR!/.test(t) || /^FAILURE:/.test(t)) return 'err';
    if (t.startsWith('…') || t.startsWith('[注意]')) return 'dim';
    return '';
  }
  function appendLogLine(line) {
    const body = el.consoleBody;
    if (!body) return;
    const nearBottom = body.scrollHeight - body.scrollTop - body.clientHeight < 90;
    const div = document.createElement('div');
    div.className = ('log-line ' + logClass(line)).trim();
    div.textContent = line;
    body.appendChild(div);
    state.logLines.push(line);
    if (state.logLines.length > 2500) state.logLines.shift();
    if (body.childElementCount > 2500) body.removeChild(body.firstChild);
    if (nearBottom) body.scrollTop = body.scrollHeight;
  }
  function renderLogsFrom(lines, onlyIfMore = false) {
    if (!Array.isArray(lines)) return;
    if (onlyIfMore && lines.length <= state.logLines.length) return;
    const body = el.consoleBody;
    body.innerHTML = '';
    state.logLines = [];
    for (const line of lines.slice(-2500)) appendLogLine(line);
    body.scrollTop = body.scrollHeight;
  }
  function updateConsoleMeta(job) {
    el.console.hidden = false;
    document.body.classList.add('has-console');
    el.consoleTitle.textContent = job.title || '运行输出';
    const st = el.consoleStatus;
    if (job.status === 'running') {
      st.className = 'chip';
      st.textContent = '运行中';
      el.consoleSpinner.style.display = '';
    } else if (job.status === 'success') {
      st.className = 'chip ok';
      st.textContent = '已完成';
      el.consoleSpinner.style.display = 'none';
    } else {
      st.className = 'chip err';
      st.textContent = '失败';
      el.consoleSpinner.style.display = 'none';
    }
  }
  function handleJob(job, { logs } = {}) {
    if (!job) return;
    const isNew = !state.job || state.job.id !== job.id;
    state.job = { ...job };
    if (isNew) {
      state.logLines = [];
      el.consoleBody.innerHTML = '';
    }
    if (Array.isArray(logs) && logs.length) {
      renderLogsFrom(logs, !isNew);
    }
    updateConsoleMeta(state.job);
    updateBusy();
  }
  function onJobFinished(job) {
    if (!job || state.finishedHandled.has(job.id)) return;
    state.finishedHandled.add(job.id);
    const ok = job.status === 'success';
    if (ok) {
      if (job.type === 'package') {
        const res = job.result || {};
        toast(`部署包已生成：${res.file || ''}`, 'ok');
        const hint = $('#pkg-output-hint');
        if (hint && res.file) hint.textContent = `最新：dist-deploy/${res.file}`;
      } else if (job.type === 'android') {
        toast('APK 构建完成，可在「安卓端」下载', 'ok');
      } else if (job.type === 'server') {
        toast('服务端操作完成', 'ok');
      } else {
        toast('任务完成', 'ok');
      }
    } else {
      toast('任务失败：' + (job.error || '请查看底部日志'), 'err');
    }
    refreshOverview();
  }
  function watchJobFallback(job) {
    if (!job || !job.id) return;
    const started = Date.now();
    const timer = setInterval(async () => {
      if (Date.now() - started > 45 * 60 * 1000) { clearInterval(timer); return; }
      try {
        const r = await api('/api/jobs/active');
        const j = r.job;
        if (!j || j.id !== job.id) { if (!j) clearInterval(timer); return; }
        if (j.status !== 'running') {
          clearInterval(timer);
          handleJob(j, { logs: j.logs });
          onJobFinished(j);
        }
      } catch (_) { /* ignore */ }
    }, 1600);
  }
  function attachStartedJob(job) {
    if (!job) return;
    handleJob(job);
    watchJobFallback(job);
  }
  function initSSE() {
    if (typeof EventSource === 'undefined') return;
    const es = new EventSource('/api/events');
    es.addEventListener('hello', (ev) => {
      try {
        const d = JSON.parse(ev.data);
        if (d.activeJob) handleJob(d.activeJob, { logs: d.activeJob.logs });
      } catch (_) { /* ignore */ }
    });
    es.addEventListener('job', (ev) => {
      try {
        const job = JSON.parse(ev.data);
        handleJob(job);
        if (job.status !== 'running') onJobFinished(job);
      } catch (_) { /* ignore */ }
    });
    es.addEventListener('log', (ev) => {
      try {
        const d = JSON.parse(ev.data);
        if (state.job && state.job.id === d.jobId) appendLogLine(d.line || '');
      } catch (_) { /* ignore */ }
    });
  }

  function updateBusy() {
    const busy = isBusy();
    if (el.busyPill) el.busyPill.classList.toggle('hidden', !busy);
    $$('[data-busy-disable]').forEach((node) => {
      if (node.tagName === 'BUTTON') node.disabled = busy;
    });
  }

  // -------------------------------------------------------------------------
  // 渲染：侧边环境 & 总览
  // -------------------------------------------------------------------------
  function envTile(icon, name, status, value, sub) {
    const cls = status === 'ok' ? 'ok' : status === 'warn' ? 'warn' : status === 'bad' ? 'bad' : '';
    return `<div class="env-tile ${cls}">
      <span class="env-icon">${esc(icon)}</span>
      <div class="env-meta">
        <div class="env-name">${esc(name)}<span class="chip ${cls === 'bad' ? 'err' : cls}">${status === 'ok' ? '就绪' : status === 'warn' ? '注意' : status === 'bad' ? '缺失' : '—'}</span></div>
        <div class="env-val">${esc(value)}</div>
        <div class="env-sub">${esc(sub)}</div>
      </div>
    </div>`;
  }

  function renderSideEnv(env) {
    const setDot = (node, ok, warn) => {
      if (!node) return;
      node.className = 'dot ' + (ok ? 'ok' : warn ? 'warn' : 'err');
    };
    const nodeMajor = String(env.node.version || '').replace(/^v/, '');
    el.sideNode.textContent = nodeMajor || '—';
    setDot(el.sideNodeDot, env.node.ok, false);
    el.sideDocker.textContent = env.docker.running ? env.docker.version.split('-')[0] : env.docker.installed ? '未运行' : '未安装';
    setDot(el.sideDockerDot, env.docker.running, env.docker.installed && !env.docker.running);
    el.sideSdk.textContent = env.androidSdk.ok ? '34' : '缺失';
    setDot(el.sideSdkDot, env.androidSdk.ok, false);
  }

  function renderOverview() {
    const o = state.overview;
    if (!o) return;
    const { env, server, android, packages, project } = o;

    // hero chips
    const svrChip = $('#ov-server-chip');
    svrChip.textContent = server.running ? '运行中' : '未启动';
    svrChip.className = 'chip ' + (server.running ? 'ok' : '');
    $('#ov-server-desc').textContent = server.running
      ? `${server.mode === 'docker' ? 'Docker 容器' : 'Node.js 直接运行'} · 端口 ${server.port}`
      : 'Docker 容器或 Node.js 直接运行';

    const apkChip = $('#ov-apk-chip');
    const apks = android.apks || [];
    apkChip.textContent = apks.length ? `${apks.length} 个包` : '未构建';
    apkChip.className = 'chip ' + (apks.length ? 'ok' : '');
    if (apks.length) {
      const latest = [...apks].sort((a, b) => b.mtime - a.mtime)[0];
      $('#ov-apk-desc').textContent = `${latest.variant === 'release' ? 'Release' : 'Debug'} · ${fmtBytes(latest.size)} · ${fmtTime(latest.mtime)}`;
    } else {
      $('#ov-apk-desc').textContent = 'Debug / Release 一键构建';
    }

    const pkgChip = $('#ov-pkg-chip');
    pkgChip.textContent = packages.length ? `${packages.length} 个` : '未生成';
    pkgChip.className = 'chip ' + (packages.length ? 'ok' : '');
    if (packages.length) {
      $('#ov-pkg-desc').textContent = `${fmtBytes(packages[0].size)} · ${fmtTime(packages[0].mtime)}`;
    } else {
      $('#ov-pkg-desc').textContent = '镜像 + 源码 + APK + install.sh';
    }

    // hero actions
    const adminLink = $('#hero-admin-link');
    adminLink.href = server.urls.admin;
    adminLink.classList.toggle('disabled-link', !server.running);
    adminLink.title = server.running ? '在本机浏览器打开管理后台' : '请先启动服务端';

    // env grid
    const d = env.docker;
    const dockerStatus = d.running ? 'ok' : d.installed ? 'warn' : 'bad';
    const tiles = [
      envTile('JS', 'Node.js', env.node.ok ? 'ok' : 'bad', env.node.version, env.node.note || ''),
      envTile('npm', 'npm', env.npm.ok ? 'ok' : 'bad', env.npm.version ? 'v' + env.npm.version : '未找到', '用于安装服务端依赖'),
      envTile('DK', 'Docker', dockerStatus, d.installed ? (d.version || '已安装') : '未安装', d.running ? `Compose ${d.composeVersion || '可用'}` : d.installed ? '守护进程未运行，可改用 Node 直接运行' : '可直接用 Node.js 模式运行'),
      envTile('J', 'JDK 17–21', env.jdk.ok ? 'ok' : 'bad', env.jdk.ok ? `Java ${env.jdk.major}` : '未找到', env.jdk.ok ? env.jdk.dir : '安卓构建需要 JDK 17–21'),
      envTile('SDK', 'Android SDK 34', env.androidSdk.ok ? 'ok' : 'bad', env.androidSdk.ok ? 'SDK 34 就绪' : '未找到', env.androidSdk.dir || '需要 platforms;android-34 与 build-tools;34.x'),
      envTile('adb', 'ADB 设备', env.adb.ok ? (env.adb.devices.length ? 'ok' : 'warn') : 'bad', env.adb.ok ? `${env.adb.devices.length} 台设备` : '未找到', env.adb.ok ? (env.adb.devices.length ? env.adb.devices.join(', ') : '已安装 adb，未连接设备') : '未找到 platform-tools/adb'),
    ];
    el.envGrid.innerHTML = tiles.join('');
    $('#env-checked-at').textContent = '更新于 ' + fmtTime(Date.now());

    // server card
    const statusChip = $('#ov-server-status');
    if (server.running) {
      statusChip.textContent = '运行中';
      statusChip.className = 'chip ok';
    } else {
      statusChip.textContent = '未运行';
      statusChip.className = 'chip';
    }
    const modeText = server.mode === 'docker' ? 'Docker 容器' : server.mode === 'direct' ? 'Node.js 直接运行' : '—';
    const rows = [
      `<div class="kv"><span class="k">状态</span><span class="v"><i class="dot ${server.running ? 'ok' : ''}"></i> ${server.running ? '运行中' : '已停止'}</span></div>`,
      `<div class="kv"><span class="k">运行方式</span><span class="v">${esc(modeText)}</span></div>`,
      `<div class="kv"><span class="k">服务端口</span><span class="v mono">${esc(server.port)}</span></div>`,
      `<div class="kv"><span class="k">局域网地址</span><span class="v mono">${esc(server.urls.lan)}</span></div>`,
      `<div class="kv"><span class="k">健康检查</span><span class="v">${server.running ? `通过${server.health && server.health.version ? ' · v' + esc(server.health.version) : ''}` : '—'}</span></div>`,
      `<div class="kv"><span class="k">管理后台</span><span class="v mono">${server.running ? `<a href="${esc(server.urls.admin)}" target="_blank" rel="noopener">${esc(server.urls.admin)}</a>` : '启动后可访问'}</span></div>`,
      `<div class="kv"><span class="k">App 初始账号</span><span class="v">${o.config.envExists ? `${esc(o.config.initialUserPhone || '—')}（手机号 + 初始密码登录，密码见「服务端」页）` : '尚未生成配置'}</span></div>`,
      `<div class="kv"><span class="k">管理员凭据</span><span class="v">${o.config.envExists ? '已生成（在「服务端」页查看 / 复制）' : '尚未生成配置'}</span></div>`,
    ];
    $('#ov-server-detail').innerHTML = rows.join('');

    // project card
    const rootInfo = [
      `<div class="kv"><span class="k">项目</span><span class="v">${esc(project.name)}</span></div>`,
      `<div class="kv"><span class="k">服务端版本</span><span class="v mono">v${esc(project.serverVersion)}</span></div>`,
      `<div class="kv"><span class="k">安卓版本</span><span class="v mono">${esc(project.appVersionName || '—')}${project.appVersionCode ? ' (' + esc(project.appVersionCode) + ')' : ''}</span></div>`,
      `<div class="kv"><span class="k">开源许可证</span><span class="v">${esc(project.license)}</span></div>`,
      `<div class="kv"><span class="k">源码目录</span><span class="v mono">${esc(project.root)}</span></div>`,
      `<div class="kv"><span class="k">本机局域网 IP</span><span class="v mono">${esc(o.lanIp)}</span></div>`,
    ];
    $('#ov-project-detail').innerHTML = rootInfo.join('');
  }

  // -------------------------------------------------------------------------
  // 渲染：服务端
  // -------------------------------------------------------------------------
  const SECRET_FIELDS = [
    ['adminPassword', '管理员密码'],
    ['adminTotpSecret', 'TOTP 密钥'],
    ['initialUserPassword', 'App 初始密码'],
    ['jwtSecret', 'JWT 签名密钥'],
    ['dataKey', 'DATA_KEY 字段加密密钥'],
  ];

  function showOneTimeSecrets(secrets, title) {
    const entries = Object.entries(secrets || {}).filter(([, v]) => v);
    if (!entries.length) return;
    const labels = Object.fromEntries(SECRET_FIELDS);
    const lines = entries.map(([k, v]) => `${labels[k] || k}：${v}`);
    window.alert(`${title}\n\n以下密钥只在本次显示，请立即保存到安全位置：\n\n${lines.join('\n')}`);
  }

  function fillConfig(cfg) {
    el.cfgPort.value = cfg.port || 8787;
    el.cfgRetention.value = cfg.retentionDays || 30;
    el.cfgRegister.checked = Boolean(cfg.allowRegistration);
    el.cfgSmsEnabled.checked = Boolean(cfg.smsEnabled);
    el.cfgSmsTemplate.value = cfg.smsTemplateCode || '';
    el.cfgSmsBase.value = cfg.smsApiBase || 'https://push.spug.cc';
    el.cfgSmsValid.value = cfg.smsValidMinutes || 10;
    updateSmsLabels(cfg);
    el.cfgInitialPhone.value = cfg.initialUserPhone || '13800138000';
    const secretInputs = [
      [el.cfgAdminPass, 'adminPassword'],
      [el.cfgTotp, 'adminTotpSecret'],
      [el.cfgInitialPass, 'initialUserPassword'],
      [el.cfgJwt, 'jwtSecret'],
      [el.cfgDataKey, 'dataKey'],
    ];
    const metas = cfg.secrets || {};
    for (const [input, key] of secretInputs) {
      const meta = metas[key] || {};
      input.value = '';
      input.placeholder = meta.configured
        ? `已配置（指纹 ${meta.fingerprint}），留空不修改`
        : '未配置（保存时自动生成）';
    }
    el.cfgRegisterLabel.textContent = el.cfgRegister.checked ? '允许新用户注册' : '关闭公开注册（仅管理员开通）';
    const chip = $('#cfg-saved-chip');
    chip.textContent = cfg.envExists ? '已保存' : '未生成（保存时自动生成密钥）';
    chip.className = 'chip ' + (cfg.envExists ? 'ok' : 'warn');
  }

  function updateSmsLabels(cfg) {
    if (!el.cfgSmsEnabledLabel) return;
    const on = el.cfgSmsEnabled.checked;
    const hasCode = Boolean((el.cfgSmsTemplate.value || '').trim());
    el.cfgSmsEnabledLabel.textContent = !on
      ? '关闭（仅账号密码登录）'
      : (hasCode ? '已开启 · App 可用短信验证码登录' : '已开启 · 还需填写模板编码');
  }

  function renderServer() {
    const o = state.overview;
    if (!o) return;
    const { env, server } = o;

    // 选择默认模式
    if (!state.selectedMode) {
      state.selectedMode = server.mode || server.savedMode || (env.docker.running ? 'docker' : 'direct');
    }
    $$('#mode-grid .mode-card').forEach((card) => {
      card.classList.toggle('selected', card.dataset.mode === state.selectedMode);
    });

    const d = env.docker;
    const md = $('#mode-docker-status');
    if (d.running && d.compose) {
      md.className = 'mode-status ok';
      md.textContent = `Docker ${d.version} · Compose ${d.composeVersion || '可用'}`;
    } else if (d.installed && !d.running) {
      md.className = 'mode-status warn';
      md.textContent = 'Docker 已安装，但守护进程未运行';
    } else if (d.running && !d.compose) {
      md.className = 'mode-status warn';
      md.textContent = 'Docker 运行中，但缺少 Compose 插件';
    } else {
      md.className = 'mode-status err';
      md.textContent = '未安装 Docker（可改用 Node.js 直接运行）';
    }
    const md2 = $('#mode-direct-status');
    if (env.node.ok) {
      md2.className = 'mode-status ok';
      md2.textContent = `当前 Node ${env.node.version} · npm ${env.npm.version || '—'}`;
    } else {
      md2.className = 'mode-status err';
      md2.textContent = '需要 Node.js 20/22';
    }

    // 状态行
    const dot = el.svStateDot;
    const text = el.svStateText;
    if (server.running) {
      dot.className = 'dot ok';
      const modeLabel = server.mode === 'docker' ? 'Docker 容器' : 'Node.js 直接运行';
      text.textContent = `运行中 · ${modeLabel} · 端口 ${server.port}${server.health && server.health.version ? ' · v' + server.health.version : ''}`;
    } else if (server.processUp) {
      dot.className = 'dot warn';
      text.textContent = '进程存在但健康检查未通过';
    } else {
      dot.className = 'dot';
      text.textContent = server.savedMode ? '已停止（上次使用 ' + (server.savedMode === 'docker' ? 'Docker' : '直接运行') + ' 模式）' : '未启动';
    }

    const parts = [];
    if (server.running) {
      parts.push(`<span>局域网地址 <b class="mono">${esc(server.urls.lan)}</b></span>`);
      parts.push(`<span>健康检查 <b>通过</b></span>`);
      parts.push(`<span>管理后台 <a href="${esc(server.urls.admin)}" target="_blank" rel="noopener" class="mono">${esc(server.urls.admin)}</a></span>`);
    } else {
      parts.push('<span>点击「构建并启动」后，会自动生成配置并等待健康检查通过</span>');
    }
    parts.push(`<span>配置文件 <b class="mono">server/.env</b></span>`);
    el.svInfoStrip.innerHTML = parts.join('');

    // 配置表单
    if (!state.configDirty) fillConfig(o.config);
  }

  // -------------------------------------------------------------------------
  // 渲染：安卓端
  // -------------------------------------------------------------------------
  function renderAndroid() {
    const o = state.overview;
    if (!o) return;
    const { env, android, settings } = o;

    $('#and-version-chip').textContent = `${android.version.name || '—'}${android.version.code ? ' · code ' + android.version.code : ''}`;

    // 构建环境
    if (!state.envDirty) {
      el.andJdkDir.value = settings.jdkDir || (env.jdk.ok ? env.jdk.dir : '') || '';
      el.andSdkDir.value = settings.androidSdkDir || (env.androidSdk.ok ? env.androidSdk.dir : '') || '';
      el.andGradleHome.value = settings.gradleUserHome || '';
      el.andAmapKey.value = settings.amapKey || '';
      el.andAmapWebKey.value = settings.amapWebKey || '';
      state.androidMapMode = settings.mapMode || 'auto';
    }
    const rows = [];
    rows.push(`<div class="env-mini-row"><i class="dot ${env.jdk.ok ? 'ok' : 'err'}"></i><b>JDK</b> ${env.jdk.ok ? `Java ${env.jdk.major} 就绪` : '未找到可用的 JDK 17–21'} <code>${esc(env.jdk.ok ? env.jdk.dir : '')}</code></div>`);
    rows.push(`<div class="env-mini-row"><i class="dot ${env.androidSdk.ok ? 'ok' : 'err'}"></i><b>Android SDK</b> ${env.androidSdk.ok ? 'SDK 34 就绪' : '未找到完整 SDK 34'} <code>${esc(env.androidSdk.ok ? env.androidSdk.dir : '')}</code></div>`);
    rows.push(`<div class="env-mini-row"><i class="dot ${env.adb.devices.length ? 'ok' : env.adb.ok ? 'warn' : 'err'}"></i><b>ADB</b> ${env.adb.ok ? (env.adb.devices.length ? '已连接：' + esc(env.adb.devices.join(', ')) : '已就绪，未连接设备') : '未找到 adb'}</div>`);
    el.andEnvMini.innerHTML = rows.join('');

    // 变体
    $$('#and-variant .seg-btn').forEach((b) => b.classList.toggle('active', b.dataset.variant === state.androidVariant));
    $('#and-variant-hint').textContent = state.androidVariant === 'release'
      ? 'Release 正式包：首次构建会自动生成签名密钥并提示备份，适合分发给最终用户。'
      : 'Debug 调试包：允许 HTTP 明文连接，适合局域网自用与测试。';
    $('#and-release-note').hidden = state.androidVariant !== 'release';

    // 地图构建方式
    $$('#and-map-mode .seg-btn').forEach((b) => b.classList.toggle('active', b.dataset.mapMode === state.androidMapMode));
    const hasAmapKey = el.andAmapKey.value.trim().length > 0;
    let mapHint = hasAmapKey
      ? '自动：已填写 AMAP_KEY，构建前会校验平台与可调用性；通过后构建完整地图包，校验失败则降级为轻量包。'
      : '自动：未填写 AMAP_KEY 时构建无地图轻量包；填写可调用的 Key 后自动构建完整地图包。';
    if (state.androidMapMode === 'full') {
      mapHint = hasAmapKey
        ? '全量展示：构建前校验 AMAP_KEY，通过后打包地图 SDK、定位与地图界面；校验失败会中止构建。'
        : '全量展示需要填写 AMAP_KEY；未填写时构建会报错。';
    } else if (state.androidMapMode === 'lite') {
      mapHint = '轻量化：即使已经填写 AMAP_KEY，也不打包地图 SDK、不申请定位权限；之后可随时切回全量重新构建。';
    }
    $('#and-map-mode-hint').textContent = mapHint;

    // 设备
    $('#and-devices').textContent = env.adb.ok
      ? (env.adb.devices.length ? `已连接 ${env.adb.devices.length} 台设备` : 'adb 已就绪，未检测到设备')
      : 'adb 不可用';

    // 产物
    const apks = android.apks || [];
    if (!apks.length) {
      el.apkList.innerHTML = '<div class="empty-state">还没有构建产物。选择类型后点击左侧「开始构建 APK」。</div>';
    } else {
      el.apkList.innerHTML = apks.map((a) => {
        const canInstall = env.adb.ok && env.adb.devices.length > 0;
        return `<div class="item-card">
          <span class="item-icon"><svg viewBox="0 0 24 24"><rect x="6" y="3" width="12" height="18" rx="2.5"/><path d="M10 18h4"/></svg></span>
          <div class="item-main">
            <div class="item-title">${esc(a.name)}
              <span class="chip ${a.variant === 'release' ? 'teal' : 'plain'}">${a.variant === 'release' ? 'Release' : 'Debug'}</span>
            </div>
            <div class="item-sub">${esc(fmtBytes(a.size))} · 构建于 ${esc(fmtTime(a.mtime))}</div>
          </div>
          <div class="item-actions">
            <a class="btn small" href="${esc(a.url)}" download>下载 APK</a>
            <button class="btn small ghost" data-install="${esc(a.variant)}" ${canInstall ? '' : 'disabled title="未检测到已连接设备"'}>安装到设备</button>
            <button class="btn small ghost" data-install="${esc(a.variant)}" data-uninstall="1" ${canInstall ? '' : 'disabled title="未检测到已连接设备"'}>卸载旧版并安装</button>
          </div>
        </div>`;
      }).join('');
    }
  }

  // -------------------------------------------------------------------------
  // 渲染：打包 & 服务器部署
  // -------------------------------------------------------------------------
  function renderPackage() {
    const o = state.overview;
    if (!o) return;
    const packages = o.packages || [];
    $('#pkg-count').textContent = packages.length + ' 个';
    if (!packages.length) {
      el.pkgList.innerHTML = '<div class="empty-state">还没有部署包。设置左侧选项后点击「生成部署包」。</div>';
      return;
    }
    el.pkgList.innerHTML = packages.map((p) => `<div class="item-card">
      <span class="item-icon"><svg viewBox="0 0 24 24"><path d="M12 3 4 7.5v9L12 21l8-4.5v-9L12 3Zm0 0v9m0 0 8-4.5M12 12 4 7.5"/></svg></span>
      <div class="item-main">
        <div class="item-title">${esc(p.file)}</div>
        <div class="item-sub">${esc(fmtBytes(p.size))} · ${esc(fmtTime(p.mtime))}${p.sha256 ? ' · SHA-256 ' + esc(shortHash(p.sha256)) : ''}</div>
      </div>
      <div class="item-actions">
        <a class="btn small" href="${esc(p.url)}" download>下载</a>
        <button class="btn small ghost" data-goto="deploy">去服务器部署</button>
      </div>
    </div>`).join('');
  }

  function renderDeploy() {
    const o = state.overview;
    if (!o) return;
    const packages = o.packages || [];
    const sel = el.depPackage;
    const prev = sel.value;
    if (!packages.length) {
      sel.innerHTML = '<option value="">（请先生成部署包）</option>';
    } else {
      sel.innerHTML = packages.map((p) => `<option value="${esc(p.file)}">${esc(p.file)}</option>`).join('');
      if (prev && packages.some((p) => p.file === prev)) sel.value = prev;
      else sel.value = packages[0].file;
    }

    const host = el.depHost.value.trim() || '<服务器IP>';
    const user = el.depUser.value.trim() || 'root';
    const sshPort = el.depPort.value.trim() || '22';
    const dir = el.depDir.value.trim() || '/opt/finaltask';
    const svcPort = el.depSvcPort.value.trim() || '8787';
    const pkg = sel.value || '<部署包>.tar.gz';

    $('#cmd-upload').textContent = `scp -P ${sshPort} "${pkg}" ${user}@${host}:/tmp/`;
    $('#cmd-install').textContent = [
      `ssh -p ${sshPort} ${user}@${host}`,
      `sudo mkdir -p "${dir}"`,
      `sudo tar -xzf "/tmp/${pkg}" -C "${dir}" --strip-components=1`,
      `cd "${dir}" && sudo bash install.sh --port ${svcPort}`,
    ].join('\n');
    $('#cmd-tunnel').textContent = [
      `ssh -p ${sshPort} -L 18443:127.0.0.1:18443 ${user}@${host}`,
      '# 然后浏览器打开：https://127.0.0.1:18443/admin',
      '# 首次访问会提示自签名证书不受信任，选择「高级 → 继续前往」即可',
      '# 管理员账号 admin，初始密码 / TOTP 密钥见 install.sh 输出或 .env',
    ].join('\n');
    $('#dep-port-echo').textContent = svcPort;
  }

  function renderAll() {
    const o = state.overview;
    if (!o) return;
    renderSideEnv(o.env);
    renderOverview();
    renderServer();
    renderAndroid();
    renderPackage();
    renderDeploy();
    updateBusy();
  }

  async function refreshOverview(showErr = false) {
    try {
      const data = await api('/api/overview');
      state.overview = data;
      renderAll();
      if (data.activeJob) {
        handleJob(data.activeJob, { logs: data.activeJob.logs });
      }
      return data;
    } catch (e) {
      if (showErr) toast('无法连接部署平台：' + e.message, 'err');
      return null;
    }
  }

  // -------------------------------------------------------------------------
  // 行为
  // -------------------------------------------------------------------------
  async function startServerAction(action) {
    try {
      const res = await api('/api/server/action', { method: 'POST', body: { action, mode: state.selectedMode } });
      attachStartedJob(res.job);
      toast(action === 'deploy' ? '已开始部署服务端' : action === 'restart' ? '已开始重启服务端' : '已开始停止服务端');
    } catch (e) {
      toast(e.message, 'err');
    }
  }

  async function startAndroidBuild() {
    const variant = state.androidVariant;
    try {
      const res = await api('/api/android/build', {
        method: 'POST',
        body: {
          variant,
          mapMode: state.androidMapMode,
          amapKey: el.andAmapKey.value.trim(),
          amapWebKey: el.andAmapWebKey.value.trim(),
          jdkDir: el.andJdkDir.value.trim(),
          androidSdkDir: el.andSdkDir.value.trim(),
          gradleUserHome: el.andGradleHome.value.trim(),
        },
      });
      state.envDirty = false;
      attachStartedJob(res.job);
      toast(`已开始构建 ${variant === 'release' ? 'Release' : 'Debug'} APK`);
    } catch (e) {
      toast(e.message, 'err');
    }
  }

  async function startPackage() {
    try {
      const res = await api('/api/package', {
        method: 'POST',
        body: {
          includeImage: el.pkgImage.checked,
          includeSource: el.pkgSource.checked,
          apkVariant: el.pkgApkVariant.value,
        },
      });
      attachStartedJob(res.job);
      toast('已开始生成部署包');
    } catch (e) {
      toast(e.message, 'err');
    }
  }

  async function saveConfig() {
    try {
      const body = {
        port: Number(el.cfgPort.value),
        retentionDays: Number(el.cfgRetention.value),
        allowRegistration: el.cfgRegister.checked,
        smsEnabled: el.cfgSmsEnabled.checked,
        smsTemplateCode: el.cfgSmsTemplate.value.trim(),
        smsApiBase: el.cfgSmsBase.value.trim(),
        smsValidMinutes: Number(el.cfgSmsValid.value),
        initialUserPhone: el.cfgInitialPhone.value.trim(),
      };
      for (const [input, key] of [
        [el.cfgAdminPass, 'adminPassword'],
        [el.cfgTotp, 'adminTotpSecret'],
        [el.cfgInitialPass, 'initialUserPassword'],
        [el.cfgJwt, 'jwtSecret'],
        [el.cfgDataKey, 'dataKey'],
      ]) {
        const val = input.value.trim();
        if (val) body[key] = val; // 空 = 保留服务器上已有密钥，避免误清空
      }
      const res = await api('/api/server/config', {
        method: 'POST',
        body,
      });
      state.configDirty = false;
      if (state.overview) state.overview.config = res.config;
      fillConfig(res.config);
      renderServer();
      renderOverview();
      const extra = res.generated && res.generated.filter((k) => ['JWT_SECRET', 'DATA_KEY', 'ADMIN_PASSWORD', 'ADMIN_TOTP_SECRET', 'INITIAL_USER_PASSWORD'].includes(k));
      showOneTimeSecrets(res.oneTimeSecrets, '已生成服务端密钥');
      toast(extra && extra.length ? '配置已保存（已自动生成缺失的密钥）' : '配置已保存', 'ok');
    } catch (e) {
      toast(e.message, 'err');
    }
  }

  async function regenerateConfig() {
    const ok = window.confirm('将重新生成管理员密码、TOTP 密钥、JWT 密钥与 DATA_KEY。\n\n注意：修改 DATA_KEY 后，历史加密消息 / 备忘录将无法解密；所有用户需要重新登录。\n建议先备份 server/.env 与 server/data/。\n\n确定继续？');
    if (!ok) return;
    try {
      const res = await api('/api/server/config/regenerate', { method: 'POST', body: { scope: 'all' } });
      state.configDirty = false;
      if (state.overview) state.overview.config = res.config;
      fillConfig(res.config);
      showOneTimeSecrets(res.oneTimeSecrets, '已重新生成全部密钥');
      toast('已重新生成全部密钥，重启服务端后生效', 'ok');
    } catch (e) {
      toast(e.message, 'err');
    }
  }

  async function saveAndroidEnv() {
    try {
      const res = await api('/api/settings', {
        method: 'POST',
        body: {
          jdkDir: el.andJdkDir.value.trim(),
          androidSdkDir: el.andSdkDir.value.trim(),
          gradleUserHome: el.andGradleHome.value.trim(),
          amapKey: el.andAmapKey.value.trim(),
          amapWebKey: el.andAmapWebKey.value.trim(),
          mapMode: state.androidMapMode,
        },
      });
      state.envDirty = false;
      if (state.overview) {
        state.overview.env = res.env;
        state.overview.settings = res.settings;
      }
      renderAll();
      const ok = res.env.jdk.ok && res.env.androidSdk.ok;
      toast(ok ? '构建环境已就绪' : '已保存，但 JDK 或 Android SDK 仍未就绪', ok ? 'ok' : 'err');
    } catch (e) {
      toast(e.message, 'err');
    }
  }

  async function installApk(variant, uninstallFirst = false) {
    try {
      const res = await api('/api/android/install', { method: 'POST', body: { variant, uninstallFirst } });
      attachStartedJob(res.job);
      toast(uninstallFirst ? '已开始卸载旧版并安装 APK' : '已开始安装 APK 到设备');
    } catch (e) {
      toast(e.message, 'err');
    }
  }

  // -------------------------------------------------------------------------
  // 事件绑定
  // -------------------------------------------------------------------------
  function bindEvents() {
    $$('.nav-item').forEach((b) => b.addEventListener('click', () => goto(b.dataset.view)));
    document.addEventListener('click', (ev) => {
      const gotoEl = ev.target.closest('[data-goto]');
      if (gotoEl) { goto(gotoEl.dataset.goto); return; }
      const installBtn = ev.target.closest('[data-install]');
      if (installBtn) {
        const uninstallFirst = installBtn.dataset.uninstall === '1';
        if (uninstallFirst && !window.confirm('将先卸载设备上的 com.todaylink.app（不同签名的旧版本），这会清空该应用在设备上的数据，然后再安装当前 APK。\n\n继续？')) return;
        installApk(installBtn.dataset.install, uninstallFirst);
        return;
      }
      const copyBtn = ev.target.closest('[data-copy]');
      if (copyBtn) {
        const target = $('#' + copyBtn.dataset.copy);
        copyText(target ? target.textContent : '').then((ok) => {
          if (!ok) { toast('复制失败，请手动选择文本复制', 'err'); return; }
          const prev = copyBtn.textContent;
          copyBtn.textContent = '已复制';
          copyBtn.classList.add('copied');
          setTimeout(() => { copyBtn.textContent = prev; copyBtn.classList.remove('copied'); }, 1400);
        });
        return;
      }
      const eye = ev.target.closest('.eye');
      if (eye) {
        const input = $('#' + eye.dataset.eye);
        if (!input) return;
        const show = input.type === 'password';
        input.type = show ? 'text' : 'password';
        eye.textContent = show ? '隐藏' : '显示';
      }
    });

    el.btnRefresh.addEventListener('click', async () => {
      await refreshOverview(true);
      toast('状态已刷新');
    });

    // overview
    el.btnQuickDeploy.addEventListener('click', async () => {
      if (isBusy()) return;
      const env = state.overview && state.overview.env;
      const mode = env && env.docker.running && env.docker.compose ? 'docker' : 'direct';
      state.selectedMode = mode;
      renderServer();
      await startServerAction('deploy');
    });

    // server
    $('#mode-grid').addEventListener('click', (ev) => {
      const card = ev.target.closest('.mode-card');
      if (!card) return;
      state.selectedMode = card.dataset.mode;
      renderServer();
    });
    $('#btn-server-deploy').addEventListener('click', () => startServerAction('deploy'));
    $('#btn-server-restart').addEventListener('click', () => startServerAction('restart'));
    $('#btn-server-stop').addEventListener('click', () => startServerAction('stop'));
    $('#btn-server-health').addEventListener('click', async () => {
      try {
        const r = await api('/api/server/health', { method: 'POST', body: {} });
        const ok = r.health && r.health.ok;
        toast(ok ? `健康检查通过${r.health.data && r.health.data.version ? ' · v' + r.health.data.version : ''}` : '健康检查未通过（服务端未运行？）', ok ? 'ok' : 'err');
      } catch (e) {
        toast(e.message, 'err');
      }
    });
    const markConfigDirty = () => {
      state.configDirty = true;
      const chip = $('#cfg-saved-chip');
      chip.textContent = '未保存';
      chip.className = 'chip warn';
    };
    $('#config-form').addEventListener('input', markConfigDirty);
    $('#config-form').addEventListener('change', () => {
      el.cfgRegisterLabel.textContent = el.cfgRegister.checked ? '允许新用户注册' : '关闭公开注册（仅管理员开通）';
      updateSmsLabels();
    });
    $('#config-form').addEventListener('input', () => updateSmsLabels());
    $('#btn-save-config').addEventListener('click', saveConfig);
    $('#btn-regen-config').addEventListener('click', regenerateConfig);

    // android
    $('#and-variant').addEventListener('click', (ev) => {
      const btn = ev.target.closest('.seg-btn');
      if (!btn) return;
      state.androidVariant = btn.dataset.variant;
      renderAndroid();
    });
    $('#and-map-mode').addEventListener('click', (ev) => {
      const btn = ev.target.closest('.seg-btn');
      if (!btn) return;
      state.androidMapMode = btn.dataset.mapMode;
      state.envDirty = true;
      renderAndroid();
    });
    [el.andJdkDir, el.andSdkDir, el.andGradleHome, el.andAmapKey, el.andAmapWebKey]
      .forEach((inp) => inp.addEventListener('input', () => { state.envDirty = true; }));
    $('#btn-save-android-env').addEventListener('click', saveAndroidEnv);
    $('#btn-build-apk').addEventListener('click', startAndroidBuild);

    // package
    $('#btn-package').addEventListener('click', startPackage);

    // deploy
    [el.depHost, el.depUser, el.depPort, el.depDir, el.depSvcPort].forEach((inp) => inp.addEventListener('input', renderDeploy));
    el.depPackage.addEventListener('change', renderDeploy);

    // console
    el.consoleExpand.addEventListener('click', () => {
      const expanded = document.body.classList.toggle('console-expanded');
      el.consoleExpand.textContent = expanded ? '还原' : '放大';
    });
    el.consoleCopy.addEventListener('click', async () => {
      const ok = await copyText(state.logLines.join('\n'));
      toast(ok ? '日志已复制' : '复制失败', ok ? 'ok' : 'err');
    });
    el.consoleClose.addEventListener('click', () => {
      el.console.hidden = true;
      document.body.classList.remove('has-console', 'console-expanded');
    });

    window.addEventListener('hashchange', () => {
      const v = location.hash.replace('#', '');
      if (VIEW_META[v] && v !== state.view) goto(v, false);
    });
  }

  function cacheElements() {
    el.pageTitle = $('#page-title');
    el.pageSub = $('#page-sub');
    el.busyPill = $('#busy-pill');
    el.btnRefresh = $('#btn-refresh');
    el.sideNodeDot = $('#side-node-dot');
    el.sideNode = $('#side-node');
    el.sideDockerDot = $('#side-docker-dot');
    el.sideDocker = $('#side-docker');
    el.sideSdkDot = $('#side-sdk-dot');
    el.sideSdk = $('#side-sdk');
    el.envGrid = $('#env-grid');
    el.toast = $('#toast');
    el.btnQuickDeploy = $('#btn-quick-deploy');

    el.svStateDot = $('#sv-state-dot');
    el.svStateText = $('#sv-state-text');
    el.svInfoStrip = $('#sv-info-strip');
    el.cfgPort = $('#cfg-port');
    el.cfgRetention = $('#cfg-retention');
    el.cfgRegister = $('#cfg-register');
    el.cfgRegisterLabel = $('#cfg-register-label');
    el.cfgSmsEnabled = $('#cfg-sms-enabled');
    el.cfgSmsEnabledLabel = $('#cfg-sms-enabled-label');
    el.cfgSmsTemplate = $('#cfg-sms-template');
    el.cfgSmsBase = $('#cfg-sms-base');
    el.cfgSmsValid = $('#cfg-sms-valid');
    el.cfgAdminPass = $('#cfg-admin-pass');
    el.cfgTotp = $('#cfg-totp');
    el.cfgInitialPhone = $('#cfg-initial-phone');
    el.cfgInitialPass = $('#cfg-initial-pass');
    el.cfgJwt = $('#cfg-jwt');
    el.cfgDataKey = $('#cfg-data-key');

    el.andJdkDir = $('#and-jdk-dir');
    el.andSdkDir = $('#and-sdk-dir');
    el.andGradleHome = $('#and-gradle-home');
    el.andAmapKey = $('#and-amap-key');
    el.andAmapWebKey = $('#and-amap-web-key');
    el.andEnvMini = $('#and-env-mini');
    el.apkList = $('#apk-list');

    el.pkgImage = $('#pkg-image');
    el.pkgSource = $('#pkg-source');
    el.pkgApkVariant = $('#pkg-apk-variant');
    el.pkgList = $('#pkg-list');

    el.depHost = $('#dep-host');
    el.depUser = $('#dep-user');
    el.depPort = $('#dep-port');
    el.depDir = $('#dep-dir');
    el.depSvcPort = $('#dep-svc-port');
    el.depPackage = $('#dep-package');

    el.console = $('#console');
    el.consoleTitle = $('#console-title');
    el.consoleStatus = $('#console-status');
    el.consoleSpinner = $('#console-spinner');
    el.consoleBody = $('#console-body');
    el.consoleExpand = $('#console-expand');
    el.consoleCopy = $('#console-copy');
    el.consoleClose = $('#console-close');
  }

  async function init() {
    cacheElements();
    bindEvents();
    initSSE();
    const initialView = location.hash.replace('#', '');
    goto(VIEW_META[initialView] ? initialView : 'overview', false);
    await refreshOverview(true);
    // 初次加载后同步一次渲染（配置/探活结果）
    renderAll();
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
