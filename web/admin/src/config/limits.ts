/**
 * 输入长度上限，前后端同一个数（C108）。
 * REASON_MAX：高危操作的"原因"（写进审计 audit_log.reason VARCHAR(500)）；后端是 crm-app 的 Reasons.MAX，
 * 超了回 400 REASON_TOO_LONG（PR #12 运维安全审查 🟢4）。limits.test.tsx 读后端源码核对两边一致。
 */
export const REASON_MAX = 500;

/** 按"字"数（Unicode 码点）：和后端 Reasons 的 codePointCount 一样，😀 这种两个 UTF-16 单元的字算 1 个（PR #13 测试审查 🟢1） */
export const codePoints = (s: string) => [...s].length;

/**
 * 原因输入框的计数：显示"123 / 500"（Amos 12-10 同意显示字数），按码点数；超了截到 500 个字。
 * 不用 maxLength：浏览器的 maxlength 按 UTF-16 单元算，粘 600 个 😀 只留 250 个，和后端允许的 500 个对不上。
 */
export const REASON_COUNT = {
  show: true,
  max: REASON_MAX,
  strategy: codePoints,
  exceedFormatter: (s: string, { max }: { max: number }) => [...s].slice(0, max).join(''),
};
