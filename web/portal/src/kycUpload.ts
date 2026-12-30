import { ApiError, UNAUTHORIZED_EVENT, sessionGeneration } from './api';
import { KYC_FILE_MAX_MB, KYC_UPLOAD_MAX_SECONDS } from './config/limits';

/**
 * 认证资料提交（第 2 批 F2，方案 3.4"提交中"、5.4 慢网）：用 XHR 才拿得到上传进度。
 * 只加进度、预估和超时提示，不压缩（Amos 2026-12-14 定）。
 */
export interface UploadProgress {
  pct: number;
  /** 约剩几秒；刚开始没有速度时为 null */
  secondsLeft: number | null;
  /** 按目前的速度，整次上传会超过后端的 {@link KYC_UPLOAD_MAX_SECONDS} 秒 */
  slow: boolean;
}

/** 断开（XHR status 0）、被取消用的码：页面按这两个码给提示，文件留着 */
export const UPLOAD_DROPPED = 'UPLOAD_DROPPED';
export const UPLOAD_ABORTED = 'UPLOAD_ABORTED';

/** 进度 → 预估：开始 1 秒后才估（太早的速度不准） */
export function estimate(loaded: number, total: number, elapsedMs: number): UploadProgress {
  const pct = total > 0 ? Math.min(100, Math.floor((loaded / total) * 100)) : 0;
  if (elapsedMs < 1000 || loaded <= 0) return { pct, secondsLeft: null, slow: false };
  const rate = loaded / (elapsedMs / 1000);
  const secondsLeft = Math.ceil((total - loaded) / rate);
  return { pct, secondsLeft, slow: elapsedMs / 1000 + secondsLeft > KYC_UPLOAD_MAX_SECONDS };
}

export interface Upload {
  done: Promise<void>;
  cancel: () => void;
}

/** POST /api/portal/kyc（multipart）。错误统一成 ApiError：后端的 {code, message}；断开 / 取消用上面两个码 */
export function uploadKyc(form: FormData, onProgress: (p: UploadProgress) => void, now: () => number = Date.now): Upload {
  const xhr = new XMLHttpRequest();
  const gen = sessionGeneration();
  const started = now();
  const done = new Promise<void>((resolve, reject) => {
    xhr.open('POST', '/api/portal/kyc');
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) onProgress(estimate(e.loaded, e.total, now() - started));
    };
    xhr.onload = () => {
      if (xhr.status >= 200 && xhr.status < 300) {
        onProgress({ pct: 100, secondsLeft: 0, slow: false });
        resolve();
        return;
      }
      let data: Record<string, unknown> = {};
      try {
        data = JSON.parse(xhr.responseText) as Record<string, unknown>;
      } catch {
        /* 没有正文（Nginx 断开、代理错误页） */
      }
      const { code, message, traceId, ...extra } = data;
      if (xhr.status === 401 && gen === sessionGeneration()) window.dispatchEvent(new CustomEvent(UNAUTHORIZED_EVENT)); // 退出之后才回来的不算过期
      reject(
        new ApiError(
          xhr.status,
          typeof code === 'string' ? code : `HTTP_${xhr.status}`,
          typeof message === 'string' ? message : '',
          extra,
          typeof traceId === 'string' ? traceId : null,
        ),
      );
    };
    // 连接断开、后端 408 时浏览器可能读不到正文（方案 5.3【推断】）：status 0 和 408 同一句
    xhr.onerror = () => reject(new ApiError(0, UPLOAD_DROPPED, ''));
    xhr.onabort = () => reject(new ApiError(0, UPLOAD_ABORTED, ''));
    xhr.send(form);
  });
  return { done, cancel: () => xhr.abort() };
}

export type FileProblem = 'tooBig' | 'badType' | 'empty';

const MAGIC: [number[], string][] = [
  [[0xff, 0xd8, 0xff], 'image/jpeg'],
  [[0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a], 'image/png'],
  [[0x25, 0x50, 0x44, 0x46, 0x2d], 'application/pdf'],
];

function head(file: Blob, n: number): Promise<Uint8Array> {
  return new Promise((resolve) => {
    const r = new FileReader();
    r.onload = () => resolve(new Uint8Array(r.result as ArrayBuffer));
    r.onerror = () => resolve(new Uint8Array());
    r.readAsArrayBuffer(file.slice(0, n));
  });
}

/** 选文件时先判（方案 5.3）：大小、扩展名、文件头（和后端一样只认 JPG / PNG / PDF；.heic 之类当场提示） */
export async function checkFile(file: File): Promise<FileProblem | null> {
  if (file.size <= 0) return 'empty';
  if (file.size > KYC_FILE_MAX_MB * 1024 * 1024) return 'tooBig';
  if (!/\.(jpe?g|png|pdf)$/i.test(file.name)) return 'badType';
  const b = await head(file, 8);
  return MAGIC.some(([sig]) => sig.every((x, i) => b[i] === x)) ? null : 'badType';
}

/** 文件大小显示成 MB，一位小数 */
export const mb = (bytes: number) => (bytes / 1024 / 1024).toFixed(1);
