import { safeNext } from './safeNext';

test('站内相对路径照回', () => {
  expect(safeNext('/me')).toBe('/me');
  expect(safeNext('/kyc?x=1#a')).toBe('/kyc?x=1#a');
  expect(safeNext(encodeURIComponent('/me'))).toBe('/me');
});

test('方案 5.1：?next=//evil.com、https://evil.com、/\\evil.com 都去首页；同类再补几种', () => {
  for (const bad of [
    '//evil.com',
    'https://evil.com',
    '/\\evil.com',
    'javascript:alert(1)',
    '%2F%2Fevil.com',
    '/%5Cevil.com',
    '\\\\evil.com',
    '/\t/evil.com',
    'evil.com',
    '/javascript:alert(1)',
    '%E0%A4%A',
    '',
    null,
  ]) {
    expect(safeNext(bad as string | null), String(bad)).toBe('/');
  }
});

test('不回到登录、注册、找回、推广落地页（免得绕圈）', () => {
  for (const p of ['/login', '/register', '/forgot', '/r/IB12345678']) expect(safeNext(p)).toBe('/');
});
