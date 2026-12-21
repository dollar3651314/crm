import { useEffect } from 'react';
import { Spin } from 'antd';
import { useNavigate, useParams } from 'react-router-dom';
import { ApiError, api } from '../api';

/** 推广链接落地 /r/:code（方案 1.1）；"邀请下级 IB"链接 /ri/:code（invite，第 5 批 B5-6）按邀请码记，失败不带码去注册页（邀请码不是推广码）：后端记一次点击、写 HttpOnly Cookie；然后去注册页。
 * /promo 回 429 / 503（没记上）时把网址里的码带过去预填，提交时带 promoVia: "LINK"（方案 3.1）；码无效（ok:false）不提示。 */
export function PromoLanding({ invite = false }: { invite?: boolean }) {
  const { code = '' } = useParams();
  const nav = useNavigate();
  useEffect(() => {
    let done = false;
    api<{ ok: boolean }>(`/api/portal/auth/promo?${invite ? 'invite' : 'code'}=${encodeURIComponent(code)}`)
      .then(() => !done && nav('/register', { replace: true }))
      .catch((e) => {
        if (done) return;
        const fallback = !invite && e instanceof ApiError && (e.status === 429 || e.status === 503);
        nav('/register', { replace: true, state: fallback ? { linkCode: code.slice(0, 24) } : null });
      });
    return () => {
      done = true;
    };
  }, [code, nav, invite]);
  return <Spin className="page-spin" />;
}
