import { cameraPicker } from '@kit.CameraKit';
import { camera } from '@kit.CameraKit';
import { photoAccessHelper } from '@kit.MediaLibraryKit';
import { image } from '@kit.ImageKit';
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/** 选好并压好的图片 */
export class PickedImage {
  /** data:image/jpeg;base64,... */
  dataUri: string = '';
  width: number = 0;
  height: number = 0;
  /** 压缩后的字节数 */
  bytes: number = 0;
}

/**
 * 聊天图片选择：拍照 or 相册，统一压成 JPEG。
 *
 * 压到 ≤ 180KB（base64 约 240KB），既够看清，又不会被服务端的请求体上限拒绝。
 */
export class ImagePicker {
  private static readonly MAX_BYTES: number = 180 * 1024;
  private static readonly MAX_SIDE: number = 1280;

  /** 调用系统相机拍照 */
  static async fromCamera(ctx: common.UIAbilityContext): Promise<PickedImage | undefined> {
    try {
      const profile: cameraPicker.PickerProfile = {
        cameraPosition: camera.CameraPosition.CAMERA_POSITION_BACK
      };
      const res = await cameraPicker.pick(ctx, [cameraPicker.PickerMediaType.PHOTO], profile);
      if (res.resultUri === undefined || res.resultUri.length === 0) {
        return undefined;
      }
      return await ImagePicker.compress(res.resultUri);
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'camera pick failed: %{public}s', (e as Error).message);
      return undefined;
    }
  }

  /** 从相册选择 */
  static async fromAlbum(ctx: common.UIAbilityContext): Promise<PickedImage | undefined> {
    try {
      const options = new photoAccessHelper.PhotoSelectOptions();
      options.MIMEType = photoAccessHelper.PhotoViewMIMETypes.IMAGE_TYPE;
      options.maxSelectNumber = 1;
      const picker = new photoAccessHelper.PhotoViewPicker();
      const res = await picker.select(options);
      if (res.photoUris === undefined || res.photoUris.length === 0) {
        return undefined;
      }
      return await ImagePicker.compress(res.photoUris[0]);
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'album pick failed: %{public}s', (e as Error).message);
      return undefined;
    }
  }

  /** uri → 解码 → 缩放 → JPEG → base64（逐步降质量直到达标） */
  private static async compress(uri: string): Promise<PickedImage | undefined> {
    let file: fileIo.File | undefined = undefined;
    try {
      file = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
      const src: image.ImageSource = image.createImageSource(file.fd);

      const info: image.ImageInfo = await src.getImageInfo();
      const scale: number = Math.min(1, ImagePicker.MAX_SIDE / Math.max(info.size.width, info.size.height));
      const targetW: number = Math.max(1, Math.round(info.size.width * scale));
      const targetH: number = Math.max(1, Math.round(info.size.height * scale));

      const opts: image.DecodingOptions = {
        desiredSize: { width: targetW, height: targetH }
      };
      const pixel: image.PixelMap = await src.createPixelMap(opts);

      const packer: image.ImagePacker = image.createImagePacker();
      let quality: number = 75;
      let buf: ArrayBuffer = await packer.packing(pixel, { format: 'image/jpeg', quality: quality });
      while (buf.byteLength > ImagePicker.MAX_BYTES && quality > 25) {
        quality -= 15;
        buf = await packer.packing(pixel, { format: 'image/jpeg', quality: quality });
      }

      const out: PickedImage = new PickedImage();
      out.bytes = buf.byteLength;
      out.width = targetW;
      out.height = targetH;
      out.dataUri = `data:image/jpeg;base64,${ImagePicker.toBase64(buf)}`;
      hilog.info(0x0000, 'TodayLink', 'image compressed %{public}sx%{public}s %{public}sB q=%{public}s',
        `${targetW}`, `${targetH}`, `${buf.byteLength}`, `${quality}`);
      return out;
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', 'compress failed: %{public}s', (e as Error).message);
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

  private static toBase64(buf: ArrayBuffer): string {
    const bytes: Uint8Array = new Uint8Array(buf);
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
