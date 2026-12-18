import { router } from '@kit.ArkUI';
import { window } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import {
  AMap, BitmapDescriptor, BitmapDescriptorFactory, CameraUpdateFactory, LatLng, LatLngBounds, MapView,
  MapViewComponent, MapViewManager, MarkerOptions, MapType, PolylineOptions
} from '@amap/amap_lbs_map3d';
import { Api, DAY_MS } from '../net/Api';
import { LatestResp, ProfileUser, Stay, TripsResp, User } from '../net/ApiModels';
import { GeoUtils, Gps } from '../track/GeoUtils';
import { Session } from '../store/Session';
import { T } from '../theme/Tokens';
import { AvatarPin } from '../components/AvatarPin';
import { DayLine, RouteBounds, RouteGeom, RoutePoint } from '../track/RouteGeom';
import { LastPos, PosSnapshot } from '../core/LastPos';

interface MapParams {
  userId: string;
  /** 传了 dayStart 就是「某天的路线」模式 */
  dayStart?: number;
}

/**
 * 地图页：对方当前位置 + 今日停留点。
 *
 * 不画轨迹：轨迹噪声大、信息密度低；停留点才是「他今天都待在哪」的答案。
 * 「返回」放在地图外面的 header —— MapView 是原生渲染面，会吃掉覆盖在它上面的触摸。
 */
@Entry
@Component
struct MapPage {
  @State err: string = '';
  @State target: string = '';
  @State stayInfo: string = '停留加载中…';
  @State distance: string = '';
  @State satellite: boolean = false;
  @State myAvatar: string = '';
  @State partnerAvatar: string = '';
  /** partner = 看对方；me = 看自己（同一套停留点逻辑） */
  @State who: string = 'partner';
  private userId: string = '';
  private map: AMap | undefined = undefined;
  private mapView: MapView | undefined = undefined;
  private createdCb: ((mv?: MapView) => void) | undefined = undefined;
  private dayStart: number = 0;
  @State routeMode: boolean = false;
  /** 相机定位之前盖住原生地图，避免默认的北京先闪一下 */
  @State ready: boolean = false;
  /** 状态栏高度（vp）：沉浸式布局下顶栏文字要让开这一段 */
  @State safeTop: number = 0;
  @State routeSummary: string = '';
  private pinNum: number = 0;
  /** 绘制代次：focusPartner / drawDayRoute 都有 await，过期结果直接丢弃 */
  private drawSeq: number = 0;

  private targetUser(): string {
    if (this.who === 'me') {
      const u: User | undefined = Session.getUser();
      return u === undefined ? '' : u.id;
    }
    return this.userId;
  }

  aboutToAppear(): void {
    // 沉浸式布局：整页从屏幕最顶开始，顶栏文字要自己让开状态栏
    try {
      window.getLastWindow(getContext(this)).then((win: window.Window) => {
        const sys: window.AvoidArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_SYSTEM);
        this.safeTop = px2vp(sys.topRect.height);
      }).catch((): void => {
        // 忽略
      });
    } catch (e) {
      // 忽略
    }
    const p = router.getParams() as MapParams;
    this.userId = p !== undefined && p.userId !== undefined ? p.userId : '';
    if (p !== undefined && p.dayStart !== undefined && p.dayStart > 0) {
      this.dayStart = p.dayStart;
      this.routeMode = true;
    }
    this.loadAvatars();
    const cb = (mv?: MapView): void => {
      if (!mv || this.mapView !== undefined) {
        return;
      }
      this.mapView = mv;
      mv.onCreate();
      mv.getMapAsync((map: AMap) => {
        this.map = map;
        if (this.routeMode) {
          this.drawDayRoute();
        } else {
          // 先用上次缓存的位置把镜头挪过去（毫秒级），再等接口回来精细调整，
          // 否则会先看到高德默认的北京再跳
          this.prefocusFromCache();
          this.focusPartner();
        }
      });
    };
    this.createdCb = cb;
    MapViewManager.getInstance().registerMapViewCreatedCallback(cb);
  }

  aboutToDisappear(): void {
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
    // 反注册后残留的回调仍持有 this，清掉地图引用，避免返回首页后旧页面继续往新地图落点
    this.map = undefined;
  }

  /** 用上次保存的位置先把镜头放对地方 */
  private async prefocusFromCache(): Promise<void> {
    const map = this.map;
    if (map === undefined) {
      return;
    }
    try {
      const snapshot: PosSnapshot | undefined = await LastPos.load(getContext(this) as common.UIAbilityContext);
      if (snapshot === undefined || snapshot.partnerLat === 0) {
        return;
      }
      const g: Gps = GeoUtils.wgs84ToGcj02(snapshot.partnerLat, snapshot.partnerLon);
      map.moveCamera(CameraUpdateFactory.newLatLngZoom(new LatLng(g.lat, g.lon), 16));
      this.ready = true;
    } catch (e) {
      // 忽略
    }
  }

  /** 某天的路线：每段行程一条折线，停留点打标记，相机框住全部 */
  private async drawDayRoute(): Promise<void> {
    const map = this.map;
    if (map === undefined) {
      return;
    }
    const uid: string = this.targetUser();
    if (uid.length === 0) {
      this.err = '缺少用户 ID';
      return;
    }
    const seq: number = ++this.drawSeq;
    try {
      const r: TripsResp = await Api.trips(uid, this.dayStart, this.dayStart + DAY_MS);
      if (seq !== this.drawSeq || this.map !== map) {
        return;
      }
      const segBounds: RouteBounds = RouteGeom.emptyBounds();
      const segs: Gps[][] = RouteGeom.tripSegments(r.trips, segBounds);

      // 全天原始定位点为主，行程折线只作旧数据兜底（和小地图同一套逻辑）
      let histPts: RoutePoint[] = [];
      try {
        const h = await Api.history(uid, this.dayStart, this.dayStart + DAY_MS);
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

      // 停留漂移、瞬移点都在 dayLine 里剔掉；断档处不补直线
      const line: DayLine = RouteGeom.dayLine(histPts, r.stays);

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
        RouteGeom.merge(bounds, segBounds);
      }

      // 数据齐了才清屏：clear 与 addPolyline 之间没有 await，切日期不会叠线
      map.clear();
      if (line.runs.length > 0) {
        let offset: number = 0;
        for (const run of line.runs) {
          this.addProgressLine(map, run, offset, line.total, 9);
          offset += run.length;
        }
      } else {
        this.addGradientLine(map, RouteGeom.joinSegments(segs), 9);
      }

      this.routeSummary = segs.length > 0
        ? `行程 ${r.trips.length} 段 · 停留 ${r.stays.length} 处`
        : `轨迹 ${histPts.length} 点 · 停留 ${r.stays.length} 处`;
      if (bounds.valid) {
        const b = RouteGeom.padded(bounds, 0.0015);
        map.moveCamera(CameraUpdateFactory.newLatLngBounds(
          new LatLngBounds(new LatLng(b.swLat, b.swLon), new LatLng(b.neLat, b.neLon)), 90));
      }
      this.ready = true;
      if (line.runs.length === 0 && segs.length === 0 && r.stays.length === 0) {
        this.err = '这一天没有行程记录';
      }
    } catch (e) {
      if (seq !== this.drawSeq || this.map !== map) {
        return;
      }
      this.err = `路线读取失败：${(e as Error).message}`;
    }
  }
  private routeDateLabel(): string {
    const d = new Date(this.dayStart);
    return `${d.getMonth() + 1} 月 ${d.getDate()} 日`;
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

  private startOfToday(): number {
    const d = new Date();
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }

  private async focusPartner(): Promise<void> {
    const map = this.map;
    if (map === undefined) {
      return;
    }
    const uid: string = this.targetUser();
    if (uid.length === 0) {
      this.err = '缺少用户 ID';
      return;
    }
    const seq: number = ++this.drawSeq;

    let pLat: number = 0;
    let pLon: number = 0;
    let hasPartner: boolean = false;
    try {
      const r: LatestResp = await Api.latest(uid);
      if (r.point !== null) {
        pLat = r.point.lat;
        pLon = r.point.lon;
        hasPartner = true;
      } else if (seq === this.drawSeq) {
        this.err = '还没有对方的位置数据';
      }
    } catch (e) {
      if (seq === this.drawSeq) {
        this.err = `读取位置失败：${(e as Error).message}`;
      }
      return;
    }

    // 看我自己的位置时就不用再画第二个点了
    let myLat: number = 0;
    let myLon: number = 0;
    let hasMine: boolean = false;
    if (this.who === 'partner') {
      const me: User | undefined = Session.getUser();
      if (me !== undefined) {
        try {
          const m: LatestResp = await Api.latest(me.id);
          if (m.point !== null) {
            myLat = m.point.lat;
            myLon = m.point.lon;
            hasMine = true;
          }
        } catch (e) {
          // 我没有位置就不画
        }
      }
    }

    // 先把两张头像位图异步生成好，再同步清屏 + 落点。
    // 这样 focusPartner 被并发调用（地图创建 / 头像到达）时不会叠出两个标记。
    let pIcon: BitmapDescriptor | undefined = undefined;
    if (hasPartner) {
      pIcon = await this.pinIcon(this.who === 'me');
    }
    let mIcon: BitmapDescriptor | undefined = undefined;
    if (hasMine) {
      mIcon = await this.pinIcon(true);
    }

    if (seq !== this.drawSeq || this.map !== map) {
      return;
    }

    map.clear();
    if (hasPartner) {
      this.target = `${pLat.toFixed(6)}, ${pLon.toFixed(6)}`;
      this.dropMarker(map, pLat, pLon,
        this.who === 'me' ? '我的位置' : '对方当前位置', pIcon);
    }
    if (hasMine) {
      this.dropMarker(map, myLat, myLon, '我的位置', mIcon);
    }

    this.moveCameraToFit(map, pLat, pLon, hasPartner, myLat, myLon, hasMine);
    await this.drawStays();
  }

  /** 地图标记用双方头像（对应安卓 TrailMarkers.avatar 的思路） */
  private async loadAvatars(): Promise<void> {
    try {
      const u: ProfileUser = await Api.profile();
      this.myAvatar = u.avatar;
    } catch (e) {
      this.myAvatar = '';
    }
    try {
      const p: ProfileUser = await Api.partnerProfile();
      this.partnerAvatar = p.avatar;
    } catch (e) {
      this.partnerAvatar = '';
    }
    // 头像到了补画一次标记（首次渲染时可能还没拉到）；清屏交给各自的绘制函数
    const map = this.map;
    if (map !== undefined) {
      if (this.routeMode) {
        this.drawDayRoute();
      } else {
        this.focusPartner();
      }
    }
  }

  /** 圆形头像 + 白边，转成地图图标 */
  @Builder
  pinMine() {
    AvatarPin({ avatar: this.myAvatar, ringColor: T.mapMine, fallbackText: '我', pinSize: 44 })
  }

  @Builder
  pinPartner() {
    AvatarPin({ avatar: this.partnerAvatar, ringColor: T.mapPartner, fallbackText: '他', pinSize: 44 })
  }
  /** 头像转 BitmapDescriptor；失败就退回默认水滴 */
  private async pinIcon(isMine: boolean): Promise<BitmapDescriptor | undefined> {
    try {
      if (isMine) {
        return await BitmapDescriptorFactory.fromView((): void => {
          this.pinMine();
        });
      }
      return await BitmapDescriptorFactory.fromView((): void => {
        this.pinPartner();
      });
    } catch (e) {
      return BitmapDescriptorFactory.defaultMarker();
    }
  }

  /** 落一个点（WGS-84 → GCJ-02 后再画），图标由调用方提前异步生成好 */
  private dropMarker(map: AMap, lat: number, lon: number, title: string,
    icon: BitmapDescriptor | undefined): void {
    const g: Gps = GeoUtils.wgs84ToGcj02(lat, lon);
    const opt = new MarkerOptions();
    opt.setPosition(new LatLng(g.lat, g.lon));
    opt.setTitle(title);
    if (icon !== undefined) {
      opt.setIcon(icon);
      // 图钉尖端在图片底部中心，锚点对齐真实坐标
      opt.setAnchor(0.5, 1.0);
    }
    map.addMarker(opt);
  }

  /** 两个人都画出来，相机取中点并按距离选缩放，保证都在视野里 */
  private moveCameraToFit(
    map: AMap,
    pLat: number, pLon: number, hasPartner: boolean,
    mLat: number, mLon: number, hasMine: boolean
  ): void {
    if (!hasPartner) {
      return;
    }
    if (!hasMine) {
      const g: Gps = GeoUtils.wgs84ToGcj02(pLat, pLon);
      map.moveCamera(CameraUpdateFactory.newLatLngZoom(new LatLng(g.lat, g.lon), 16));
      return;
    }
    const midLat: number = (pLat + mLat) / 2;
    const midLon: number = (pLon + mLon) / 2;
    const d: number = GeoUtils.distanceMeters(pLat, pLon, mLat, mLon);
    this.distance = d >= 1000 ? `相距 ${(d / 1000).toFixed(1)} km` : `相距 ${Math.round(d)} m`;
    let zoom: number = 17;
    if (d > 200) {
      zoom = 16;
    }
    if (d > 800) {
      zoom = 14;
    }
    if (d > 3000) {
      zoom = 12;
    }
    if (d > 10000) {
      zoom = 10;
    }
    const g: Gps = GeoUtils.wgs84ToGcj02(midLat, midLon);
    map.moveCamera(CameraUpdateFactory.newLatLngZoom(new LatLng(g.lat, g.lon), zoom));
  }

  private async drawStays(): Promise<void> {
    const map = this.map;
    if (map === undefined) {
      return;
    }
    try {
      const r: TripsResp = await Api.trips(this.targetUser(), this.startOfToday(), Date.now());
      const n: number = r.stays.length;
      this.stayInfo = n > 0 ? `今日停留 ${n} 处（见首页时间线）` : '今日没有停留记录';
    } catch (e) {
      this.stayInfo = `停留读取失败：${(e as Error).message}`;
    }
  }

  /**
   * 地图转场：从卡片上「放大」铺满全屏，返回时缩回去。
   * 地图是原生渲染面，只做整页缩放/淡入，不去动它内部节点。
   */
  pageTransition() {
    PageTransitionEnter({ duration: 320, curve: Curve.FastOutSlowIn })
      .opacity(0)
      .scale({ x: 0.92, y: 0.92 })
    PageTransitionExit({ duration: 240, curve: Curve.FastOutSlowIn })
      .opacity(0)
      .scale({ x: 0.94, y: 0.94 })
  }

  build() {
    Stack() {
      // 地图铺满整屏：从状态栏后面一直铺到手势条，顶栏改成浮层盖在上面
      Stack() {
        MapViewComponent()
          .width('100%')
          .height('100%')

        // 还没定位到：盖住原生地图，避免它默认画在北京再跳过来
        if (!this.ready) {
          Column({ space: 6 }) {
            Text(this.routeMode ? '路线加载中…' : '定位中…')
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
      .height('100%')

      // 顶栏浮层：底色交给地图，文字要自己让开状态栏
      Row() {
        Text('← 返回')
          .fontSize(15)
          .fontColor(T.primary)
          .onClick((): void => {
            router.back();
          })
        Column({ space: 2 }) {
          Text(this.routeMode ? '当天路线' : (this.who === 'me' ? '我的位置' : '对方位置'))
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontColor(T.textPrimary)
          Text(this.err.length > 0 ? this.err :
            (this.routeMode
              ? `${this.routeDateLabel()}${this.routeSummary.length > 0 ? ' · ' + this.routeSummary : ''}`
              : `${this.stayInfo}${this.distance.length > 0 ? ' · ' + this.distance : ''}`))
            .fontSize(10)
            .fontColor(this.err.length > 0 ? T.danger : T.textTertiary)
        }
        .alignItems(HorizontalAlign.Center)
        .layoutWeight(1)
        .onClick((): void => {
          if (this.routeMode) {
            return;
          }
          // 点头部切换「对方 / 我」，两边用同一套停留点渲染
          this.who = this.who === 'me' ? 'partner' : 'me';
          this.err = '';
          this.target = '';
          this.stayInfo = '加载中…';
          const map = this.map;
          if (map !== undefined) {
            map.clear();
          }
          this.focusPartner();
        })
        Text(this.satellite ? '标准图' : '卫星图')
          .fontSize(13)
          .fontColor(T.primary)
          .onClick((): void => {
            this.satellite = !this.satellite;
            const map = this.map;
            if (map !== undefined) {
              map.setMapType(this.satellite ? MapType.MAP_TYPE_SATELLITE : MapType.MAP_TYPE_NORMAL);
            }
          })
      }
      .width('100%')
      .padding({ left: 16, right: 16, top: 10 + this.safeTop, bottom: 10 })
      // 浮层要钉在顶部，不能参与 Column 那样的纵向排列
      .position({ x: 0, y: 0 })
    }
    .width('100%')
    .height('100%')
    .backgroundColor(T.bg)
  }
}
