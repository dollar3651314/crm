import { waitMinutes } from './api';

// #263 审查遗留（Amos 12-30 定）：发码冷却 120 秒以内按秒倒计时，超过显示"约 N 分钟"，向上取整
test('waitMinutes：120 秒及以内按秒（返回 0），超过按分钟向上取整', () => {
  expect(waitMinutes(1)).toBe(0);
  expect(waitMinutes(120)).toBe(0);
  expect(waitMinutes(121)).toBe(3);
  expect(waitMinutes(180)).toBe(3);
  expect(waitMinutes(181)).toBe(4);
  expect(waitMinutes(600)).toBe(10);
  expect(waitMinutes(1740)).toBe(29);
});
