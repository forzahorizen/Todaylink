import {
  AMap, BitmapDescriptor, BitmapDescriptorFactory, CameraUpdateFactory, LatLng, LatLngBounds,
  MapView, MapViewComponent, MapViewManager, MarkerOptions, PolylineOptions
} from '@amap/amap_lbs_map3d';
import { router } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Api, DAY_MS } from '../net/Api';
import { HistoryResp } from '../net/ApiModels';
import { TripsResp } from '../net/ApiModels';
import { GeoUtils, Gps } from '../track/GeoUtils';
import { DayLine, RouteBounds, RouteGeom, RoutePoint } from '../track/RouteGeom';
import { T } from '../theme/Tokens';

interface RouteArgs {
  userId: string;
  dayStart: number;
}

/**
 * 内嵌的「某天路线」小地图。
 *
 * 用途：报告页内嵌可看路线（内嵌态关手势，点击进全屏）。
 * 折线解析、停留点排序、包围盒都由 RouteGeom 统一处理，这里只管画。
 */
@Component
export struct RouteMap {
  @Prop @Watch('onDayChanged') userId: string;
  @Prop @Watch('onDayChanged') dayStart: number;
  @Prop mapHeight: number;
  @State empty: boolean = false;
  /** 相机定位之前用占位盖住，避免默认的北京先闪一下 */
  @State ready: boolean = false;
  @State summary: string = '';
  private map: AMap | undefined = undefined;
  private mapView: MapView | undefined = undefined;
  private createdCb: ((mv?: MapView) => void) | undefined = undefined;
  private pinNum: number = 0;
  private pinColor: string = '';
  private loadedKey: string = '';
  /** 绘制代次：draw 里有 await，过期结果直接丢弃，避免折线叠加 */
  private drawSeq: number = 0;
  private reloadTimer: number = -1;

  aboutToAppear(): void {
    const cb = (mv?: MapView): void => {
      if (!mv) {
        return;
      }
      // 全局回调对所有 MapView 生效，只接管自己这一个，避免抢到首页/全屏页的地图
      if (this.mapView !== undefined) {
        return;
      }
      this.mapView = mv;
      mv.onCreate();
      mv.getMapAsync((map: AMap) => {
        this.map = map;
        // 内嵌地图只做预览：关掉所有手势，拖动/缩放交给外层滚动，全屏页才可操作
        const ui = map.getUiSettings();
        if (ui !== undefined) {
          ui.setAllGesturesEnabled(false);
        }
        this.draw();
      });
    };
    this.createdCb = cb;
    MapViewManager.getInstance().registerMapViewCreatedCallback(cb);
    // 头像/坐标是异步来的，1.5 秒后再画一次，避免首个图标落到默认兜底图
    this.reloadTimer = setTimeout((): void => {
      this.lastKeyReset();
    }, 1500);
  }

  aboutToDisappear(): void {
    if (this.reloadTimer !== -1) {
      clearTimeout(this.reloadTimer);
      this.reloadTimer = -1;
    }
    const cb = this.createdCb;
    if (cb !== undefined) {
      try {
        MapViewManager.getInstance().unregisterMapViewCreatedCallback(cb);
      } catch (e) {
        // 忽略
      }
      this.createdCb = undefined;
    }
    const mv = this.mapView;
    if (mv !== undefined) {
      try {
        mv.onDestroy();
      } catch (e) {
        // 忽略
      }
      this.mapView = undefined;
    }
    // 递增代次并丢掉 map：销毁后还在飞行中的 draw 回来不能再往已销毁的地图上画
    this.drawSeq += 1;
    this.map = undefined;
  }

  onDayChanged(): void {
    this.draw();
  }

  private lastKeyReset(): void {
    this.loadedKey = '';
    this.draw();
  }

  private async draw(): Promise<void> {
    const map = this.map;
    if (map === undefined || this.dayStart <= 0 || this.userId.length === 0) {
      return;
    }
    const key: string = `${this.userId}_${this.dayStart}`;
    if (key === this.loadedKey) {
      return;
    }
    const seq: number = ++this.drawSeq;

    try {
      const r: TripsResp = await Api.trips(this.userId, this.dayStart, this.dayStart + DAY_MS);
      // await 期间可能切了日期或地图已重建：过期结果直接丢弃
      if (seq !== this.drawSeq || this.map !== map) {
        return;
      }
      const segBounds: RouteBounds = RouteGeom.emptyBounds();
      const segs: Gps[][] = RouteGeom.tripSegments(r.trips, segBounds);

      /*
       * 当天路线以「全天原始定位点」为主：行程的折线本来就是从这些点里抽的，
       * 用原始点才不会漏掉不够「成段」的短距离移动。
       *
       * 以前反过来——只有 0 段行程时才画原始点，一旦识别出第一段行程，
       * 早上那截短轨迹就整条消失，看着就像被后面那条长路径吃掉了。
       */
      let histPts: RoutePoint[] = [];
      try {
        const h: HistoryResp = await Api.history(this.userId, this.dayStart, this.dayStart + DAY_MS);
        if (seq !== this.drawSeq || this.map !== map) {
          return;
        }
        const raw: RoutePoint[] = [];
        for (const p of h.points) {
          if (p.accuracy <= 0 || p.accuracy > RouteGeom.HIST_MAX_ACCURACY_M) {
            continue;
          }
          const g: Gps = GeoUtils.wgs84ToGcj02(p.lat, p.lon);
          const rp: RoutePoint = { ts: p.ts, lat: g.lat, lon: g.lon };
          raw.push(rp);
        }
        // 先按时间排好再抽稀，否则服务端乱序时「相邻 3 m」会误删点
        raw.sort((a: RoutePoint, b: RoutePoint): number => a.ts - b.ts);
        for (const rp of raw) {
          if (histPts.length > 0) {
            const last: RoutePoint = histPts[histPts.length - 1];
            if (GeoUtils.distanceMeters(last.lat, last.lon, rp.lat, rp.lon) < 3) {
              continue;
            }
          }
          histPts.push(rp);
        }
      } catch (e) {
        histPts = [];
      }

      // 停留漂移、瞬移点都在 dayLine 里剔掉；只剩真正的「走过的路」
      const line: DayLine = RouteGeom.dayLine(histPts, r.stays);

      // 取景只框画出来的点和停留点：被丢掉的漂移点若参与取景，
      // 一个跑出去几公里的点就能把整天的路线压成地图中央一小团
      const bounds: RouteBounds = RouteGeom.emptyBounds();
      for (const run of line.runs) {
        for (const p of run) {
          RouteGeom.extend(bounds, p.lat, p.lon);
        }
      }
      for (const s of r.stays) {
        const g: Gps = GeoUtils.wgs84ToGcj02(s.lat, s.lon);
        RouteGeom.extend(bounds, g.lat, g.lon);
      }
      if (line.runs.length === 0) {
        // 没有可画的原始点：退回行程折线的范围
        RouteGeom.merge(bounds, segBounds);
      }

      // 数据齐了才清屏：clear 与 addPolyline 之间没有 await，不会叠出两份线
      map.clear();
      if (line.runs.length > 0) {
        let offset: number = 0;
        for (const run of line.runs) {
          this.addProgressLine(map, run, offset, line.total, 8);
          offset += run.length;
        }
        hilog.info(0x0000, 'TodayLink', 'dayLine %{public}s',
          `pts=${histPts.length} runs=${line.runs.length} trips=${r.trips.length}`);
      } else {
        // 服务端只留行程、没有原始点（旧数据）时退回行程折线
        this.addGradientLine(map, RouteGeom.joinSegments(segs), 8);
      }

      this.empty = line.runs.length === 0 && segs.length === 0 && r.stays.length === 0;
      this.ready = true;
      this.summary = segs.length > 0
        ? `行程 ${r.trips.length} 段 · 停留 ${r.stays.length} 处`
        : `轨迹 ${histPts.length} 点 · 停留 ${r.stays.length} 处`;
      hilog.info(0x0000, 'TodayLink', 'routeMap %{public}s',
        `day=${this.dayStart} trips=${r.trips.length} stays=${r.stays.length} segs=${segs.length}`);

      if (bounds.valid) {
        const b = RouteGeom.padded(bounds, 0.0012);
        map.moveCamera(CameraUpdateFactory.newLatLngBounds(
          new LatLngBounds(new LatLng(b.swLat, b.swLon), new LatLng(b.neLat, b.neLon)), 70));
      }
      this.loadedKey = key;
    } catch (e) {
      if (seq !== this.drawSeq || this.map !== map) {
        return;
      }
      this.empty = true;
      this.summary = '';
      // 失败不记为已加载，下次还能重试
      this.loadedKey = '';
    }
  }

  /** 画一条折线，颜色沿路径从早（蓝）到晚（红）渐变 */
  private addGradientLine(map: AMap, pts: Gps[], width: number): void {
    if (pts.length < 2) {
      return;
    }
    const opt = new PolylineOptions();
    const colors: Int32Array = new Int32Array(pts.length);
    const last: number = pts.length - 1;
    for (let i = 0; i < pts.length; i++) {
      opt.add(new LatLng(pts[i].lat, pts[i].lon));
      colors[i] = RouteGeom.rainbowColor(i / last);
    }
    opt.setColorValues(colors);
    opt.setGradient(true);
    opt.setWidth(width);
    map.addPolyline(opt);
  }

  /** 按点在当天整条路径上的位置取彩虹色（offset 是本段首点在整条线上的序号） */
  private addProgressLine(map: AMap, pts: RoutePoint[], offset: number, total: number, width: number): void {
    if (pts.length < 2) {
      return;
    }
    const span: number = total > 1 ? total - 1 : 1;
    const opt = new PolylineOptions();
    const colors: Int32Array = new Int32Array(pts.length);
    for (let i = 0; i < pts.length; i++) {
      opt.add(new LatLng(pts[i].lat, pts[i].lon));
      colors[i] = RouteGeom.rainbowColor((offset + i) / span);
    }
    opt.setColorValues(colors);
    opt.setGradient(true);
    opt.setWidth(width);
    map.addPolyline(opt);
  }

  build() {
    Stack({ alignContent: Alignment.TopStart }) {
      MapViewComponent()
        .width('100%')
        .height('100%')
      // 原生地图面会吃掉触摸，盖一层透明层接住点击 → 进全屏路线
      Column()
        .width('100%')
        .height('100%')
        .onClick((): void => {
          if (this.userId.length > 0 && this.dayStart > 0) {
            router.pushUrl({
              url: 'pages/MapPage',
              params: { userId: this.userId, dayStart: this.dayStart } as RouteArgs
            });
          }
        })
      if (this.empty) {
        Column() {
          Text('这一天没有行程记录')
            .fontSize(11)
            .fontColor(T.textTertiary)
        }
        .width('100%')
        .height('100%')
        .justifyContent(FlexAlign.Center)
        .backgroundColor('#F2F4F7')
      } else if (!this.ready) {
        // 路线还没画好：先盖住，避免地图默认画在北京
        Column({ space: 6 }) {
          Text('路线加载中…')
            .fontSize(11)
            .fontColor(T.textTertiary)
        }
        .width('100%')
        .height('100%')
        .justifyContent(FlexAlign.Center)
        .backgroundColor(T.bg)
      }
    }
    .width('100%')
    .height(this.mapHeight)
    .borderRadius(T.rCard)
    .clip(true)
  }
}
