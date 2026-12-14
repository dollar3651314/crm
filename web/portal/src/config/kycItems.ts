/**
 * 认证页用的驳回项、原因码（第 2 批 F2）：后端定死在 crm-app 的 KycReject.java，这里一份一样的（后台 web/admin/src/config/kycReject.ts 也是）；
 * kycItems.test.ts 读后端源码核对（码、中文、英文、顺序）。上传字段名对应 PortalKycController.submit 的参数名。
 */
export interface KycLabel {
  code: string;
  zh: string;
  en: string;
}

export const KYC_ITEMS: KycLabel[] = [
  { code: 'ID_FRONT', zh: '证件正面', en: 'ID front' },
  { code: 'ID_BACK', zh: '证件反面', en: 'ID back' },
  { code: 'PASSPORT', zh: '护照页', en: 'Passport page' },
  { code: 'SELFIE', zh: '自拍', en: 'Selfie' },
  { code: 'ADDRESS_PROOF', zh: '地址证明', en: 'Proof of address' },
  { code: 'PROFILE', zh: '个人资料', en: 'Personal details' },
];

export const KYC_REASONS: KycLabel[] = [
  { code: 'UNREADABLE', zh: '看不清', en: 'Unreadable' },
  { code: 'EXPIRED', zh: '过期', en: 'Expired' },
  { code: 'MISMATCH', zh: '与资料不符', en: "Doesn't match" },
  { code: 'MISSING', zh: '缺页', en: 'Missing page' },
  { code: 'COUNTRY_EXCLUDED', zh: '不接受的国家', en: 'Excluded country' },
  { code: 'OTHER', zh: '其他', en: 'Other' },
];

export const PROFILE = 'PROFILE';
export type DocType = 'ID_CARD' | 'PASSPORT';

/** 上传项 → multipart 字段名（PortalKycController.submit） */
export const FILE_FIELD: Record<string, string> = {
  ID_FRONT: 'front',
  ID_BACK: 'back',
  PASSPORT: 'passport',
  SELFIE: 'selfie',
  ADDRESS_PROOF: 'addressProof',
};

/** 这种证件能驳回的项（同 KycReject.itemsFor）：身份证没有护照页，护照没有正反面 */
export function itemsFor(docType: string): string[] {
  const other = docType === 'PASSPORT' ? ['ID_FRONT', 'ID_BACK'] : ['PASSPORT'];
  return KYC_ITEMS.map((i) => i.code).filter((c) => !other.includes(c));
}

/** 这种证件要传的文件（同 KycReject.filesFor） */
export function filesFor(docType: string): string[] {
  return itemsFor(docType).filter((c) => c !== PROFILE);
}

export const label = (list: KycLabel[], code: string, lang: string) => {
  const l = list.find((x) => x.code === code);
  return l ? (lang.startsWith('en') ? l.en : l.zh) : code;
};
