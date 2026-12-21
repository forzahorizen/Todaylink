/* ============================================================
   TodayLink 管理后台 · 服务端 API 层
   同源 Cookie 会话 + CSRF 双提交；不保存任何凭据到 localStorage。
   ============================================================ */
(function () {
  'use strict';

  const BASE = '/api/admin';
  let csrfToken = '';

  function cookie(name) {
    const hit = document.cookie.split(';').map((s) => s.trim())
      .find((s) => s.indexOf(name + '=') === 0);
    return hit ? decodeURIComponent(hit.slice(name.length + 1)) : '';
  }

  async function request(path, options) {
    const opts = options || {};
    const method = (opts.method || 'GET').toUpperCase();
    const headers = { Accept: 'application/json' };
    if (opts.body) headers['Content-Type'] = 'application/json';
    if (method !== 'GET' && method !== 'HEAD') {
      headers['X-CSRF-Token'] = csrfToken || cookie('tl_admin_csrf');
    }
    let res;
    try {
      res = await fetch(BASE + path, {
        method,
        credentials: 'same-origin',
        headers,
        body: opts.body ? JSON.stringify(opts.body) : undefined,
      });
    } catch (e) {
      throw new Error('无法连接服务端：' + (e && e.message ? e.message : '网络错误'));
    }
    let data = {};
    try { data = await res.json(); } catch { /* 非 JSON 响应 */ }
    if (!res.ok) {
      const err = new Error(data.message || ('请求失败 HTTP ' + res.status));
      err.status = res.status;
      err.code = data.code || '';
      err.retryAfter = data.retryAfter || 0;
      // 启动时的 /me 探测本来就是「判断有没有登录」，401 不算会话失效
      if (res.status === 401 && path !== '/login' && !opts.silent401) {
        window.dispatchEvent(new CustomEvent('admin:unauthorized'));
      }
      throw err;
    }
    return data;
  }

  window.AdminApi = {
    async login(password, code) {
      const r = await request('/login', {
        method: 'POST',
        body: { account: 'admin', password, code },
      });
      csrfToken = r.csrfToken || '';
      return r;
    },
    async me() {
      const r = await request('/me', { silent401: true });
      csrfToken = r.csrfToken || '';
      return r;
    },
    logout() { return request('/logout', { method: 'POST', body: {} }); },
    bootstrap() { return request('/bootstrap'); },
    audits() { return request('/audits'); },
    get(path) { return request(path); },
    post(path, body) { return request(path, { method: 'POST', body: body || {} }); },
    get csrfToken() { return csrfToken; },
  };
})();
