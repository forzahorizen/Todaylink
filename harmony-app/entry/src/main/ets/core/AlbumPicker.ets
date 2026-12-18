import { photoAccessHelper } from '@kit.MediaLibraryKit';
import { image } from '@kit.ImageKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';

/** 选好并（必要时）转好的相册图片 */
export class AlbumPicked {
  dataUri: string = '';
  width: number = 0;
  height: number = 0;
  bytes: number = 0;
}

/**
 * 相册选图：这不是「原图仓库」，是两个人一起翻的相册。
 *
 * 之前 12MB 以内的原图直接上传，一张手机照片能有 9MB：详情页要下 8 秒，
 * 而共享元素转场只有 300 多毫秒，点开时大图还没到，只看到缩略图消失、
 * 过一会儿图突然出现（＝用户说的「没有中间的动画」）。
 * 现在统一按长边 1600 / JPEG 84 转码（约 300～600KB），转场首帧就能有内容。
 * 小图（含 GIF）原样上传，不折腾。
 */
export class AlbumPicker {
  /** 超过这个大小才转码：小图原样保留（GIF 还能保住动画） */
  private static readonly PASS_BYTES: number = 600 * 1024;
  /** 转码后的目标上限，超过就继续降质量 */
  private static readonly MAX_BYTES: number = 1600 * 1024;
  /** 转码长边。1080 宽的屏幕上，1600 已经比显示尺寸大一截 */
  private static readonly MAX_SIDE: number = 1600;

  static async pick(): Promise<AlbumPicked | undefined> {
    try {
      const options = new photoAccessHelper.PhotoSelectOptions();
      options.MIMEType = photoAccessHelper.PhotoViewMIMETypes.IMAGE_TYPE;
      options.maxSelectNumber = 1;
      const picker = new photoAccessHelper.PhotoViewPicker();
      const res = await picker.select(options);
      if (res.photoUris === undefined || res.photoUris.length === 0) {
        return undefined;
      }
      return await AlbumPicker.prepare(res.photoUris[0]);
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'album pick failed: %{public}s', (e as Error).message);
      return undefined;
    }
  }

  private static async prepare(uri: string): Promise<AlbumPicked | undefined> {
    let file: fileIo.File | undefined = undefined;
    try {
      file = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
      const stat = fileIo.statSync(file.fd);
      let buf: ArrayBuffer = new ArrayBuffer(stat.size);
      fileIo.readSync(file.fd, buf);
      fileIo.closeSync(file);
      file = undefined;

      const src: image.ImageSource = image.createImageSource(buf);
      const info: image.ImageInfo = await src.getImageInfo();
      const w: number = info.size.width;
      const h: number = info.size.height;

      const mime: string = AlbumPicker.sniffMime(buf);
      const supported: boolean = mime === 'image/jpeg' || mime === 'image/png'
        || mime === 'image/webp' || mime === 'image/gif';

      let out: ArrayBuffer = buf;
      let outMime: string = mime;
      // 输出尺寸：原样上传时等于原图；转码时是缩放后的实际尺寸（服务端只存不校验，但要存对）
      let outW: number = w;
      let outH: number = h;
      if (supported && stat.size <= AlbumPicker.PASS_BYTES) {
        // 小图原样上传
        out = buf;
        outMime = mime;
      } else {
        // 太大或非常规格式（HEIC 等）：解码后转 JPEG，逐级降质量
        const scale: number = Math.min(1, AlbumPicker.MAX_SIDE / Math.max(w, h));
        const tw: number = Math.max(1, Math.round(w * scale));
        const th: number = Math.max(1, Math.round(h * scale));
        outW = tw;
        outH = th;
        const pm: image.PixelMap = await src.createPixelMap({ desiredSize: { width: tw, height: th } });
        const packer: image.ImagePacker = image.createImagePacker();
        let q: number = 84;
        let packed: ArrayBuffer = await packer.packing(pm, { format: 'image/jpeg', quality: q });
        while (packed.byteLength > AlbumPicker.MAX_BYTES && q > 40) {
          q -= 10;
          packed = await packer.packing(pm, { format: 'image/jpeg', quality: q });
        }
        out = packed;
        outMime = 'image/jpeg';
        pm.release();
        packer.release();
      }
      src.release();

      const outObj: AlbumPicked = new AlbumPicked();
      outObj.dataUri = `data:${outMime};base64,${AlbumPicker.toB64(out)}`;
      outObj.width = outW;
      outObj.height = outH;
      outObj.bytes = out.byteLength;
      return outObj;
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'album prepare failed: %{public}s', (e as Error).message);
      return undefined;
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

  /** 按魔数识别格式，认不出返回空串（调用方转 JPEG） */
  private static sniffMime(buf: ArrayBuffer): string {
    const b: Uint8Array = new Uint8Array(buf);
    if (b.length >= 3 && b[0] === 0xFF && b[1] === 0xD8 && b[2] === 0xFF) {
      return 'image/jpeg';
    }
    if (b.length >= 4 && b[0] === 0x89 && b[1] === 0x50 && b[2] === 0x4E && b[3] === 0x47) {
      return 'image/png';
    }
    if (b.length >= 6 && b[0] === 0x47 && b[1] === 0x49 && b[2] === 0x46 && b[3] === 0x38) {
      return 'image/gif';
    }
    if (b.length >= 12 && b[0] === 0x52 && b[1] === 0x49 && b[2] === 0x46 && b[3] === 0x46
      && b[8] === 0x57 && b[9] === 0x45 && b[10] === 0x42 && b[11] === 0x50) {
      return 'image/webp';
    }
    return '';
  }

  private static toB64(buf: ArrayBuffer): string {
    return new util.Base64Helper().encodeToStringSync(new Uint8Array(buf));
  }
}
