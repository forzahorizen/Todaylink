import { common } from '@kit.AbilityKit';
import { Base64 } from './Base64';
import { hilog } from '@kit.PerformanceAnalysisKit';

/**
 * 内置表情包。
 *
 * 字体渲染出来的 emoji 直接打进 resources/rawfile/stickers/*.png，
 * 发送时读成 data URI → 走 /api/upload → 再以 kind='sticker' 发给对方，
 * 这样不依赖任何外部图床，也不会因为版本更新导致老消息裂图。
 */
export class Stickers {
  /** 面板里按顺序展示 */
  static readonly NAMES: string[] = [
    's1', 's2', 's3', 's4', 's5', 's6',
    's7', 's8', 's9', 's10', 's11', 's12'
  ];

  static rawPath(name: string): string {
    return `stickers/${name}.png`;
  }

  /** 读 rawfile → data:image/png;base64,...（失败返回空串） */
  static async dataUri(ctx: common.UIAbilityContext, name: string): Promise<string> {
    try {
      const bytes: Uint8Array = await ctx.resourceManager.getRawFileContent(Stickers.rawPath(name));
      return `data:image/png;base64,${Base64.encode(bytes)}`;
    } catch (e) {
      hilog.error(0x0000, 'TodayLink', `sticker load failed: ${(e as Error).message}`);
      return '';
    }
  }
}
