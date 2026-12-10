import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { Providers } from '../Providers';
import { ApiError, errorText } from '../api';
import i18n from '../i18n';
import { ReasonModal } from '../pages/StaffPage';
import { REASON_MAX, codePoints } from './limits';

// C108：原因的长度上限前后端同一个数（PR #12 运维安全审查 🟢4）
test('前端 REASON_MAX 和后端 Reasons.MAX 一样，都是 500（审计表 reason 列 VARCHAR(500)）', () => {
  const java = readFileSync(resolve(process.cwd(), '../../crm-app/src/main/java/app/crm/admin/auth/Reasons.java'), 'utf8');
  expect(java.match(/static final int MAX = (\d+);/)?.[1]).toBe(String(REASON_MAX));
  expect(REASON_MAX).toBe(500);
});

test('原因输入框最多 REASON_MAX 个字：粘贴 600 个字只留 500 个，发给接口的也是 500 个', async () => {
  await i18n.changeLanguage('zh-CN');
  const sent: string[] = [];
  render(
    <Providers>
      <ReasonModal open title="禁用" warn="" okText="禁用" onCancel={() => {}} onOk={async (r) => void sent.push(r)} />
    </Providers>,
  );
  const box = screen.getByLabelText('原因（必填，写进审计）');
  await userEvent.click(box);
  await userEvent.paste('长'.repeat(600));
  expect((box as HTMLTextAreaElement).value).toHaveLength(REASON_MAX);
  await userEvent.click(screen.getByRole('checkbox'));
  await userEvent.click(screen.getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '禁用')!);
  expect(sent).toEqual(['长'.repeat(REASON_MAX)]);
});

test('PR #13 测试审查 🟢1：按字（码点）数，和后端一样——粘 600 个 😀 留 500 个（不是浏览器 maxlength 的 250 个），发出去 500 个；框下面显示"500 / 500"', async () => {
  await i18n.changeLanguage('zh-CN');
  const sent: string[] = [];
  const { container } = render(
    <Providers>
      <ReasonModal open title="禁用" warn="" okText="禁用" onCancel={() => {}} onOk={async (r) => void sent.push(r)} />
    </Providers>,
  );
  const box = screen.getByLabelText('原因（必填，写进审计）') as HTMLTextAreaElement;
  const count = () => document.body.querySelector('.ant-input-data-count')?.textContent;
  expect(count()).toBe('0 / 500');
  await userEvent.click(box);
  await userEvent.paste('a😀字');
  expect(count()).toBe('3 / 500');
  await userEvent.clear(box);
  await userEvent.paste('😀'.repeat(600));
  expect(codePoints(box.value)).toBe(REASON_MAX);
  expect(box.value).toBe('😀'.repeat(REASON_MAX));
  expect(box.value.length).toBe(REASON_MAX * 2);
  expect(count()).toBe('500 / 500');
  expect(box).not.toHaveAttribute('maxlength');
  await userEvent.click(screen.getByRole('checkbox'));
  await userEvent.click(screen.getAllByRole('button').find((b) => b.textContent?.replace(/\s/g, '') === '禁用')!);
  expect(sent).toEqual(['😀'.repeat(REASON_MAX)]);
  expect(container).toBeTruthy();
});

test('后端回 REASON_TOO_LONG：中英文提示写明上限', async () => {
  const e = new ApiError(400, 'REASON_TOO_LONG', '原因最多 500 个字', { max: 500 });
  await i18n.changeLanguage('zh-CN');
  expect(errorText(i18n.t.bind(i18n), e)).toBe('原因最多 500 个字');
  await i18n.changeLanguage('en');
  expect(errorText(i18n.t.bind(i18n), e)).toBe('The reason can be at most 500 characters');
  await i18n.changeLanguage('zh-CN');
});
