import javaSrc from '../../../../crm-app/src/main/java/app/crm/kyc/api/KycReject.java?raw';
import ctrlSrc from '../../../../crm-app/src/main/java/app/crm/kyc/web/AdminKycController.java?raw';
import { KYC_REASON_TEXT_MAX, KYC_REJECT_ITEMS, KYC_REJECT_REASONS, kycItemsFor } from './kycReject';

/** 读 KycReject.java 里一张表：一行一个 item("码", "中文", "英文") */
function table(name: string) {
  const start = javaSrc.indexOf(`List<Label> ${name} = List.of(`);
  expect(start).toBeGreaterThan(0);
  const body = javaSrc.slice(start, javaSrc.indexOf(');', start));
  return [...body.matchAll(/item\("([^"]+)", "([^"]+)", "([^"]+)"\)/g)].map((m) => ({ code: m[1], zh: m[2], en: m[3] }));
}

test('驳回项、原因码和后端 KycReject 完全一致（码、中文、英文、顺序）', () => {
  expect(KYC_REJECT_ITEMS).toEqual(table('ITEMS'));
  expect(KYC_REJECT_REASONS).toEqual(table('REASONS'));
});

test('补充说明上限和后端一致；身份证没有护照页、护照没有正反面', () => {
  expect(ctrlSrc.match(/REASON_TEXT_MAX = (\d+);/)?.[1]).toBe(String(KYC_REASON_TEXT_MAX));
  expect(kycItemsFor('ID_CARD').map((i) => i.code)).toEqual(['ID_FRONT', 'ID_BACK', 'SELFIE', 'ADDRESS_PROOF', 'PROFILE']);
  expect(kycItemsFor('PASSPORT').map((i) => i.code)).toEqual(['PASSPORT', 'SELFIE', 'ADDRESS_PROOF', 'PROFILE']);
});
