import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { fetchServerOffset, gmtLabel, SERVER_OFFSET_REFRESH_MS } from '../../../shell/serverTime';

/** 顶栏右侧的小灰字"服务器时间 GMT+2"（Amos 2026-12-09 定）；手机宽度只显示"GMT+2"。偏移取自后端，取不到就不显示（不猜）。 */
export function ServerTimeTag() {
  const { t } = useTranslation();
  const [offset, setOffset] = useState<number | null>(null);
  useEffect(() => {
    let alive = true;
    let retry: ReturnType<typeof setTimeout> | undefined;
    // 取不到（如 crm-app 刚重启）隔 3 秒再试，最多 5 次；之后每小时重取（夏令时切换）
    const load = (left: number) =>
      fetchServerOffset().then((h) => {
        if (!alive) return;
        setOffset(h);
        if (h === null && left > 0) retry = setTimeout(() => load(left - 1), 3000);
      });
    load(5);
    const timer = setInterval(() => load(0), SERVER_OFFSET_REFRESH_MS);
    return () => {
      alive = false;
      clearInterval(timer);
      clearTimeout(retry);
    };
  }, []);
  if (offset === null) return null;
  return (
    <span className="server-tz" data-testid="server-tz">
      <span className="server-tz-word">{t('shell.serverTime')} </span>
      {gmtLabel(offset)}
    </span>
  );
}
