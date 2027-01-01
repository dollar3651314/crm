import { useCallback, useEffect, useState } from 'react';
import { api } from './api';
import { useLatestRequest } from './useLatestRequest';

/** GET /api/portal/kyc 的回应（PortalKycController，B2） */
export interface KycView {
  status: 'NONE' | 'SUBMITTED' | 'REJECTED' | 'APPROVED' | 'REVOKED';
  canEdit: boolean;
  locked?: boolean;
  rejectItems?: { item: string; reasonCode: string; reasonText: string | null }[];
  submittedAtUtc?: string | null;
  decidedAtUtc?: string | null;
  // 第 2 批 F2 用到的：下一次提交要填的项（补件时只有被驳回的）、证件类型、还没签当前版本的协议、当前协议版本
  version?: number;
  docType?: string;
  last4?: string;
  openItems?: string[];
  requiredSlots?: string[];
  agreementsNeeded?: boolean;
  agreementVersions?: Record<string, string>;
}

/** 首页、认证页的认证状态 */
export type KycState = 'none' | 'pending' | 'rejected' | 'locked' | 'revoked' | 'approved';

export function kycState(v: KycView, kycLocked: boolean): KycState {
  if (v.status === 'SUBMITTED') return 'pending';
  if (v.status === 'APPROVED') return 'approved';
  if (v.status === 'REVOKED') return 'revoked';
  if (v.status === 'REJECTED') return v.locked || kycLocked ? 'locked' : 'rejected';
  return 'none';
}

export function useKyc() {
  const [view, setView] = useState<KycView | null>(null);
  const [error, setError] = useState<unknown>(null);
  const latest = useLatestRequest();
  // 只认最后一次（重读和进页那次同时在途时，旧的后回来不盖掉新的；卸载后不写）——crm-latest-request#3 审查 #45 🟡B①
  const load = useCallback(() => {
    const live = latest.begin();
    setError(null);
    api<KycView>('/api/portal/kyc').then(
      (v) => { if (live()) setView(v); },
      (e: unknown) => { if (live()) setError(e); },
    );
  }, [latest]);
  useEffect(load, [load]);
  return { view, error, reload: load };
}
