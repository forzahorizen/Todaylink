import { media } from '@kit.MediaKit';
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { Http } from '../net/Http';

/**
 * 语音消息播放器。
 *
 * 先用 Http.getBytes 把音频下到 cacheDir，再交给 AVPlayer 播本地文件：
 * 1) AVPlayer 直接播 https 时对自签证书不友好，走 HTTP 层能复用已有的网络配置；
 * 2) 同一条语音重复点不用反复下载。
 *
 * 单实例只播一条：点另一条会先停掉当前这条。
 */
export class VoicePlayer {
  private player: media.AVPlayer | undefined = undefined;
  private file: fileIo.File | undefined = undefined;
  private key: string = '';
  private busy: boolean = false;
  private cacheDir: string = '';

  /** 播放状态回调：key 开始播 / 结束播（含被打断） */
  onState: (key: string, playing: boolean) => void = (key: string, playing: boolean): void => {};
  /** 拿到时长回调（毫秒）：给人发来的语音补上气泡上的秒数 */
  onDuration: (key: string, ms: number) => void = (key: string, ms: number): void => {};

  currentKey(): string {
    return this.key;
  }

  isPlaying(key: string): boolean {
    return this.key.length > 0 && this.key === key;
  }

  /** 点同一条 = 停止；点另一条 = 切过去 */
  async play(ctx: common.UIAbilityContext, url: string, key: string): Promise<void> {
    if (this.key.length > 0 && this.key === key) {
      await this.stop();
      return;
    }
    if (this.busy) {
      return;
    }
    this.busy = true;
    this.cacheDir = ctx.cacheDir;
    try {
      await this.stop();
      const path: string = await VoicePlayer.localCopy(ctx, url);
      const file: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const p: media.AVPlayer = await media.createAVPlayer();
      this.player = p;
      this.file = file;
      this.key = key;
      p.on('stateChange', (state: media.AVPlayerState): void => {
        this.onPlayerState(state);
      });
      p.on('error', (err: BusinessError): void => {
        hilog.error(0x0000, 'TodayLink', 'voice play error: %{public}s %{public}s',
          `${err.code}`, err.message);
        this.finish();
      });
      p.url = `fd://${file.fd}`;
      this.busy = false;
      this.onState(key, true);
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'voice play failed: %{public}s', (e as Error).message);
      this.busy = false;
      await this.stop();
    }
  }

  async stop(): Promise<void> {
    const k: string = this.key;
    this.key = '';
    const p: media.AVPlayer | undefined = this.player;
    this.player = undefined;
    if (p !== undefined) {
      try {
        await p.release();
      } catch (e) {
        // 已经释放过
      }
    }
    if (this.file !== undefined) {
      try {
        fileIo.closeSync(this.file);
      } catch (e) {
        // 忽略
      }
      this.file = undefined;
    }
    if (k.length > 0) {
      this.onState(k, false);
    }
  }

  private onPlayerState(state: media.AVPlayerState): void {
    const p: media.AVPlayer | undefined = this.player;
    if (p === undefined) {
      return;
    }
    if (state === 'initialized') {
      p.prepare().catch((e: Error): void => {
        hilog.error(0x0000, 'TodayLink', 'voice prepare failed: %{public}s', e.message);
        this.finish();
      });
    } else if (state === 'prepared') {
      // prepared 之后 duration 才有效，顺手回传，气泡就能显示秒数
      const ms: number | undefined = p.duration;
      if (ms !== undefined && ms > 0) {
        this.onDuration(this.key, ms);
      }
      p.play().catch((e: Error): void => {
        hilog.error(0x0000, 'TodayLink', 'voice play start failed: %{public}s', e.message);
        this.finish();
      });
    } else if (state === 'completed') {
      this.finish();
    }
  }

  /** 播完 / 出错：释放资源并通知 UI 复位 */
  private finish(): void {
    this.stop();
  }

  /** 缓存命中就直接用，否则下载一次 */
  private static async localCopy(ctx: common.UIAbilityContext, url: string): Promise<string> {
    const path: string = `${ctx.cacheDir}/voice_${VoicePlayer.hash(url)}.m4a`;
    try {
      if (fileIo.accessSync(path)) {
        return path;
      }
    } catch (e) {
      // 不存在，往下走
    }
    const buf: ArrayBuffer = await Http.getBytes(url);
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
    try {
      fileIo.writeSync(f.fd, buf);
    } finally {
      fileIo.closeSync(f);
    }
    return path;
  }

  private static hash(s: string): string {
    let h: number = 5381;
    for (let i = 0; i < s.length; i++) {
      h = ((h << 5) + h + s.charCodeAt(i)) & 0x7fffffff;
    }
    return h.toString(16);
  }
}
