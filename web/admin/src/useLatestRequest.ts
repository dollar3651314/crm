import { useEffect, useRef } from 'react';
import { LatestRequest } from '../../shell/latestRequest';

/** 只认最后一次请求（写法见 web/shell/latestRequest.ts）；页面卸载后所有回应都不再写状态。门户有同样的一份（web/portal/src/useLatestRequest.ts） */
export function useLatestRequest(): LatestRequest {
  const ref = useRef<LatestRequest | null>(null);
  if (!ref.current) ref.current = new LatestRequest();
  useEffect(() => {
    const r = ref.current!;
    r.revive();
    return () => r.dispose();
  }, []);
  return ref.current;
}
