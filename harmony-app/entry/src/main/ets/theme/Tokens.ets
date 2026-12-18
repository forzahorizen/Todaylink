/**
 * 设计令牌。
 *
 * 基准：TodayLink · 液态玻璃 UI 设计（v1.0.15 / 2026-11-10）
 * 颜色、圆角、字号全部取自原型 CSS 里的 token，不再自己估。
 */
export class T {
  // ---------- 颜色 ----------
  /** 页面底色：中性灰白，不带蓝调 */
  static readonly bg: string = '#F5F5F5';
  /** 卡片（原型 --card；玻璃卡片另用 glass 渐变） */
  static readonly surface: string = '#FFFFFF';
  /** 玻璃卡片底（略透，让极光透出来一点） */
  static readonly cardGlass: string = '#E0FFFFFF';
  /** 下沉块 / 输入框底（原型 --sunken） */
  static readonly sunken: string = '#F1F5F9';
  /** 正文（原型 --ink） */
  static readonly textPrimary: string = '#0F172A';
  /** 次要文字（原型 --ink-soft） */
  static readonly textSecondary: string = '#64748B';
  /** 小字（原型 --ink-faint，已收敛到 4.76:1） */
  static readonly textTertiary: string = '#64748B';

  /** 品牌蓝（原型 --blue） */
  static readonly primary: string = '#2563EB';
  /** 深一档的蓝（按下态 / 渐变尾） */
  static readonly primaryDeep: string = '#1D4ED8';
  /** 品牌浅底 */
  static readonly primarySoft: string = '#EEF4FF';
  /** 天蓝（原型 --sky） */
  static readonly sky: string = '#0EA5E9';
  /** 成功绿（原型 --green） */
  static readonly success: string = '#10B981';
  /** 琥珀（原型 --amber） */
  static readonly warning: string = '#F59E0B';
  /** 红（原型 --red） */
  static readonly danger: string = '#EF4444';
  /** 玫红 / 紫，用于徽章 */
  static readonly rose: string = '#EC4899';
  static readonly violet: string = '#8B5CF6';

  /** 分隔线（原型 --line / --line-soft） */
  static readonly divider: string = '#E2E8F0';
  static readonly dividerSoft: string = '#EEF2F7';

  // ---------- 语义底片（徽章 / 告警条） ----------
  static readonly amberBg: string = '#FFFBEB';
  static readonly amberText: string = '#92400E';
  static readonly amberSub: string = '#B45309';
  static readonly blueBg: string = '#EDF6FB';
  static readonly blueText: string = '#0369A1';

  // 地图相关
  static readonly mapMine: string = '#2563EB';
  static readonly mapPartner: string = '#10B981';
  static readonly sysBarText: string = '#0F172A';
  static readonly inputBg: string = '#F1F5F9';

  // 玻璃
  static readonly glassTint: string = '#C7FFFFFF';
  static readonly glassBorder: string = '#E6FFFFFF';
  /** 卡片投影：0 8px 28px rgba(15,23,42,.08) */
  static readonly shadowColor: string = '#140F172A';

  // ---------- 间距（原型 4 / 8 / 12 / 16 / 24 / 32） ----------
  static readonly s4: number = 4;
  static readonly s8: number = 8;
  static readonly s12: number = 12;
  static readonly s16: number = 16;
  static readonly s20: number = 20;
  static readonly s24: number = 24;
  static readonly s32: number = 32;
  static readonly pagePadding: number = 16;

  // ---------- 圆角（原型 10 / 12 / 16 / 18 / 24 / 999） ----------
  static readonly rCard: number = 22;
  static readonly rTile: number = 14;
  static readonly rChip: number = 999;
  static readonly rBar: number = 33;

  // ---------- 字号（原型 10 / 11 / 12.5 / 14 / 16 / 20 / 24） ----------
  static readonly fsTitle: number = 24;
  static readonly fsSection: number = 14.5;
  static readonly fsBody: number = 12.5;
  static readonly fsCaption: number = 10.5;
  static readonly fsMetric: number = 22;
}
