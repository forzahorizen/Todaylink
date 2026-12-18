import { User } from '../net/ApiModels';

/** 进程内的会话状态。Token 本身在 Http.token + 加密存储里，这里只放展示用的用户信息 */
export class Session {
  private static user: User | undefined = undefined;
  private static account: string = '';

  static setUser(u: User): void {
    Session.user = u;
    Session.account = u.account;
  }

  static getUser(): User | undefined {
    return Session.user;
  }

  static getDisplayName(): string {
    const u = Session.user;
    if (u === undefined) {
      return Session.account.length > 0 ? Session.account : '未登录';
    }
    return u.name.length > 0 ? u.name : u.account;
  }

  static clear(): void {
    Session.user = undefined;
    Session.account = '';
  }
}
