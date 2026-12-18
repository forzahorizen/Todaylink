import { image } from '@kit.ImageKit';
import { util } from '@kit.ArkTS';
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { photoAccessHelper } from '@kit.MediaLibraryKit';

const MAX_EDGE: number = 256;
const JPEG_QUALITY: number = 70;

/**
 * 头像处理（对应安卓端头像上传）。
 *
 * 服务端要求 data URL，且长度 ≤ 400000 字符（约 300KB 原图）。
 * 这里统一压到 256px / JPEG 70，实测 3-8KB，远低于上限。
 */
export class ImageUtil {
  /** 从相册选一张图 → data URL */
  static async pickAndEncode(): Promise<string> {
    const picker = new photoAccessHelper.PhotoViewPicker();
    const res = await picker.select({
      MIMEType: photoAccessHelper.PhotoViewMIMETypes.IMAGE_TYPE,
      maxSelectNumber: 1
    });
    if (res.photoUris.length === 0) {
      return '';
    }
    return ImageUtil.fromFileUri(res.photoUris[0]);
  }

  static async fromFileUri(uri: string): Promise<string> {
    const file = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
    try {
      const stat = fileIo.statSync(file.fd);
      const buf = new ArrayBuffer(stat.size);
      fileIo.readSync(file.fd, buf);
      return await ImageUtil.fromBuffer(buf);
    } finally {
      fileIo.closeSync(file);
    }
  }

  /** 内置示例图（用于不打开相册也能验证整条上传链路） */
  static async sampleAvatar(ctx: common.UIAbilityContext): Promise<string> {
    const data: Uint8Array = ctx.resourceManager.getMediaContentSync($r('app.media.avatar_sample').id);
    const buf: ArrayBuffer = data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength);
    return await ImageUtil.fromBuffer(buf);
  }

  static async fromBuffer(buf: ArrayBuffer): Promise<string> {
    const src = image.createImageSource(buf);
    const info: image.ImageInfo = await src.getImageInfo();
    const w: number = info.size.width;
    const h: number = info.size.height;
    const scale: number = Math.min(MAX_EDGE / w, MAX_EDGE / h, 1);
    const pm = await src.createPixelMap({
      desiredSize: { width: Math.max(1, Math.round(w * scale)), height: Math.max(1, Math.round(h * scale)) }
    });
    const packer = image.createImagePacker();
    const out: ArrayBuffer = await packer.packing(pm, { format: 'image/jpeg', quality: JPEG_QUALITY });
    const bytes = new Uint8Array(out);
    const b64: string = new util.Base64Helper().encodeToStringSync(bytes);
    pm.release();
    src.release();
    packer.release();
    return `data:image/jpeg;base64,${b64}`;
  }
}
