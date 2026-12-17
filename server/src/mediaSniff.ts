/**
 * 上传文件头（Magic Bytes）校验。
 *
 * 客户端把文件转成 `data:<mime>;base64,...` 发上来，服务端以前只信 mime 字符串。
 * 一个 HTML/PHP 文件只要声明成 image/jpeg 就能落盘（虽然静态目录只按扩展名下发，
 * 仍不该把「内容与类型不符」的文件收进来）。
 *
 * 只做「像不像」的头部判断，不替代完整解码；允许各容器常见变体。
 */
export function looksLikeMime(mime: string, b: Buffer): boolean {
  const at = (offset: number, text: string): boolean =>
    b.length >= offset + text.length
    && b.subarray(offset, offset + text.length).toString('latin1') === text;
  const bytes = (...values: number[]): boolean =>
    b.length >= values.length && values.every((v, i) => b[i] === v);

  switch (mime) {
    case 'image/jpeg':
    case 'image/jpg':
      return bytes(0xff, 0xd8, 0xff);
    case 'image/png':
      return bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a);
    case 'image/gif':
      return at(0, 'GIF87a') || at(0, 'GIF89a');
    case 'image/webp':
      return at(0, 'RIFF') && at(8, 'WEBP');
    case 'audio/wav':
    case 'audio/x-wav':
    case 'audio/wave':
      return at(0, 'RIFF') && at(8, 'WAVE');
    case 'audio/mp4':
    case 'audio/m4a':
      // ISO BMFF: ftyp 在 offset 4
      return at(4, 'ftyp');
    case 'audio/aac':
      // 既允许封装成 m4a（ftyp），也允许裸 ADTS（0xFFF 同步字）
      return at(4, 'ftyp') || (b.length >= 2 && b[0] === 0xff && (b[1] & 0xf6) === 0xf0);
    default:
      return false;
  }
}
