/**
 * 统一使用北京时间（Asia/Shanghai，UTC+8）。
 *
 * 服务端的「按天」统计（日志、后台聚合、行程/留存清理、异性时段判断）
 * 都依赖进程本地时区；容器默认是 UTC，会让零点从北京时间 08:00 才切换。
 * 这个模块必须在 index.ts 的最前面导入，早于其它业务模块；
 * 同时 Dockerfile / compose / .env / install.sh 也都会固定 TZ=Asia/Shanghai。
 */
process.env.TZ = 'Asia/Shanghai';

export const APP_TIMEZONE = 'Asia/Shanghai';
