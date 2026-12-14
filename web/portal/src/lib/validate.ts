import { PASSWORD_MAX, PASSWORD_MIN } from '../config/limits';

/** 邮箱格式：和后端 PortalAuthService.emailLc 同一条规则 */
export const EMAIL_RE = /^[^@\s]+@[^@\s]+\.[^@\s]+$/;
/** 至少 PASSWORD_MIN 位（UTF-16 单元，和后端 String.length() 一样）、最多 PASSWORD_MAX、同时有字母和数字（R-01-07） */
export const passwordOk = (p: string) => p.length >= PASSWORD_MIN && p.length <= PASSWORD_MAX && /[A-Za-z]/.test(p) && /\d/.test(p);
