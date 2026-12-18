import {
  AMap, BitmapDescriptor, BitmapDescriptorFactory, CameraUpdateFactory, LatLng, MapView,
  MapViewComponent, MapViewManager, MarkerOptions
} from '@amap/amap_lbs_map3d';
import { router } from '@kit.ArkUI';
import { GeoUtils, Gps } from '../track/GeoUtils';
import { T } from '../theme/Tokens';
import { AvatarPin } from './AvatarPin';

interface MapArgs {
  userId: string;
}

/**
 * 首页内嵌地图：双头像标记（我 + 对方）。
 *
 * 为什么不用静态图：内嵌地图能直接拖动缩放，不用为了看近一点跳一次页。
 * 注意：MapView 是原生渲染面，会吃掉覆盖在它上面的触摸，
 * 所以「全屏」入口一律放在地图外面。
 */
@Component
export struct NowMap {
  @Prop @Watch('onDataChanged') partnerLat: number;
  @Prop @Watch('onDataChanged') partnerLon: number;
  @Prop @Watch('onDataChanged') myLat: number;
  @Prop @Watch('onDataChanged') myLon: number;
  @Prop @Watch('onDataChanged') myAvatar: string;
  @Prop @Watch('onDataChanged') partnerAvatar: string;
  @Prop mapHeight: number;
  @Prop userId: string;
  private map: AMap | undefined = undefined;
  private mapView: MapView | undefined = undefined;
  private createdCb: ((mv?: MapView) => void) | undefined = undefined;
  private lastKey: string = '';
  /**
   * 头像钉位图缓存：实例级而不是静态级。
   * fromView 生成的位图跟创建它的组件/渲染上下文相关，跨实例复用可能变空白。
   */
  private pinCache: Map<string, BitmapDescriptor> = new Map<string, BitmapDescriptor>();
  /** 正在生成的位图：同一头像并发绘制时复用同一个 Promise，避免重复 fromView */
  private pendingIcons: Map<string, Promise<BitmapDescriptor | undefined>> =
    new Map<string, Promise<BitmapDescriptor | undefined>>();
  /**
   * 相机还没挪到真实位置之前，先用同色底盖住地图（否则会先闪一下默认的北京）。
   * 这个窗口只有几十毫秒：地图一就绪就同步挪镜头，不等头像位图，所以只是个防闪层，不写提示文字。
   */
  @State ready: boolean = false;
  /**
   * 绘制代次。draw() 里要 await 异步生成头像位图，期间可能被新的 draw 打断；
   * 每次发起 draw 自增，await 回来后只有代次仍是最新的那次才允许落地标记。
   */
  private drawSeq: number = 0;
  private readyTimer: number = -1;
  private redrawTimer: number = -1;
  /** 同一帧内多个 @Prop 变化合并成一次重绘 */
  private drawTimer: number = -1;
  private drawPending: boolean = false;

  aboutToAppear(): void {
    const cb = (mv?: MapView): void => {
      if (!mv) {
        return;
      }
      // 全局回调会被页面上每个 MapView 的创建触发；已经接管过自己的地图就不再接管，
      // 否则会把全屏页/报告页的 MapView 也当成自己的，往同一张地图上重复落标记。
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
        // 先把镜头挪到已知坐标：这一步是同步的，不用等头像位图，
        // 所以遮罩立刻撤掉，用户不会盯着灰底等「定位中」
        this.prefocus();
        this.lastKey = '';
        this.draw();
      });
    };
    this.createdCb = cb;
    MapViewManager.getInstance().registerMapViewCreatedCallback(cb);
    // 兜底：极少数情况下 getMapAsync 迟迟不回，2.5 秒后也把地图露出来，别一直挡着
    this.readyTimer = setTimeout((): void => {
      if (!this.ready) {
        this.ready = true;
      }
    }, 2500);
    // 头像/坐标是异步来的，1.5 秒后再画一次，避免首个图标落到默认兜底图
    this.redrawTimer = setTimeout((): void => {
      this.lastKey = '';
      this.draw();
    }, 1500);
  }

  aboutToDisappear(): void {
    if (this.readyTimer !== -1) {
      clearTimeout(this.readyTimer);
      this.readyTimer = -1;
    }
    if (this.redrawTimer !== -1) {
      clearTimeout(this.redrawTimer);
      this.redrawTimer = -1;
    }
    if (this.drawTimer !== -1) {
      clearTimeout(this.drawTimer);
      this.drawTimer = -1;
      this.drawPending = false;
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

  onDataChanged(): void {
    // 一次刷新会连着改 6 个 @Prop，每个都触发 @Watch；
    // 合并到下一帧只画一次，避免 6 次 clear/位图查找
    if (this.drawPending) {
      return;
    }
    this.drawPending = true;
    this.drawTimer = setTimeout((): void => {
      this.drawPending = false;
      this.drawTimer = -1;
      this.draw();
    }, 16);
  }

  @Builder
  pinMine() {
    AvatarPin({ avatar: this.myAvatar, ringColor: T.mapMine, fallbackText: '我', pinSize: 44 })
  }

  @Builder
  pinPartner() {
    AvatarPin({ avatar: this.partnerAvatar, ringColor: T.mapPartner, fallbackText: '他', pinSize: 44 })
  }

  private async icon(isMine: boolean): Promise<BitmapDescriptor | undefined> {
    const avatar: string = isMine ? this.myAvatar : this.partnerAvatar;
    // key 带上样式尺寸（44 圆 + 8 尖）：同一头像以后换尺寸/颜色也不会串图
    const key: string = `${isMine ? 'me' : 'partner'}_44_8_${avatar}`;
    const hit: BitmapDescriptor | undefined = this.pinCache.get(key);
    if (hit !== undefined) {
      return hit;
    }
    // 同一头像并发绘制时复用同一个 Promise，避免两份 fromView
    const pending: Promise<BitmapDescriptor | undefined> | undefined = this.pendingIcons.get(key);
    if (pending !== undefined) {
      return pending;
    }
    const task: Promise<BitmapDescriptor | undefined> = this.buildIcon(isMine, key);
    this.pendingIcons.set(key, task);
    const icon: BitmapDescriptor | undefined = await task;
    this.pendingIcons.delete(key);
    return icon;
  }

  private async buildIcon(isMine: boolean, key: string): Promise<BitmapDescriptor | undefined> {
    try {
      const icon: BitmapDescriptor | undefined = isMine
        ? await BitmapDescriptorFactory.fromView((): void => {
            this.pinMine();
          })
        : await BitmapDescriptorFactory.fromView((): void => {
            this.pinPartner();
          });
      if (icon !== undefined) {
        if (this.pinCache.size > 20) {
          this.pinCache.clear();
        }
        this.pinCache.set(key, icon);
      }
      return icon;
    } catch (e) {
      return BitmapDescriptorFactory.defaultMarker();
    }
  }

  /** 两人距离 → 合适的缩放级别；太近会把两个头像钉怼在一起看不清 */
  private fitZoom(distance: number): number {
    if (distance > 8000) {
      return 12;
    }
    if (distance > 3000) {
      return 13;
    }
    if (distance > 1200) {
      return 14;
    }
    if (distance > 500) {
      return 15;
    }
    return 16;
  }

  /**
   * 地图一就绪就把镜头挪到已知坐标上（纯同步，不涉及头像位图）。
   * 报告页是数据回来才画；首页坐标在组件创建时就有了，没必要等异步的头像，
   * 否则遮罩要挡上整整一轮 fromView 的时间。
   */
  private prefocus(): void {
    const map = this.map;
    if (map === undefined) {
      this.ready = true;
      return;
    }
    if (this.partnerLat === 0 || this.partnerLon === 0) {
      this.ready = true;
      return;
    }
    const pg: Gps = GeoUtils.wgs84ToGcj02(this.partnerLat, this.partnerLon);
    let cLat: number = pg.lat;
    let cLon: number = pg.lon;
    let zoom: number = 16;
    if (this.myLat !== 0 && this.myLon !== 0) {
      const mg: Gps = GeoUtils.wgs84ToGcj02(this.myLat, this.myLon);
      cLat = (pg.lat + mg.lat) / 2;
      cLon = (pg.lon + mg.lon) / 2;
      zoom = this.fitZoom(GeoUtils.distanceMeters(
        this.partnerLat, this.partnerLon, this.myLat, this.myLon));
    }
    map.moveCamera(CameraUpdateFactory.newLatLngZoom(new LatLng(cLat, cLon), zoom));
    this.ready = true;
  }

  private async draw(): Promise<void> {
    const map = this.map;
    if (map === undefined || this.partnerLat === 0 || this.partnerLon === 0) {
      return;
    }
    const key: string =
      `${this.partnerLat}_${this.partnerLon}_${this.myLat}_${this.myLon}_` +
      `${this.myAvatar}_${this.partnerAvatar}`;
    if (key === this.lastKey) {
      return;
    }
    // 占位：每次绘制领一个代次，await 回来后代次不是最新的就作废
    const seq: number = ++this.drawSeq;

    const pg: Gps = GeoUtils.wgs84ToGcj02(this.partnerLat, this.partnerLon);
    const hasMine: boolean = this.myLat !== 0 && this.myLon !== 0;
    const mg: Gps = GeoUtils.wgs84ToGcj02(this.myLat, this.myLon);
    // 头像位图是异步渲染的（fromView），先把两张图都拿到，再一次性清屏落点。
    // 这样 clear() 与 addMarker() 之间没有 await，不会被另一次 draw 插进来。
    const pIcon: BitmapDescriptor | undefined = await this.icon(false);
    let mIcon: BitmapDescriptor | undefined = undefined;
    if (hasMine) {
      mIcon = await this.icon(true);
    }

    // await 期间可能又发起了更新的绘制，或地图已被销毁/重建：本次结果直接丢弃
    if (seq !== this.drawSeq || this.map !== map) {
      return;
    }

    map.clear();

    const po = new MarkerOptions();
    po.setPosition(new LatLng(pg.lat, pg.lon));
    po.setTitle('对方当前位置');
    if (pIcon !== undefined) {
      po.setIcon(pIcon);
      // 图钉的尖端在图片底部中心，锚点对齐坐标点
      po.setAnchor(0.5, 1.0);
    }
    map.addMarker(po);

    let zoom: number = 16;
    let cLat: number = pg.lat;
    let cLon: number = pg.lon;

    if (hasMine) {
      const mo = new MarkerOptions();
      mo.setPosition(new LatLng(mg.lat, mg.lon));
      mo.setTitle('我的位置');
      if (mIcon !== undefined) {
        mo.setIcon(mIcon);
        mo.setAnchor(0.5, 1.0);
      }
      map.addMarker(mo);

      const midLat: number = (pg.lat + mg.lat) / 2;
      const midLon: number = (pg.lon + mg.lon) / 2;
      cLat = midLat;
      cLon = midLon;
      zoom = this.fitZoom(GeoUtils.distanceMeters(
        this.partnerLat, this.partnerLon, this.myLat, this.myLon));
    }

    map.moveCamera(CameraUpdateFactory.newLatLngZoom(new LatLng(cLat, cLon), zoom));
    // 落点成功后才记住 key：中途失败/作废时下次还能重试
    this.lastKey = key;
    this.ready = true;
  }

  build() {
    Stack() {
      MapViewComponent()
        .width('100%')
        .height('100%')
      // 原生地图面会吃掉触摸，这里盖一层透明层接住点击 → 进全屏
      Column()
        .width('100%')
        .height('100%')
        .onClick((): void => {
          if (this.userId.length > 0) {
            router.pushUrl({
              url: 'pages/MapPage',
              params: { userId: this.userId } as MapArgs
            });
          }
        })

      // 防闪层：只盖同色底，不写「定位中」——
      // 镜头在 getMapAsync 里就同步到位了，这层几乎看不见
      if (!this.ready) {
        Column()
          .width('100%')
          .height('100%')
          .backgroundColor(T.bg)
      }
    }
    .width('100%')
    .height(this.mapHeight)
    .borderRadius(T.rCard)
    .clip(true)
    .backgroundColor(T.bg)
  }
}
