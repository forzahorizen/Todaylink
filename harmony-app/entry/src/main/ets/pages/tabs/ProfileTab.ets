import { router } from '@kit.ArkUI';
import { promptAction } from '@kit.ArkUI';
import { DeviceSession } from '../../net/ApiModels';
import { TodayCard } from '../../components/Common';
import { TrackSettings } from '../../core/TrackSettings';
import { T } from '../../theme/Tokens';

/**
 * 我的 tab：账号卡 / 账号与配对 / 我的设备 / 各入口 / 两个开关 / 自检。
 *
 * 纯展示 + 转发：数据由 Index 传进来，动作通过回调回到 Index，
 * 这样它不依赖 Index 内部的任何状态字段。
 */
@Component
export struct ProfileTab {
  @Prop deviceRole: string;
  @Prop ownerName: string;
  @Prop loggedIn: boolean;
  @Prop nickname: string;
  @Prop netOk: boolean;
  @Prop netState: string;
  @Prop myAccount: string;
  @Prop myNick: string;
  @Prop partnerName: string;
  @Prop pendingRequests: number;
  @Prop preset: string;
  @Prop lockOn: boolean;
  @Prop preciseOn: boolean;
  @Prop preciseLeft: number;
  @Prop selfTest: string;
  @Prop selfTestOk: boolean;
  @Prop thisDeviceId: string;
  @Prop devList: DeviceSession[];
  @Prop devMerged: number;
  /** 本机设备名（可改，云端同步） */
  @Prop myDeviceName: string;
  /** 是否已完成配对授权 */
  @Prop pairOk: boolean;
  @Prop pairState: string;
  @Prop pairStateText: string;
  @Prop pairMine: number;
  /** 正在改名的会话 id（空=没有在改名） */
  @State editingId: string = '';
  @State editText: string = '';
  /** 正在保存的会话 id（保存中禁连点） */
  @State savingId: string = '';
  @Prop pairPartner: number;

  onCheckHealth: () => void = (): void => {};
  onLogout: () => void = (): void => {};
  onRefreshDevices: () => void = (): void => {};
  onSwitchPrimary: (sessionId: string) => void = (sessionId: string): void => {};
  onRenameDevice: (sessionId: string, name: string) => Promise<boolean> =
    (sessionId: string, name: string): Promise<boolean> => Promise.resolve(false);
  onLockChange: (on: boolean) => void = (on: boolean): void => {};
  onPreciseChange: (on: boolean) => void = (on: boolean): void => {};

  private timeOf(ts: number): string {
    if (ts <= 0) {
      return '-';
    }
    const d = new Date(ts);
    const h: string = `${d.getHours()}`.padStart(2, '0');
    const m: string = `${d.getMinutes()}`.padStart(2, '0');
    return `${h}:${m}`;
  }

  private isThisDevice(did: string): boolean {
    return did.length > 0 && did === this.thisDeviceId;
  }

  /**
   * 设备显示名。
   * 本机用本地值（改完立刻生效，不等接口回来）；
   * 其他设备优先用服务端的 customName（设备自己改的名字），再退回本机旧备注，最后出厂名。
   */
  private displayNameOf(d: DeviceSession): string {
    if (this.isThisDevice(d.deviceId)) {
      return this.myDeviceName.length > 0 ? this.myDeviceName : d.deviceName;
    }
    if (d.customName !== undefined && d.customName.length > 0) {
      return d.customName;
    }
    if (d.alias !== undefined && d.alias.length > 0) {
      return d.alias;
    }
    return d.deviceName;
  }

  /** 保存改名：只允许改本机，保存中禁连点 */
  private async saveRename(d: DeviceSession): Promise<void> {
    if (!this.isThisDevice(d.deviceId)) {
      return;
    }
    const name: string = this.editText.trim();
    if (name.length === 0) {
      promptAction.showToast({ message: '设备名不能为空', duration: 1500 });
      return;
    }
    if (this.savingId.length > 0) {
      return;
    }
    this.savingId = d.id;
    const ok: boolean = await this.onRenameDevice(d.id, name);
    this.savingId = '';
    if (ok) {
      this.editingId = '';
    }
  }

  /** 设备短码：取 deviceId 末尾 4 位，方便区分同型号设备 */
  private shortCode(deviceId: string): string {
    if (deviceId.length < 4) {
      return '----';
    }
    return deviceId.slice(-4).toUpperCase();
  }

  private countColor(n: number): string {
    if (n >= 4) {
      return T.success;
    }
    return n > 0 ? T.warning : T.textTertiary;
  }

  @Builder
  infoRow(label: string, value: string, last: boolean = false) {
    Column() {
      Row() {
        Text(label)
          .fontSize(T.fsBody)
          .fontColor(T.textSecondary)
        Blank()
        Text(value)
          .fontSize(T.fsBody)
          .fontColor(T.textPrimary)
      }
      .width('100%')
      .padding({ top: 7, bottom: 7 })

    }
    .width('100%')
  }

  build() {
    Column({ space: 12 }) {
      if (this.deviceRole === 'guest') {
        Row({ space: 10 }) {
          Text('ℹ')
            .fontSize(14)
            .fontColor(T.primary)
          Column({ space: 2 }) {
            Text('共享查看设备')
              .fontSize(13)
              .fontWeight(FontWeight.Medium)
              .fontColor(T.textPrimary)
            Text(`这台手机由${this.ownerName.length > 0 ? `「${this.ownerName}」` : '主设备'}授权共享：可以查看和发消息，不能修改账号设置`)
              .fontSize(10)
              .fontColor(T.textSecondary)
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)
        }
        .width('100%')
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor('#EAF1FF')
      }

      Column({ space: 8 }) {
        Row({ space: 12 }) {
          // 头像：昵称首字（设计稿的圆形头像）
          Stack({ alignContent: Alignment.Center }) {
            Circle({ width: 46, height: 46 })
              .fill(T.primary)
            Text(this.loggedIn ? this.nickname.slice(0, 1) : '?')
              .fontSize(20)
              .fontWeight(FontWeight.Medium)
              .fontColor(Color.White)
          }

          Column({ space: 2 }) {
            Text(this.loggedIn ? this.nickname : '未登录')
              .fontSize(T.fsTitle)
              .fontWeight(FontWeight.Bold)
              .fontColor(T.textPrimary)
            Text(this.loggedIn ? '主设备 · 全部权限' : '登录后开始共享')
              .fontSize(T.fsCaption)
              .fontColor(T.textTertiary)
          }
          .alignItems(HorizontalAlign.Start)
          .layoutWeight(1)

          Text(this.netOk ? '在线' : '离线')
            .fontSize(T.fsCaption)
            .fontColor(this.netOk ? T.success : T.textTertiary)
        }
        .width('100%')

        Row({ space: 10 }) {
          Button('检测服务端')
            .height(34)
            .fontSize(13)
            .backgroundColor(T.primarySoft)
            .fontColor(T.primary)
            .onClick((): void => {
              this.onCheckHealth();
            })
          if (this.loggedIn) {
            Button('退出登录')
              .height(34)
              .fontSize(13)
              .backgroundColor('#FFF1F0')
              .fontColor(T.danger)
              .onClick((): void => {
                this.onLogout();
              })
          }
        }
        .width('100%')
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .padding(T.s16)
      .borderRadius(T.rCard)
      .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
      .onClick((): void => {
        if (!this.loggedIn) {
          return;
        }
        if (this.deviceRole === 'guest') {
          promptAction.showToast({ message: '被授权设备不能修改账号资料', duration: 2000 });
          return;
        }
        router.pushUrl({ url: 'pages/Profile' });
      })

      // ---- 账号与配对 ----
      if (this.loggedIn) {
        Column({ space: 10 }) {
          Text('账号与配对')
            .fontSize(T.fsSection)
            .fontColor(T.textSecondary)
            .width('100%')
          this.infoRow('账号', this.myAccount.length > 0 ? this.myAccount : '-')
          this.infoRow('昵称', this.myNick.length > 0 ? this.myNick : this.nickname)
          this.infoRow('对方', this.partnerName.length > 0 ? this.partnerName : '未配对')
          this.infoRow('服务器', this.netOk ? '已连接 · HTTPS 加密' : '未连接')

          // 配对与授权：左侧标题与其它行一致；右侧两行分别显示本机 / 对方
          Row() {
            Text('配对与授权')
              .fontSize(T.fsBody)
              .fontColor(T.textSecondary)
            Blank()
            Column({ space: 2 }) {
              Row({ space: 6 }) {
                Text('本机')
                  .fontSize(T.fsCaption)
                  .fontColor(T.textTertiary)
                Text(`${this.pairMine}/4`)
                  .fontSize(T.fsCaption)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.countColor(this.pairMine))
              }
              Row({ space: 6 }) {
                Text('对方')
                  .fontSize(T.fsCaption)
                  .fontColor(T.textTertiary)
                Text(`${this.pairPartner}/4`)
                  .fontSize(T.fsCaption)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.countColor(this.pairPartner))
              }
            }
            .alignItems(HorizontalAlign.End)
            Text('›')
              .fontSize(14)
              .fontColor(T.textTertiary)
              .margin({ left: 6 })
          }
          .width('100%')
          .padding({ top: 7, bottom: 7 })
          .onClick((): void => {
            if (this.deviceRole === 'guest') {
              promptAction.showToast({ message: '配对与授权只能在主设备上操作', duration: 2000 });
              return;
            }
            router.pushUrl({ url: 'pages/Pair' });
          })
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
      }

      // ---- 我的设备（内联，省得再跳一层） ----
      if (this.loggedIn && this.devList.length > 0) {
        Column({ space: 8 }) {
          Row() {
            Text('我的设备')
              .fontSize(T.fsSection)
              .fontColor(T.textSecondary)
            Blank()
            Text('刷新')
              .fontSize(11)
              .fontColor(T.primary)
              .onClick((): void => {
                this.onRefreshDevices();
              })
          }
          .width('100%')
          Text('设备名跟着账号走，改完其他登录设备都能看到；别人的设备只能由那台设备自己改')
            .fontSize(10)
            .fontColor(T.textTertiary)
            .width('100%')
          if (this.devMerged > 0) {
            Text(`已合并 ${this.devMerged} 条历史会话（同一台手机的旧 ID）`)
              .fontSize(T.fsCaption)
              .fontColor(T.textTertiary)
              .width('100%')
          }
          if (this.deviceRole === 'guest') {
            Text('这台是共享查看设备，不能审批或撤销其他设备')
              .fontSize(10)
              .fontColor(T.textTertiary)
              .width('100%')
          }
          ForEach(this.devList, (d: DeviceSession) => {
            Row({ space: 8 }) {
              // 设备图标底：主设备蓝、共享灰
              Stack({ alignContent: Alignment.Center }) {
                Column()
                  .width(30)
                  .height(30)
                  .borderRadius(T.rTile)
                  .backgroundColor(d.role === 'owner' ? T.primarySoft : T.sunken)
                Text(d.platform === 'harmony' ? '鸿' : '安')
                  .fontSize(11)
                  .fontColor(d.role === 'owner' ? T.primary : T.textSecondary)
              }

              Column({ space: 2 }) {
                if (this.editingId === d.id) {
                  Row({ space: 6 }) {
                    TextInput({ text: this.editText, placeholder: '给本机起个名字' })
                      .layoutWeight(1)
                      .height(32)
                      .fontSize(T.fsBody)
                      .maxLength(16)
                      .borderRadius(8)
                      .backgroundColor(T.sunken)
                      .onChange((v: string): void => {
                        this.editText = v;
                      })
                    Text(this.savingId === d.id ? '保存中…' : '保存')
                      .fontSize(T.fsCaption)
                      .fontColor(this.savingId === d.id ? T.textTertiary : T.primary)
                      .onClick((): void => {
                        if (this.savingId.length === 0) {
                          this.saveRename(d);
                        }
                      })
                    Text('取消')
                      .fontSize(T.fsCaption)
                      .fontColor(T.textTertiary)
                      .onClick((): void => {
                        this.editingId = '';
                      })
                  }
                  .width('100%')
                } else {
                  Row({ space: 6 }) {
                    Text(this.displayNameOf(d))
                      .fontSize(T.fsBody)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(T.textPrimary)
                      .maxLines(1)
                      .textOverflow({ overflow: TextOverflow.Ellipsis })
                    Text(d.role === 'owner' ? '主设备' : (this.isThisDevice(d.deviceId) ? '本机' : '共享'))
                      .fontSize(9)
                      .fontColor(d.role === 'owner' ? T.primary : T.textSecondary)
                      .backgroundColor(d.role === 'owner' ? T.primarySoft : T.sunken)
                      .padding({ left: 6, right: 6, top: 1, bottom: 1 })
                      .borderRadius(8)
                    // 只有本机能改自己的名字：别人的设备名由那台设备自己决定，
                    // 和微信昵称一样，改一次全账号可见
                    if (this.isThisDevice(d.deviceId)) {
                      Text('改名')
                        .fontSize(9)
                        .fontColor(T.primary)
                        .onClick((): void => {
                          this.editText = this.displayNameOf(d);
                          this.editingId = d.id;
                        })
                    }
                  }
                  .width('100%')

                  Text(`最后活跃 ${this.timeOf(d.lastSeenAt)} · ${d.platform} · 设备码 ${this.shortCode(d.deviceId)}`)
                    .fontSize(T.fsCaption)
                    .fontColor(T.textTertiary)
                }
              }
              .alignItems(HorizontalAlign.Start)
              .layoutWeight(1)

              // 只有主设备能操作；本机自己和已是主设备的不显示
              if (this.deviceRole === 'owner' && d.role !== 'owner' && !this.isThisDevice(d.deviceId)) {
                Text('设为主设备')
                  .fontSize(T.fsCaption)
                  .fontColor(T.primary)
                  .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                  .borderRadius(T.rChip)
                  .backgroundColor(T.primarySoft)
                  .onClick((): void => {
                    this.onSwitchPrimary(d.id);
                  })
              }
            }
            .width('100%')
            .padding({ top: 6, bottom: 6 })
          }, (d: DeviceSession): string => d.id)

          // 设备管理：居中放在卡片最下方，只留标题
          Text('设备管理')
            .fontSize(T.fsBody)
            .fontWeight(FontWeight.Medium)
            .fontColor(this.pendingRequests > 0 ? T.warning : T.primary)
            .width('100%')
            .textAlign(TextAlign.Center)
            .padding({ top: 6, bottom: 0 })
            .onClick((): void => {
              if (this.deviceRole === 'guest') {
                promptAction.showToast({ message: '被授权设备无此权限，需在主设备上管理', duration: 2000 });
                return;
              }
              router.pushUrl({ url: 'pages/Devices' });
            })
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .padding(T.s16)
        .borderRadius(T.rCard)
        .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
      }

      TodayCard({
        title: '设置',
            subtitle: `定位档位：${TrackSettings.label(this.preset)}`
      })
        .onClick((): void => {
          router.pushUrl({ url: 'pages/Settings' });
        })

      // ---- 锁定采样间隔 ----
      Column({ space: 6 }) {
        Row() {
          Text('锁定采样间隔')
            .fontSize(T.fsSection)
            .fontColor(T.textSecondary)
          Blank()
          Toggle({ type: ToggleType.Switch, isOn: this.lockOn })
            .onChange((on: boolean): void => {
              this.onLockChange(on);
            })
        }
        .width('100%')

        Text(this.lockOn
          ? '已锁定：始终按当前档位间隔采集，不再随静止/移动自动调整'
          : '关闭时会自动调节：久坐不动拉到 10 分钟一次，走快或拿起手机自动恢复')
          .fontSize(10)
          .fontColor(this.lockOn ? T.primary : T.textTertiary)
          .width('100%')
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .padding(T.s16)
      .borderRadius(T.rCard)
      .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

      // ---- 精确采集 ----
      Column({ space: 6 }) {
        Row() {
          Text('精确采集')
            .fontSize(T.fsSection)
            .fontColor(T.textSecondary)
          Blank()
          Toggle({ type: ToggleType.Switch, isOn: this.preciseOn })
            .onChange((on: boolean): void => {
              this.onPreciseChange(on);
            })
        }
        .width('100%')

        Text(this.preciseOn
          ? `每 5 秒定位一次 · ${this.preciseLeft} 秒后若仍未走远将自动关闭`
          : '开启后改为每 5 秒定位一次，方便临时精确碰头；3 分钟内没怎么移动会自动关闭')
          .fontSize(10)
          .fontColor(this.preciseOn ? T.primary : T.textTertiary)
          .width('100%')
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .padding(T.s16)
      .borderRadius(T.rCard)
      .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })

      Column({ space: 6 }) {
        Row() {
          Text('停留判定引擎自检')
            .fontSize(T.fsSection)
            .fontColor(T.textSecondary)
          Blank()
          Text(this.selfTestOk ? '通过' : '有失败项')
            .fontSize(T.fsCaption)
            .fontColor(this.selfTestOk ? T.success : T.danger)
        }
        .width('100%')
        Text(this.selfTest)
          .fontSize(10)
          .fontColor(this.selfTestOk ? T.textTertiary : T.danger)
          .width('100%')
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .padding(T.s16)
      .borderRadius(T.rCard)
      .backgroundColor(T.cardGlass)
      .shadow({ radius: 18, color: T.shadowColor, offsetY: 6 })
    }
    .width('100%')
  }
}
