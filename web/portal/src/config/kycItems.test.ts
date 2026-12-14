import javaSrc from '../../../../crm-app/src/main/java/app/crm/kyc/api/KycReject.java?raw';
import ctrlSrc from '../../../../crm-app/src/main/java/app/crm/kyc/web/PortalKycController.java?raw';
import { FILE_FIELD, KYC_ITEMS, KYC_REASONS, filesFor, itemsFor } from './kycItems';

/** 读 KycReject.java 里一张表：一行一个 item("码", "中文", "英文") */
function table(name: string) {
  const start = javaSrc.indexOf(`List<Label> ${name} = List.of(`);
  expect(start).toBeGreaterThan(0);
  const body = javaSrc.slice(start, javaSrc.indexOf(');', start));
  return [...body.matchAll(/item\("([^"]+)", "([^"]+)", "([^"]+)"\)/g)].map((m) => ({ code: m[1], zh: m[2], en: m[3] }));
}

test('驳回项、原因码和后端 KycReject 完全一致（码、中文、英文、顺序）', () => {
  expect(KYC_ITEMS).toEqual(table('ITEMS'));
  expect(KYC_REASONS).toEqual(table('REASONS'));
});

test('身份证 4 个上传位、护照 3 个；上传字段名和 PortalKycController 的参数、put(…) 一一对应', () => {
  expect(filesFor('ID_CARD')).toEqual(['ID_FRONT', 'ID_BACK', 'SELFIE', 'ADDRESS_PROOF']);
  expect(filesFor('PASSPORT')).toEqual(['PASSPORT', 'SELFIE', 'ADDRESS_PROOF']);
  expect(itemsFor('PASSPORT')).toContain('PROFILE');
  const puts = Object.fromEntries([...ctrlSrc.matchAll(/put\(files, "([A-Z_]+)", (\w+)\);/g)].map((m) => [m[1], m[2]]));
  expect(puts).toEqual(FILE_FIELD);
  for (const f of Object.values(FILE_FIELD)) expect(ctrlSrc).toContain(`MultipartFile ${f}`);
});
