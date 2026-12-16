/**
 * 门户的数字常量（方案第 3 节：文案里的数字一律插值取这里，C108 / C140）。limits.test.ts 读后端源码核对两边一致。
 * 密码长度按 UTF-16 单元数（和后端 String.length() 一样），不是码点。
 */
export const RESEND_SECONDS = 60; // PortalAuthService.RESEND_SECONDS
export const CODE_EXPIRE_MINUTES = 5; // EmailCodes.EXPIRE_MINUTES
export const CODE_MAX_TRIES = 5; // EmailCodes.MAX_TRIES
export const CODE_INPUT_MAX = 64; // EmailCodes.MAX_CODE_INPUT
export const PASSWORD_MIN = 8; // PortalAuthService.password
export const PASSWORD_MAX = 64; // PortalAuthService.password
export const EMAIL_MAX = 254; // PortalAuthService.emailLc
export const NAME_MAX = 64; // PortalAuthService.name（码点）
export const SUPPORT_EMAIL = 'support@example.invalid'; // 占位：客服邮箱等 Amos 定（待统一修复）

// ---- 认证页（第 2 批 F2）：上传上限、慢网时长，limits.test.ts 读后端源码和 web/nginx.conf 核对
export const KYC_FILE_MAX_MB = 10; // KycService.MAX_BYTES
export const KYC_TOTAL_MAX_MB = 45; // web/nginx.conf 证件上传 location 的 client_max_body_size
export const KYC_UPLOAD_MAX_SECONDS = 120; // application.yml crm.kyc.upload.max-seconds（SlowUploadValve，超了 408）
export const KYC_LOCK_AFTER = 3; // KycService.LOCK_AFTER
export const KYC_NAME_MAX = 100; // KycService.NAME_MAX（码点）
export const KYC_ADDRESS_MAX = 255; // KycService.ADDRESS_MAX（码点）
export const KYC_PHONE_MAX = 32; // KycService.PHONE_MAX
export const KYC_DOC_NO_MAX = 32; // KycService.DOC_NO_MAX
export const KYC_MIN_AGE = 18; // KycService.checkAdult
