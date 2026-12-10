/**
 * 用户填的字（员工名、原因、驳回原因、单号……）里的双向文字控制符、零宽字符（PR #18 运维安全审查 🟢3）：
 * U+202E 这类能把后面的字倒过来显示（让驳回原因读起来像"已通过"、伪装成别的员工名），零宽字符看不见。
 * 页面上把它们显示成看得见的 \uXXXX（和后端 Reset2faService.visible 同一种写法），外面再用 bdi 隔开（unicode-bidi: isolate），
 * 免得一段用户文字的方向影响整行。不是 XSS 问题：React 本来就按文本显示。
 */
// 阿拉伯字母标记、零宽空格 / 连接符 / 方向标记、嵌入和覆盖、词连接符和方向隔离、字节顺序标记
const CONTROLS = /[\u061C\u200B-\u200F\u202A-\u202E\u2060-\u2069\uFEFF]/g;

export function visibleControls(s: string): string {
  return s.replace(CONTROLS, (c) => '\\u' + c.charCodeAt(0).toString(16).toUpperCase().padStart(4, '0'));
}

/** 一段用户文字：控制符看得见，方向和外面隔开 */
export function Bidi({ text, className }: { text: string | null | undefined; className?: string }) {
  return <bdi className={className ? `bidi ${className}` : 'bidi'}>{visibleControls(text ?? '')}</bdi>;
}
