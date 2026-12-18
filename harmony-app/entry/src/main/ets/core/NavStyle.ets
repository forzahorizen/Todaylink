import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';

/**
 * 导航栏 / 标题栏的材质设置。
 *
 * 存两件事：
 *   1. 档位（0~3，`navMaterialStyle`）：早期 HDS `MaterialLevel` 实验的遗留。
 *      实测四档差异极小（整块像素差 mean 1.7~2.5），当前组件**不消费**，
 *      保留读写只为兼容旧数据；
 *   2. 系统材质开关（`navMaterialOn`）：决定 `PageTitleBar` / `GlassNavBar`
 *      是否挂 `systemMaterial`（API 26 沉浸光感）。
 */
export class NavStyle {
  private static readonly KEY: string = 'navMaterialStyle';
  private static readonly KEY_ON: string = 'navMaterialOn';

  /** 默认档：自适应（跟随系统策略） */
  static readonly DEFAULT: number = 0;

  static readonly LABELS: string[] = ['自适应', '柔和', '顺滑', '精致'];
  static readonly DETAILS: string[] = [
    '跟随系统策略，官方示例默认档',
    '更柔和的过渡（GENTLE）',
    '更顺滑的高光（SMOOTH）',
    '更精致的高光与层次（EXQUISITE）'
  ];

  static async load(ctx: common.UIAbilityContext): Promise<number> {
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      const v = await st.get(NavStyle.KEY, NavStyle.DEFAULT) as number;
      const n: number = Number(v);
      // 过早期版本存过 0~4 的其它档位，超出范围的归到默认
      return n >= 0 && n <= 3 ? n : NavStyle.DEFAULT;
    } catch (e) {
      return NavStyle.DEFAULT;
    }
  }

  static async save(ctx: common.UIAbilityContext, index: number): Promise<void> {
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      await st.put(NavStyle.KEY, index);
      await st.flush();
    } catch (e) {
      // 忽略
    }
  }

  /**
   * 读取系统材质开关（默认开）。
   *
   * 默认值改成的理由：关掉材质时导航栏整体是透明的，标签直接压在页面内容上，
   * 新装用户第一眼就是「导航栏坏了」。旧版本关过材质的仍按存下的 false 走。
   */
  static async loadMaterial(ctx: common.UIAbilityContext): Promise<boolean> {
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      return await st.get(NavStyle.KEY_ON, true) as boolean;
    } catch (e) {
      return true;
    }
  }

  /** 写入系统材质开关 */
  static async saveMaterial(ctx: common.UIAbilityContext, on: boolean): Promise<void> {
    try {
      const st = await preferences.getPreferences(ctx, 'todaylink');
      await st.put(NavStyle.KEY_ON, on);
      await st.flush();
    } catch (e) {
      // 忽略
    }
  }
}
