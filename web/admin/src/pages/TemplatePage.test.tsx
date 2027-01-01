import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { audienceText, recipientsOf } from './TemplatePage';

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

test('客户模板（第 2 批 PR-③ 起）：列表和编辑页的"发给谁"显示"客户本人"，不冒充"安全提醒邮箱"（第 2 轮 🟡6）', async () => {
  const cust = { key: 'CUST_CODE', nameZh: '客户注册验证码', nameEn: 'Customer sign-up code', audience: 'CUSTOMER', version: 1, changed: false, zhSubject: '验证码', enSubject: 'Verification code' };
  loggedIn({ [LIST]: () => json({ items: [...rows, cust] }) }, SA6);
  const { unmount } = renderAt('/settings');
  const table = await screen.findByRole('table', {}, LONG);
  const tr = within(table).getByText('客户注册验证码').closest('tr') as HTMLElement;
  expect(within(tr).getByText('客户本人')).toBeTruthy();
  expect(within(table).getAllByText('安全提醒邮箱')).toHaveLength(1);
  unmount();
  await i18n.changeLanguage('en');
  renderAt('/settings');
  const t2 = await screen.findByRole('table', {}, LONG);
  const tr2 = within(t2).getByText('Customer sign-up code').closest('tr') as HTMLElement;
  expect(within(tr2).getByText('The customer')).toBeTruthy();
});

test('audienceText：三种都有中英文，认不得的原样显示', async () => {
  const t = i18n.getFixedT('zh-CN');
  expect(audienceText(t, 'STAFF')).toBe('员工本人');
  expect(audienceText(t, 'CUSTOMER')).toBe('客户本人');
  expect(audienceText(t, 'SECURITY')).toBe('安全提醒邮箱');
  expect(audienceText(t, 'OTHER')).toBe('OTHER');
  const e = i18n.getFixedT('en');
  expect(audienceText(e, 'CUSTOMER')).toBe('The customer');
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

test('变量块：块里写短名（{code} 验证码）、必填的标"必填"、样例值直接写在块下面（不靠悬停，跟着标签页换语言）；点一下把 {code} 插到光标处', async () => {
  loggedIn(
    { [DETAIL]: () => json(detail({ zh: { subject: 'S', body: 'AB' }, optional: ['email'], samples: { code: ['123456', '123456'], email: ['张***@example.test', 'z***@example.test'] } })), [PREVIEW]: () => json(preview) },
    SA6,
  );
  renderAt('/settings/templates/STAFF_CODE');
  const body = (await screen.findByLabelText('正文', {}, LONG)) as HTMLTextAreaElement;
  expect(screen.getByTestId('var-code').textContent).toBe('{code}验证码必填');
  expect(screen.getByTestId('var-email').textContent).toBe('{email}邮箱');
  expect(screen.getByTestId('sample-code').textContent).toBe('样例：123456');
  expect(screen.getByTestId('sample-email').textContent).toBe('样例：张***@example.test');
  expect(document.querySelector('.ant-tooltip')).toBeNull();
  await setupUser().click(screen.getByTestId('tab-en'));
  expect(screen.getByTestId('sample-email').textContent).toBe('样例：z***@example.test');
  await setupUser().click(screen.getByTestId('tab-zh'));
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

test('PR #29 第 3 轮 🟢5、第 5 轮 🟡1：预览、保存被 Web 的 Nginx 挡下（413 REQUEST_TOO_LARGE）时显示模板页专用提示，字数上限和计数器是同一个 bodyMax（插值，不写死）；全局文案不提通知模板', async () => {
  const MAX = 3210; // 故意不用 4000：文案写死成 4000 时这里就对不上
  const TOO_LARGE = () => apiError(413, 'REQUEST_TOO_LARGE', '提交的内容太大');
  const f = loggedIn({ [DETAIL]: () => json(detail({ bodyMax: MAX })), [PREVIEW]: TOO_LARGE }, SA6);
  f.mockImplementation((url: string, init?: RequestInit) => {
    if (url === DETAIL && init?.body) return Promise.resolve(TOO_LARGE());
    const routes: Record<string, () => Response> = {
      '/api/admin/me': () => json(SA6),
      '/api/ping': () => json({ status: 'ok', serverOffsetHours: 2 }),
      [DETAIL]: () => json(detail({ bodyMax: MAX })),
      [PREVIEW]: TOO_LARGE,
    };
    const h = routes[url];
    return h ? Promise.resolve(h()) : Promise.reject(new TypeError(`no route ${url}`));
  });
  renderAt('/settings/templates/STAFF_CODE');
  const user = setupUser();
  const want = `正文太长：每种语言最多 ${MAX} 字（看输入框右下角的字数），请删减后再试`;
  expect(await screen.findByText(want, { exact: false }, LONG)).toBeTruthy();
  // 提示里的数字 = 正文输入框计数器的上限
  const body = await screen.findByLabelText('正文', {}, LONG);
  const counter = body.closest('.ant-input-textarea-show-count, .ant-input-affix-wrapper, .ant-input-textarea')?.querySelector('.ant-input-data-count');
  expect(counter?.textContent).toMatch(new RegExp(`/ ${MAX}$`));
  await user.type(body, '！');
  await user.type(screen.getByLabelText('原因（必填，写进审计）'), '加长');
  await user.click(screen.getByRole('checkbox'));
  await user.click(screen.getByTestId('save'));
  await waitFor(() => expect(screen.getByTestId('form-error').textContent).toContain(want));
  // 全局文案：任何接口回 413 都会用，不提通知模板、不写具体上限
  expect(i18n.t('err.REQUEST_TOO_LARGE')).toBe('提交的内容太长，超过了系统上限，请删减后再试');
  await i18n.changeLanguage('en');
  expect(i18n.t('err.REQUEST_TOO_LARGE')).toBe('The content is too long and exceeds the system limit. Please shorten it and try again.');
  expect(i18n.t('tpl.tooLarge', { max: MAX })).toContain(`at most ${MAX} characters per language`);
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

test('409 别人刚改过：草稿留着、基础版本换成最新的、右边并排显示对方的版本；再保存带新的版本号；点"放弃我的修改"才载入最新的文字', async () => {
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
  v = 5; // 别人在你编辑时存成了第 5 版
  await user.click(screen.getByTestId('save'));
  const err = await screen.findByTestId('form-error', {}, LONG);
  expect(err.textContent).toContain('现在是第 5 版');
  expect(err.textContent).toContain('你的修改还在');
  const theirs = await screen.findByTestId('theirs', {}, LONG);
  expect(theirs.textContent).toContain('对方的版本（第 5 版 · 中文）');
  expect(theirs.textContent).toContain('新：{code}');
  // 草稿没被覆盖；页头换成第 5 版
  expect((screen.getByLabelText('正文') as HTMLTextAreaElement).value).toBe('验证码：{code}（5 分钟内有效）。！');
  expect(screen.getByText(/第 5 版/, { selector: 'p.hint' })).toBeTruthy();
  // 再保存：基础版本是 5
  await user.click(screen.getByTestId('save'));
  await waitFor(() => expect(bodyOf(f, DETAIL).slice(-1)[0]).toMatchObject({ baseVersion: 5, zh: { body: '验证码：{code}（5 分钟内有效）。！' } }), LONG);
  // 放弃我的修改：载入最新的
  await user.click(within(await screen.findByTestId('form-error', {}, LONG)).getByTestId('reload'));
  await waitFor(() => expect((screen.getByLabelText('正文') as HTMLTextAreaElement).value).toBe('新：{code}'), LONG);
  expect(screen.queryByTestId('form-error')).toBeNull();
  expect(screen.queryByTestId('theirs')).toBeNull();
});

test('409 后最新的取不到：草稿照样留着，提示先复制、再"放弃我的修改"', async () => {
  let n = 0;
  const f = loggedIn({}, SA6);
  f.mockImplementation((url: string, init?: RequestInit) => {
    if (url === DETAIL && init?.body) return Promise.resolve(apiError(409, 'TEMPLATE_CHANGED', '', { version: 6 }));
    if (url === DETAIL) return Promise.resolve(n++ === 0 ? json(detail()) : apiError(500, 'INTERNAL'));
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
  await waitFor(() => expect(err.textContent).toContain('最新的文字没取到'), LONG);
  expect(err.textContent).toContain('第 6 版');
  expect(screen.queryByTestId('theirs')).toBeNull();
  expect((screen.getByLabelText('正文') as HTMLTextAreaElement).value).toBe('验证码：{code}（5 分钟内有效）。！');
});

test('409 手机宽（≤ 860）："放弃我的修改"放在文字下面，宽屏放右边（放右边会把文字挤成一个字一行）', async () => {
  const orig = window.matchMedia;
  window.matchMedia = ((q: string) => ({
    matches: q.includes('860px'), media: q, onchange: null, addListener: () => {}, removeListener: () => {},
    addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => false,
  })) as typeof window.matchMedia;
  try {
    const f = loggedIn({}, SA6);
    f.mockImplementation((url: string, init?: RequestInit) => {
      if (url === DETAIL && init?.body) return Promise.resolve(apiError(409, 'TEMPLATE_CHANGED', '', { version: 4 }));
      if (url === DETAIL) return Promise.resolve(json(detail()));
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
    const btn = await screen.findByTestId('reload', {}, LONG);
    expect(btn.closest('.ant-alert-description')).not.toBeNull();
    expect(btn.closest('.ant-alert-action')).toBeNull();
  } finally {
    window.matchMedia = orig;
  }
});

test('有没保存的修改：点"取消"、菜单先问一句；"留下继续改"不走，"离开，不保存"才走；没改动直接走；关标签页由浏览器问', async () => {
  loggedIn({ [DETAIL]: () => json(detail()), [PREVIEW]: () => json(preview), [LIST]: () => json({ items: rows }) }, SA6);
  renderAt('/settings/templates/STAFF_CODE');
  const user = setupUser();
  const body = await screen.findByLabelText('正文', {}, LONG);
  // 没改动：beforeunload 不拦
  const clean = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(clean);
  expect(clean.defaultPrevented).toBe(false);
  await user.type(body, '！');
  const dirty = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(dirty);
  expect(dirty.defaultPrevented).toBe(true);
  // 取消 → 问；留下
  await user.click(screen.getByRole('link', { name: '取消' }));
  const dlg = await screen.findByRole('dialog', {}, LONG);
  expect(dlg.textContent).toContain('有没保存的修改');
  await user.click(within(dlg).getByRole('button', { name: '留下继续改' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull(), LONG);
  expect((screen.getByLabelText('正文') as HTMLTextAreaElement).value).toContain('！');
  // 菜单里的链接也问；离开
  await user.click(screen.getAllByRole('link', { name: '审计日志' })[0]);
  const dlg2 = await screen.findByRole('dialog', {}, LONG);
  await user.click(within(dlg2).getByRole('button', { name: '离开，不保存' }));
  await waitFor(() => expect(screen.queryByLabelText('正文')).toBeNull(), LONG);
});

test('没改动时点"取消"不问，直接回到列表', async () => {
  loggedIn({ [DETAIL]: () => json(detail()), [PREVIEW]: () => json(preview), [LIST]: () => json({ items: rows }) }, SA6);
  renderAt('/settings/templates/STAFF_CODE');
  await screen.findByLabelText('正文', {}, LONG);
  await setupUser().click(screen.getByRole('link', { name: '取消' }));
  expect(await screen.findByRole('table', {}, LONG)).toBeTruthy();
  expect(screen.queryByRole('dialog')).toBeNull();
});

test('"查看修改记录"：跳到审计日志，只看这个模板（对象 = 通知模板 + STAFF_CODE，时间 = 全部）；模板名按界面语言只显示一半', async () => {
  const AUDIT = '/api/admin/audit?size=10&sort=desc&objectType=template&objectId=STAFF_CODE&span=all';
  const arow = {
    id: 9, at: '2026-12-10 09:00:00', actorType: 'STAFF', actorId: 7, actorName: '超管S', category: '系统设置', objectType: 'template', objectId: 'STAFF_CODE',
    objectName: '重新绑定 2FA 的邮箱验证码 / 2FA re-bind verification code', action: '改通知模板', before: null, after: null, extra: null, ip: null, reason: '统一标点', highRisk: false,
  };
  const f = loggedIn(
    {
      [DETAIL]: () => json(detail()),
      [PREVIEW]: () => json(preview),
      [AUDIT]: () => json({ items: [arow], total: 1, size: 10, next: null, stats: { records: 1, today: 0, highRisk: 0, idViews: 0, from: null, to: null } }),
      '/api/admin/audit/options?span=all': () => json({ actions: [], actors: [] }),
    },
    SA6,
  );
  renderAt('/settings/templates/STAFF_CODE');
  const link = await screen.findByTestId('history', {}, LONG);
  // 审计日志页记住的旧筛选（搜索词、类别）：带着筛选跳过来时要清掉，不然请求里多了 q、category 就查不到这个模板
  sessionStorage.setItem('crm.list.audit', JSON.stringify({ q: '旧的搜索', sort: 'desc', size: 10, category: '资金' }));
  expect(link.textContent).toBe('查看修改记录');
  await setupUser().click(link);
  await waitFor(() => expect(f.mock.calls.some(([u]) => u === AUDIT)).toBe(true), LONG);
  expect(await screen.findByText('重新绑定 2FA 的邮箱验证码', {}, LONG)).toBeTruthy();
  expect(screen.queryByText(/2FA re-bind verification code/)).toBeNull();
  expect((screen.getByRole('searchbox', { name: '对象编号' }) as HTMLInputElement).value).toBe('STAFF_CODE');
  sessionStorage.clear();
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
  expect(screen.getByTestId('var-code').textContent).toBe('{code}CodeRequired');
  expect(screen.getByTestId('sample-code').textContent).toBe('Example: 123456');
  expect(screen.getByTestId('history').textContent).toBe('View change history');
});

const LOCKED = '/api/admin/mail-templates/E49_ALERT';
const lockedRows = rows.map((r) => ({ ...r, editable: r.audience === 'STAFF' }));

test('运维安全审查 🟡2：发给安全提醒邮箱的模板在列表里标"只读"并写理由，链接是"查看"；发给员工本人的照样"编辑"', async () => {
  loggedIn({ [LIST]: () => json({ items: lockedRows }) }, SA6);
  renderAt('/settings/templates');
  await screen.findByRole('table', {}, LONG);
  expect(screen.getByTestId('locked-E49_ALERT').textContent).toBe('只读安全提醒，文字固定');
  expect(screen.getByTestId('edit-E49_ALERT').textContent).toBe('查看');
  expect(screen.queryByTestId('locked-STAFF_CODE')).toBeNull();
  expect(screen.getByTestId('edit-STAFF_CODE').textContent).toBe('编辑');
});

test('运维安全审查 🟡2：只读模板的详情页能看、能预览，但字段只读、变量块点不了、没有原因 / 二次确认 / 保存，只有"返回列表"', async () => {
  let previews = 0;
  const d = {
    ...detail(),
    ...lockedRows[2],
    zhSubject: undefined,
    editable: false,
    fixedTail: { zh: null, en: null },
    zh: { subject: '【安全提醒】员工 2FA 被重置', body: '{operator} 重置了员工 #{staffId} 的 2FA，原因：{reason}' },
    required: ['operator', 'staffId', 'reason'],
    samples: { operator: ['李四', 'Li Si'], staffId: ['12', '12'], reason: ['新同事入职', 'New hire'] },
  };
  const f = loggedIn({ [LOCKED]: () => json(d), [`${LOCKED}/preview`]: () => (previews++, json(preview)) }, SA6);
  renderAt('/settings/templates/E49_ALERT');
  const body = (await screen.findByLabelText('正文', {}, LONG)) as HTMLTextAreaElement;
  expect(screen.getByTestId('locked-hint').textContent).toContain('不能改');
  expect(body.readOnly).toBe(true);
  expect(document.querySelector<HTMLInputElement>('input[aria-label="主题"]')?.readOnly).toBe(true);
  expect((screen.getByTestId('var-reason') as HTMLButtonElement).disabled).toBe(true);
  expect(screen.queryByTestId('save')).toBeNull();
  expect(screen.queryByLabelText('原因（必填，写进审计）')).toBeNull();
  expect(screen.queryByText('我确认要改这封邮件的文字（会记入审计并发安全提醒）')).toBeNull();
  expect(screen.getByTestId('back').textContent).toBe('返回列表');
  // 看起来也是只读（PR #19 第 3 轮复审 🟢6）：灰底、没有字数、标题不说"点一下插入"、变量块不像按钮
  expect(body.classList.contains('tpl-ro')).toBe(true);
  expect(document.querySelector('.ant-input-data-count')).toBeNull();
  expect(screen.getByText('变量', { selector: '.field-label' })).toBeTruthy();
  expect(screen.queryByText('变量（点一下插到光标处）')).toBeNull();
  expect(screen.getByTestId('var-reason').classList.contains('tpl-var-ro')).toBe(true);
  expect(screen.queryByTestId('tpl-tail')).toBeNull();
  await waitFor(() => expect(previews).toBe(1), LONG);
  await setupUser().type(body, '改');
  expect(body.value).toBe(d.zh.body);
  expect(bodyOf(f, LOCKED)).toEqual([]);
});

test('运维安全审查 🟡2：发给员工本人的模板，正文下面灰着显示固定结尾（改不了）；预览里中英两句结尾按位置灰着（自己写的同一句不灰）', async () => {
  const tail = { zh: '不是你本人操作请马上联系超管。', en: 'If this was not you, contact a super admin immediately.' };
  // 管理员自己在中文正文开头也写了这一句：只有后端 tailAt 指的两处灰显（PR #19 第 3 轮复审 🟢7）
  const zhSec = `${tail.zh}验证码：123456。\n\n${tail.zh}`;
  const body = `${zhSec}\n\nVerification code: 123456.\n\n${tail.en}`;
  loggedIn(
    {
      [DETAIL]: () => json(detail({ editable: true, fixedTail: tail })),
      [PREVIEW]: () =>
        json({
          subject: preview.subject,
          body,
          zh: { tail: tail.zh },
          en: { tail: tail.en },
          tailAt: [
            [zhSec.length - tail.zh.length, zhSec.length],
            [body.length - tail.en.length, body.length],
          ],
        }),
    },
    SA6,
  );
  renderAt('/settings/templates/STAFF_CODE');
  expect((await screen.findByTestId('tpl-tail', {}, LONG)).textContent).toBe('固定结尾（每封信都会加，改不了）' + tail.zh);
  const grey = await screen.findAllByTestId('preview-tail', {}, LONG);
  expect(grey.map((g) => g.textContent)).toEqual([tail.zh, tail.en]);
  expect(screen.getByTestId('preview-body').textContent).toBe(body);
  // 第一个灰块前面是自己写的那句 + 正文（没被灰掉）
  expect(grey[0].previousSibling?.textContent).toBe(`${tail.zh}验证码：123456。\n\n`);
  await setupUser().click(screen.getByTestId('tab-en'));
  expect(screen.getByTestId('tpl-tail').textContent).toContain(tail.en);
  expect(screen.getByTestId('save')).toBeTruthy();
});

test('渲染上限、组合表情的提示：TOO_LONG_RENDERED 说清是按变量最长的值算；BAD_CHAR 提到 U+200D 常见于组合表情', async () => {
  loggedIn(
    {
      [DETAIL]: () => json(detail()),
      [PREVIEW]: () =>
        apiError(400, 'TEMPLATE_INVALID', '', { fields: { 'zh.body': { code: 'TOO_LONG_RENDERED', detail: '20000' }, 'zh.subject': { code: 'BAD_CHAR', detail: 'U+200D' } } }),
    },
    SA6,
  );
  renderAt('/settings/templates/STAFF_CODE');
  expect((await screen.findByTestId('err-zh.body', {}, LONG)).textContent).toContain('变量都按最长的值算，发出去会超过 20000 个字');
  expect(screen.getByTestId('err-zh.subject').textContent).toContain('组合表情');
});

const ALERT_ROWS = [
  ...lockedRows,
  { key: 'ALERT_TEST', nameZh: '已加入 crm 提醒', nameEn: 'You are now on a crm alert list', audience: 'SECURITY', recipients: 'ALERT_NEW', editable: false, version: 1, changed: false, zhSubject: '已加入 crm 提醒', enSubject: 'Added to crm alerts' },
  { key: 'ALERT_CHANGED', nameZh: '安全提醒：提醒收件人被改', nameEn: 'Security alert: alert recipients changed', audience: 'SECURITY', recipients: 'SECURITY_AND_ALERT', editable: false, version: 1, changed: false, zhSubject: '安全提醒：提醒收件人被改', enSubject: 'Security alert: alert recipients changed' },
];

test('D4-3 ALERT_TEST 收件对象：列表"发给谁"按后端 recipients 显示——测试邮件发给"刚加的提醒邮箱"、改动提醒发给"安全提醒邮箱 + 这一类原来的收件人"，不再一律写"安全提醒邮箱"；只读理由也分开写', async () => {
  loggedIn({ [LIST]: () => json({ items: ALERT_ROWS }) }, SA6);
  renderAt('/settings/templates');
  const table = await screen.findByRole('table', {}, LONG);
  const rowOf = (key: string) => within(table).getByTestId(`edit-${key}`).closest('tr') as HTMLElement;
  expect(within(rowOf('ALERT_TEST')).getByText('刚加的提醒邮箱')).toBeTruthy();
  expect(within(rowOf('ALERT_TEST')).queryByText('安全提醒邮箱')).toBeNull();
  expect(within(rowOf('ALERT_CHANGED')).getByText('安全提醒邮箱 + 这一类原来的收件人')).toBeTruthy();
  expect(within(rowOf('E49_ALERT')).getByText('安全提醒邮箱')).toBeTruthy();
  expect(screen.getByTestId('locked-ALERT_TEST').textContent).toBe('只读提醒邮箱的测试邮件，文字固定');
  expect(screen.getByTestId('locked-ALERT_CHANGED').textContent).toBe('只读安全提醒，文字固定');
});

test('D4-3 ALERT_TEST 详情页：头部和只读提示都写"刚加的提醒邮箱"；英文界面同样', async () => {
  const URL_T = '/api/admin/mail-templates/ALERT_TEST';
  const d = {
    ...detail(),
    ...ALERT_ROWS[3],
    zhSubject: undefined,
    fixedTail: { zh: null, en: null },
    zh: { subject: '已加入 crm 提醒', body: '你的邮箱已加入 crm 的「{category}」提醒收件人。' },
    en: { subject: 'Added to crm alerts', body: 'Your address is now on the recipient list for crm alerts ({category}).' },
    required: ['category'],
    samples: { category: ['MT5 异常', 'MT5 alerts'] },
  };
  loggedIn({ [URL_T]: () => json(d), [`${URL_T}/preview`]: () => json(preview) }, SA6);
  const r = renderAt('/settings/templates/ALERT_TEST');
  expect((await screen.findByTestId('locked-hint', {}, LONG)).textContent).toBe('这个模板发给刚加的提醒邮箱，文字固定在代码里，不能改（只能查看和预览）。');
  expect(screen.getAllByText(/刚加的提醒邮箱 · 第 1 版/).length).toBeGreaterThan(0);
  r.unmount();
  await i18n.changeLanguage('en');
  renderAt('/settings/templates/ALERT_TEST');
  expect((await screen.findByTestId('locked-hint', {}, LONG)).textContent).toContain("Recipients — The newly added alert address. This template's wording is fixed");
});

test('recipientsOf / audienceText：有 recipients 用 recipients（老后端没这个字段时退回 audience）；两个新的收件对象都有中英文', async () => {
  expect(recipientsOf({ audience: 'SECURITY', recipients: 'ALERT_NEW' })).toBe('ALERT_NEW');
  expect(recipientsOf({ audience: 'STAFF' })).toBe('STAFF');
  const t = i18n.getFixedT('zh-CN');
  expect(audienceText(t, 'ALERT_NEW')).toBe('刚加的提醒邮箱');
  expect(audienceText(t, 'SECURITY_AND_ALERT')).toBe('安全提醒邮箱 + 这一类原来的收件人');
  expect(audienceText(t, 'ALERT_LIST')).toBe('提醒邮箱里「MT5 异常」那一类的收件人');
  expect(audienceText(t, 'SECURITY_AND_SA')).toBe('安全提醒邮箱 + 全部在职超管');
  expect(audienceText(t, 'MONITOR_ROUTE')).toBe('按提醒项：提醒邮箱里对应那一类（MT5 异常、出金付款异常、验签失败等），部分提醒项再加安全提醒邮箱');
  const e = i18n.getFixedT('en');
  expect(audienceText(e, 'ALERT_NEW')).toBe('The newly added alert address');
  expect(audienceText(e, 'SECURITY_AND_ALERT')).toBe("Security alert addresses + the category's previous recipients");
  expect(audienceText(e, 'ALERT_LIST')).toBe('Alert addresses in the MT5 alerts category');
  expect(audienceText(e, 'SECURITY_AND_SA')).toBe('Security alert addresses + all active super admins');
  expect(audienceText(e, 'MONITOR_ROUTE')).toBe('Depends on the alert: the matching alert-address category (MT5, payout failures, signature failures, etc.); some alerts also go to security alert addresses');
});
