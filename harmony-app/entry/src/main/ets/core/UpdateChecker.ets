import { hilog } from '@kit.PerformanceAnalysisKit';
import { Http } from '../net/Http';
import { Caps } from './Caps';
import { AppVersion } from './AppVersion';

/**
 * 更新清单（分发站静态文件，形如 /dl/harmony/latest-harmony.json）。
 *
 * 字段名同时兼容几种写法：手写清单用 hapUrl，推送台自动生成用 pkgUrl，
 * 安卓清单用 apkUrl / url —— 谁先改都不会把解析打挂。
 */
interface ManifestRaw {
  ok?: boolean;
  platform?: string;
  versionName?: string;
  versionCode?: number;
  version?: string;
  code?: number;
  hapUrl?: string;
  /** 推送台（push.dfwce.cn）生成的鸿蒙清单用这个字段 */
  pkgUrl?: string;
  apkUrl?: string;
  url?: string;
  changelog?: string[];
  force?: boolean;
  message?: string;
}

/** 一次检查的结果 */
export class UpdateInfo {
  /** 清单取到了（不代表有新版本） */
  ok: boolean = false;
  available: boolean = false;
  versionName: string = '';
  versionCode: number = 0;
  url: string = '';
  notes: string[] = [];
  force: boolean = false;
  /** 失败原因，直接给用户看 */
  message: string = '';
}

export class UpdateChecker {
  /** 最近一次结果：设置页先显示缓存，点一下才重新查 */
  static last: UpdateInfo | undefined = undefined;
  static lastAt: number = 0;

  /**
   * 由 health 的 updateBase 推清单地址。
   *
   * 安卓的 updateBase 指向 `/dl/android`，鸿蒙清单在 `/dl/harmony/`，
   * 所以只取 origin 再固定拼路径，不直接拿 updateBase 去替换目录。
   * HAP 里不写死分发站域名。
   */
  static manifestUrls(): string[] {
    const base: string = Caps.updateBase.trim();
    const out: string[] = [];
    if (base.length === 0) {
      return out;
    }
    const m: RegExpMatchArray | null = base.match(/^https?:\/\/[^\/]+/);
    if (m === null) {
      return out;
    }
    const origin: string = m[0];
    // 文档写的是 latest-harmony.json；安卓同目录用的是 latest.json，两个都试
    out.push(`${origin}/dl/harmony/latest-harmony.json`);
    out.push(`${origin}/dl/harmony/latest.json`);
    return out;
  }

  /**
   * 拉清单并和本机版本比对。
   * 任何失败都返回 ok=false + message，不抛异常（更新检查不该打断使用）。
   */
  static async check(): Promise<UpdateInfo> {
    const info: UpdateInfo = new UpdateInfo();
    const urls: string[] = UpdateChecker.manifestUrls();
    if (urls.length === 0) {
      info.message = '服务端还没有下发更新地址（updateBase 为空）';
      UpdateChecker.last = info;
      return info;
    }
    let raw: ManifestRaw | undefined = undefined;
    let lastErr: string = '';
    /** 几个候选地址都回了 404：分发站还没放清单，不是故障 */
    let notFound: number = 0;
    for (const u of urls) {
      try {
        const text: string = await Http.getUrl(u);
        raw = JSON.parse(text) as ManifestRaw;
        hilog.info(0x0000, 'TodayLink', 'update manifest %{public}s', u);
        break;
      } catch (e) {
        lastErr = (e as Error).message;
        // Http.getUrl 对非 200 抛「HTTP <code>」
        if (lastErr.indexOf('404') >= 0) {
          notFound += 1;
        }
      }
    }
    if (raw === undefined) {
      if (notFound === urls.length) {
        // 清单根本没发布，等价于「还没有新版本」。
        // 这里不能报错：只会让用户以为网络或应用坏了，实际情况是分发站没放文件。
        info.ok = true;
        info.available = false;
        info.message = '没有新版本';
        hilog.info(0x0000, 'TodayLink', 'update manifest not published (404), treat as up-to-date');
        UpdateChecker.last = info;
        UpdateChecker.lastAt = Date.now();
        return info;
      }
      info.message = `拿不到更新清单：${lastErr}`;
      hilog.info(0x0000, 'TodayLink', 'update check failed: %{public}s', info.message);
      UpdateChecker.last = info;
      UpdateChecker.lastAt = Date.now();
      return info;
    }

    info.ok = true;
    info.versionName = UpdateChecker.text(raw.versionName, raw.version);
    info.versionCode = UpdateChecker.num(raw.versionCode, raw.code);
    info.url = UpdateChecker.text(raw.hapUrl,
      UpdateChecker.text(raw.pkgUrl, UpdateChecker.text(raw.apkUrl, raw.url)));
    info.notes = raw.changelog !== undefined ? raw.changelog : [];
    info.force = raw.force === true;

    const localCode: number = AppVersion.versionCode();
    if (info.versionCode > 0 && localCode > 0) {
      info.available = info.versionCode > localCode;
    } else {
      // 清单没带 versionCode 时退化成字符串比较（只用于「明显不同」的提示）
      info.available = info.versionName.length > 0 &&
        AppVersion.withV(info.versionName) !== AppVersion.displayV();
    }
    hilog.info(0x0000, 'TodayLink',
      'update check: local=%{public}s(%{public}s) remote=%{public}s(%{public}s) available=%{public}s',
      AppVersion.displayV(), `${localCode}`, AppVersion.withV(info.versionName),
      `${info.versionCode}`, `${info.available}`);
    if (info.available) {
      // 清单字段名各家不同，把最终取到的地址打出来，点不动时一眼看出是不是空
      hilog.info(0x0000, 'TodayLink', 'update url=%{public}s',
        info.url.length > 0 ? info.url : '(EMPTY: 清单没有下载地址字段)');
    }
    UpdateChecker.last = info;
    UpdateChecker.lastAt = Date.now();
    return info;
  }

  private static text(a: string | undefined, b: string | undefined): string {
    if (a !== undefined && a !== null && a.length > 0) {
      return a;
    }
    return b !== undefined && b !== null ? b : '';
  }

  private static num(a: number | undefined, b: number | undefined): number {
    if (a !== undefined && a !== null && a > 0) {
      return a;
    }
    return b !== undefined && b !== null ? b : 0;
  }
}
