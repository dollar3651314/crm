// web/shell/serverTime.ts 的取数节奏（两个前端共用，在后台这边测）：打开时一次、每小时一次；失败不重试、保留上一次的值、打警告。
import { watchServerOffset, SERVER_OFFSET_REFRESH_MS, gmtLabel } from '../../shell/serverTime';

const ok = (h: unknown) => Promise.resolve(new Response(JSON.stringify({ serverOffsetHours: h })));
const down = () => Promise.reject(new Error('down'));

beforeEach(() => vi.useFakeTimers());
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

test('打开时取一次；之后每小时一次（夏令时切换后变 +3）；失败时不重试、不回调（界面保留上一次的值）、打一条警告', async () => {
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  const fetchFn = vi.fn().mockImplementationOnce(() => ok(2)).mockImplementationOnce(down).mockImplementationOnce(() => ok('3')).mockImplementationOnce(() => ok(3));
  const seen: number[] = [];
  const stop = watchServerOffset((h) => seen.push(h), fetchFn as unknown as typeof fetch);
  await vi.advanceTimersByTimeAsync(0);
  expect(seen).toEqual([2]);
  expect(fetchFn).toHaveBeenCalledTimes(1);
  // 失败后 59 分钟内不再请求（没有重试）
  await vi.advanceTimersByTimeAsync(SERVER_OFFSET_REFRESH_MS);
  expect(fetchFn).toHaveBeenCalledTimes(2);
  expect(seen).toEqual([2]);
  expect(warn).toHaveBeenCalledTimes(1);
  await vi.advanceTimersByTimeAsync(SERVER_OFFSET_REFRESH_MS - 1);
  expect(fetchFn).toHaveBeenCalledTimes(2);
  // 下一小时：格式不对（字符串）也算取不到
  await vi.advanceTimersByTimeAsync(1);
  expect(seen).toEqual([2]);
  expect(warn).toHaveBeenCalledTimes(2);
  await vi.advanceTimersByTimeAsync(SERVER_OFFSET_REFRESH_MS);
  expect(seen).toEqual([2, 3]);
  stop();
  await vi.advanceTimersByTimeAsync(SERVER_OFFSET_REFRESH_MS * 3);
  expect(fetchFn).toHaveBeenCalledTimes(4);
});

test('停止后，已经发出的请求回来也不再回调', async () => {
  let resolve!: (r: Response) => void;
  const fetchFn = vi.fn(() => new Promise<Response>((r) => (resolve = r)));
  const seen: number[] = [];
  const stop = watchServerOffset((h) => seen.push(h), fetchFn as unknown as typeof fetch);
  stop();
  resolve(new Response(JSON.stringify({ serverOffsetHours: 2 })));
  await vi.advanceTimersByTimeAsync(0);
  expect(seen).toEqual([]);
});

test('GMT 标签', () => {
  expect(gmtLabel(2)).toBe('GMT+2');
  expect(gmtLabel(3)).toBe('GMT+3');
  expect(gmtLabel(-5)).toBe('GMT-5');
});
