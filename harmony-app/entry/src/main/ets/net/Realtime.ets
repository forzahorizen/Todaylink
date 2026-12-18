import { webSocket } from '@kit.NetworkKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { ServerConfig } from '../core/ServerConfig';

interface WsBase {
  type: string;
  seq?: number;
}

interface ResumeBody {
  type: string;
  since: number;
}

interface AckBody {
  type: string;
  seq: number;
}

/**
 * 实时通道（/ws）。
 *
 * 服务端协议要点（server/src/ws.ts）：
 * - 连上先发 hello，带 epoch + seq
 * - 断线重连发 resume {since}，服务端回 sync:state 和 sync:replay
 * - 客户端要 periodic ack {seq}
 * - 服务端 30s ping 一次；被撤销的设备会被 close(4001)
 *
 * 这一版重点修了**连接泄漏**：之前 open() 直接覆盖 this.ws，旧 socket 没关，
 * 实测同时存在 4 条连接、每条都收到同一批广播，重连期间还会丢消息。
 * 现在每个回调都校验「是不是当前这条 socket」，旧的一律忽略并关闭。
 */
/** 心跳间隔：服务端 60s 超时，这里 45s 发一次 */
const HEARTBEAT_MS: number = 45_000;
/** 超过这个时间没发成功过，就认为链路半死，主动重连 */
const SEND_STALE_MS: number = 120_000;
/** 重连退避上限 */
const RETRY_CAP_MS: number = 30_000;

export class Realtime {
  private ws: webSocket.WebSocket | undefined = undefined;
  private lastSeq: number = 0;
  private epoch: number = 0;
  private retry: number = 0;
  private manualClose: boolean = false;
  private reconnectTimer: number = -1;
  private token: string = '';
  private connecting: boolean = false;
  /** 心跳：定时发一个 ack 探活，send 失败就说明连接已死 */
  private heartbeatTimer: number = -1;
  private lastSendOkAt: number = 0;

  onEvent: (type: string, raw: string) => void = (type: string, raw: string): void => {};
  onState: (state: string) => void = (state: string): void => {};

  /**
   * 看门狗：每 45 秒发一个 ack 探活。
   * 鸿蒙的 WebSocket 可能「静默假死」——TCP 半开但没有 close 事件，
   * 这时状态还是 ready、实际收不到任何消息，只能靠 send 是否成功来判断。
   */
  private startHeartbeat(ws: webSocket.WebSocket): void {
    this.stopHeartbeat();
    this.lastSendOkAt = Date.now();
    this.heartbeatTimer = setInterval((): void => {
      if (this.ws !== ws) {
        this.stopHeartbeat();
        return;
      }
      // 上一次成功发送距今超过阈值 = 链路已经半死（send 的 Promise 可能一直不 resolve）。
      // 必须在发这次之前判：原来是在 send 成功后立刻 lastSendOkAt=now 再比，差值恒为 0，永远不触发。
      if (this.lastSendOkAt > 0 && Date.now() - this.lastSendOkAt > SEND_STALE_MS) {
        this.onHeartbeatFail();
        return;
      }
      const ack: AckBody = { type: 'ack', seq: this.lastSeq };
      try {
        ws.send(JSON.stringify(ack)).then((ok: boolean): void => {
          if (this.ws !== ws) {
            return;
          }
          if (!ok) {
            this.onHeartbeatFail();
            return;
          }
          this.lastSendOkAt = Date.now();
        }).catch((): void => {
          // 旧 socket 迟到的失败回调不能把新连接关掉
          if (this.ws === ws) {
            this.onHeartbeatFail();
          }
        });
      } catch (e) {
        this.onHeartbeatFail();
      }
    }, HEARTBEAT_MS);
  }

  private onHeartbeatFail(): void {
    if (this.manualClose) {
      return;
    }
    hilog.warn(0x0000, 'TodayLink', 'ws heartbeat failed, reconnecting');
    this.stopHeartbeat();
    this.closeSocketQuietly();
    this.retry = 0;
    this.open();
  }

  private stopHeartbeat(): void {
    if (this.heartbeatTimer >= 0) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = -1;
    }
  }

  private url(): string {
    let base: string = ServerConfig.get();
    if (base.startsWith('https://')) {
      base = `wss://${base.substring(8)}`;
    } else if (base.startsWith('http://')) {
      base = `ws://${base.substring(7)}`;
    }
    return `${base}/ws`;
  }

  connect(token: string): void {
    this.token = token;
    this.manualClose = false;
    this.open();
  }

  private open(): void {
    // 先安静地关掉上一条，绝不并行存在两条连接
    this.stopHeartbeat();
    this.closeSocketQuietly();
    if (this.reconnectTimer >= 0) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = -1;
    }

    const ws = webSocket.createWebSocket();
    this.ws = ws;
    this.connecting = true;
    this.onState('connecting');

    ws.on('open', (): void => {
      if (this.ws !== ws) {
        return;
      }
      this.connecting = false;
      this.retry = 0;
      hilog.info(0x0000, 'TodayLink', 'ws opened');
      this.onState('open');
      this.startHeartbeat(ws);
      if (this.lastSeq > 0) {
        const body: ResumeBody = { type: 'resume', since: this.lastSeq };
        ws.send(JSON.stringify(body));
      }
    });

    ws.on('message', (err: BusinessError, value: string | ArrayBuffer): void => {
      if (this.ws !== ws) {
        return;
      }
      if (typeof value !== 'string') {
        return;
      }
      try {
        const msg = JSON.parse(value) as WsBase;
        if (msg.seq !== undefined) {
          this.lastSeq = msg.seq;
          const ack: AckBody = { type: 'ack', seq: this.lastSeq };
          ws.send(JSON.stringify(ack));
        }
        if (msg.type === 'hello') {
          this.onState('ready');
        }
        this.onEvent(msg.type, value);
      } catch (e) {
        // 非 JSON 消息忽略
      }
    });

    ws.on('close', (): void => {
      if (this.ws !== ws) {
        return;
      }
      this.ws = undefined;
      this.connecting = false;
      this.stopHeartbeat();
      this.onState('closed');
      hilog.info(0x0000, 'TodayLink', 'ws closed');
      if (!this.manualClose) {
        this.scheduleReconnect();
      }
    });

    ws.on('error', (err: BusinessError): void => {
      if (this.ws !== ws) {
        return;
      }
      this.connecting = false;
      this.onState('error');
      hilog.error(0x0000, 'TodayLink', 'ws error: %{public}s', err.message);
      if (!this.manualClose) {
        this.scheduleReconnect();
      }
    });

    ws.connect(this.url(), {
      header: { 'Authorization': `Bearer ${this.token}` }
    });
  }

  private closeSocketQuietly(): void {
    const old = this.ws;
    this.ws = undefined;
    if (old !== undefined) {
      try {
        old.close();
      } catch (e) {
        // 已经关了
      }
    }
  }

  private scheduleReconnect(): void {
    if (this.reconnectTimer >= 0) {
      return;
    }
    const delay: number = Math.min(RETRY_CAP_MS, 1000 * Math.pow(2, this.retry));
    this.retry += 1;
    hilog.info(0x0000, 'TodayLink', 'ws reconnect in %{public}d ms', delay);
    this.reconnectTimer = setTimeout((): void => {
      this.reconnectTimer = -1;
      this.open();
    }, delay);
  }

  close(): void {
    this.manualClose = true;
    if (this.reconnectTimer >= 0) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = -1;
    }
    this.stopHeartbeat();
    this.closeSocketQuietly();
    this.connecting = false;
    this.onState('idle');
  }
}
