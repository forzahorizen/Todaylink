/**
 * 本机私有配置模板（这份模板可以入库）。
 *
 * 用法：把本文件复制为同目录的 `LocalSecrets.ets`，填入自己的值。
 * `LocalSecrets.ets` 已写进 .gitignore，**不要提交它**（里面有真实 Key）。
 *
 * - AMAP_WEB_KEY      高德「Web 服务」Key —— 逆地理编码 restapi.amap.com 用
 * - AMAP_HARMONY_KEY  高德 HarmonyOS 平台 SDK Key —— 绑 bundleName + 签名
 *
 * 两个 Key 都在高德开放平台申请，类型不同不能混用。留空也能编译：
 * 地图/逆地理编码会不可用，其它功能不受影响。
 */
export const AMAP_WEB_KEY: string = '';
export const AMAP_HARMONY_KEY: string = '';
