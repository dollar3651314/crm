import { Alert, Button } from 'antd';
import { useTranslation } from 'react-i18next';
import { errorText } from '../api';

/** 读取失败：页内错误 + 重试，顶栏照常（方案 3.5"读取失败"） */
export function LoadError({ error, onRetry }: { error: unknown; onRetry: () => void }) {
  const { t } = useTranslation();
  return (
    <Alert
      type="error"
      showIcon
      message={errorText(t, error)}
      action={
        <Button size="small" onClick={onRetry}>
          {t('common.retry')}
        </Button>
      }
      data-testid="load-error"
    />
  );
}

/** 不撑宽的单行文本：长邮箱、长名字在窄屏里换行（不横滑） */
export function Wrap({ children }: { children: React.ReactNode }) {
  return <span className="wrap-any">{children}</span>;
}
