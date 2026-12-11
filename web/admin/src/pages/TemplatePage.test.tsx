import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';

vi.setConfig({ testTimeout: 20_000 });

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

/** 超管：有 XT-06（通知模板）、XT-08（审计日志） */
const SA6 = { ...ME, name: '超管S', superAdmin: true, perms: ['XT-01', 'XT-06', 'XT-08'] };
const LIST = '/api/admin/mail-templates';
const DETAIL = '/api/admin/mail-templates/STAFF_CODE';
const PREVIEW = '/api/admin/mail-templates/STAFF_CODE/preview';

const rows = [
  { key: 'STAFF_INVITE', nameZh: '邀请新员工', nameEn: 'Staff invitation', audience: 'STAFF', version: 1, changed: false, zhSubject: '邀请你加入 crm 内部后台', enSubject: 'Invitation to the crm admin console' },
  { key: 'STAFF_CODE', nameZh: '重新绑定 2FA 的邮箱验证码', nameEn: '2FA re-bind verification code', audience: 'STAFF', version: 3, changed: true, zhSubject: '验证\u202E码', enSubject: 'Verification code' },
  { key: 'E49_ALERT', nameZh: '安全提醒：员工 2FA 被重置', nameEn: 'Security alert: staff 2FA reset', audience: 'SECURITY', version: 1, changed: false, zhSubject: '【安全提醒】员工 2FA 被重置', enSubject: 'Staff 2FA reset' },
];
const detail = (over: object = {}) => ({
  ...rows[1],
  zhSubject: undefined,
  version: 3,
  updatedAt: '2026-12-10T09:30:00',
  updatedBy: '超管S',
  zh: { subject: 'crm 内部后台：验证码', body: '验证码：{code}（5 分钟内有效）。' },
  en: { subject: 'Verification code', body: 'Verification code: {code}.' },
  required: ['code'],
  optional: [],
  samples: { code: ['123456', '123456'] },
  subjectMax: 200,
  bodyMax: 4000,
  ...over,
});
const preview = { subject: 'crm 内部后台：验证码 / Verification code', body: '验证码：123456（5 分钟内有效）。\n\nVerification code: 123456.' };

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});

test('TZ-3 入口：有 XT-06 的人点"设置"进通知模板列表（10 个里的几个、版本、"改过"、发给谁）；主题里的方向控制符显示成 \\u202E 并带"含隐藏字符"', async () => {
  loggedIn({ [LIST]: () => json({ items: rows }) }, SA6);
  renderAt('/settings');
  const table = await screen.findByRole('table', {}, LONG);
  expect(within(table).getByText('邀请新员工')).toBeTruthy();
  expect(within(table).getByText('安全提醒邮箱')).toBeTruthy();
  expect(screen.getByTestId('ver-STAFF_CODE').textContent).toBe('第 3 版改过');
  expect(within(table).getByText('验证\\u202E码')).toBeTruthy();
  expect(within(table).getAllByTestId('hidden-chars')).toHaveLength(1);
  // 设置页的两个标签：通知模板、审计日志（跳到审计日志页）
  const tabs = screen.getByRole('tablist');
  expect(within(tabs).getByRole('tab', { name: '通知模板' }).getAttribute('aria-selected')).toBe('true');
  expect(within(tabs).getByRole('tab', { name: '审计日志' }).getAttribute('href')).toBe('/audit');
  expect(screen.getByTestId('edit-STAFF_CODE').getAttribute('href')).toBe('/settings/templates/STAFF_CODE');
});

test('没有 XT-06：直接输网址进模板列表、编辑页都是"没有权限"，不调模板接口；只有别的设置权限点的人点"设置"看到占位页', async () => {
  const f = loggedIn({}, { ...ME, perms: ['XT-08'] });
  const { unmount } = renderAt('/settings/templates');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeTruthy();
  unmount();
  renderAt('/settings/templates/STAFF_CODE');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeTruthy();
  expect(f.mock.calls.some(([u]) => String(u).startsWith(LIST))).toBe(false);
});

test('窄屏（390）每个模板一张卡片：名字、编辑、发给谁 · 版本、中英主题；主题里的方向控制符照样显示成 \\u202E 并带"含隐藏字符"', async () => {
  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: q.includes('860px'), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  try {
    loggedIn({ [LIST]: () => json({ items: rows }) }, SA6);
    renderAt('/settings/templates');
    const card = await screen.findByTestId('card-STAFF_CODE', {}, LONG);
    expect(screen.queryByRole('table')).toBeNull();
    expect(within(card).getByText('验证\\u202E码')).toBeTruthy();
    expect(within(card).getAllByTestId('hidden-chars')).toHaveLength(1);
    expect(within(card).getByTestId('ver-STAFF_CODE').textContent).toBe('第 3 版改过');
    expect(within(card).getByTestId('edit-STAFF_CODE').getAttribute('href')).toBe('/settings/templates/STAFF_CODE');
  } finally {
    window.matchMedia = orig;
  }
});

test('预览：先发的请求后回来，不覆盖后发的结果（只认最后一次）', async () => {
  let n = 0;
  let releaseFirst: () => void = () => {};
  const first = new Promise<void>((r) => (releaseFirst = r));
  loggedIn(
    {
      [DETAIL]: () => json(detail()),
      [PREVIEW]: async () => {
        n += 1;
        if (n === 1) {
          await first;
          return json({ ...preview, subject: '旧的预览' });
        }
        return json({ ...preview, subject: `新的预览 ${n}` });
      },
    },
    SA6,
  );
  renderAt('/settings/templates/STAFF_CODE');
  const body = (await screen.findByLabelText('正文', {}, LONG)) as HTMLTextAreaElement;
  await waitFor(() => expect(n).toBe(1), LONG);
  await setupUser().type(body, '！');
  await waitFor(() => expect(screen.getByTestId('preview-subject').textContent).toMatch(/^新的预览 \d$/), LONG);
  releaseFirst();
  await new Promise((r) => setTimeout(r, 50));
  expect(screen.getByTestId('preview-subject').textContent).toMatch(/^新的预览 \d$/);
});

test('列表取不到：说出来并给"重试"，重试成功后显示列表', async () => {
  let n = 0;
  loggedIn({ [LIST]: () => (n++ === 0 ? apiError(500, 'INTERNAL') : json({ items: rows })) }, SA6);
  renderAt('/settings/templates');
  const alert = await screen.findByRole('alert', {}, LONG);
  expect(alert.textContent).toContain('服务暂时不可用');
  await setupUser().click(within(alert).getByRole('button', { name: /重\s*试/ }));
  expect(await screen.findByRole('table', {}, LONG)).toBeTruthy();
});

test('编辑：载入中英两份，改正文后停手就调预览接口，预览显示整封信（中文在前、英文在后）', async () => {
  const f = loggedIn({ [DETAIL]: () => json(detail()), [PREVIEW]: () => json(preview) }, SA6);
  renderAt('/settings/templates/STAFF_CODE');
  const body = (await screen.findByLabelText('正文', {}, LONG)) as HTMLTextAreaElement;
  expect(body.value).toBe('验证码：{code}（5 分钟内有效）。');
  expect(await screen.findByTestId('preview-subject', {}, LONG)).toHaveTextContent('crm 内部后台：验证码 / Verification code');
  expect(screen.getByTestId('preview-body').textContent).toBe(preview.body);
  const user = setupUser();
  await user.type(body, '！');
  await waitFor(() => expect(bodyOf(f, PREVIEW).slice(-1)[0]).toEqual({ zh: { subject: 'crm 内部后台：验证码', body: '验证码：{code}（5 分钟内有效）。！' }, en: detail().en }), LONG);
  // 切到 English 标签页：显示英文
  await user.click(screen.getByTestId('tab-en'));
  expect((screen.getByLabelText('正文') as HTMLTextAreaElement).value).toBe('Verification code: {code}.');
});

test('变量块：点一下把 {code} 插到光标处；必填的变量标"必填"', async () => {
  loggedIn({ [DETAIL]: () => json(detail({ zh: { subject: 'S', body: 'AB' } })), [PREVIEW]: () => json(preview) }, SA6);
  renderAt('/settings/templates/STAFF_CODE');
  const body = (await screen.findByLabelText('正文', {}, LONG)) as HTMLTextAreaElement;
  expect(screen.getByTestId('var-code').textContent).toBe('{code}必填');
  body.focus();
  body.setSelectionRange(1, 1);
  body.dispatchEvent(new Event('select', { bubbles: true }));
  await setupUser().click(screen.getByTestId('var-code'));
  expect(body.value).toBe('A{code}B');
});

test('AC-32-05 删掉必填变量：预览接口 400 TEMPLATE_INVALID，字段下面就近显示"必填的变量 code 不能删"，英文标签页标红点，预览换成提示', async () => {
  loggedIn(
    {
      [DETAIL]: () => json(detail()),
      [PREVIEW]: () =>
        apiError(400, 'TEMPLATE_INVALID', '', { fields: { 'zh.body': { code: 'MISSING_VAR', detail: 'code' }, 'en.subject': { code: 'BAD_CHAR', detail: 'U+202E' } } }),
    },
    SA6,
  );
  renderAt('/settings/templates/STAFF_CODE');
  expect((await screen.findByTestId('err-zh.body', {}, LONG)).textContent).toBe('必填的变量 code 不能删');
  expect(screen.getByTestId('preview-blocked')).toBeTruthy();
  expect(screen.queryByTestId('preview-body')).toBeNull();
  expect(within(screen.getByTestId('tab-en')).getByLabelText('这个标签页里有问题')).toBeTruthy();
  await setupUser().click(screen.getByTestId('tab-en'));
  expect(screen.getByTestId('err-en.subject').textContent).toContain('发现 U+202E');
});

test('保存：先查原因、二次确认、有没有改动；发出的请求带中英草稿、基于的版本、原因；成功回到列表并提示"已保存为第 4 版"', async () => {
  const f = loggedIn({ [DETAIL]: () => json(detail()), [PREVIEW]: () => json(preview), [LIST]: () => json({ items: rows }) }, SA6);
  f.mockImplementation((url: string, init?: RequestInit) => {
    if (url === DETAIL && init?.body) return Promise.resolve(json({ version: 4 }));
    const routes: Record<string, () => Response> = {
      '/api/admin/me': () => json(SA6),
      '/api/ping': () => json({ status: 'ok', serverOffsetHours: 2 }),
      [DETAIL]: () => json(detail()),
      [PREVIEW]: () => json(preview),
      [LIST]: () => json({ items: rows }),
    };
    const h = routes[url];
    return h ? Promise.resolve(h()) : Promise.reject(new TypeError(`no route ${url}`));
  });
  renderAt('/settings/templates/STAFF_CODE');
  const user = setupUser();
  const body = await screen.findByLabelText('正文', {}, LONG);
  await user.click(screen.getByTestId('save'));
  expect(screen.getByTestId('form-error').textContent).toBe('没有改动，不用保存');
  await user.type(body, '！');
  await user.click(screen.getByTestId('save'));
  expect(screen.getByTestId('form-error').textContent).toBe('原因必填');
  await user.type(screen.getByLabelText('原因（必填，写进审计）'), '统一标点');
  await user.click(screen.getByTestId('save'));
  expect(screen.getByTestId('form-error').textContent).toBe('请先勾选二次确认');
  expect(bodyOf(f, DETAIL)).toHaveLength(0);
  await user.click(screen.getByRole('checkbox'));
  await user.click(screen.getByTestId('save'));
  expect((await screen.findByTestId('done', {}, LONG)).textContent).toContain('「重新绑定 2FA 的邮箱验证码」已保存为第 4 版');
  expect(bodyOf(f, DETAIL)).toEqual([
    { zh: { subject: 'crm 内部后台：验证码', body: '验证码：{code}（5 分钟内有效）。！' }, en: detail().en, baseVersion: 3, reason: '统一标点', confirm: true },
  ]);
});

test('409 别人刚改过：提示现在是第几版、改动会丢，点"刷新"重新载入最新的文字', async () => {
  let v = 3;
  const f = loggedIn({}, SA6);
  f.mockImplementation((url: string, init?: RequestInit) => {
    if (url === DETAIL && init?.body) return Promise.resolve(apiError(409, 'TEMPLATE_CHANGED', '', { version: 5 }));
    if (url === DETAIL) return Promise.resolve(json(detail(v === 3 ? {} : { version: 5, zh: { subject: 'crm 内部后台：验证码', body: '新：{code}' } })));
    if (url === PREVIEW) return Promise.resolve(json(preview));
    if (url === '/api/admin/me') return Promise.resolve(json(SA6));
    return Promise.resolve(json({ status: 'ok', serverOffsetHours: 2 }));
  });
  renderAt('/settings/templates/STAFF_CODE');
  const user = setupUser();
  await user.type(await screen.findByLabelText('正文', {}, LONG), '！');
  await user.type(screen.getByLabelText('原因（必填，写进审计）'), '改');
  await user.click(screen.getByRole('checkbox'));
  await user.click(screen.getByTestId('save'));
  const err = await screen.findByTestId('form-error', {}, LONG);
  expect(err.textContent).toContain('现在是第 5 版');
  v = 5;
  await user.click(within(err).getByTestId('reload'));
  await waitFor(() => expect((screen.getByLabelText('正文') as HTMLTextAreaElement).value).toBe('新：{code}'), LONG);
  expect(screen.queryByTestId('form-error')).toBeNull();
});

test('英文界面：列表、编辑页、字段错误、409 都是英文', async () => {
  await i18n.changeLanguage('en');
  loggedIn(
    {
      [LIST]: () => json({ items: rows }),
      [DETAIL]: () => json(detail()),
      [PREVIEW]: () => apiError(400, 'TEMPLATE_INVALID', '', { fields: { 'zh.body': { code: 'LINK', detail: 'x.com' } } }),
    },
    SA6,
  );
  const { unmount } = renderAt('/settings/templates');
  const table = await screen.findByRole('table', {}, LONG);
  expect(within(table).getByText('Staff invitation')).toBeTruthy();
  expect(within(table).getByText('Security alert addresses')).toBeTruthy();
  expect(screen.getByTestId('ver-STAFF_CODE').textContent).toBe('Version 3Edited');
  unmount();
  renderAt('/settings/templates/STAFF_CODE');
  expect((await screen.findByTestId('err-zh.body', {}, LONG)).textContent).toBe('Web addresses are not allowed (x.com). Links can only come from the {link} variable.');
  expect(screen.getByText('Preview (whole email)')).toBeTruthy();
  expect(screen.getByTestId('var-code').textContent).toBe('{code}Required');
});
