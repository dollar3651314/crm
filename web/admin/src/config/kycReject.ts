/**
 * KYC 驳回清单（PR-③ 方案 3.8、界面清单 A3）：驳回项、原因码由后端定死在 crm-app 的 KycReject.java，这里一份一样的；
 * kycReject.test.ts 读后端源码核对两边完全一致（码、中文、英文、顺序）。补充说明上限同后端 AdminKycController.REASON_TEXT_MAX。
 */
export interface KycLabel {
  code: string;
  zh: string;
  en: string;
}

export const KYC_REJECT_ITEMS: KycLabel[] = [
  { code: 'ID_FRONT', zh: '证件正面', en: 'ID front' },
  { code: 'ID_BACK', zh: '证件反面', en: 'ID back' },
  { code: 'PASSPORT', zh: '护照页', en: 'Passport page' },
  { code: 'SELFIE', zh: '自拍', en: 'Selfie' },
  { code: 'ADDRESS_PROOF', zh: '地址证明', en: 'Proof of address' },
  { code: 'PROFILE', zh: '个人资料', en: 'Personal details' },
];

export const KYC_REJECT_REASONS: KycLabel[] = [
  { code: 'UNREADABLE', zh: '看不清', en: 'Unreadable' },
  { code: 'EXPIRED', zh: '过期', en: 'Expired' },
  { code: 'MISMATCH', zh: '与资料不符', en: "Doesn't match" },
  { code: 'MISSING', zh: '缺页', en: 'Missing page' },
  { code: 'COUNTRY_EXCLUDED', zh: '不接受的国家', en: 'Excluded country' },
  { code: 'OTHER', zh: '其他', en: 'Other' },
];

export const KYC_REASON_OTHER = 'OTHER';
export const KYC_REASON_TEXT_MAX = 500;

/** 这种证件能驳回的项：身份证没有护照页，护照没有正反面（同后端 KycReject.itemsFor） */
export function kycItemsFor(docType: string): KycLabel[] {
  const other = docType === 'PASSPORT' ? ['ID_FRONT', 'ID_BACK'] : ['PASSPORT'];
  return KYC_REJECT_ITEMS.filter((i) => !other.includes(i.code));
}

export const kycLabel = (list: KycLabel[], code: string, lang: string) => {
  const l = list.find((x) => x.code === code);
  return l ? (lang.startsWith('en') ? l.en : l.zh) : code;
};

/** 看图只接受这三种类型的文件（方案 5.2：其他一律不显示） */
export const KYC_DOC_TYPES = ['image/jpeg', 'image/png', 'application/pdf'] as const;
/** PDF 只画前几页 */
export const PDF_MAX_PAGES = 10;
/** 每页渲染超时（毫秒） */
export const PDF_PAGE_TIMEOUT_MS = 15_000;
