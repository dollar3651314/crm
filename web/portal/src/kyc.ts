import { useCallback, useEffect, useState } from 'react';
import { api } from './api';

/** GET /api/portal/kyc 的回应（PortalKycController，B2） */
export interface KycView {
  status: 'NONE' | 'SUBMITTED' | 'REJECTED' | 'APPROVED' | 'REVOKED';
  canEdit: boolean;
  locked?: boolean;
  rejectItems?: { item: string; reasonCode: string; reasonText: string | null }[];
  submittedAtUtc?: string | null;
  decidedAtUtc?: string | null;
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
  const load = useCallback(() => {
    setError(null);
    api<KycView>('/api/portal/kyc').then(setView, setError);
  }, []);
  useEffect(load, [load]);
  return { view, error, reload: load };
}
