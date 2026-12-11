import labels from '../config/auditLabels.json';

/**
 * 审计日志一行的"人话"（PR #18 产品审查 🔴1；说明书 33 的 SJ-1、SJ-3）：库里存的是动作原文、对象类型代码、改前改后 JSON，
 * 这里按 config/auditLabels.json 翻成当前语言。查不到的值原样给出、标 raw（页面加灰字"原始值"），不猜。
 * 对照表要齐：后端测试 AuditLabelsTest（M8）用 Java 解析器扫每一处 new Audit.Entry( 核对动作、对象类型。
 */

type ZhEn = { zh: string; en: string };
type Dict = Record<string, ZhEn>;

const ACTIONS = labels.actions as Dict;
const OBJECT_TYPES = labels.objectTypes as Dict;
const CATEGORIES = labels.categories as Dict;
const FIELDS = labels.fields as Dict;
const VALUES = labels.values as Record<string, Dict>;
const EFFECTS = labels.effects as Dict;
const ENUM_FIELDS = new Set<string>(labels.enumFields);
const SENSITIVE = new Set<string>(labels.sensitive);
/** 系统经办人名字里"系统·"后面那段（定时器……） */
const SYSTEM_NAMES: Dict = { 定时器: { zh: '定时器', en: 'Scheduler' } };

/** 一个要显示的值：raw 为 true 时页面加灰字"原始值"；hidden 为 true 时是后端藏起来的值（只看资金类的人看别处的值），页面不标"原始值"、悬停说明为什么 */
export interface Shown {
  text: string;
  raw?: boolean;
  hidden?: boolean;
}

/** 后端藏起来的值（AuditQuery.HIDDEN） */
export const HIDDEN = '已隐藏';

/** 一行改动：字段名；before 为 undefined 时只显示"字段：值"（新建、附带的上下文）；note 是括号里的补充（释放原因） */
export interface Change {
  key: string;
  field: Shown;
  before?: Shown;
  after?: Shown;
  note?: Shown;
}

const en = (lang: string) => lang.startsWith('en');
const pick = (lang: string, z: ZhEn) => (en(lang) ? z.en : z.zh);
const has = (d: Dict | undefined, k: string): d is Dict => !!d && Object.prototype.hasOwnProperty.call(d, k);

export function actionLabel(lang: string, action: string): Shown {
  return has(ACTIONS, action) ? { text: pick(lang, ACTIONS[action]) } : { text: action, raw: true };
}

export function categoryLabel(lang: string, c: string): Shown {
  return has(CATEGORIES, c) ? { text: pick(lang, CATEGORIES[c]) } : { text: c, raw: true };
}

export function objectTypeLabel(lang: string, type: string): Shown {
  return has(OBJECT_TYPES, type) ? { text: pick(lang, OBJECT_TYPES[type]) } : { text: type, raw: true };
}

/** 后端 TemplateAuditNames.SEP，两边要一致 */
export const TEMPLATE_NAME_SEP = ' / ';

/** 对象：类型 + 名字或单号（后端 objectName）；没有名字写"#编号"；没有对象是 null */
export function objectLabel(lang: string, r: { objectType: string | null; objectId: string | null; objectName?: string | null }): { type: Shown; name: string } | null {
  if (!r.objectType && !r.objectId) return null;
  const type = r.objectType ? objectTypeLabel(lang, r.objectType) : { text: '—' };
  let name = r.objectName ?? (r.objectId ? `#${r.objectId}` : '');
  // 通知模板的名字后端给"中文名 / English name"（TemplateAuditNames），按界面语言取一半（PR #19 产品审查 🟡3）
  if (r.objectType === 'template' && r.objectName) {
    const i = r.objectName.indexOf(TEMPLATE_NAME_SEP);
    if (i > 0) name = lang.startsWith('zh') ? r.objectName.slice(0, i) : r.objectName.slice(i + TEMPLATE_NAME_SEP.length);
  }
  return { type, name };
}

/** 系统经办人的名字后缀："系统·定时器" → 定时器 / Scheduler；就叫"系统"的返回 null */
export function systemSuffix(lang: string, name: string): Shown | null {
  const s = name.replace(/^系统\s*[·・]?\s*/, '');
  if (!s) return null;
  return has(SYSTEM_NAMES, s) ? { text: pick(lang, SYSTEM_NAMES[s]) } : { text: s, raw: true };
}

function parse(j: string | null): Record<string, unknown> | null {
  if (j === null || j === undefined) return null;
  try {
    const o = JSON.parse(j) as unknown;
    return o && typeof o === 'object' && !Array.isArray(o) ? (o as Record<string, unknown>) : { '': o };
  } catch {
    return { '': j };
  }
}

function fieldLabel(lang: string, k: string): Shown {
  if (k === '') return { text: '—' };
  return has(FIELDS, k) ? { text: pick(lang, FIELDS[k]) } : { text: k, raw: true };
}

/** 一个值：枚举字段查对照表（先"对象类型.字段"，再"*.字段"），查不到标 raw；别的字段原样（名字、单号这些本来就是人写的） */
export function valueLabel(lang: string, objectType: string | null, k: string, v: unknown): Shown {
  if (v === null || v === undefined) return { text: '—' };
  if (Array.isArray(v)) return { text: v.length ? v.map((x) => valueLabel(lang, objectType, k, x).text).join(en(lang) ? ', ' : '、') : '—' };
  if (typeof v === 'object') return { text: JSON.stringify(v), raw: true };
  const s = String(v);
  if (s === HIDDEN) return { text: pick(lang, { zh: '已隐藏', en: 'hidden' }), hidden: true };
  for (const d of [VALUES[`${objectType ?? ''}.${k}`], VALUES[`*.${k}`], VALUES['*.*']]) if (has(d, s)) return { text: pick(lang, d[s]) };
  return ENUM_FIELDS.has(k) ? { text: s, raw: true } : { text: s };
}

/**
 * 改前 → 改后，逐字段：两边都有的写"字段：改前 → 改后"；新建（没有改前）、只在改后的上下文写"字段：值"；只在改前的写"字段：改前 → —"。
 * 敏感字段（Audit.SENSITIVE）改前一律"—"、改后"已改"。释放原因 why 并进状态那一行的括号里；附带结果（释放了几张单……）不在这里，见 {@link extras}。
 */
export function changes(lang: string, r: { objectType: string | null; before: string | null; after: string | null }): Change[] {
  const b = parse(r.before);
  const a = parse(r.after) ?? {};
  const keys = [...new Set([...Object.keys(b ?? {}), ...Object.keys(a)])].filter((k) => !has(EFFECTS, k));
  const mergeWhy = 'why' in a && 'status' in a;
  const out: Change[] = [];
  for (const k of keys) {
    if (k === 'why' && mergeWhy) continue;
    const field = fieldLabel(lang, k);
    const inB = !!b && k in b;
    const inA = k in a;
    const changed = { text: pick(lang, { zh: '已改', en: 'changed' }) };
    let c: Change;
    if (SENSITIVE.has(k)) c = { key: k, field, before: { text: '—' }, after: inA ? changed : { text: '—' } };
    else if (inB && inA) c = { key: k, field, before: valueLabel(lang, r.objectType, k, b[k]), after: valueLabel(lang, r.objectType, k, a[k]) };
    else if (inB) c = { key: k, field, before: valueLabel(lang, r.objectType, k, b[k]), after: { text: '—' } };
    else c = { key: k, field, after: valueLabel(lang, r.objectType, k, a[k]) };
    if (k === 'status' && mergeWhy) c.note = valueLabel(lang, r.objectType, 'why', a.why);
    // 值被藏起来的行：字段名不标"原始值"（PR #20 审查 🟢3：灰字"原始值"挨着"已隐藏"读起来自相矛盾）
    if (c.before?.hidden || c.after?.hidden) c.field = { text: field.text };
    out.push(c);
  }
  return out;
}

/** "附带："一行：改后里的附带结果（释放了 N 张审批单……，0 不写）+ extra 的每一项（字段：值） */
export function extras(lang: string, r: { objectType: string | null; after: string | null; extra: string | null }): Shown[] {
  const out: Shown[] = [];
  const a = parse(r.after) ?? {};
  for (const [k, v] of Object.entries(a)) {
    if (!has(EFFECTS, k) || v === 0 || v === null) continue;
    out.push({ text: pick(lang, EFFECTS[k]).replace('{{n}}', String(v)) });
  }
  const x = parse(r.extra) ?? {};
  const colon = en(lang) ? ': ' : '：';
  for (const [k, v] of Object.entries(x)) {
    const f = fieldLabel(lang, k);
    const val = valueLabel(lang, r.objectType, k, v);
    out.push(val.hidden ? { text: `${f.text}${colon}${val.text}`, hidden: true } : { text: `${f.text}${colon}${val.text}`, raw: f.raw || val.raw });
  }
  return out;
}

/** 动作筛选下拉的选项：值是库里原文，显示当前语言 */
export function actionOptions(lang: string, actions: string[]) {
  return actions.map((a) => ({ value: a, label: actionLabel(lang, a).text }));
}

export const OBJECT_TYPE_KEYS = Object.keys(OBJECT_TYPES);
