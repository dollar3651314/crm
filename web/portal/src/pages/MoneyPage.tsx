import { Card } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { useSession } from '../session';
import { PageHead } from '../components/PageHead';

/**
 * 门户 › 资金（手机宽度底部标签栏"资金"的落脚页，原型 外部门户.html 的"资金"页；crm-funds-list#1 F）：
 * 钱包余额 + 入金、划转、出金、资金记录四个入口。宽屏顶栏本来就有这几项，这页主要给手机用；宽屏打开也能用。
 */
const ENTRIES = [
  { to: '/deposit', key: 'deposit' },
  { to: '/transfer', key: 'transfer' },
  { to: '/withdraw', key: 'withdraw' },
  { to: '/records', key: 'records' },
] as const;

export function MoneyPage() {
  const { t } = useTranslation();
  const { state } = useSession();
  if (state.kind !== 'in') return null;
  return (
    <div className="money">
      <PageHead><h1>{t('money.title')}</h1></PageHead>
      <Card size="small" title={t('home.wallet')} className="money-wallet">
        <div className="big-num" data-testid="money-wallet">{String(state.me.mainBalance)}</div>
      </Card>
      <div className="money-grid">
        {ENTRIES.map((e) => (
          <Link key={e.key} to={e.to} className="money-entry" data-testid={`money-${e.key}`}>
            <b>{t(`nav.${e.key}`)}</b>
            <span className="muted">{t(`money.${e.key}Hint`)}</span>
          </Link>
        ))}
      </div>
    </div>
  );
}
