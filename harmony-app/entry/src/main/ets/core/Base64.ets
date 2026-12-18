/** 轻量 base64 编码（ArkTS 里不能用 Function.apply，只能自己按字节拼） */
export class Base64 {
  private static readonly CHARS: string =
    'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';

  static encode(bytes: Uint8Array): string {
    const chars: string = Base64.CHARS;
    let out: string = '';
    const len: number = bytes.length;
    let i: number = 0;
    while (i < len) {
      const c1: number = bytes[i++];
      const has2: boolean = i < len;
      const c2: number = has2 ? bytes[i++] : 0;
      const has3: boolean = i < len;
      const c3: number = has3 ? bytes[i++] : 0;
      out += chars.charAt(c1 >> 2);
      out += chars.charAt(((c1 & 3) << 4) | (c2 >> 4));
      out += has2 ? chars.charAt(((c2 & 15) << 2) | (c3 >> 6)) : '=';
      out += has3 ? chars.charAt(c3 & 63) : '=';
    }
    return out;
  }
}
