import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Checkbox, Input, InputNumber, Skeleton, Tag } from 'antd';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { api, errorText } from '../api';
import { can, useMe } from '../auth/me';
import { NoPermission, ReasonModal } from './StaffPage';
import { SettingsTabs, canParams } from './TemplatePage';
import { PageHead } from '../components/PageHead';

/**
 * 设置 › 系统参数（crm-proto-gap#1 第 4 项，原型 settings 的 params 页；XT-03）。
 * 后台能改的 5 项（迁移清单 A1～A4，主会话 12-29 确认）：不接受的国家 / 地区、每个客户最多几个交易账号、安全提醒 N13 的单笔大额门槛和当天累计每档、
 * 审批领取自动放回分钟数。每行写现在的值、来源（后台 / .env / 默认）、作用范围、说明；点"改"弹原因框（ReasonModal，要原因 + 勾确认），
 * 后端校验范围（账号 1～20、金额大于 0、每档整数、国家 ISO 两位）并记高危审计。后台的值为准，.env 只在第一次启动时导入一次。
 * 出金的几项（A6）已经在"应急开关"改，这里只展示，有 XT-05 的给链接过去。
 * crm-sysparam-fix#1：保存带上读到的版本号 version，后端发现已被别人改过回 409 PARAM_STALE，弹窗红框里给"刷新"（不悄悄覆盖）；
 * 不接受的国家可以清空 = 不排除任何国家（只在非生产，limits.allowEmptyCountries），清空时弹窗里另外要勾"我确认不排除任何国家"。
 * crm-a-batch#1#9（#304 审查 🟡1）：加"注册：同一来源地址每小时 / 每天最多注册成功几个"两行（原 .env 的 CRM_REGISTER_IP_PER_HOUR / _PER_DAY），
 * 范围 regMin～regHourMax / regDayMax，每小时的不能大于每天的（页面先核，后端再核）；保存后马上生效、不用重启。
 */

export interface ParamItem {
  key: string;
  value: string;
  source: 'ADMIN' | 'ENV' | 'DEFAULT';
  updatedAt: string | null;
  /** 版本号（0 = 还没有这一行）；保存时带回，防两个人互相覆盖 */
  version: number;
  codes?: string[];
}

interface ParamList {
  items: ParamItem[];
  limits: {
    accountMin: number;
    accountMax: number;
    claimMin: number;
    claimMax: number;
    allowEmptyCountries?: boolean;
    regMin?: number;
    regHourMax?: number;
    regDayMax?: number;
  };
}

interface Withdraw {
  min: number;
  maxPerTx: number;
  maxPerDay: number;
  makeupHoldHours: number;
  ratePerMinute: number;
  emailChangeHoldHours: number;
}

export const COUNTRIES = 'registration.excluded-countries';
export const ACCOUNT_LIMIT = 'tradeacct.account-limit';
export const LARGE_AMOUNT = 'alert.large-amount';
export const LARGE_TIER = 'alert.large-tier';
export const CLAIM_MINUTES = 'approval.claim-minutes';
export const REG_HOUR = 'registration.ip-per-hour';
export const REG_DAY = 'registration.ip-per-day';
/** 原型的行名 → i18n 键里的短名 */
const SHORT: Record<string, string> = {
  [COUNTRIES]: 'countries',
  [ACCOUNT_LIMIT]: 'accounts',
  [LARGE_AMOUNT]: 'large',
  [LARGE_TIER]: 'tier',
  [CLAIM_MINUTES]: 'claim',
  [REG_HOUR]: 'regHour',
  [REG_DAY]: 'regDay',
};

/**
 * 每小时的比每天的大时（只可能是手工改库，或两个人同时改，#304 复审 🟢2），后端每天按较大的值算：返回那个值，没有这种情况返回 null
 */
function regOver(v: ParamList): number | null {
  const hour = Number(v.items.find((x) => x.key === REG_HOUR)?.value);
  const day = Number(v.items.find((x) => x.key === REG_DAY)?.value);
  return Number.isFinite(hour) && Number.isFinite(day) && hour > day ? hour : null;
}

/** 注册上限两行的范围（后端没给时按后端的常量：1～10000 / 1～100000） */
function regRange(v: ParamList, key: string): { min: number; max: number } {
  return { min: v.limits.regMin ?? 1, max: key === REG_HOUR ? (v.limits.regHourMax ?? 10000) : (v.limits.regDayMax ?? 100000) };
}

function money(v: string | number): string {
  const n = Number(v);
  return Number.isFinite(n) ? n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) : String(v);
}

/** 输入框里的国家清单 → 两位大写代码（逗号、分号、空白分隔，去重） */
export function splitCodes(s: string): string[] {
  return [...new Set(s.split(/[,;\s]+/).map((x) => x.trim().toUpperCase()).filter(Boolean))];
}

export function SystemParamsPage() {
  const me = useMe();
  if (!canParams(me)) return <NoPermission />;
  return <ParamsList canSwitches={can(me, 'XT-05')} />;
}

function ParamsList({ canSwitches }: { canSwitches: boolean }) {
  const { t } = useTranslation();
  const [v, setV] = useState<ParamList | null>(null);
  const [wd, setWd] = useState<Withdraw | null>(null);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [editing, setEditing] = useState<ParamItem | null>(null);
  const [draft, setDraft] = useState('');
  const [confirmEmpty, setConfirmEmpty] = useState(false);

  const load = useCallback(async () => {
    setError('');
    try {
      const [p, w] = await Promise.all([
        api<ParamList>('/api/admin/settings/params'),
        canSwitches ? api<Withdraw>('/api/admin/settings/withdraw').catch(() => null) : Promise.resolve(null),
      ]);
      setV(p);
      setWd(w);
    } catch (e) {
      setError(errorText(t, e));
    }
  }, [t, canSwitches]);

  useEffect(() => {
    void load();
  }, [load]);

  const shown = (i: ParamItem) => {
    switch (i.key) {
      case COUNTRIES:
        return (i.codes ?? []).length ? (
          <span className="chips" data-testid="param-codes">
            {(i.codes ?? []).map((c) => (
              <span className="chip mono" key={c}>{c}</span>
            ))}
          </span>
        ) : (
          <span className="subtle">{t(i.source === 'ADMIN' ? 'param.countriesNone' : 'param.countriesEmpty')}</span>
        );
      case ACCOUNT_LIMIT:
        return t('param.accountsValue', { n: i.value });
      case LARGE_AMOUNT:
        return t('param.largeValue', { v: money(i.value) });
      case LARGE_TIER:
        return t('param.tierValue', { v: Number(i.value).toLocaleString('en-US') });
      case REG_HOUR:
        return t('param.regHourValue', { n: i.value });
      case REG_DAY:
        return t('param.regDayValue', { n: i.value });
      default:
        return t('param.claimValue', { n: i.value });
    }
  };

  const check = (): string => {
    if (!editing || !v) return '';
    const s = draft.trim();
    if (editing.key === COUNTRIES) {
      if (splitCodes(s).length) return '';
      if (!v.limits.allowEmptyCountries) return t('param.countriesRequired');
      return confirmEmpty ? '' : t('param.countriesEmptyConfirmRequired');
    }
    const n = Number(s);
    if (editing.key === ACCOUNT_LIMIT && !(Number.isInteger(n) && n >= v.limits.accountMin && n <= v.limits.accountMax)) {
      return t('param.accountsRange', { min: v.limits.accountMin, max: v.limits.accountMax });
    }
    if (editing.key === CLAIM_MINUTES && !(Number.isInteger(n) && n >= v.limits.claimMin && n <= v.limits.claimMax)) {
      return t('param.claimRange', { min: v.limits.claimMin, max: v.limits.claimMax });
    }
    if (editing.key === REG_HOUR || editing.key === REG_DAY) {
      const r = regRange(v, editing.key);
      if (!(s !== '' && Number.isInteger(n) && n >= r.min && n <= r.max)) return t('param.regRange', r);
      const other = Number(v.items.find((x) => x.key === (editing.key === REG_HOUR ? REG_DAY : REG_HOUR))?.value);
      if (Number.isFinite(other) && (editing.key === REG_HOUR ? n > other : n < other)) {
        return t('param.regHourOverDay', editing.key === REG_HOUR ? { hour: n, day: other } : { hour: other, day: n });
      }
    }
    if ((editing.key === LARGE_AMOUNT || editing.key === LARGE_TIER) && !(s !== '' && n > 0)) return t('param.amountPositive');
    if (editing.key === LARGE_TIER && !Number.isInteger(n)) return t('param.tierWhole');
    return '';
  };

  const editor = () => {
    if (!editing || !v) return null;
    const label = t(`param.${SHORT[editing.key]}`);
    if (editing.key === COUNTRIES) {
      return (
        <label className="param-edit">
          {label}
          <Input.TextArea autoSize={{ minRows: 2, maxRows: 6 }} value={draft} onChange={(e) => setDraft(e.target.value)} data-testid="param-input" />
          <span className="subtle">{t('param.countriesHint', { n: splitCodes(draft).length })}</span>
          {splitCodes(draft).length === 0 && v.limits.allowEmptyCountries && (
            <>
              <Alert type="warning" showIcon message={t('param.countriesEmptyWarn')} data-testid="param-empty-warn" />
              <Checkbox checked={confirmEmpty} onChange={(e) => setConfirmEmpty(e.target.checked)} data-testid="param-empty-confirm">
                {t('param.countriesEmptyConfirm')}
              </Checkbox>
            </>
          )}
        </label>
      );
    }
    const whole = editing.key !== LARGE_AMOUNT;
    const range =
      editing.key === ACCOUNT_LIMIT
        ? { min: v.limits.accountMin, max: v.limits.accountMax }
        : editing.key === CLAIM_MINUTES
          ? { min: v.limits.claimMin, max: v.limits.claimMax }
          : editing.key === REG_HOUR || editing.key === REG_DAY
            ? regRange(v, editing.key)
            : {};
    return (
      <label className="param-edit">
        {label}
        <InputNumber
          {...range}
          precision={whole ? 0 : 2}
          value={draft === '' ? null : Number(draft)}
          onChange={(x) => setDraft(x === null || x === undefined ? '' : String(x))}
          style={{ width: 220 }}
          data-testid="param-input"
        />
      </label>
    );
  };

  return (
    <>
      <PageHead className="ph">
        <h1>{t('menu.settings')}</h1>
        <p className="hint" style={{ margin: '4px 0 0' }}>{t('param.sub')}</p>
      </PageHead>
      <SettingsTabs tab="params" />
      {done && <Alert type="success" showIcon closable message={done} style={{ marginBottom: 12 }} data-testid="done" onClose={() => setDone('')} />}
      {error && !v && <Alert type="error" showIcon message={error} action={<Button size="small" onClick={() => void load()}>{t('list.retry')}</Button>} />}
      {!v && !error && <Skeleton active paragraph={{ rows: 4 }} />}
      {v && (
        <div className="card" data-testid="param-card">
          {v.items.map((i) => (
            <div className="param-row" key={i.key} data-testid={`param-${SHORT[i.key]}`}>
              <div className="param-name">
                <b>{t(`param.${SHORT[i.key]}`)}</b>
                <div className="subtle">{t(`param.${SHORT[i.key]}D`)}</div>
              </div>
              <div className="param-value" data-testid="param-value">
                {shown(i)}
                {i.key === REG_DAY && regOver(v) !== null && (
                  <div className="subtle" style={{ color: 'var(--warn, #d48806)' }} data-testid="param-reg-over">
                    {t('param.regOverDay', { n: regOver(v) })}
                  </div>
                )}
              </div>
              <div className="param-meta">
                <Tag color={i.source === 'ADMIN' ? 'green' : 'default'} data-testid="param-source">{t(`param.src${i.source}`)}</Tag>
                <span className="subtle">{t('param.scopeGlobal')}</span>
                {i.updatedAt && <span className="subtle">{t('param.updatedAt', { at: i.updatedAt })}</span>}
              </div>
              <Button
                size="small"
                onClick={() => {
                  setDraft(i.key === COUNTRIES ? (i.codes ?? []).join(', ') : i.value);
                  setConfirmEmpty(false);
                  setEditing(i);
                }}
                data-testid="param-edit"
              >
                {t('param.edit')}
              </Button>
            </div>
          ))}
          <div className="param-row param-ro" data-testid="param-withdraw">
            <div className="param-name">
              <b>{t('param.withdraw')}</b>
              <div className="subtle">{t('param.withdrawD')}</div>
            </div>
            <div className="param-value">
              {wd ? (
                <ul className="param-list">
                  <li>{t('param.wdTx', { min: money(wd.min), max: money(wd.maxPerTx) })}</li>
                  <li>{t('param.wdDay', { v: money(wd.maxPerDay) })}</li>
                  <li>{t('param.wdHold', { n: wd.makeupHoldHours })}</li>
                  <li>{t('param.wdRate', { n: wd.ratePerMinute })}</li>
                  <li>{t('param.wdEmail', { n: wd.emailChangeHoldHours })}</li>
                </ul>
              ) : (
                <span className="subtle">{t('param.withdrawNoPerm')}</span>
              )}
            </div>
            <div className="param-meta">
              <span className="subtle">{t('param.scopeGlobal')}</span>
            </div>
            {canSwitches ? (
              <Link className="ant-btn ant-btn-default ant-btn-sm" to="/settings/switches" data-testid="param-go-switches">
                {t('param.goSwitches')}
              </Link>
            ) : (
              <span />
            )}
          </div>
          <p className="subtle" style={{ marginTop: 12 }}>{t('param.foot')}</p>
        </div>
      )}
      <ReasonModal
        open={editing !== null}
        title={editing ? t('param.editTitle', { what: t(`param.${SHORT[editing.key]}`) }) : ''}
        warn={t('param.warn')}
        okText={t('param.save')}
        check={check}
        staleCodes={['PARAM_STALE']}
        onRefresh={() => {
          setEditing(null);
          void load();
        }}
        onCancel={() => setEditing(null)}
        onOk={async (reason) => {
          if (!editing) return;
          const value = editing.key === COUNTRIES ? splitCodes(draft).join(',') : draft.trim();
          const body: Record<string, unknown> = { value, reason, version: editing.version };
          if (editing.key === COUNTRIES && value === '') body.confirmEmpty = confirmEmpty;
          await api(`/api/admin/settings/params/${encodeURIComponent(editing.key)}`, body, 'PUT');
          setDone(t('param.done', { what: t(`param.${SHORT[editing.key]}`) }));
          setEditing(null);
          await load();
        }}
      >
        {editor()}
      </ReasonModal>
    </>
  );
}
