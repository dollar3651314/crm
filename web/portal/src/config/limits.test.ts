import authSrc from '../../../../crm-app/src/main/java/app/crm/identity/internal/PortalAuthService.java?raw';
import codesSrc from '../../../../crm-app/src/main/java/app/crm/identity/internal/EmailCodes.java?raw';
import kycSrc from '../../../../crm-app/src/main/java/app/crm/kyc/internal/KycService.java?raw';
import openSrc from '../../../../crm-app/src/main/java/app/crm/tradeacct/internal/MtOpenService.java?raw';
import paramsSrc from '../../../../crm-app/src/main/java/app/crm/common/param/SystemParams.java?raw';
import accountsCtlSrc from '../../../../crm-app/src/main/java/app/crm/tradeacct/web/PortalAccountsController.java?raw';
import levSrc from '../../../../crm-app/src/main/java/app/crm/tradeacct/internal/MtLeverageService.java?raw';
import appYml from '../../../../crm-app/src/main/resources/application.yml?raw';
import nginxConf from '../../../nginx.conf?raw';
import * as L from './limits';

// C108：文案里的数字和后端同一个数，读后端源码核对（改了后端这里会红）
const src = (p: string) => (p === 'PortalAuthService.java' ? authSrc : codesSrc);

test('发码间隔、验证码有效期、错几次、码长上限和后端一致', () => {
  const auth = src('PortalAuthService.java');
  const codes = src('EmailCodes.java');
  expect(auth.match(/static final int RESEND_SECONDS = (\d+);/)?.[1]).toBe(String(L.RESEND_SECONDS));
  expect(codes.match(/static final int EXPIRE_MINUTES = (\d+);/)?.[1]).toBe(String(L.CODE_EXPIRE_MINUTES));
  expect(codes.match(/static final int MAX_TRIES = (\d+);/)?.[1]).toBe(String(L.CODE_MAX_TRIES));
  expect(codes.match(/static final int MAX_CODE_INPUT = (\d+);/)?.[1]).toBe(String(L.CODE_INPUT_MAX));
});

test('密码 8～64、邮箱 254、姓名 64 和后端一致', () => {
  const auth = src('PortalAuthService.java');
  expect(auth.match(/p\.length\(\) < (\d+)\)/)?.[1]).toBe(String(L.PASSWORD_MIN));
  expect(auth.match(/p\.length\(\) > (\d+)\)/)?.[1]).toBe(String(L.PASSWORD_MAX));
  expect(auth.match(/e\.length\(\) > (\d+)\)/)?.[1]).toBe(String(L.EMAIL_MAX));
  expect(auth.match(/codePointCount\(0, v\.length\(\)\) > (\d+)\)/)?.[1]).toBe(String(L.NAME_MAX));
});

test('认证页：单文件 10 MB、一次 45 MB、300 秒、驳回 3 次锁、资料长度、18 岁和后端 / Nginx 一致', () => {
  expect(kycSrc.match(/static final int MAX_BYTES = (\d+) \* 1024 \* 1024;/)?.[1]).toBe(String(L.KYC_FILE_MAX_MB));
  expect(kycSrc.match(/static final int LOCK_AFTER = (\d+);/)?.[1]).toBe(String(L.KYC_LOCK_AFTER));
  expect(kycSrc.match(/static final int NAME_MAX = (\d+);/)?.[1]).toBe(String(L.KYC_NAME_MAX));
  expect(kycSrc.match(/static final int ADDRESS_MAX = (\d+);/)?.[1]).toBe(String(L.KYC_ADDRESS_MAX));
  expect(kycSrc.match(/static final int PHONE_MAX = (\d+);/)?.[1]).toBe(String(L.KYC_PHONE_MAX));
  expect(kycSrc.match(/static final int DOC_NO_MAX = (\d+);/)?.[1]).toBe(String(L.KYC_DOC_NO_MAX));
  expect(kycSrc.match(/b\.plusYears\((\d+)\)\.isAfter\(today\)/)?.[1]).toBe(String(L.KYC_MIN_AGE));
  // crm-a-batch#1#6：改成环境变量占位 ${CRM_KYC_UPLOAD_MAX_SECONDS:120}，核默认值
  expect(appYml.match(/upload:\s*\n\s*max-seconds: \$\{CRM_KYC_UPLOAD_MAX_SECONDS:(\d+)\}/)?.[1]).toBe(String(L.KYC_UPLOAD_MAX_SECONDS));
  // 两份编排文件的默认值和 application.yml 一致由 deploy/crm.test.mjs 核（vitest 读 deploy/ 下的文件不稳）
  // 证件上传那两段（location = /api/portal/kyc 和 @kyc_upload）的上限
  const kyc = [...nginxConf.matchAll(/client_max_body_size (\d+)m;/g)].map((m) => m[1]);
  expect(kyc.length).toBeGreaterThan(0);
  expect(new Set(kyc.filter((x) => x !== '1'))).toEqual(new Set([String(L.KYC_TOTAL_MAX_MB)]));
});

test('交易账号页：MT5 密码 8～16 位、每人默认 5 个（后台可改，接口回 accountLimit）、杠杆 1～1000 和后端一致', () => {
  expect(openSrc.match(/static final int PASSWORD_MIN = (\d+);/)?.[1]).toBe(String(L.MT5_PASSWORD_MIN));
  expect(openSrc.match(/static final int PASSWORD_MAX = (\d+);/)?.[1]).toBe(String(L.MT5_PASSWORD_MAX));
  // crm-proto-gap#1 第 4 项：上限在后台系统参数改；兜底的默认值和后端默认一致，账号列表接口要回当前的上限、开户被拒要带 limit
  expect(paramsSrc.match(/static final int DEFAULT_ACCOUNT_LIMIT = (\d+);/)?.[1]).toBe(String(L.MT5_ACCOUNT_LIMIT_DEFAULT));
  expect(accountsCtlSrc).toContain('m.put("accountLimit", open.accountLimit());');
  expect(openSrc).toContain('"ACCOUNT_LIMIT", "每个客户最多 " + n + " 个交易账号（含正在开的）", java.util.Map.of("limit", n)');
  expect(openSrc).not.toMatch(/static final int ACCOUNT_LIMIT = /);
  expect(levSrc.match(/static final int LEV_MIN = (\d+);/)?.[1]).toBe(String(L.LEVERAGE_MIN));
  expect(levSrc.match(/static final int LEV_MAX = (\d+);/)?.[1]).toBe(String(L.LEVERAGE_MAX));
  // 开户也按同一个范围（MtOpenService 自己也有一份）
  expect(openSrc.match(/static final int LEV_MAX = (\d+);/)?.[1]).toBe(String(L.LEVERAGE_MAX));
});
