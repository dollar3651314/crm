/**
 * 证件 PDF 只画到 canvas（PR-③ 方案 5.2）：pdfjs-dist 精确版本（package.json 不带 ^）、worker 打进本站静态文件（不用 CDN）；
 * 不开注释层、文本层、脚本、XFA，isEvalSupported: false；只画前 PDF_MAX_PAGES 页，每页有超时。
 * 动态 import：只有点开 PDF 时才加载 pdf.js，审批中心其他页面不带它。
 */
import { PDF_MAX_PAGES, PDF_PAGE_TIMEOUT_MS } from '../../config/kycReject';

/** 传给 pdf.js getDocument 的安全选项（单测核对） */
export const PDF_OPTIONS = {
  isEvalSupported: false,
  enableXfa: false,
  disableFontFace: true,
  useSystemFonts: false,
  // 不配 cMap、标准字体地址：不去别处取文件
} as const;

export class PdfTimeout extends Error {}

function withTimeout<T>(p: Promise<T>, ms: number): Promise<T> {
  return new Promise((resolve, reject) => {
    const id = setTimeout(() => reject(new PdfTimeout('timeout')), ms);
    p.then(
      (v) => {
        clearTimeout(id);
        resolve(v);
      },
      (e) => {
        clearTimeout(id);
        reject(e);
      },
    );
  });
}

export interface PdfLib {
  GlobalWorkerOptions: { workerPort: Worker | null };
  getDocument: (src: Record<string, unknown>) => {
    promise: Promise<{
      numPages: number;
      getPage: (n: number) => Promise<{
        getViewport: (o: { scale: number }) => { width: number; height: number };
        render: (o: { canvasContext: CanvasRenderingContext2D; viewport: unknown; annotationMode?: number }) => { promise: Promise<void>; cancel: () => void };
      }>;
      destroy: () => Promise<void>;
    }>;
    destroy: () => Promise<void>;
  };
}

async function loadLib(): Promise<PdfLib> {
  // 用 Vite 的 ?worker 打包成 .js：Nginx 默认 mime.types 把 .mjs 发成 application/octet-stream，module worker 会拒绝加载
  const [lib, worker] = await Promise.all([import('pdfjs-dist'), import('pdfjs-dist/build/pdf.worker.min.mjs?worker')]);
  const l = lib as unknown as PdfLib;
  if (!l.GlobalWorkerOptions.workerPort) l.GlobalWorkerOptions.workerPort = new worker.default();
  return l;
}

/**
 * 把 PDF 画进 container（每页一个 canvas）。返回取消函数（关弹层时调：停掉渲染、销毁文档）。
 * 读不出、超时都走 onError。lib 可注入（单测用）。
 */
export function renderPdf(
  data: ArrayBuffer,
  container: HTMLElement,
  onError: (e: unknown) => void,
  lib?: Promise<PdfLib>,
): () => void {
  let cancelled = false;
  let destroy: (() => Promise<void>) | null = null;
  void (async () => {
    try {
      const pdf = await (lib ?? loadLib());
      const task = pdf.getDocument({ data: new Uint8Array(data), ...PDF_OPTIONS });
      destroy = () => task.destroy();
      const doc = await withTimeout(task.promise, PDF_PAGE_TIMEOUT_MS);
      const pages = Math.min(doc.numPages, PDF_MAX_PAGES);
      for (let n = 1; n <= pages && !cancelled; n++) {
        const page = await withTimeout(doc.getPage(n), PDF_PAGE_TIMEOUT_MS);
        const viewport = page.getViewport({ scale: 1.5 });
        const canvas = document.createElement('canvas');
        canvas.width = viewport.width;
        canvas.height = viewport.height;
        canvas.className = 'kyc-pdf-page';
        const ctx = canvas.getContext('2d');
        if (!ctx) throw new Error('no canvas');
        container.appendChild(canvas);
        // annotationMode 0 = DISABLE：不画注释、不建表单
        const r = page.render({ canvasContext: ctx, viewport, annotationMode: 0 });
        await withTimeout(r.promise, PDF_PAGE_TIMEOUT_MS).catch((e) => {
          r.cancel();
          throw e;
        });
      }
    } catch (e) {
      if (!cancelled) onError(e);
    }
  })();
  return () => {
    cancelled = true;
    if (destroy) void destroy().catch(() => {});
  };
}
