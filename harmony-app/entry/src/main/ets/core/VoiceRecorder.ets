import { media } from '@kit.MediaKit';
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Permissions } from './Permissions';

/** 一段录好的语音 */
export class VoiceClip {
  /** 沙箱内的绝对路径 */
  path: string = '';
  /** 说话时长（毫秒） */
  ms: number = 0;
  /** 文件字节数 */
  bytes: number = 0;
}

/**
 * 按住说话录音。
 *
 * 只用官方 AVRecorder：AAC-LC / 16kHz / 单声道 / 32kbps。
 * 32kbps 是 AAC 的下限，1 分钟约 240KB，base64 后 320KB，
 * 与图片走同一条 /api/upload 通道，不会被请求体上限拦住。
 */
export class VoiceRecorder {
  /** 最长录音时长：到点自动收尾，别让用户按着一直录 */
  static readonly MAX_MS: number = 60000;
  /** 短于这个时长视为误触，不发送 */
  static readonly MIN_MS: number = 600;

  private rec: media.AVRecorder | undefined = undefined;
  private file: fileIo.File | undefined = undefined;
  private path: string = '';
  private startAt: number = 0;
  private active: boolean = false;
  /** 初始化是异步的：按下后立刻松手时，要等它准备好再收尾 */
  private starting: boolean = false;

  isRecording(): boolean {
    return this.active || this.starting;
  }

  /** 当前已录时长（毫秒），用于浮层上的秒数 */
  elapsed(): number {
    return this.active ? Date.now() - this.startAt : 0;
  }

  /**
   * 开始录音。返回 false = 权限没给或麦克风被占用。
   * 权限走 Permissions 统一申请（部分机型会静默拒绝，所以必须看返回值）。
   */
  async start(ctx: common.UIAbilityContext): Promise<boolean> {
    if (this.isRecording()) {
      return true;
    }
    const granted: boolean = await Permissions.check('ohos.permission.MICROPHONE');
    if (!granted) {
      const res: boolean[] = await Permissions.request(ctx, ['ohos.permission.MICROPHONE']);
      if (!(res.length > 0 && res[0])) {
        hilog.error(0x0000, 'TodayLink', 'voice rec: microphone denied');
        return false;
      }
    }

    this.starting = true;
    try {
      this.path = `${ctx.cacheDir}/voice_${Date.now()}.m4a`;
      this.file = fileIo.openSync(this.path, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE);
      const rec: media.AVRecorder = await media.createAVRecorder();
      const profile: media.AVRecorderProfile = {
        audioBitrate: 32000,
        audioChannels: 1,
        audioCodec: media.CodecMimeType.AUDIO_AAC,
        audioSampleRate: 16000,
        fileFormat: media.ContainerFormatType.CFT_MPEG_4A
      };
      const cfg: media.AVRecorderConfig = {
        audioSourceType: media.AudioSourceType.AUDIO_SOURCE_TYPE_MIC,
        profile: profile,
        url: `fd://${this.file.fd}`
      };
      await rec.prepare(cfg);
      await rec.start();
      this.rec = rec;
      this.startAt = Date.now();
      this.active = true;
      this.starting = false;
      hilog.info(0x0000, 'TodayLink', 'voice rec: start %{public}s', this.path);
      return true;
    } catch (e) {
      // 201 权限 / 5400105 服务异常 / 5400102 状态不允许
      hilog.error(0x0000, 'TodayLink', 'voice rec: start failed %{public}s', (e as Error).message);
      this.starting = false;
      await this.teardown();
      return false;
    }
  }

  /** 收尾并返回录音结果；太短或没声音返回 undefined */
  async stop(): Promise<VoiceClip | undefined> {
    if (this.starting) {
      // 按下就松手：等初始化完成再收尾，否则会留下一个没 stop 的录制器
      const waited: number = await this.waitReady();
      if (waited <= 0) {
        return undefined;
      }
    }
    if (!this.active) {
      return undefined;
    }
    const ms: number = Date.now() - this.startAt;
    const path: string = this.path;
    await this.teardown();
    let bytes: number = 0;
    try {
      bytes = fileIo.statSync(path).size;
    } catch (e) {
      bytes = 0;
    }
    if (ms < VoiceRecorder.MIN_MS || bytes <= 0) {
      this.removeFile(path);
      return undefined;
    }
    const clip: VoiceClip = new VoiceClip();
    clip.path = path;
    clip.ms = ms;
    clip.bytes = bytes;
    hilog.info(0x0000, 'TodayLink', 'voice rec: stop %{public}sms %{public}sB', `${ms}`, `${bytes}`);
    return clip;
  }

  /** 上滑取消：停掉并删文件 */
  async cancel(): Promise<void> {
    if (this.starting) {
      await this.waitReady();
    }
    const path: string = this.path;
    await this.teardown();
    this.removeFile(path);
  }

  /** 把文件读成 data URI，交给 Api.uploadFile */
  readDataUri(clip: VoiceClip): string {
    let file: fileIo.File | undefined = undefined;
    try {
      file = fileIo.openSync(clip.path, fileIo.OpenMode.READ_ONLY);
      const buf: ArrayBuffer = new ArrayBuffer(clip.bytes);
      const n: number = fileIo.readSync(file.fd, buf);
      const bytes: Uint8Array = new Uint8Array(buf.slice(0, n));
      return `data:audio/mp4;base64,${VoiceRecorder.toBase64(bytes)}`;
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'voice read failed: %{public}s', (e as Error).message);
      return '';
    } finally {
      if (file !== undefined) {
        try {
          fileIo.closeSync(file);
        } catch (e) {
          // 忽略
        }
      }
    }
  }

  /** 发完就把临时文件删掉：语音只留服务端那份 */
  removeFile(path: string): void {
    if (path.length === 0) {
      return;
    }
    try {
      fileIo.unlinkSync(path);
    } catch (e) {
      // 忽略
    }
  }

  /** 轮询等初始化结束，返回可录音的剩余状态 */
  private async waitReady(): Promise<number> {
    let waited: number = 0;
    while (this.starting && waited < 1500) {
      await new Promise<void>((resolve: () => void): void => {
        setTimeout(resolve, 50);
      });
      waited += 50;
    }
    return this.active ? 1 : 0;
  }

  /** 停 + 释放 + 关文件，任何一步失败都不影响后面 */
  private async teardown(): Promise<void> {
    const rec: media.AVRecorder | undefined = this.rec;
    this.rec = undefined;
    this.active = false;
    this.starting = false;
    if (rec !== undefined) {
      try {
        await rec.stop();
      } catch (e) {
        // 没真正开始录时会抛，忽略
      }
      try {
        await rec.release();
      } catch (e) {
        // 忽略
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
  }

  private static toBase64(bytes: Uint8Array): string {
    const chars: string = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    let out: string = '';
    const len: number = bytes.length;
    let i: number = 0;
    while (i < len) {
      const c1: number = bytes[i++];
      const has2: boolean = i < len;
      const c2: number = has2 ? bytes[i++] : 0;
      const has3: boolean = i < len;
      const c3: number = has3 ? bytes[i++] : 0;
      out += chars.charAt(c1 >> 2);
      out += chars.charAt(((c1 & 3) << 4) | (c2 >> 4));
      out += has2 ? chars.charAt(((c2 & 15) << 2) | (c3 >> 6)) : '=';
      out += has3 ? chars.charAt(c3 & 63) : '=';
    }
    return out;
  }
}
