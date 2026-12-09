import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { gmtLabel, watchServerOffset } from '../../../shell/serverTime';

/**
 * 顶栏右侧的小灰字"服务器时间 GMT+2"（Amos 2026-12-09 定）；手机宽度只显示"GMT+2"。
 * 偏移取自后端：打开时取一次、之后每小时一次；取不到保留上一次的值，一次都没取到就不显示（不猜），见 web/shell/serverTime.ts。
 */
export function ServerTimeTag() {
  const { t } = useTranslation();
  const [offset, setOffset] = useState<number | null>(null);
  useEffect(() => watchServerOffset(setOffset), []);
  if (offset === null) return null;
  return (
    <span className="server-tz" data-testid="server-tz">
      <span className="server-tz-word">{t('shell.serverTime')} </span>
      {gmtLabel(offset)}
    </span>
  );
}
