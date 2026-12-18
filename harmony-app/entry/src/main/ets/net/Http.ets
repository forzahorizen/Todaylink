import { http } from '@kit.NetworkKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { ServerConfig } from '../core/ServerConfig';
import { AppVersion } from '../core/AppVersion';

interface ErrBody {
  ok: boolean;
  message: string;
}

/**
 * HTTP 传输层。只负责「发出去、拿回来、把错误说清楚」，
 * 不关心业务字段——解析在 net/Api.ets 里做。
 *
 * 整个应用只有这一处 `http.createHttp()`：页面一律走 Http/Api，
 * 不允许各自建客户端（安卓端 1.4.0 就是吃了「6 套客户端各带连接池」的亏）。
 * 没有合并成「一个 HttpRequest 对象」是因为 ArkTS 的 HttpRequest
 * 同一时刻只能跑一个请求，共用会把 60 秒的上传和 1 秒的心跳串起来。
 */
export class Http {
  /** 当前会话 token，由 Api 在登录/恢复时写入 */
  static token: string = '';
  /** 401 且**已带 token** 时回调：由上层退回登录页 */
  static onUnauthorized: () => void = (): void => {};

  /** 429 冷却秒数（服务端 Retry-After 未读取，先固定 60） */
  static retryAfterOf(sec: number): number {
    return sec > 0 ? sec : 60;
  }

  /** 从服务端错误体里取可读文案，取不到就用兜底 */
  private static serverMessage(text: string, fallback: string): string {
    try {
      const j = JSON.parse(text) as ErrBody;
      if (j.message !== undefined && j.message.length > 0) {
        return j.message;
      }
    } catch (e) {
      // 不是 JSON，忽略
    }
    return fallback;
  }

  /** 公共请求头：版本号每次请求都带（服务端据此刷新会话上的 client_version） */
  private static header(withJson: boolean, withToken: boolean): Record<string, string> {
    const h: Record<string, string> = { 'X-Client-Version': AppVersion.header() };
    if (withJson) {
      h['Content-Type'] = 'application/json';
    }
    if (withToken && Http.token.length > 0) {
      h['Authorization'] = `Bearer ${Http.token}`;
    }
    return h;
  }

  /** 把网络层异常翻成人话（DNS/TLS/超时的 code 都在这里统一处理） */
  private static humanError(e: Object): Error {
    const err = e as BusinessError;
    if (err.code !== undefined && err.code !== 0) {
      return new Error(`网络错误 ${err.code}: ${err.message}`);
    }
    return new Error((e as Error).message);
  }

  /** 发一个请求并拿文本；调用方负责解释状态码 */
  private static async requestText(url: string, method: http.RequestMethod, textBody: string,
    withJson: boolean, withToken: boolean, connectMs: number, readMs: number): Promise<http.HttpResponse> {
    const req = http.createHttp();
    try {
      return await req.request(url, {
        method: method,
        header: Http.header(withJson, withToken),
        extraData: textBody.length > 0 ? textBody : undefined,
        expectDataType: http.HttpDataType.STRING,
        connectTimeout: connectMs,
        readTimeout: readMs
      });
    } finally {
      req.destroy();
    }
  }

  /** 下载二进制（图片/语音）：返回 ArrayBuffer，失败抛错 */
  static async getBytes(url: string): Promise<ArrayBuffer> {
    const req = http.createHttp();
    try {
      const full: string = url.startsWith('http') ? url : `${ServerConfig.get()}${url}`;
      const res = await req.request(full, {
        method: http.RequestMethod.GET,
        header: Http.header(false, false),
        expectDataType: http.HttpDataType.ARRAY_BUFFER,
        connectTimeout: 10000,
        readTimeout: 20000
      });
      if (res.responseCode !== 200) {
        throw new Error(res.responseCode === 404 ? '文件不存在或已被删除' : `HTTP ${res.responseCode}`);
      }
      return res.result as ArrayBuffer;
    } catch (e) {
      throw Http.humanError(e);
    } finally {
      req.destroy();
    }
  }

  /**
   * 探活任意地址（登录前的「测试连接」用）。
   * 此时地址还没保存，不能走 ServerConfig；health 也不需要 token。
   */
  static async probe(base: string): Promise<string> {
    try {
      const res = await Http.requestText(`${base}/api/health`, http.RequestMethod.GET, '',
        false, false, 8000, 8000);
      const text: string = res.result as string;
      if (res.responseCode !== 200) {
        throw new Error(Http.serverMessage(text, `连接失败（HTTP ${res.responseCode}）`));
      }
      return text;
    } catch (e) {
      throw Http.humanError(e);
    }
  }

  /** 读一个绝对地址（更新清单在分发站，不在 API 服务器上） */
  static async getUrl(url: string): Promise<string> {
    try {
      const res = await Http.requestText(url, http.RequestMethod.GET, '', false, false, 8000, 10000);
      const text: string = res.result as string;
      if (res.responseCode !== 200) {
        throw new Error(`HTTP ${res.responseCode}`);
      }
      return text;
    } catch (e) {
      throw Http.humanError(e);
    }
  }

  private static async send(method: http.RequestMethod, path: string, body: string,
    passCodes: number[] = []): Promise<string> {
    const hasToken: boolean = Http.token.length > 0;
    const base: string = ServerConfig.get();
    if (base.length === 0) {
      throw new Error('请先在登录页填写服务器地址');
    }
    try {
      const res = await Http.requestText(`${base}${path}`, method, body, true, true, 10000, 20000);
      const text = res.result as string;

      // 调用方显式放行的状态码（如相册重复上传 409）：不抛错，把响应体原样交回去自己解释
      if (passCodes.length > 0 && passCodes.indexOf(res.responseCode) >= 0) {
        return text;
      }

      if (res.responseCode === 401) {
        // 关键区分：带 token 的 401 才是「会话过期」，要退登；
        // 登录接口本身返回 401 只是「账号密码错」，不能把页面重置掉。
        if (hasToken) {
          Http.token = '';
          Http.onUnauthorized();
          throw new Error('登录已失效，请重新登录');
        }
        throw new Error(Http.serverMessage(text, '账号或密码错误'));
      }

      if (res.responseCode === 403 && text.indexOf('ACCOUNT_DISABLED') >= 0) {
        // 账号被禁用/注销：清掉令牌，由上层回登录页
        Http.token = '';
        Http.onUnauthorized();
        throw new Error('账号已被禁用或注销');
      }
      if (res.responseCode === 415) {
        // 上传格式白名单（服务端 1.5.1）：图片只收 jpg/png/webp/gif，语音只收 wav/m4a/aac
        throw new Error(Http.serverMessage(text,
          '文件格式不支持（图片限 JPG/PNG/WebP/GIF，语音限 WAV/M4A/AAC）'));
      }
      if (res.responseCode === 404) {
        // 服务端 1.5.1 把「文件不存在」从 500 改成 404：这是资源没了，不是服务器挂了，
        // 不能据此清 token / 重新登录
        throw new Error(Http.serverMessage(text, '请求的资源不存在（HTTP 404）'));
      }
      if (res.responseCode === 429) {
        // 服务端给了 Retry-After，交给上传层退避
        throw new Error('RATE_LIMITED:60');
      }
      if (res.responseCode !== 200) {
        throw new Error(Http.serverMessage(text, `请求失败（HTTP ${res.responseCode}）`));
      }
      return text;
    } catch (e) {
      throw Http.humanError(e);
    }
  }

  static async get(path: string): Promise<string> {
    return Http.send(http.RequestMethod.GET, path, '');
  }

  /** passCodes：额外放行的状态码，命中时不抛错、直接返回响应体 */
  static async post(path: string, body: string, passCodes: number[] = []): Promise<string> {
    return Http.send(http.RequestMethod.POST, path, body, passCodes);
  }

  static async put(path: string, body: string): Promise<string> {
    return Http.send(http.RequestMethod.PUT, path, body);
  }

  static async del(path: string): Promise<string> {
    return Http.send(http.RequestMethod.DELETE, path, '');
  }
}
