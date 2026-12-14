/**
 * 登录后回原页（方案 3.2、5.1 开放跳转）：只认站内相对路径——以 / 开头、第二个字符不是 / 或 \、不含协议和控制字符；
 * 别的（//evil.com、https://evil.com、/\evil.com、javascript:…）一律回首页。
 */
export function safeNext(raw: string | null | undefined): string {
  if (!raw) return '/';
  let v: string;
  try {
    v = decodeURIComponent(raw);
  } catch {
    return '/';
  }
  if (!v.startsWith('/')) return '/';
  if (v.length > 1 && (v[1] === '/' || v[1] === '\\')) return '/';
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u001f\u007f\\]/.test(v)) return '/';
  if (/^\/[^?#]*:/.test(v)) return '/';
  // 不回到登录、注册这类页面（会绕圈）
  if (/^\/(login|register|forgot|r\/)/.test(v)) return '/';
  return v;
}
