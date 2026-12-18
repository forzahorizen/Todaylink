/**
 * 网络类型文案。
 *
 * 上报方可能给两种格式：
 * 1. 简写：`cellular` / `wifi` / `ethernet` / `none`（安卓端目前就是这种）
 * 2. 富文本：`中国移动 5G` / `WiFi`（鸿蒙端 DeviceStatus.networkLabel 生成的就是这种）
 *
 * 三处界面各自写过一份映射，后来出现「首页 cellular、详情页正确」的错位，
 * 所以统一收到这里，谁要显示都调这个。
 */
export class NetText {
  static of(raw: string): string {
    if (raw === undefined || raw === null || raw.length === 0) {
      return '-';
    }
    const v: string = raw.trim();
    if (v.length === 0) {
      return '-';
    }
    const low: string = v.toLowerCase();
    if (low === 'none' || low === 'unknown' || low === 'other' || low === 'disconnected') {
      return '-';
    }
    if (low === 'wifi' || low === 'wlan') {
      return 'WiFi';
    }
    if (low === 'cellular' || low === 'cell' || low === 'mobile' || low === '4g' || low === '5g') {
      // 只有制式信息、没有运营商时，退化成「移动数据」；能拿到运营商就别写这五个字
      return low === '4g' || low === '5g' ? `移动数据 ${low.toUpperCase()}` : '移动数据';
    }
    if (low === 'ethernet') {
      return '以太网';
    }
    // 已经是「中国移动 5G」这种富文本：原样显示
    return v;
  }
}
