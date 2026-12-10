import { Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { setLanguage, type Lang } from '../i18n';
import { useThemeMode, type ThemeChoice } from '../hooks';

/**
 * 语言、主题两个下拉（外壳顶栏、手机侧栏底部、登录页、接受邀请页、IP 被拒页共用；PR #8 产品复审 🟡1：登录前的页面也能切）。
 * 选的值记在浏览器里，登录前后一致。
 */
export function Prefs() {
  const { t, i18n } = useTranslation();
  const { choice, setChoice } = useThemeMode();
  return (
    <>
      <Select<Lang>
        size="small"
        aria-label={t('shell.language')}
        value={i18n.language.startsWith('zh') ? 'zh-CN' : 'en'}
        onChange={setLanguage}
        options={[
          { value: 'zh-CN', label: '中文' },
          { value: 'en', label: 'English' },
        ]}
        style={{ width: 96 }}
      />
      <Select<ThemeChoice>
        size="small"
        aria-label={t('shell.theme')}
        value={choice}
        onChange={setChoice}
        options={[
          { value: 'system', label: t('shell.themeSystem') },
          { value: 'light', label: t('shell.themeLight') },
          { value: 'dark', label: t('shell.themeDark') },
        ]}
        style={{ width: 104 }}
      />
    </>
  );
}

/** 登录前的页面右上角放一组语言、主题 */
export function PrefsBar() {
  return (
    <div className="prefs-bar" data-testid="prefs-bar">
      <Prefs />
    </div>
  );
}
