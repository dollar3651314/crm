/**
 * 顶栏的"服务器时间 GMT+2"标记（Amos 2026-12-09 定）：两个前端共用，不依赖任何包。
 * 偏移不写死：取 crm-app 的 /api/ping 里的 serverOffsetHours（后端按 MT5 服务器时间规则算，冬令 +2、夏令自动 +3），每小时重取一次。
 */
export const gmtLabel = (hours: number) => `GMT${hours >= 0 ? '+' : '-'}${Math.abs(hours)}`;

export const SERVER_OFFSET_REFRESH_MS = 60 * 60 * 1000;

/** 取不到（网络错、格式不对）返回 null，界面上就不显示标记，绝不猜一个偏移 */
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
