import type http from 'node:http';
import { WebSocketServer, WebSocket } from 'ws';
import jwt from 'jsonwebtoken';
import { JWT_SECRET } from './secret';
import { db } from './db';
import { touchPresence } from './presence';
import { sessionById, touchSession } from './sessions';
import { EPOCH, ackUpTo, currentSeq, hasGap, replaySince } from './sync';

const sockets = new Map<string, Set<WebSocket>>();
/** socket → 会话信息：用于「撤销某台手机」精确掐连接，以及只向主设备推送审批申请 */
const socketSessions = new Map<
  WebSocket,
  { userId: string; sessionId: string; role: string; deviceId: string }
>();

function addSocket(userId: string, ws: WebSocket) {
  let set = sockets.get(userId);
  if (!set) {
    set = new Set();
    sockets.set(userId, set);
  }
  set.add(ws);
}

function removeSocket(userId: string, ws: WebSocket) {
  socketSessions.delete(ws);
  const set = sockets.get(userId);
  if (!set) return;
  set.delete(ws);
  if (set.size === 0) sockets.delete(userId);
}

/**
 * 主设备撤销共享后调用：把这台手机的所有实时连接踢掉。
 * 客户端重连时 upgrade 会拿到 401，界面随之退回登录页。
 */
export function closeSessionSockets(userId: string, sessionId: string): void {
  for (const [ws, meta] of socketSessions.entries()) {
    if (meta.userId === userId && meta.sessionId === sessionId) {
      try {
        ws.close(4001, 'session revoked');
      } catch {
        /* ignore */
      }
      socketSessions.delete(ws);
    }
  }
}

/**
 * 账号注销 / 删除时调用：不管主设备、共享设备还是老令牌，全部立即掐断。
 * 与 closeSessionSockets 的区别是不依赖具体 sessionId —— 注销时会话记录已被删除，
 * 逐个 sessionId 去关会漏掉没有 sid 的老连接。
 */
export function closeUserSockets(userId: string): void {
  const set = sockets.get(userId);
  if (set) {
    for (const ws of set) {
      try {
        ws.close(4001, 'account deleted');
      } catch {
        /* ignore */
      }
      socketSessions.delete(ws);
    }
    sockets.delete(userId);
  }
  // 兜底：清理没有登记进 sockets 的残留 socketSession
  for (const [ws, meta] of socketSessions.entries()) {
    if (meta.userId !== userId) continue;
    try {
      ws.close(4001, 'account deleted');
    } catch {
      /* ignore */
    }
    socketSessions.delete(ws);
  }
}

/**
 * 只推给指定角色的在线连接。
 * 审批申请必须走这条：共享设备没有审批权，连「同意登录」的窗口都不该收到。
 * 老令牌（没有 sid）识别不出角色，按主设备处理，兼容 1.0.5。
 */
export function broadcastToUserRole(userId: string, role: 'owner' | 'companion', payload: unknown): void {
  const set = sockets.get(userId);
  if (!set || set.size === 0) return;
  const data = JSON.stringify(payload);
  for (const ws of set) {
    if (ws.readyState !== WebSocket.OPEN) continue;
    const meta = socketSessions.get(ws);
    const socketRole = meta ? meta.role : 'owner';
    if (socketRole !== role) continue;
    try {
      ws.send(data);
    } catch {
      // 忽略单个连接发送失败
    }
  }
}

/** 向某个用户的所有在线连接广播消息（离线则丢弃，客户端上线后走 REST 拉取） */
export function broadcastToUser(userId: string, payload: unknown): void {
  const set = sockets.get(userId);
  if (!set || set.size === 0) return;
  const data = JSON.stringify(payload);
  for (const ws of set) {
    if (ws.readyState === WebSocket.OPEN) {
      try {
        ws.send(data);
      } catch {
        // 忽略单个连接发送失败
      }
    }
  }
}

/** 给 /api/health 用的连接数统计：不暴露用户身份，只看规模 */
export function wsStats(): { clients: number; users: number } {
  let clients = 0;
  for (const set of sockets.values()) clients += set.size;
  return { clients, users: sockets.size };
}

export function initWebSocket(server: http.Server): WebSocketServer {
  const wss = new WebSocketServer({ noServer: true });

  server.on('upgrade', (req, socket, head) => {
    const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
    if (url.pathname !== '/ws') {
      socket.destroy();
      return;
    }
    // 优先从 Authorization 头取 token；查询参数只作旧客户端兼容
    // （URL 会进代理/访问日志，令牌不该出现在里面）
    const authHeader = String(req.headers.authorization || '');
    const token = authHeader.toLowerCase().startsWith('bearer ')
      ? authHeader.slice(7).trim()
      : (url.searchParams.get('token') || '');
    try {
      const payload = jwt.verify(token, JWT_SECRET) as jwt.JwtPayload;
      const userId = String(payload.sub || '');
      if (!userId) throw new Error('no user');
      const sid = String(payload.sid || '');
      // 与 requireAuth 同口径：无 sid 的旧令牌不绑定会话，禁止建实时通道
      if (!sid) {
        socket.destroy();
        return;
      }
      const session = sessionById(sid);
      if (!session || session.user_id !== userId || session.status !== 'active') {
        socket.destroy();
        return;
      }
      // 管理员禁用账号后，已签发的 token 也不能再连 WS 持续收推送
      const account = db.prepare('SELECT status FROM users WHERE id=?').get(userId) as any;
      if (account && account.status && account.status !== 'normal') {
        socket.destroy();
        return;
      }
      (req as any).sessionId = sid;
      (req as any).deviceRole = session.role;
      (req as any).deviceId = String(session.device_id || '');
      (req as any).userId = userId;
    } catch {
      socket.destroy();
      return;
    }
    wss.handleUpgrade(req, socket, head, (ws) => wss.emit('connection', ws, req));
  });

  wss.on('connection', (ws: any, req) => {
    const userId = String((req as any).userId || '');
    const sessionId = String((req as any).sessionId || '');
    if (!userId) {
      ws.close();
      return;
    }

    ws.isAlive = true;
    ws.on('pong', () => {
      ws.isAlive = true;
    });

    addSocket(userId, ws);
    if (sessionId) {
      socketSessions.set(ws, {
        userId,
        sessionId,
        role: String((req as any).deviceRole || 'owner'),
        deviceId: String((req as any).deviceId || ''),
      });
      touchSession(sessionId);
    }
    // 按设备记心跳：共享设备的连接不代表主设备在线
    touchPresence(userId, String((req as any).deviceId || ''));
    // epoch + seq：客户端据此判断服务端有没有重启、断线期间丢了多少条
    ws.send(JSON.stringify({ type: 'hello', userId, ts: Date.now(), epoch: EPOCH, seq: currentSeq(userId) }));

    ws.on('message', (raw: any) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg?.type === 'ping') {
          // 回带 echo 便于客户端/压测脚本算 RTT
          ws.send(JSON.stringify({ type: 'pong', ts: Date.now(), echo: msg.echo ?? null }));
          return;
        }
        if (msg?.type === 'resume') {
          // 重连补发：把 since 之后的推送按顺序回放
          const since = Number(msg.since) || 0;
          const missed = replaySince(userId, since);
          ws.send(JSON.stringify({
            type: 'sync:state',
            epoch: EPOCH,
            seq: currentSeq(userId),
            gap: hasGap(userId, since),
            replayed: missed.length,
          }));
          if (missed.length) {
            ws.send(JSON.stringify({ type: 'sync:replay', events: missed }));
          }
          return;
        }
        if (msg?.type === 'ack') {
          ackUpTo(userId, Number(msg.seq) || 0);
          return;
        }
      } catch {
        // 忽略非法消息
      }
    });

    ws.on('close', () => removeSocket(userId, ws));
    ws.on('error', () => removeSocket(userId, ws));
  });

  const heartbeat = setInterval(() => {
    wss.clients.forEach((client: any) => {
      if (client.isAlive === false) {
        client.terminate();
        return;
      }
      client.isAlive = false;
      try {
        client.ping();
      } catch {
        // 忽略
      }
    });
  }, 30_000);
  heartbeat.unref?.();

  return wss;
}
