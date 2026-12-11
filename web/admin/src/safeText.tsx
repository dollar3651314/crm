import { Tooltip } from 'antd';
import { useTranslation } from 'react-i18next';
/**
 * 用户填的字（员工名、原因、驳回原因、单号……）里的双向文字控制符、零宽字符（PR #18 运维安全审查 🟢3）：
 * U+202E 这类能把后面的字倒过来显示（让驳回原因读起来像"已通过"、伪装成别的员工名），零宽字符看不见。
 * 页面上把它们显示成看得见的 \uXXXX（和后端 Reset2faService.visible 同一种写法），外面再用 bdi 隔开（unicode-bidi: isolate），
 * 免得一段用户文字的方向影响整行。不是 XSS 问题：React 本来就按文本显示。
 */
// 阿拉伯字母标记、零宽空格 / 连接符 / 方向标记、嵌入和覆盖、词连接符和方向隔离、字节顺序标记
const CONTROLS = /[\u061C\u200B-\u200F\u202A-\u202E\u2060-\u2069\uFEFF]/g;

/** 有没有方向控制符、零宽字符 */
export function hasControls(s: string | null | undefined): boolean {
  return !!s && new RegExp(CONTROLS.source).test(s);
}

export function visibleControls(s: string): string {
  return s.replace(CONTROLS, (c) => '\\u' + c.charCodeAt(0).toString(16).toUpperCase().padStart(4, '0'));
}

/**
 * 一段用户文字：控制符看得见，方向和外面隔开。含控制符时后面跟一个灰色小标签"含隐藏字符"（悬停说明；PR #18 复审 🟢1：\uXXXX 对不懂技术的人像乱码，
 * 标签告诉他这是有意显示出来的，编码照样留给技术人员看）。hidden 不传时按 text 自己判断；文字已经被别处换成 \uXXXX 的（通知内容）由调用方传。
 * multiline：按换行显示（后台填的原因可以换行，Amos 2026-12-11；CSS white-space: pre-line，换行以外的连续空白照常合并），换行仍在同一个 bdi 里隔开方向。
 */
export function Bidi({ text, className, hidden, multiline }: { text: string | null | undefined; className?: string; hidden?: boolean; multiline?: boolean }) {
  const { t } = useTranslation();
  const show = hidden ?? hasControls(text);
  const cls = ['bidi', multiline ? 'bidi-ml' : '', className ?? ''].filter(Boolean).join(' ');
  return (
    <>
      <bdi className={cls} data-multiline={multiline ? '1' : undefined}>{visibleControls(text ?? '')}</bdi>
      {show && (
        <Tooltip title={t('safe.hiddenTip')}>
          <span className="raw-tag" data-testid="hidden-chars">{t('safe.hidden')}</span>
        </Tooltip>
      )}
    </>
  );
}
