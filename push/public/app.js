/* TodayLink 推送台 · Android / 鸿蒙 */
'use strict';

const $ = (id) => document.getElementById(id);
const params = new URLSearchParams(location.search);
let PLATFORM = params.get('platform') === 'harmony' ? 'harmony' : 'android';

const DEVICE_ID = (() => {
  const key = 'tl_push_device';
  let v = localStorage.getItem(key) || '';
  if (!/^[A-Za-z0-9_-]{16,128}$/.test(v)) {
    v = crypto.randomUUID().replace(/-/g, '') + crypto.randomUUID().replace(/-/g, '');
    localStorage.setItem(key, v);
  }
  return v;
})();

const state = {
  token: '',
  current: null,
  next: null,
  upload: null,
  busy: false,
};

const els = {
  certBadge: $('certBadge'), certName: $('certName'), certFp: $('certFp'),
  current: $('current'), platformPill: $('platformPill'), nextHint: $('nextHint'),
  vPrefix: $('vPrefix'), vMajor: $('vMajor'), vMinor: $('vMinor'), vPatch: $('vPatch'), vDate: $('vDate'),
  vName: $('vName'), vCode: $('vCode'), buildCmd: $('buildCmd'), copyCmd: $('copyCmd'),
  drop: $('drop'), file: $('file'), dropTitle: $('dropTitle'), dropSub: $('dropSub'), uploadHint: $('uploadHint'),
  progress: $('progress'), bar: $('bar'), pct: $('pct'), speed: $('speed'),
  uploadResult: $('uploadResult'), changelog: $('changelog'), overwrite: $('overwrite'),
  publishBtn: $('publishBtn'), publishResult: $('publishResult'),
  logBody: $('logBody'), securityList: $('securityList'), footState: $('footState'),
  lockScreen: $('lockScreen'), lockReason: $('lockReason'), lockUntil: $('lockUntil'), retryLock: $('retryLock'),
  main: $('main'), platforms: $('platforms'),
};

function esc(v) {
  return String(v ?? '').replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
  }[c]));
}
function fmtBytes(n) {
  const v = Number(n || 0);
  if (v >= 1024 * 1024) return (v / 1024 / 1024).toFixed(1) + ' MB';
  if (v >= 1024) return (v / 1024).toFixed(0) + ' KB';
  return v + ' B';
}
function fmtTime(s) {
  if (!s) return '—';
  const d = new Date(s);
  return Number.isNaN(d.getTime()) ? String(s) : d.toLocaleString('zh-CN', { hour12: false });
}
function shortHash(s) { return s ? String(s).slice(0, 12) + '…' : '—'; }
function todayYmd() {
  return new Date(Date.now() + 8 * 3600 * 1000).toISOString().slice(0, 10).replace(/-/g, '');
}
function isHarmony() { return PLATFORM === 'harmony'; }
function label() { return isHarmony() ? 'HAP' : 'APK'; }
function currentCode() { return Number(state.current?.versionCode || 0); }

function buildCommand(name, code) {
  return [
    'cd android-app',
    './gradlew assembleRelease -PVERSION_CODE=' + code + ' -PVERSION_NAME=' + name,
  ].join('\n');
}

function readVersionFields() {
  return {
    prefix: els.vPrefix.value.trim(),
    major: Number(els.vMajor.value || 0),
    minor: Number(els.vMinor.value || 0),
    patch: Number(els.vPatch.value || 0),
    date: els.vDate.value.trim(),
  };
}
function updateComputed() {
  const v = readVersionFields();
  const name = `${v.prefix}${v.major}.${v.minor}.${v.patch}.${v.date}`;
  const code = currentCode() + 1;
  els.vName.textContent = name;
  els.vCode.textContent = String(code);
  if (isHarmony()) {
    els.buildCmd.textContent = `鸿蒙：在 DevEco 里把 versionName 设为 ${name}、versionCode 设为 ${code}，打包已签名的 .hap 后上传。`;
    els.copyCmd.textContent = '复制版本信息';
  } else {
    els.buildCmd.textContent = buildCommand(name, code);
    els.copyCmd.textContent = '复制构建命令';
  }
}
function fillVersionFields(next) {
  els.vPrefix.value = next.prefix || 'v';
  els.vMajor.value = String(next.major ?? 1);
  els.vMinor.value = String(next.minor ?? 0);
  els.vPatch.value = String(next.patch ?? 0);
  els.vDate.value = next.date || todayYmd();
  updateComputed();
}

function renderCert(identity) {
  els.certBadge.classList.add('ok');
  els.certName.textContent = '证书已验证 · ' + identity.name;
  els.certFp.textContent = 'SHA1 ' + (identity.fingerprint || '').slice(0, 20) + '…';
}

function renderCurrent(cur) {
  if (!cur || !cur.versionName) {
    els.current.innerHTML = '<div class="empty">线上还没有版本清单</div>';
    return;
  }
  const harmony = isHarmony();
  const rawUrl = harmony ? cur.pkgUrl : cur.apkUrl;
  const fileName = rawUrl ? String(rawUrl).split('/').pop().split('?')[0] : '';
  const dl = fileName
    ? `/api/download?platform=${PLATFORM}&file=${encodeURIComponent(fileName)}&dt=${encodeURIComponent(DEVICE_ID)}`
    : '';
  const pkg = harmony ? cur.bundleName : cur.package;
  const api = harmony ? cur.minApiVersion : cur.minSdk;

  els.current.innerHTML = `
    <div class="kv"><span class="k">versionName</span><span class="v mono">${esc(cur.versionName)}</span></div>
    <div class="kv"><span class="k">versionCode</span><span class="v">${esc(cur.versionCode)}</span></div>
    <div class="kv"><span class="k">${harmony ? 'bundleName' : '包名'}</span><span class="v mono">${esc(pkg || '—')}</span></div>
    <div class="kv"><span class="k">${harmony ? 'minApiVersion' : 'minSdk'}</span><span class="v">${esc(api ?? '—')}</span></div>
    <div class="kv"><span class="k">包大小</span><span class="v">${esc(fmtBytes(cur.sizeBytes))}</span></div>
    <div class="kv"><span class="k">发布时间</span><span class="v">${esc(fmtTime(cur.publishedAt))}</span></div>
    <div class="kv wide"><span class="k">SHA-256</span><span class="v mono">${esc(shortHash(cur.sha256))}</span></div>
    <div class="kv wide"><span class="k">下载（需证书 + 已绑定设备）</span><span class="v mono">
      ${dl ? `<a class="dl" href="${esc(dl)}">${esc(fileName)}</a>` : '—'}
    </span></div>
  `;
}

function resultBox(el, tone, title, lines) {
  el.hidden = false;
  el.className = 'result ' + tone;
  el.innerHTML = `<h3>${esc(title)}</h3>${lines}`;
}
function clearResult(el) { el.hidden = true; el.innerHTML = ''; }

function renderUploadOk(data) {
  const a = data.apk || {};
  const bits = [
    `<p>版本 <code>${esc(a.versionName)}</code>（code ${esc(a.versionCode)}）· ${isHarmony() ? 'bundle' : '包名'} <code>${esc(a.package)}</code> · ${isHarmony() ? 'minApi' : 'minSdk'} ${esc(a.minSdk ?? '—')}</p>`,
    `<p>大小 ${esc(fmtBytes(data.sizeBytes))} · SHA-256 <code>${esc(data.sha256)}</code></p>`,
  ];
  if (data.signer) {
    bits.push(`<p>签名证书 SHA-256 <code>${esc(shortHash(data.signer))}</code></p>`);
  }
  bits.push('<p>文件已落到服务器临时区，确认无误后点「发布到线上」。</p>');
  if (data.warnings && data.warnings.length) {
    bits.push('<ul>' + data.warnings.map((w) => `<li>${esc(w)}</li>`).join('') + '</ul>');
    resultBox(els.uploadResult, 'warn', '校验通过（有提醒）', bits.join(''));
  } else {
    resultBox(els.uploadResult, 'ok', '校验通过', bits.join(''));
  }
}
function renderUploadBad(data) {
  const ps = Array.isArray(data.problems) ? data.problems : [data.message || '上传失败'];
  const expected = data.next
    ? `<p>建议版本：<code>${esc(data.next.versionName)}</code>（code ${esc(data.next.versionCode)}）</p>`
    : '';
  resultBox(els.uploadResult, 'bad', '校验不通过',
    '<ul>' + ps.map((p) => `<li>${esc(p)}</li>`).join('') + '</ul>' + expected);
}

function renderLogs(logs) {
  if (!logs || !logs.length) {
    els.logBody.innerHTML = '<tr><td colspan="8" class="empty">还没有记录</td></tr>';
    return;
  }
  els.logBody.innerHTML = logs.map((r) => {
    const result = r.result === 'ok'
      ? '<span class="tag ok">成功</span>'
      : r.result === 'reject'
        ? '<span class="tag bad">拒绝</span>'
        : r.result === 'lock'
          ? '<span class="tag bad">锁定</span>'
          : `<span class="tag gray">${esc(r.result)}</span>`;
    const action = { upload: '上传', publish: '发布', download: '下载', security: '安全' }[r.action] || r.action;
    const plat = r.platform === 'harmony' ? '鸿蒙' : 'Android';
    const msg = r.message ? `<br><small class="muted">${esc(String(r.message).slice(0, 90))}</small>` : '';
    return `<tr>
      <td class="mono">${esc(fmtTime(r.ts))}</td>
      <td>${esc(r.cert_cn || '—')}<br><small class="muted mono">${esc(r.ip || '')}</small></td>
      <td>${esc(plat)}</td>
      <td>${esc(action)}</td>
      <td class="mono">${esc(r.version_name || '—')}${r.version_code ? ' (' + esc(r.version_code) + ')' : ''}</td>
      <td>${esc(fmtBytes(r.size_bytes))}</td>
      <td class="mono">${esc(shortHash(r.sha256))}</td>
      <td>${result}${msg}</td>
    </tr>`;
  }).join('');
}

function renderSecurity(alerts) {
  if (!alerts || !alerts.length) {
    els.securityList.innerHTML = '<div class="empty">没有异常记录</div>';
    return;
  }
  els.securityList.innerHTML = alerts.map((a) => {
    const mail = a.mailed ? '<span class="tag ok">已发邮件</span>'
      : `<span class="tag warn">邮件未发${a.mail_error ? '：' + esc(a.mail_error) : ''}</span>`;
    return `<div class="alert">
      <div class="alert-top"><b>${esc(a.message || '证书告警')}</b>${mail}</div>
      <div class="alert-meta">${esc(fmtTime(a.ts))} · ${esc(a.cert_cn || '')} · ${esc(a.ip || '')}</div>
      <div class="alert-meta">新设备 ${esc(a.device_id || '—')} · 已绑定 ${esc(a.bound_device || '—')}</div>
    </div>`;
  }).join('');
}

function showLock(data) {
  const until = Number(data.lockedUntil || 0);
  els.lockReason.textContent = data.lockReason === 'device_mismatch'
    ? '检测到这张证书在另一台设备上使用，按规则立即锁定。'
    : (data.message || '该证书已被锁定。');
  els.lockUntil.textContent = until ? new Date(until).toLocaleString('zh-CN', { hour12: false }) : '—';
  els.lockScreen.hidden = false;
  els.main.style.filter = 'blur(2px)';
  els.certBadge.classList.remove('ok');
}
function hideLock() {
  els.lockScreen.hidden = true;
  els.main.style.filter = '';
}

async function api(path, opts = {}) {
  const headers = new Headers(opts.headers || {});
  headers.set('X-Device-Id', DEVICE_ID);
  const res = await fetch(path, { ...opts, headers, cache: 'no-store' });
  let data = {};
  try { data = await res.json(); } catch { /* ignore */ }
  if (res.status === 423) { showLock(data); throw new Error('LOCKED'); }
  if (res.status === 401) {
    els.certName.textContent = '证书未通过验证';
    els.certFp.textContent = '请确认已安装客户端证书';
    throw new Error('AUTH');
  }
  if (!res.ok || data.ok === false) {
    const err = new Error(data.message || `HTTP ${res.status}`);
    err.data = data;
    throw err;
  }
  return data;
}

async function loadState() {
  const data = await api(`/api/state?platform=${PLATFORM}`);
  state.token = data.token;
  state.current = data.current;
  state.next = data.next;
  renderCert(data.identity);
  renderCurrent(data.current);
  fillVersionFields(data.next);
  renderLogs(data.logs);
  renderSecurity(data.security);
  hideLock();
  els.footState.textContent = `设备 ${data.device?.id || DEVICE_ID.slice(0, 12) + '…'} · ${data.identity.name}`;
}

async function refreshLogs() {
  try {
    const data = await api(`/api/logs?limit=50&platform=${PLATFORM}`);
    renderLogs(data.logs);
  } catch { /* lock handled */ }
}
async function refreshSecurity() {
  try {
    const data = await api('/api/security');
    renderSecurity(data.security);
  } catch { /* lock handled */ }
}

function applyPlatform(p) {
  PLATFORM = p === 'harmony' ? 'harmony' : 'android';
  const harmony = isHarmony();
  document.querySelectorAll('#platforms button').forEach((b) => {
    b.classList.toggle('active', b.dataset.platform === PLATFORM);
  });
  els.platformPill.textContent = harmony ? '鸿蒙' : 'Android';
  els.uploadHint.textContent = harmony ? '只接受已签名的 .hap，上限 200 MB' : '只接受 .apk，上限 200 MB';
  els.dropTitle.textContent = harmony ? '拖入 HAP' : '拖入 APK';
  els.dropSub.textContent = harmony ? '或点击选择已签名的安装包' : '或点击选择文件';
  els.file.accept = harmony ? '.hap' : '.apk,application/vnd.android.package-archive';
  els.nextHint.textContent = harmony
    ? '五段式版本；在 DevEco 里填同样的 versionName / versionCode'
    : '按五段式生成，打包时用下面的命令';
  const q = harmony ? '?platform=harmony' : '';
  history.replaceState(null, '', location.pathname + q);
  state.upload = null;
  els.publishBtn.disabled = true;
  clearResult(els.uploadResult);
  clearResult(els.publishResult);
  loadState().catch(() => {});
}

function uploadFile(file) {
  if (state.busy) return;
  const ext = isHarmony() ? '.hap' : '.apk';
  if (!file.name.toLowerCase().endsWith(ext)) {
    resultBox(els.uploadResult, 'bad', '文件类型不对', `<p>当前是${isHarmony() ? '鸿蒙' : 'Android'}，只接受 ${ext}。</p>`);
    return;
  }
  if (file.size > 200 * 1024 * 1024) {
    resultBox(els.uploadResult, 'bad', '文件太大', '<p>上限 200 MB。</p>');
    return;
  }

  state.busy = true;
  state.upload = null;
  els.publishBtn.disabled = true;
  clearResult(els.uploadResult);
  clearResult(els.publishResult);
  els.progress.hidden = false;
  els.bar.style.width = '0%';
  els.pct.textContent = '0%';
  els.speed.textContent = `${fmtBytes(file.size)} · 准备上传`;

  const started = Date.now();
  const xhr = new XMLHttpRequest();
  xhr.open('POST', `/api/upload?platform=${PLATFORM}&channel=release`);
  xhr.setRequestHeader('X-CSRF-Token', state.token);
  xhr.setRequestHeader('X-Device-Id', DEVICE_ID);
  xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
  xhr.setRequestHeader('Content-Type', 'application/octet-stream');

  xhr.upload.onprogress = (e) => {
    if (!e.lengthComputable) return;
    const pct = Math.max(0, Math.min(100, (e.loaded / e.total) * 100));
    els.bar.style.width = pct.toFixed(1) + '%';
    els.pct.textContent = pct.toFixed(1) + '%';
    const sec = Math.max(0.2, (Date.now() - started) / 1000);
    els.speed.textContent = `${fmtBytes(e.loaded)} / ${fmtBytes(e.total)} · ${fmtBytes(e.loaded / sec)}/s`;
  };

  xhr.onload = () => {
    state.busy = false;
    els.progress.hidden = true;
    let data;
    try { data = JSON.parse(xhr.responseText || '{}'); } catch {
      resultBox(els.uploadResult, 'bad', '上传失败', `<p>服务器返回非 JSON（HTTP ${xhr.status}）。</p>`);
      return;
    }
    if (xhr.status === 423) { showLock(data); return; }
    if (data.ok) {
      state.upload = data;
      renderUploadOk(data);
      els.publishBtn.disabled = false;
    } else {
      state.upload = null;
      renderUploadBad(data);
    }
  };
  xhr.onerror = () => {
    state.busy = false;
    els.progress.hidden = true;
    resultBox(els.uploadResult, 'bad', '网络中断', '<p>上传没有完成，检查网络后重试。</p>');
  };
  xhr.send(file);
}

async function publish() {
  if (!state.upload || state.busy) return;
  const lines = els.changelog.value.split(/\r?\n/).map((s) => s.trim()).filter(Boolean).slice(0, 10);
  if (!lines.length) {
    resultBox(els.publishResult, 'bad', '缺少更新说明', '<p>至少写一条，客户端更新弹窗要用。</p>');
    return;
  }
  const u = state.upload.apk || state.upload.info;
  if (!confirm(`确认发布 ${u.versionName}（code ${u.versionCode}）到${isHarmony() ? '鸿蒙' : ' Android '}线上？`)) return;

  state.busy = true;
  els.publishBtn.disabled = true;
  clearResult(els.publishResult);
  try {
    const data = await api('/api/publish', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': state.token },
      body: JSON.stringify({ uploadId: state.upload.uploadId, changelog: lines, overwrite: els.overwrite.checked }),
    });
    const m = data.manifest;
    resultBox(els.publishResult, 'ok', '已发布',
      `<p><code>${esc(m.versionName)}</code>（code ${esc(m.versionCode)}）已写入清单。</p>
       <p><a class="dl" href="${esc(data.url)}" target="_blank" rel="noreferrer">${esc(data.url)}</a></p>
       <p>SHA-256 <code>${esc(m.sha256)}</code></p>`);
    state.upload = null;
    els.changelog.value = '';
    els.overwrite.checked = false;
    await loadState();
  } catch (err) {
    if (err.message !== 'LOCKED') {
      resultBox(els.publishResult, 'bad', '发布失败', `<p>${esc(err.message)}</p>`);
      els.publishBtn.disabled = false;
    }
  } finally {
    state.busy = false;
  }
}

/* ---------------- 事件 ---------------- */
els.drop.addEventListener('click', () => els.file.click());
els.file.addEventListener('change', () => {
  if (els.file.files && els.file.files[0]) uploadFile(els.file.files[0]);
});
['dragenter', 'dragover'].forEach((ev) => els.drop.addEventListener(ev, (e) => {
  e.preventDefault(); els.drop.classList.add('on');
}));
['dragleave', 'drop'].forEach((ev) => els.drop.addEventListener(ev, (e) => {
  e.preventDefault(); els.drop.classList.remove('on');
}));
els.drop.addEventListener('drop', (e) => {
  const f = e.dataTransfer?.files?.[0];
  if (f) uploadFile(f);
});

[els.vPrefix, els.vMajor, els.vMinor, els.vPatch, els.vDate].forEach((el) => el.addEventListener('input', updateComputed));

document.querySelectorAll('[data-bump]').forEach((btn) => btn.addEventListener('click', () => {
  const kind = btn.getAttribute('data-bump');
  let { major, minor, patch } = readVersionFields();
  if (kind === 'patch') patch += 1;
  if (kind === 'minor') { minor += 1; patch = 0; }
  if (kind === 'major') { major += 1; minor = 0; patch = 0; }
  els.vMajor.value = String(major);
  els.vMinor.value = String(minor);
  els.vPatch.value = String(patch);
  updateComputed();
}));

els.copyCmd.addEventListener('click', async () => {
  const text = els.buildCmd.textContent;
  try {
    await navigator.clipboard.writeText(text);
    els.copyCmd.textContent = '已复制';
    setTimeout(() => updateComputed(), 1200);
  } catch {
    const r = document.createRange();
    r.selectNodeContents(els.buildCmd);
    const sel = window.getSelection();
    sel.removeAllRanges();
    sel.addRange(r);
    els.copyCmd.textContent = '选中了，按 Ctrl+C';
  }
});

els.publishBtn.addEventListener('click', publish);
$('refreshLogs').addEventListener('click', refreshLogs);
$('refreshSecurity').addEventListener('click', refreshSecurity);
els.retryLock.addEventListener('click', () => loadState().catch(() => {}));
els.platforms.addEventListener('click', (e) => {
  const b = e.target.closest('button[data-platform]');
  if (b) applyPlatform(b.dataset.platform);
});

/* 初始化 */
document.querySelectorAll('#platforms button').forEach((b) => {
  b.classList.toggle('active', b.dataset.platform === PLATFORM);
});
applyPlatform(PLATFORM);
