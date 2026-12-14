import authSrc from '../../../../crm-app/src/main/java/app/crm/identity/internal/PortalAuthService.java?raw';
import codesSrc from '../../../../crm-app/src/main/java/app/crm/identity/internal/EmailCodes.java?raw';
import * as L from './limits';

// C108：文案里的数字和后端同一个数，读后端源码核对（改了后端这里会红）
const src = (p: string) => (p === 'PortalAuthService.java' ? authSrc : codesSrc);

test('发码间隔、验证码有效期、错几次、码长上限和后端一致', () => {
  const auth = src('PortalAuthService.java');
  const codes = src('EmailCodes.java');
  expect(auth.match(/static final int RESEND_SECONDS = (\d+);/)?.[1]).toBe(String(L.RESEND_SECONDS));
  expect(codes.match(/static final int EXPIRE_MINUTES = (\d+);/)?.[1]).toBe(String(L.CODE_EXPIRE_MINUTES));
  expect(codes.match(/static final int MAX_TRIES = (\d+);/)?.[1]).toBe(String(L.CODE_MAX_TRIES));
  expect(codes.match(/static final int MAX_CODE_INPUT = (\d+);/)?.[1]).toBe(String(L.CODE_INPUT_MAX));
});

test('密码 8～64、邮箱 254、姓名 64 和后端一致', () => {
  const auth = src('PortalAuthService.java');
  expect(auth.match(/p\.length\(\) < (\d+)\)/)?.[1]).toBe(String(L.PASSWORD_MIN));
  expect(auth.match(/p\.length\(\) > (\d+)\)/)?.[1]).toBe(String(L.PASSWORD_MAX));
  expect(auth.match(/e\.length\(\) > (\d+)\)/)?.[1]).toBe(String(L.EMAIL_MAX));
  expect(auth.match(/codePointCount\(0, v\.length\(\)\) > (\d+)\)/)?.[1]).toBe(String(L.NAME_MAX));
});
