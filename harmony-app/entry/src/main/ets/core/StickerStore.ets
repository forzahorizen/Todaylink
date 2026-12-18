import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { Base64 } from './Base64';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Http } from '../net/Http';

/** 一个已收藏的表情：文件名 + 可直接给 Image 用的 data URI */
export class SavedSticker {
  name: string = '';
  uri: string = '';
}

/**
 * 表情收藏夹：存在应用沙箱 filesDir/stickers 下。
 *
 * 只存图片文件、不上传服务端 —— 收藏是「我这台手机」的偏好，
 * 换设备不跟着走（否则列表里的表情会莫名其妙变多）。
 * 发送时才读成 data URI 走 /api/upload。
 */
export class StickerStore {
  private static readonly MAX: number = 60;

  private static dir(ctx: common.UIAbilityContext): string {
    return `${ctx.filesDir}/stickers`;
  }

  private static ensureDir(ctx: common.UIAbilityContext): string {
    const d: string = StickerStore.dir(ctx);
    try {
      if (!fileIo.accessSync(d)) {
        fileIo.mkdirSync(d, true);
      }
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', `sticker dir failed: ${(e as Error).message}`);
    }
    return d;
  }

  /** 保存一条 data URI，返回文件名；失败返回空串 */
  static async save(ctx: common.UIAbilityContext, dataUri: string): Promise<string> {
    const m: RegExpMatchArray | null = dataUri.match(/^data:image\/(png|jpeg|jpg|webp);base64,(.+)$/);
    if (m === null) {
      return '';
    }
    const ext: string = m[1] === 'jpeg' ? 'jpg' : m[1];
    const bytes: Uint8Array = new util.Base64Helper().decodeSync(m[2]);
    const name: string = `s_${Date.now()}.${ext}`;
    try {
      const d: string = StickerStore.ensureDir(ctx);
      const f = fileIo.openSync(`${d}/${name}`, fileIo.OpenMode.CREATE | fileIo.OpenMode.WRITE_ONLY);
      fileIo.writeSync(f.fd, bytes.buffer);
      fileIo.closeSync(f);
      StickerStore.trim(ctx);
      return name;
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', `sticker save failed: ${(e as Error).message}`);
      return '';
    }
  }

  /** 从网络地址收藏：服务端存的是 /uploads/xxx.png，需要先下载 */
  static async saveFromUrl(ctx: common.UIAbilityContext, url: string): Promise<string> {
    try {
      const buf: ArrayBuffer = await Http.getBytes(url);
      const bytes: Uint8Array = new Uint8Array(buf);
      let ext: string = 'png';
      const low: string = url.toLowerCase();
      if (low.indexOf('.jpg') >= 0 || low.indexOf('.jpeg') >= 0) {
        ext = 'jpg';
      } else if (low.indexOf('.webp') >= 0) {
        ext = 'webp';
      }
      const name: string = `s_${Date.now()}.${ext}`;
      const d: string = StickerStore.ensureDir(ctx);
      const f = fileIo.openSync(`${d}/${name}`, fileIo.OpenMode.CREATE | fileIo.OpenMode.WRITE_ONLY);
      fileIo.writeSync(f.fd, bytes.buffer);
      fileIo.closeSync(f);
      StickerStore.trim(ctx);
      return name;
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', `sticker download failed: ${(e as Error).message}`);
      return '';
    }
  }

  /** 收藏列表（新的在前） */
  static async list(ctx: common.UIAbilityContext): Promise<SavedSticker[]> {
    const out: SavedSticker[] = [];
    try {
      const d: string = StickerStore.ensureDir(ctx);
      const names: string[] = fileIo.listFileSync(d);
      names.sort((a: string, b: string): number => b.localeCompare(a));
      for (const n of names) {
        if (!n.startsWith('s_')) {
          continue;
        }
        const uri: string = await StickerStore.dataUri(ctx, n);
        if (uri.length > 0) {
          const s: SavedSticker = new SavedSticker();
          s.name = n;
          s.uri = uri;
          out.push(s);
        }
      }
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', `sticker list failed: ${(e as Error).message}`);
    }
    hilog.info(0x0000, 'TodayLink', `sticker list: ${out.length} saved`);
    return out;
  }

  /** 读成 data URI（给 Image 显示 / 发送用） */
  static async dataUri(ctx: common.UIAbilityContext, name: string): Promise<string> {
    try {
      const path: string = `${StickerStore.dir(ctx)}/${name}`;
      const stat = fileIo.statSync(path);
      const buf: ArrayBuffer = new ArrayBuffer(stat.size);
      const f = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const bytes: Uint8Array = new Uint8Array(buf);
      let mime: string = 'image/png';
      if (name.endsWith('.jpg')) {
        mime = 'image/jpeg';
      } else if (name.endsWith('.webp')) {
        mime = 'image/webp';
      }
      return `data:${mime};base64,${Base64.encode(bytes)}`;
    } catch (e) {
      return '';
    }
  }

  static delete(ctx: common.UIAbilityContext, name: string): void {
    try {
      fileIo.unlinkSync(`${StickerStore.dir(ctx)}/${name}`);
    } catch (e) {
      // 忽略
    }
  }

  /** 超出上限时删最旧的，避免沙箱无限膨胀 */
  private static trim(ctx: common.UIAbilityContext): void {
    try {
      const d: string = StickerStore.dir(ctx);
      const names: string[] = fileIo.listFileSync(d).filter((n: string): boolean => n.startsWith('s_'));
      if (names.length <= StickerStore.MAX) {
        return;
      }
      names.sort((a: string, b: string): number => a.localeCompare(b));
      const drop: number = names.length - StickerStore.MAX;
      for (let i = 0; i < drop; i++) {
        StickerStore.delete(ctx, names[i]);
      }
    } catch (e) {
      // 忽略
    }
  }
}
