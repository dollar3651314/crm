/**
 * 输入长度上限，前后端同一个数（C108）。
 * REASON_MAX：高危操作的"原因"（写进审计 audit_log.reason VARCHAR(500)）；后端是 crm-app 的 Reasons.MAX，
 * 超了回 400 REASON_TOO_LONG（PR #12 运维安全审查 🟢4）。limits.test.ts 读后端源码核对两边一致。
 */
export const REASON_MAX = 500;
