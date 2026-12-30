import { ApiError, UNAUTHORIZED_EVENT, api, beginSignOut } from './api';
import { uploadKyc } from './kycUpload';

/**
 * crm-portal-logout-race#1：退出前发出、退出后才回 401 的请求不算"会话过期"（不发 UNAUTHORIZED_EVENT），
 * 退出之后新发的请求回 401 照常算。api() 和证件上传（XHR）两条路都核。
 */
let events = 0;
const count = () => (events += 1);
beforeEach(() => {
  events = 0;
  window.addEventListener(UNAUTHORIZED_EVENT, count);
});
afterEach(() => {
  window.removeEventListener(UNAUTHORIZED_EVENT, count);
  vi.unstubAllGlobals();
});

const r401 = () => new Response(JSON.stringify({ code: 'NOT_SIGNED_IN' }), { status: 401, headers: { 'Content-Type': 'application/json' } });

test('api()：退出前发出的请求之后回 401，不发过期事件、错误标 afterSignOut；退出之后新发的回 401 照常发', async () => {
  let release!: () => void;
  const held = new Promise<void>((r) => (release = r));
  vi.stubGlobal('fetch', vi.fn(async () => {
    await held;
    return r401();
  }));
  const before = api('/api/portal/notices/unread').catch((e: unknown) => e);
  beginSignOut();
  release();
  const e1 = await before;
  expect(e1).toBeInstanceOf(ApiError);
  expect((e1 as ApiError).afterSignOut).toBe(true);
  expect(events).toBe(0);

  const e2 = await api('/api/portal/notices/unread').catch((e: unknown) => e);
  expect((e2 as ApiError).afterSignOut).toBe(false);
  expect(events).toBe(1);
});

class FakeXhr {
  static last: FakeXhr | null = null;
  upload = { onprogress: null };
  onload: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onabort: (() => void) | null = null;
  status = 0;
  responseText = '';
  open() {}
  send() {
    FakeXhr.last = this;
  }
  abort() {}
}

test('证件上传：退出前开始的上传之后回 401，不发过期事件；退出之后新开始的回 401 照常发', async () => {
  vi.stubGlobal('XMLHttpRequest', FakeXhr);
  const first = uploadKyc(new FormData(), () => {});
  const x1 = FakeXhr.last!;
  beginSignOut();
  x1.status = 401;
  x1.responseText = JSON.stringify({ code: 'NOT_SIGNED_IN' });
  x1.onload?.();
  await expect(first.done).rejects.toBeInstanceOf(ApiError);
  expect(events).toBe(0);

  const second = uploadKyc(new FormData(), () => {});
  const x2 = FakeXhr.last!;
  x2.status = 401;
  x2.responseText = JSON.stringify({ code: 'NOT_SIGNED_IN' });
  x2.onload?.();
  await expect(second.done).rejects.toBeInstanceOf(ApiError);
  expect(events).toBe(1);
});
