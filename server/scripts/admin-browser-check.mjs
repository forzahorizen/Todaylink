#!/usr/bin/env node
/**
 * 管理后台 · 真实浏览器登录验收
 *
 * 起隔离服务端 → 生成注入了「自动填表」脚本的页面副本 → Chrome headless
 * 提交登录 → 轮询等主框架渲染 → 截图 + dump-dom 断言。
 * 页面副本、临时 profile、临时 DB 跑完即删，不留在仓库里。
 */
import { spawn, execFileSync } from 'node:child_process';
import { createHmac } from 'node:crypto';
import Database from 'better-sqlite3';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SERVER = path.resolve(HERE, '..');
const ADMIN = path.resolve(SERVER, '..', 'admin');
const SHOTS = path.resolve(SERVER, '..', '..', '.tools', 'shots', 'admin');
const PORT = 18788;
const BASE = `http://127.0.0.1:${PORT}`;
const PASSWORD = 'Browser-Check-Pass-92ab';
const SECRET = 'JBSWY3DPEHPK3PXP';
const CHROME = 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), 'tl-admin-browser-'));
const SHELL = path.join(ADMIN, '_e2e.html');

function b32(s) {
  const a = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const c of s.toUpperCase()) { const i = a.indexOf(c); if (i >= 0) bits += i.toString(2).padStart(5, '0'); }
  const out = [];
  for (let i = 0; i + 8 <= bits.length; i += 8) out.push(parseInt(bits.slice(i, i + 8), 2));
  return Buffer.from(out);
}
function totp() {
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(Math.floor(Date.now() / 30_000)));
  const mac = createHmac('sha1', b32(SECRET)).update(msg).digest();
  const off = mac[mac.length - 1] & 0x0f;
  return String((mac.readUInt32BE(off) & 0x7fffffff) % 1_000_000).padStart(6, '0');
}

const child = spawn(process.execPath, ['dist/index.js'], {
  cwd: SERVER,
  env: {
    ...process.env,
    DB_PATH: path.join(TMP, 'todaylink.db'),
    PORT: String(PORT),
    HTTP_BIND_HOST: '127.0.0.1',
    ADMIN_WEB_DIR: ADMIN,
    ADMIN_PASSWORD: PASSWORD,
    ADMIN_TOTP_SECRET: SECRET,
    JWT_SECRET: 'browser-check-jwt-secret-'.repeat(2),
    TLS_CERT: '', TLS_KEY: '', HTTPS_PORT: '0',
    NODE_ENV: 'test',
  },
  stdio: ['ignore', 'pipe', 'pipe'],
});
let log = '';
child.stdout.on('data', (d) => { log += d; });
child.stderr.on('data', (d) => { log += d; });

async function ready() {
  for (let i = 0; i < 60; i++) {
    try { const r = await fetch(`${BASE}/api/health`, { signal: AbortSignal.timeout(1000) }); if (r.ok) return; } catch {}
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error('服务未就绪\n' + log.slice(-1500));
}

/** 造一稳定 ID + 一旧随机 ID 的设备会话，让设备页能真渲染出两种标识类型 */
function seedDevices() {
  const db = new Database(path.join(TMP, 'todaylink.db'));
  const uid = 'browser-demo-user';
  db.prepare('INSERT OR IGNORE INTO users (id, account, password_hash, name, created_at) VALUES (?,?,?,?,?)')
    .run(uid, 'browser-demo', 'x', '浏览器验收号', Date.now());
  const rows = [
    ['s1', uid, 'u9a6213194783b3eababfb089d8d9bb', 'vivo 主设备', 'owner'],
    ['s2', uid, '114d5483a5a44129', '旧共享设备', 'companion'],
  ];
  const ins = db.prepare('INSERT OR IGNORE INTO device_sessions (id,user_id,device_id,device_name,platform,role,status,created_at,last_seen_at) VALUES (?,?,?,?,?,?,?,?,?)');
  for (const [id, u, did, name, role] of rows) {
    ins.run(id, u, did, name, 'android', role, 'active', Date.now() - 86_400_000, Date.now() - 60_000);
  }
  db.close();
}

// 直接注入到页面副本：与 admin.js 同一文档，避免 iframe 的加载时序问题
const injected = `<script>
(function () {
  var PWD = ${JSON.stringify(PASSWORD)}, CODE = ${JSON.stringify(totp())};
  var errors = [];
  window.addEventListener('error', function (e) { errors.push(e.message); });
  function finish(info) {
    if (document.body.dataset.diag) return;
    document.body.dataset.diag = JSON.stringify(info);
    var pre = document.createElement('pre');
    pre.id = 'diag';
    pre.style.cssText = 'position:fixed;left:-99999px';
    pre.textContent = 'DIAGJSON' + JSON.stringify(info) + 'ENDDIAG';
    document.body.appendChild(pre);
    document.title = info.ok ? 'E2E_OK' : 'E2E_FAIL';
  }
  function inspect() {
    var app = document.getElementById('app');
    var login = document.getElementById('login');
    var sidebar = document.getElementById('sidebar');
    var page = document.getElementById('page');
    var navs = sidebar ? sidebar.querySelectorAll('[data-page]').length : 0;
    var text = page ? page.innerText : '';
    var bad = /undefined|NaN|\\[object Object\\]/.test(text);
    var errText = (document.getElementById('login-err') || {}).textContent || '';
    var ok = !!app && !app.hidden && !!login && login.hidden && navs >= 10 && text.length > 100 && !bad && !errors.length;
    return { ok: ok, appShown: !!app && !app.hidden, loginHidden: !!login && login.hidden,
      navs: navs, pageLen: text.length, bad: bad, errors: errors, errText: errText };
  }
  var PAGES = ['dashboard', 'users', 'devices', 'pairs', 'audits', 'config', 'retention', 'versions', 'alerts', 'about'];
  // 四个反馈点的专项验收：品牌块 / 图表 hover / 新增账号 / 设备标识
  function extraCheck(p) {
    var bad = [], pass = [];
    try {
      if (p === 'dashboard') {
        var lm = document.querySelector('.brand .logo-mark');
        var sub = document.querySelector('.brand > div > span');
        if (lm && getComputedStyle(lm).display === 'grid') pass.push('品牌块 logo 居中(grid)');
        else bad.push('品牌块 logo 未居中 display=' + (lm ? getComputedStyle(lm).display : 'missing'));
        if (sub && getComputedStyle(sub).display !== 'none') pass.push('品牌块副标题可见');
        else bad.push('品牌块副标题被隐藏');
        var svg = document.querySelector('svg.chart');
        if (!svg) bad.push('趋势图缺失');
        else {
          var r = svg.getBoundingClientRect();
          svg.dispatchEvent(new MouseEvent('mousemove', {
            bubbles: true, clientX: r.left + r.width * 0.55, clientY: r.top + r.height * 0.5
          }));
          var tip = document.querySelector('.chart-tip');
          var layer = svg.querySelector('.hover-layer');
          if (tip && tip.classList.contains('on') && /位置点/.test(tip.textContent)) pass.push('趋势图 hover 提示含数据');
          else bad.push('趋势图 hover 无数据提示');
          if (layer && layer.style.display !== 'none') pass.push('趋势图 hover 标线显示');
          else bad.push('趋势图 hover 标线未显示');
        }
      }
      if (p === 'users') {
        var btn = document.querySelector('[data-act="user-create"]');
        if (!btn) bad.push('账号页缺少新增账号入口');
        else {
          btn.click();
          var has = document.getElementById('nu-account') && document.getElementById('nu-password')
            && document.getElementById('nu-password2') && document.getElementById('modal-reason');
          if (has) pass.push('新增账号表单完整(账号/密码/确认/理由)');
          else bad.push('新增账号表单字段缺失');
          var cancel = document.querySelector('[data-act="modal-cancel"]');
          if (cancel) cancel.click();
        }
        // 注销删除入口：不需要 App 先提交注销申请，任意未注销账号都可执行
        var openBtn = document.querySelector('[data-act="user-open"]');
        if (!openBtn) bad.push('账号页没有可打开的账号');
        else {
          openBtn.click();
          var purgeBtn = document.querySelector('[data-act="deletion-by-user"]');
          if (purgeBtn) pass.push('账号详情可直接执行注销删除');
          else bad.push('账号详情缺少注销删除入口');
          var closeBtn = document.querySelector('[data-act="close"]');
          if (closeBtn) closeBtn.click();
        }
      }
      if (p === 'devices') {
        var note = document.querySelector('#page .sec-note');
        if (note && /客户端当前正在用的 ID/.test(note.textContent)) pass.push('设备标识说明为当前使用的 ID');
        else bad.push('设备标识说明缺失');
        var cells = document.querySelectorAll('#page .did-cell');
        if (!cells.length) bad.push('设备列表没有标识单元格');
        else {
          var kinds = Array.prototype.map.call(cells, function (c) { return c.textContent; }).join(' | ');
          if (/硬件稳定 ID/.test(kinds) && /旧随机 ID/.test(kinds)) pass.push('同时显示稳定 ID 与旧随机 ID 类型');
          else bad.push('设备标识类型未区分：' + kinds.slice(0, 120));
          var full = document.querySelector('#page .did-full');
          if (full && /^u[0-9a-f]{30}$/.test(full.textContent.trim())) pass.push('设备标识展示当前完整 ID');
          else bad.push('设备标识不是当前完整 ID');
        }
      }
    } catch (e) { bad.push(p + ' 专项检查异常: ' + e.message); }
    return { bad: bad, pass: pass };
  }
  function scanPages(base) {
    var issues = [], i = 0;
    function step() {
      if (i >= PAGES.length) {
        base.pageIssues = issues;
        base.pagesScanned = PAGES.length;
        base.ok = base.ok && issues.length === 0;
        finish(base);
        return;
      }
      var p = PAGES[i++];
      location.hash = '#/' + p;
      setTimeout(function () {
        var text = (document.getElementById('page') || {}).innerText || '';
        var bad = /undefined|NaN|\\[object Object\\]|\\bnull\\b/.test(text);
        var ex = extraCheck(p);
        base.passes = (base.passes || []).concat(ex.pass);
        if (bad || text.length < 60 || ex.bad.length) {
          issues.push({ page: p, len: text.length, bad: bad, extras: ex.bad, sample: text.slice(0, 160) });
        }
        step();
      }, 140);
    }
    step();
  }
  function start() {
    var form = document.getElementById('login-form');
    if (!form) { setTimeout(start, 50); return; }
    document.getElementById('login-password').value = PWD;
    document.getElementById('login-code').value = CODE;
    form.requestSubmit();
    var tries = 0;
    var timer = setInterval(function () {
      tries += 1;
      var info = inspect();
      if (info.ok || tries >= 120) {
        clearInterval(timer);
        if (info.ok) scanPages(info); else finish(info);
      }
    }, 100);
  }
  if (document.readyState === 'complete') start();
  else window.addEventListener('load', start);
})();
</script>`;

let result = null;
try {
  await ready();
  seedDevices();
  const html = fs.readFileSync(path.join(ADMIN, 'index.html'), 'utf8');
  fs.writeFileSync(SHELL, html.replace('</body>', injected + '\n</body>'), 'utf8');
  fs.mkdirSync(SHOTS, { recursive: true });
  const profile = path.join(TMP, 'chrome');
  const outPng = path.join(SHOTS, 'admin-logged-in.png');
  const common = [
    '--headless=new', '--disable-gpu', '--disable-extensions', '--no-first-run',
    '--no-proxy-server', '--hide-scrollbars', '--no-sandbox',
    `--user-data-dir=${profile}`, '--window-size=1600,1000',
  ];
  const dom = execFileSync(CHROME, [
    ...common, '--virtual-time-budget=15000', '--dump-dom',
    `${BASE}/admin/_e2e.html`,
  ], { encoding: 'utf8', timeout: 120_000, maxBuffer: 20 * 1024 * 1024 });
  const m = /DIAGJSON(\{.*?\})ENDDIAG/.exec(dom);
  result = m ? JSON.parse(m[1]) : { ok: false, errors: ['没有拿到 DIAG 输出'], title: (/<title>([^<]*)/.exec(dom) || [])[1] };
  // 截图单独跑一次：同一 profile 里已有 HttpOnly 会话 Cookie，页面会自动进入控制台
  execFileSync(CHROME, [
    ...common, '--virtual-time-budget=8000', `--screenshot=${outPng}`,
    `${BASE}/admin/index.html`,
  ], { encoding: 'utf8', timeout: 120_000, maxBuffer: 4 * 1024 * 1024, stdio: 'ignore' });
  console.log(JSON.stringify(result, null, 2));
  console.log('screenshot:', outPng, fs.existsSync(outPng) ? fs.statSync(outPng).size + ' bytes' : 'MISSING');
} catch (e) {
  console.error('浏览器验收异常:', e.message);
  result = { ok: false, errors: [e.message] };
} finally {
  child.kill('SIGKILL');
  try { fs.unlinkSync(SHELL); } catch {}
  await new Promise((r) => setTimeout(r, 250));
  try { fs.rmSync(TMP, { recursive: true, force: true }); } catch {}
}
console.log(result?.ok ? '\n✅ 浏览器登录与页面渲染验收通过' : '\n❌ 浏览器验收失败');
process.exit(result?.ok ? 0 : 1);
