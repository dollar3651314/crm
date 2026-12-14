import { createContext, useContext } from 'react';
import type { ThemeName } from './theme';

export type ThemeChoice = 'system' | 'light' | 'dark';
export const THEME_KEY = 'crm-portal-theme';

export interface ThemeMode {
  choice: ThemeChoice;
  theme: ThemeName;
  setChoice: (c: ThemeChoice) => void;
}

export const ThemeModeContext = createContext<ThemeMode>({ choice: 'system', theme: 'light', setChoice: () => {} });
export const useThemeMode = () => useContext(ThemeModeContext);
