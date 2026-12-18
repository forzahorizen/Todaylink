/**
 * 地理计算。对应安卓端 core/GeoUtils.kt。
 * 纯函数，无平台依赖——可以脱离设备单测。
 */
export class GeoUtils {
  private static readonly EARTH_R: number = 6371000.0;

  /** 坐标是否有效（0,0 视为无效：那是「没有定位」的常见默认值） */
  static isCoordValid(lat: number, lon: number): boolean {
    if (!Number.isFinite(lat) || !Number.isFinite(lon)) {
      return false;
    }
    if (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
      return false;
    }
    return !(lat === 0 && lon === 0);
  }

  /** 两点球面距离（米），Haversine */
  static distanceMeters(lat1: number, lon1: number, lat2: number, lon2: number): number {
    const dLat: number = GeoUtils.rad(lat2 - lat1);
    const dLon: number = GeoUtils.rad(lon2 - lon1);
    const a: number =
      Math.sin(dLat / 2) * Math.sin(dLat / 2) +
      Math.cos(GeoUtils.rad(lat1)) * Math.cos(GeoUtils.rad(lat2)) *
      Math.sin(dLon / 2) * Math.sin(dLon / 2);
    const c: number = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    return GeoUtils.EARTH_R * c;
  }

  /** 方位角（0–360，正北为 0） */
  static bearing(lat1: number, lon1: number, lat2: number, lon2: number): number {
    const p1: number = GeoUtils.rad(lat1);
    const p2: number = GeoUtils.rad(lat2);
    const dl: number = GeoUtils.rad(lon2 - lon1);
    const y: number = Math.sin(dl) * Math.cos(p2);
    const x: number = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
    const deg: number = GeoUtils.deg(Math.atan2(y, x));
    return (deg + 360) % 360;
  }

  private static rad(d: number): number {
    return d * Math.PI / 180;
  }

  private static deg(r: number): number {
    return r * 180 / Math.PI;
  }

  // ---------------- 坐标系 ----------------
  //
  // 系统定位给的是 WGS-84，高德/腾讯/百度这类国内底图用的是 GCJ-02（「火星坐标系」）。
  // 直接把 WGS-84 丢给高德画点，全国范围会固定偏移 300~800 米——
  // 这就是「定位看起来不准」的主因，渲染前必须转换。
  // **存储、距离计算、行程识别仍统一用 WGS-84**，只在画地图和逆地理编码时转。

  private static readonly GCJ_A: number = 6378245.0;
  private static readonly GCJ_EE: number = 0.00669342162296594323;

  /** 粗略判断是否在中国境外（境外不做偏移） */
  static isOutOfChina(lat: number, lon: number): boolean {
    return lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271;
  }

  private static transformLat(x: number, y: number): number {
    let ret: number = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
    ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
    ret += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0;
    ret += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
    return ret;
  }

  private static transformLon(x: number, y: number): number {
    let ret: number = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
    ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
    ret += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0;
    ret += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
    return ret;
  }

  /** WGS-84 → GCJ-02，用于在高德地图上正确落点 / 逆地理编码 */
  static wgs84ToGcj02(lat: number, lon: number): Gps {
    if (GeoUtils.isOutOfChina(lat, lon)) {
      return new Gps(lat, lon);
    }
    let dLat: number = GeoUtils.transformLat(lon - 105.0, lat - 35.0);
    let dLon: number = GeoUtils.transformLon(lon - 105.0, lat - 35.0);
    const radLat: number = lat / 180.0 * Math.PI;
    let magic: number = Math.sin(radLat);
    magic = 1 - GeoUtils.GCJ_EE * magic * magic;
    const sqrtMagic: number = Math.sqrt(magic);
    dLat = (dLat * 180.0) / ((GeoUtils.GCJ_A * (1 - GeoUtils.GCJ_EE)) / (magic * sqrtMagic) * Math.PI);
    dLon = (dLon * 180.0) / (GeoUtils.GCJ_A / sqrtMagic * Math.cos(radLat) * Math.PI);
    return new Gps(lat + dLat, lon + dLon);
  }

  /** GCJ-02 → WGS-84（迭代反算，误差 < 1 米） */
  static gcj02ToWgs84(lat: number, lon: number): Gps {
    if (GeoUtils.isOutOfChina(lat, lon)) {
      return new Gps(lat, lon);
    }
    let wgsLat: number = lat;
    let wgsLon: number = lon;
    for (let i = 0; i < 5; i++) {
      const g: Gps = GeoUtils.wgs84ToGcj02(wgsLat, wgsLon);
      wgsLat += lat - g.lat;
      wgsLon += lon - g.lon;
    }
    return new Gps(wgsLat, wgsLon);
  }
}

/** 经纬度对（ArkTS 没有 Pair，用一个小类） */
export class Gps {
  lat: number;
  lon: number;

  constructor(lat: number, lon: number) {
    this.lat = lat;
    this.lon = lon;
  }
}
