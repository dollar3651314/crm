import { createContext, useContext, useEffect, useState } from 'react';
import type { ThemeName } from './theme';

export type ThemeChoice = ThemeName | 'system';

export interface ThemeMode {
  choice: ThemeChoice;
  theme: ThemeName;
  setChoice: (c: ThemeChoice) => void;
}

export const ThemeModeContext = createContext<ThemeMode>({ choice: 'system', theme: 'light', setChoice: () => {} });
export const useThemeMode = () => useContext(ThemeModeContext);

const NARROW = '(max-width: 860px)';

/** 手机宽度（≤ 860px，和 shell.css 的断点一致）：语言、主题挪进侧栏底部，顶栏留给页名（PR #6 产品复审：390 宽时页名被挤没）；员工列表改成不横滑、单元格换行 */
export function useNarrow() {
  const query = () => globalThis.matchMedia?.(NARROW).matches ?? false;
  const [narrow, setNarrow] = useState(query);
  useEffect(() => {
    const mq = globalThis.matchMedia?.(NARROW);
    if (!mq) return;
    const on = () => setNarrow(mq.matches);
    mq.addEventListener('change', on);
    return () => mq.removeEventListener('change', on);
  }, []);
  return narrow;
}
