/**
 * 顶栏的"服务器时间 GMT+2"标记（Amos 2026-12-09 定）：两个前端共用，不依赖任何包。
 * 偏移不写死：取 crm-app 的 /api/ping 里的 serverOffsetHours（后端按 MT5 服务器时间规则算，冬令 +2、夏令自动 +3）。
 */
export const gmtLabel = (hours: number) => `GMT${hours >= 0 ? '+' : '-'}${Math.abs(hours)}`;

export const SERVER_OFFSET_REFRESH_MS = 60 * 60 * 1000;

/** 取不到（网络错、格式不对）返回 null，绝不猜一个偏移 */
export async function fetchServerOffset(fetchFn: typeof fetch = fetch): Promise<number | null> {
  try {
    const res = await fetchFn('/api/ping', { headers: { Accept: 'application/json' } });
    if (!res.ok) return null;
    const h = (await res.json())?.serverOffsetHours;
    return Number.isInteger(h) && h >= -12 && h <= 14 ? h : null;
  } catch {
    return null;
  }
}

/**
 * 打开页面时取一次，之后每小时取一次（夏令时切换）。没有失败重试（PR #6 测试复审 🔴1：重试会盖住真故障）：
 * 取到了就回调 onValue；取不到只打一条 console.warn，界面保留上一次取到的值（一次都没取到就不显示），下个小时再取。
 * 返回停止函数。
 */
export function watchServerOffset(onValue: (hours: number) => void, fetchFn?: typeof fetch): () => void {
  let alive = true;
  const load = () =>
    fetchServerOffset(fetchFn ?? fetch).then((h) => {
      if (!alive) return;
      if (h === null) console.warn('[crm] 取不到服务器时区偏移（/api/ping），保留上一次的值，一小时后再取');
      else onValue(h);
    });
  load();
  const timer = setInterval(load, SERVER_OFFSET_REFRESH_MS);
  return () => {
    alive = false;
    clearInterval(timer);
  };
}
