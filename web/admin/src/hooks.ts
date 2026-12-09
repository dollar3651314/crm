import { createContext, useContext } from 'react';
import type { ThemeName } from './theme';

export type ThemeChoice = ThemeName | 'system';

export interface ThemeMode {
  choice: ThemeChoice;
  theme: ThemeName;
  setChoice: (c: ThemeChoice) => void;
}

export const ThemeModeContext = createContext<ThemeMode>({ choice: 'system', theme: 'light', setChoice: () => {} });
export const useThemeMode = () => useContext(ThemeModeContext);
