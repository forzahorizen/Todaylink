/**
 * 相册库接口回归（上传 / 列表 / 详情 / 去重 / 双方确认删除 / 记录 / 浏览 / 引用）
 *
 * 跑法（先起一个临时库的服务端，别对着生产跑）：
 *
 *   cd server
 *   node node_modules/typescript/bin/tsc -p tsconfig.json
 *   PORT=8899 DB_PATH=../.tmp/album-test/todaylink.db ADMIN_PORT=off node dist/index.js
 *   BASE_URL=http://127.0.0.1:8899 node scripts/album.test.mjs
 *
 * 覆盖的验收项（ALBUM-HANDOFF §8）：
 *   - A 上传后 B 能看到（列表 + 详情）
 *   - 同一 pair 重复照片被去重，返回 409 + 已有照片
 *   - 非 pair 用户猜 ID 读不到（列表 403 / 详情 404），未登录取不到（401）
 *   - 分页游标不重不漏 / 聊天图片 url 加入相册 / 类型与文件头校验
 *   - 双方确认删除：发起 → 待确认 → 拒绝恢复 / 撤销 / 同意后删文件；越权、重复确认
 *   - 照片记录：双方可写、只能删自己的、正文加密落库后能读回
 *   - 浏览记录：第 N 次看、60 秒节流、区分你我
 *   - 聊天 album_ref：持久化、kind 保留、缺 photoIds 被拒
 *
 * 全部走真实 HTTP，不再需要 DB_PATH（删除语义已经有接口了）。
 */
import zlib from 'node:zlib';

const BASE = (process.env.BASE_URL || 'http://127.0.0.1:8787').replace(/\/+$/, '');

/* ---------------- 极简 PNG 生成：保证是真图，且不同颜色 = 不同 sha256 ---------------- */

const CRC_TABLE = (() => {
  const table = new Int32Array(256);
  for (let n = 0; n < 256; n += 1) {
    let c = n;
    for (let k = 0; k < 8; k += 1) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c;
  }
  return table;
})();

function crc32(buf) {
  let c = -1;
  for (const byte of buf) c = CRC_TABLE[(c ^ byte) & 0xff] ^ (c >>> 8);
  return (c ^ -1) >>> 0;
}

function pngChunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length);
  const tag = Buffer.from(type, 'latin1');
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(Buffer.concat([tag, data])));
  return Buffer.concat([len, tag, data, crc]);
}

function makePng(width, height, [r, g, b]) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8;  // bit depth
  ihdr[9] = 2;  // color type: truecolor
  const stride = width * 3 + 1;
  const raw = Buffer.alloc(stride * height);
  for (let y = 0; y < height; y += 1) {
    const off = y * stride;
    raw[off] = 0; // filter: none
    for (let x = 0; x < width; x += 1) {
      raw[off + 1 + x * 3] = r;
      raw[off + 2 + x * 3] = g;
      raw[off + 3 + x * 3] = b;
    }
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', zlib.deflateSync(raw)),
    pngChunk('IEND', Buffer.alloc(0)),
  ]);
}

const dataUrl = (mime, buf) => `data:${mime};base64,${buf.toString('base64')}`;

/* ---------------- HTTP ---------------- */

async function call(path, { method = 'GET', token, body } = {}) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const json = await res.json().catch(() => ({}));
  return { status: res.status, json, headers: res.headers };
}

let passed = 0;
const failures = [];

function expect(name, cond, detail = '') {
  if (cond) {
    passed += 1;
    console.log(`  \u2713 ${name}`);
  } else {
    failures.push(name);
    console.log(`  \u2717 ${name}${detail ? `\n      ${detail}` : ''}`);
  }
}

/** 前置步骤：失败直接中断，避免后面一连串误导性的 401/403 */
function need(name, cond, detail = '') {
  if (!cond) {
    throw new Error(`前置条件失败 · ${name}${detail ? `：${detail}` : ''}`);
  }
  passed += 1;
  console.log(`  \u2713 ${name}`);
}

const stamp = Date.now();

console.log(`相册库 M1 回归 · ${BASE}\n`);

try {
  /* ---------- 0. 账号与配对 ---------- */
  console.log('0. 账号与配对');

  const reg = async (tag, name) =>
    call('/api/auth/register', {
      method: 'POST',
      body: { account: `album_${tag}_${stamp}@test.local`, password: 'secret123', name },
    });

  const aReg = await reg('a', '相册A');
  const bReg = await reg('b', '相册B');
  const cReg = await reg('c', '路人C');
  need('注册 A/B/C 成功', aReg.status === 200 && bReg.status === 200 && cReg.status === 200,
    JSON.stringify([aReg.status, bReg.status, cReg.status]));

  const A = aReg.json.token;
  const B = bReg.json.token;
  const C = cReg.json.token;
  const idA = aReg.json.user.id;
  const idB = bReg.json.user.id;
  need('注册返回 userId 与 token', Boolean(idA && A && B && C));

  // 未配对时相册不可用
  const preList = await call('/api/album/photos', { token: A });
  expect('未配对时列表 403', preList.status === 403, `实际 ${preList.status} ${JSON.stringify(preList.json)}`);

  const codeRes = await call('/api/pairs/code', { method: 'POST', token: A });
  need('A 生成配对码', codeRes.status === 200 && /^\d{6}$/.test(String(codeRes.json.code || '')),
    JSON.stringify(codeRes.json));
  const redeem = await call('/api/pairs/redeem', {
    method: 'POST', token: B, body: { code: codeRes.json.code },
  });
  need('B 兑换配对码', redeem.status === 200 && Boolean(redeem.json.pair?.id), JSON.stringify(redeem.json));
  const pairId = redeem.json.pair.id;

  /* ---------- 1. 上传 ---------- */
  console.log('\n1. 上传');

  const png1 = makePng(8, 6, [12, 34, 56]);
  const up1 = await call('/api/album/photos', {
    method: 'POST',
    token: A,
    body: { data: dataUrl('image/png', png1), width: 8, height: 6 },
  });
  need('A 上传第一张照片成功', up1.status === 200 && up1.json.ok === true,
    `${up1.status} ${JSON.stringify(up1.json)}`);

  const photo1 = up1.json.photo;
  expect('照片 id 形如 alb_<uuid>', /^alb_[0-9a-f-]{36}$/.test(String(photo1.id)), photo1.id);
  expect('照片地址落在 /uploads/album/', String(photo1.url).startsWith('/uploads/album/'), photo1.url);
  expect('初始状态为 active', photo1.state === 'active', photo1.state);
  expect('返回宽高', photo1.width === 8 && photo1.height === 6, `${photo1.width}x${photo1.height}`);
  expect('上传者是 A', photo1.uploaderId === idA, photo1.uploaderId);
  expect('记录数为 0', photo1.recordCount === 0, String(photo1.recordCount));
  expect('无待确认删除', photo1.pendingDelete === null, JSON.stringify(photo1.pendingDelete));

  const fileHead = await fetch(BASE + photo1.url);
  expect('照片文件可通过 url 读取', fileHead.status === 200, `实际 ${fileHead.status}`);
  expect('静态响应 Content-Type 为 png',
    String(fileHead.headers.get('content-type') || '').includes('image/png'),
    String(fileHead.headers.get('content-type')));

  const dup = await call('/api/album/photos', {
    method: 'POST', token: A, body: { data: dataUrl('image/png', png1) },
  });
  expect('重复上传返回 409', dup.status === 409, `实际 ${dup.status} ${JSON.stringify(dup.json)}`);
  expect('重复上传带 ALBUM_DUPLICATE 码', dup.json.code === 'ALBUM_DUPLICATE', String(dup.json.code));
  expect('重复上传回带已有照片 id', dup.json.photo?.id === photo1.id, JSON.stringify(dup.json.photo?.id));

  // 对方上传同一张图也算重复：去重是 pair 作用域，不是 uploader 作用域
  const dupByB = await call('/api/album/photos', {
    method: 'POST', token: B, body: { data: dataUrl('image/png', png1) },
  });
  expect('B 上传同一张图同样被判重', dupByB.status === 409 && dupByB.json.photo?.id === photo1.id,
    `${dupByB.status} ${JSON.stringify(dupByB.json)}`);

  /* ---------- 2. 类型与内容校验 ---------- */
  console.log('\n2. 类型与内容校验');

  const gifAsData = await call('/api/album/photos', {
    method: 'POST', token: A,
    body: { data: `data:text/html;base64,${Buffer.from('<h1>x</h1>').toString('base64')}` },
  });
  expect('非图片 mime 被拒（415）', gifAsData.status === 415, `${gifAsData.status} ${JSON.stringify(gifAsData.json)}`);

  const wrongHeader = await call('/api/album/photos', {
    method: 'POST', token: A, body: { data: dataUrl('image/jpeg', png1) },
  });
  expect('声明 jpeg 但内容不是 jpeg 被拒（415）', wrongHeader.status === 415,
    `${wrongHeader.status} ${JSON.stringify(wrongHeader.json)}`);

  const emptyBody = await call('/api/album/photos', { method: 'POST', token: A, body: {} });
  expect('空请求体被拒（400）', emptyBody.status === 400, String(emptyBody.status));

  const noAuth = await call('/api/album/photos');
  expect('未带令牌列表返回 401', noAuth.status === 401, String(noAuth.status));

  /* ---------- 3. 列表与详情：双方可见 ---------- */
  console.log('\n3. 列表与详情：双方可见');

  const listB = await call('/api/album/photos', { token: B });
  expect('B 能看到 A 上传的照片', listB.status === 200 && listB.json.photos?.length === 1,
    `${listB.status} ${JSON.stringify(listB.json).slice(0, 200)}`);
  expect('B 看到的 id 一致', listB.json.photos?.[0]?.id === photo1.id, String(listB.json.photos?.[0]?.id));
  expect('B 看到的上传者是 A', listB.json.photos?.[0]?.uploaderId === idA);

  const detailB = await call(`/api/album/photos/${photo1.id}`, { token: B });
  expect('B 能打开详情', detailB.status === 200 && detailB.json.photo?.id === photo1.id, String(detailB.status));
  expect('详情带空的记录数组', Array.isArray(detailB.json.records) && detailB.json.records.length === 0);

  /* ---------- 4. 越权 ---------- */
  console.log('\n4. 越权（非 pair / 未登录）');

  const listC = await call('/api/album/photos', { token: C });
  expect('路人 C 列表 403', listC.status === 403, `${listC.status} ${JSON.stringify(listC.json)}`);

  const detailC = await call(`/api/album/photos/${photo1.id}`, { token: C });
  expect('路人 C 猜 id 打开详情 404', detailC.status === 404, `${detailC.status} ${JSON.stringify(detailC.json)}`);

  const uploadC = await call('/api/album/photos', {
    method: 'POST', token: C, body: { data: dataUrl('image/png', png1) },
  });
  expect('路人 C 上传 403', uploadC.status === 403, `${uploadC.status} ${JSON.stringify(uploadC.json)}`);

  const bogusId = await call('/api/album/photos/alb_00000000-0000-0000-0000-000000000000', { token: A });
  expect('不存在的 id 返回 404', bogusId.status === 404, String(bogusId.status));

  const junkId = await call('/api/album/photos/%20%20', { token: A });
  expect('非法 id 返回 400', junkId.status === 400, `${junkId.status}`);

  /* ---------- 5. 分页 ---------- */
  console.log('\n5. 分页游标');

  const png2 = makePng(10, 10, [200, 30, 40]);
  const up2 = await call('/api/album/photos', {
    method: 'POST', token: B, body: { data: dataUrl('image/png', png2) },
  });
  need('B 上传第二张照片', up2.status === 200 && Boolean(up2.json.photo?.id),
    `${up2.status} ${JSON.stringify(up2.json)}`);
  const photo2 = up2.json.photo;

  const page1 = await call('/api/album/photos?limit=1', { token: A });
  expect('limit=1 只返回 1 条', page1.status === 200 && page1.json.photos?.length === 1,
    `${page1.status} ${JSON.stringify(page1.json.photos?.length)}`);
  expect('还有下一页时给出 nextCursor', Boolean(page1.json.nextCursor), String(page1.json.nextCursor));

  const page2 = await call(`/api/album/photos?limit=1&cursor=${encodeURIComponent(page1.json.nextCursor)}`, { token: A });
  expect('第二页拿到另一张', page2.status === 200
    && page2.json.photos?.length === 1
    && page2.json.photos[0].id !== page1.json.photos[0].id,
  `${page2.status} ${JSON.stringify(page2.json.photos?.map((p) => p.id))}`);
  expect('照片总数为 2', new Set([page1.json.photos[0].id, page2.json.photos[0].id]).size === 2);

  const page3 = await call(`/api/album/photos?limit=1&cursor=${encodeURIComponent(page2.json.nextCursor || '')}`, { token: A });
  expect('最后一页 nextCursor 为 null', page3.status === 200 && page3.json.nextCursor === null,
    `${page3.status} ${String(page3.json.nextCursor)}`);
  expect('最后一页没有多余数据', page3.json.photos?.length === 0, String(page3.json.photos?.length));

  const badCursor = await call('/api/album/photos?cursor=!!!notbase64', { token: A });
  expect('非法游标按首页处理', badCursor.status === 200 && badCursor.json.photos?.length === 2,
    `${badCursor.status} ${String(badCursor.json.photos?.length)}`);

  /* ---------- 6. 聊天图片加入相册 ---------- */
  console.log('\n6. 聊天图片 url 加入相册');

  const png3 = makePng(4, 4, [7, 220, 90]);
  const chatUp = await call('/api/upload', {
    method: 'POST', token: A, body: { data: dataUrl('image/png', png3) },
  });
  need('先按聊天图片上传一份', chatUp.status === 200 && Boolean(chatUp.json.url), JSON.stringify(chatUp.json));

  const importRes = await call('/api/album/photos', {
    method: 'POST', token: A, body: { url: chatUp.json.url },
  });
  expect('已有聊天图可加入相册', importRes.status === 200 && importRes.json.photo?.state === 'active',
    `${importRes.status} ${JSON.stringify(importRes.json).slice(0, 200)}`);
  expect('加入相册后是新文件（不动原聊天图）',
    Boolean(importRes.json.photo?.url) && importRes.json.photo.url !== chatUp.json.url,
    `${importRes.json.photo?.url} vs ${chatUp.json.url}`);

  const importAgain = await call('/api/album/photos', {
    method: 'POST', token: A, body: { url: chatUp.json.url },
  });
  expect('同一张聊天图二次加入被判重', importAgain.status === 409, String(importAgain.status));

  const chatStillThere = await fetch(BASE + chatUp.json.url);
  expect('原聊天图仍可访问', chatStillThere.status === 200, String(chatStillThere.status));

  const traversal = await call('/api/album/photos', {
    method: 'POST', token: A, body: { url: '/uploads/../todaylink.db' },
  });
  expect('路径穿越被拒（400）', traversal.status === 400, `${traversal.status} ${JSON.stringify(traversal.json)}`);

  const foreignUrl = await call('/api/album/photos', {
    method: 'POST', token: A, body: { url: 'https://example.com/a.png' },
  });
  expect('外站 url 被拒（400）', foreignUrl.status === 400, String(foreignUrl.status));

  /* ---------- 7. 双方确认删除 ---------- */
  console.log('\n7. 双方确认删除');

  const req1 = await call(`/api/album/photos/${photo1.id}/delete-request`, { method: 'POST', token: A, body: {} });
  need('A 发起删除', req1.status === 200 && req1.json.request?.status === 'pending',
    `${req1.status} ${JSON.stringify(req1.json).slice(0, 200)}`);
  const requestId = req1.json.request.id;
  expect('发起后照片变 pending_delete', req1.json.photo?.state === 'pending_delete', String(req1.json.photo?.state));

  const reqAgain = await call(`/api/album/photos/${photo1.id}/delete-request`, { method: 'POST', token: A, body: {} });
  expect('重复发起返回 409 ALBUM_DELETE_PENDING',
    reqAgain.status === 409 && reqAgain.json.code === 'ALBUM_DELETE_PENDING',
    `${reqAgain.status} ${reqAgain.json.code}`);

  const selfApprove = await call(`/api/album/delete-requests/${requestId}/respond`, {
    method: 'POST', token: A, body: { approve: true },
  });
  expect('发起人不能自己批自己（403）', selfApprove.status === 403, String(selfApprove.status));

  const pendingB = await call('/api/album/delete-requests/pending', { token: B });
  const pendingItem = pendingB.json.requests?.[0];
  expect('B 拉得到待确认请求，且标记不是自己发起的',
    pendingB.status === 200 && pendingB.json.requests?.length === 1 && pendingItem?.id === requestId && pendingItem?.mine === false,
    JSON.stringify(pendingB.json).slice(0, 200));

  const listAsB = await call('/api/album/photos?limit=100', { token: B });
  const pendingRow = listAsB.json.photos?.find((p) => p.id === photo1.id);
  expect('B 的列表里照片仍可见并带待确认标记',
    Boolean(pendingRow) && pendingRow.state === 'pending_delete' && pendingRow.pendingDelete?.requestId === requestId,
    JSON.stringify(pendingRow).slice(0, 200));

  const reject = await call(`/api/album/delete-requests/${requestId}/respond`, {
    method: 'POST', token: B, body: { approve: false },
  });
  expect('B 拒绝后照片恢复 active', reject.status === 200 && reject.json.photo?.state === 'active',
    `${reject.status} ${reject.json.photo?.state}`);

  const req2 = await call(`/api/album/photos/${photo1.id}/delete-request`, { method: 'POST', token: A, body: {} });
  need('A 再次发起删除', req2.status === 200 && Boolean(req2.json.request?.id), JSON.stringify(req2.json).slice(0, 160));
  const cancelByB = await call(`/api/album/delete-requests/${req2.json.request.id}/cancel`, { method: 'POST', token: B });
  expect('非发起人不能撤销（403）', cancelByB.status === 403, String(cancelByB.status));
  const cancel = await call(`/api/album/delete-requests/${req2.json.request.id}/cancel`, { method: 'POST', token: A });
  expect('A 撤销后照片恢复 active', cancel.status === 200 && cancel.json.photo?.state === 'active',
    `${cancel.status} ${cancel.json.photo?.state}`);

  const req3 = await call(`/api/album/photos/${photo1.id}/delete-request`, { method: 'POST', token: A, body: {} });
  need('A 第三次发起删除', req3.status === 200 && Boolean(req3.json.request?.id), JSON.stringify(req3.json).slice(0, 160));
  const approve = await call(`/api/album/delete-requests/${req3.json.request.id}/respond`, {
    method: 'POST', token: B, body: { approve: true },
  });
  expect('B 同意后照片置 deleted', approve.status === 200 && approve.json.photo?.state === 'deleted',
    `${approve.status} ${approve.json.photo?.state}`);

  const dupApprove = await call(`/api/album/delete-requests/${req3.json.request.id}/respond`, {
    method: 'POST', token: B, body: { approve: true },
  });
  expect('重复确认返回 409 ALREADY_RESPONDED',
    dupApprove.status === 409 && dupApprove.json.code === 'ALREADY_RESPONDED',
    `${dupApprove.status} ${dupApprove.json.code}`);

  const listAfterDelete = await call('/api/album/photos?limit=100', { token: A });
  expect('已删除照片不再出现在列表',
    !listAfterDelete.json.photos?.some((p) => p.id === photo1.id),
    JSON.stringify(listAfterDelete.json.photos?.map((p) => p.id)));

  const detailDeleted = await call(`/api/album/photos/${photo1.id}`, { token: B });
  expect('已删除详情 200 + state=deleted + 不回 url',
    detailDeleted.status === 200 && detailDeleted.json.photo?.state === 'deleted' && detailDeleted.json.photo?.url === '',
    `${detailDeleted.status} ${JSON.stringify(detailDeleted.json.photo).slice(0, 160)}`);

  const fileGone = await fetch(BASE + photo1.url);
  expect('文件真的从磁盘删掉了（404）', fileGone.status === 404, String(fileGone.status));

  const readd = await call('/api/album/photos', {
    method: 'POST', token: A, body: { data: dataUrl('image/png', png1) },
  });
  expect('删除后同一张图可以重新加入（部分唯一索引生效）',
    readd.status === 200 && readd.json.photo?.id !== photo1.id,
    `${readd.status} ${JSON.stringify(readd.json).slice(0, 160)}`);

  /* ---------- 8. 照片记录（信封背面） ---------- */
  console.log('\n8. 照片记录');

  const recA = await call(`/api/album/photos/${photo2.id}/records`, {
    method: 'POST', token: A, body: { body: '第一次一起看电影' },
  });
  need('A 写一条记录', recA.status === 200 && Boolean(recA.json.record?.id),
    `${recA.status} ${JSON.stringify(recA.json).slice(0, 160)}`);

  const recB = await call(`/api/album/photos/${photo2.id}/records`, {
    method: 'POST', token: B, body: { body: '那天你迟到了十分钟' },
  });
  need('B 也写一条', recB.status === 200, `${recB.status}`);

  const detailRec = await call(`/api/album/photos/${photo2.id}`, { token: B });
  const recs = detailRec.json.records || [];
  expect('双方共两条记录', recs.length === 2, String(recs.length));
  expect('记录带作者与正文（加密落库后能正确读回）',
    recs.some((r) => r.authorId === idA && r.body === '第一次一起看电影') &&
    recs.some((r) => r.authorId === idB && r.body === '那天你迟到了十分钟'),
    JSON.stringify(recs));

  const delOther = await call(`/api/album/photos/${photo2.id}/records/${recB.json.record.id}`, {
    method: 'DELETE', token: A,
  });
  expect('不能删对方的记录（403）', delOther.status === 403, String(delOther.status));

  const delMine = await call(`/api/album/photos/${photo2.id}/records/${recA.json.record.id}`, {
    method: 'DELETE', token: A,
  });
  expect('可以删自己的记录', delMine.status === 200, String(delMine.status));
  const detailRec2 = await call(`/api/album/photos/${photo2.id}`, { token: A });
  expect('删掉后只剩一条', (detailRec2.json.records || []).length === 1, String((detailRec2.json.records || []).length));

  const emptyRec = await call(`/api/album/photos/${photo2.id}/records`, {
    method: 'POST', token: A, body: { body: '   ' },
  });
  expect('空记录被拒（400）', emptyRec.status === 400, String(emptyRec.status));

  /* ---------- 9. 浏览记录 ---------- */
  console.log('\n9. 浏览记录');

  const v1 = await call(`/api/album/photos/${photo2.id}/view`, { method: 'POST', token: A });
  expect('A 第一次看：mine=1', v1.status === 200 && v1.json.views?.mine === 1,
    `${v1.status} ${JSON.stringify(v1.json.views)?.slice(0, 160)}`);

  const v2 = await call(`/api/album/photos/${photo2.id}/view`, { method: 'POST', token: A });
  expect('60 秒内重复上报不重复计数', v2.json.views?.mine === 1, String(v2.json.views?.mine));

  const v3 = await call(`/api/album/photos/${photo2.id}/view`, { method: 'POST', token: B });
  expect('B 看过后：B 的 mine=1、partner=1',
    v3.json.views?.mine === 1 && v3.json.views?.partner === 1,
    JSON.stringify(v3.json.views)?.slice(0, 160));

  const detailViews = await call(`/api/album/photos/${photo2.id}`, { token: A });
  expect('详情带浏览汇总（mine/partner）',
    detailViews.json.views?.mine === 1 && detailViews.json.views?.partner === 1,
    JSON.stringify(detailViews.json.views)?.slice(0, 160));

  const recent = detailViews.json.views?.recent || [];
  expect('recent 每条都有「第 N 次」与精确时间',
    recent.length >= 2 && recent.every((v) => v.ordinal >= 1 && v.at > 0),
    JSON.stringify(recent).slice(0, 220));
  expect('recent 区分你我',
    recent.some((v) => v.mine) && recent.some((v) => !v.mine),
    JSON.stringify(recent.map((v) => v.mine)));

  /* ---------- 10. 相册引用消息 ---------- */
  console.log('\n10. 相册引用消息（album_ref）');

  const refBody = JSON.stringify({
    photoIds: [photo2.id, readd.json.photo.id],
    coverUrl: photo2.url,
    count: 2,
    title: '相册库引用',
  });
  const refMsg = await call('/api/messages', {
    method: 'POST', token: A, body: { body: refBody, kind: 'album_ref' },
  });
  need('发送相册引用消息', refMsg.status === 200 && refMsg.json.kind === 'album_ref',
    `${refMsg.status} ${JSON.stringify(refMsg.json).slice(0, 200)}`);

  const badRef = await call('/api/messages', {
    method: 'POST', token: A, body: { body: '{"count":2}', kind: 'album_ref' },
  });
  expect('没有 photoIds 的引用被拒（400）', badRef.status === 400, String(badRef.status));

  const plainMsg = await call('/api/messages', { method: 'POST', token: A, body: { body: '普通消息' } });
  expect('普通文字消息不受影响', plainMsg.status === 200 && (plainMsg.json.kind || '') === '',
    `${plainMsg.status} ${plainMsg.json.kind}`);

  const msgs = await call('/api/messages?limit=50', { token: B });
  const foundMsg = (msgs.json.messages || []).find((m) => m.id === refMsg.json.id);
  expect('引用消息持久化且 kind 保留', Boolean(foundMsg) && foundMsg.kind === 'album_ref',
    foundMsg ? String(foundMsg.kind) : 'not found');
  expect('引用 body 能解析出 photoIds', (() => {
    try {
      return JSON.parse(foundMsg.body).photoIds.length === 2;
    } catch {
      return false;
    }
  })(), foundMsg ? String(foundMsg.body).slice(0, 120) : 'no body');
} catch (e) {
  failures.push(`异常中断：${e.message}`);
  console.log(`\n✗ 异常中断：${e.message}`);
}

console.log(`\n${passed} 通过 / ${failures.length} 失败`);
if (failures.length) {
  console.log('失败项：');
  for (const f of failures) console.log(`  - ${f}`);
  // 用 exitCode 而不是 process.exit()：后者会在 fetch 还挂着 keep-alive 连接时
  // 触发 libuv 的 "handle->flags & UV_HANDLE_CLOSING" 断言，把失败信息淹没掉
  process.exitCode = 1;
}
