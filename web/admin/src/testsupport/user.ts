import userEvent, { PointerEventsCheckLevel } from '@testing-library/user-event';

/**
 * 页面测试用的 user-event（PR #13 测试审查 🔴1）。
 * jsdom 的 getComputedStyle 要过 antd 插入的 30 多个 <style>，很慢；user-event 默认每次点击都检查一遍祖先的 pointer-events，
 * 一次点击约 0.5 秒，CPU 紧张时整条用例超时。这里关掉这项检查：disabled 的按钮照样不派发点击（user-event 另外判 disabled），
 * 我们的页面也没有靠 pointer-events: none 挡点击的地方。
 * 同样的原因，热路径上的 *ByRole 查询用 within(弹窗 / 表格) 缩小范围，可见性不是验证点的加 { hidden: true }。
 */
export const setupUser = () => userEvent.setup({ pointerEventsCheck: PointerEventsCheckLevel.Never });

/** 异步查询的等待交给用例的总超时（20 秒），不让内层等待在 CPU 紧张时先失败 */
export const LONG = { timeout: 19_000 } as const;
