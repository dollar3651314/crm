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
