import { useLayoutEffect, useRef, type HTMLAttributes, type ReactNode, type RefObject } from 'react';
import type { TabsProps } from 'antd';

/**
 * 页头和二级菜单固定在顶栏下方（crm-sticky-tabs#1，Amos 2026-12-30："向上滑动页面时，要把这个二级菜单固定到顶部……没有二级菜单，也要有一个固定位置"；
 * 产品做法 02 界面设计原则第 5 条，同类第 2 次 → 机器检查 scripts/check-page-head.mjs：页面里的 h1 只能放在 PageHead 里，页面级的 Tabs / 标签条只能经 SubNav）。
 *
 * - PageHead：页面标题那一块（门户：客户、IB 端同一个组件；和后台 web/admin/src/components/PageHead.tsx 一样的写法）。页面没有二级菜单时它贴在顶栏下方；有二级菜单时它跟着内容滚走，只固定二级菜单
 *   （两样都固定手机上占屏太多；样式 .pmain:has(.sub-nav) .page-head）。
 * - SubNav：二级菜单（标签条、antd Tabs 的标签栏、当二级菜单用的 Segmented）。贴在顶栏下方，横向放不下时横向滑动、不换行。
 *   切换时：如果二级菜单已经贴在顶上（往下翻过了），换完把页面停在"二级菜单刚好贴顶"的位置——新标签的内容从第一行开始看，
 *   标题和筛选不会突然跳回来把二级菜单挤下去；没翻过就不动。
 * - 贴的位置 = 顶栏实际高度（--top-h，App 里 useTopBarHeight 量 .ptop；写死会被盖住）。
 * 背景色、分隔线见 styles/shell.css 的 .page-head / .sub-nav（门户现在没有二级菜单；以后加了照后台用 SubNav）：内容滚到下面不透出来。页面里的红色提示条不固定，跟着内容滚走。
 */
export function PageHead({ className, children, ...rest }: HTMLAttributes<HTMLDivElement>) {
  const ref = useRef<HTMLDivElement>(null);
  useTallHead(ref);
  return (
    <div ref={ref} className={className ? `page-head ${className}` : 'page-head'} {...rest}>
      {children}
    </div>
  );
}

/** 页头贴顶部分最多占屏幕高度的几分之一（超过就只留标题那一行，crm-sticky-tabs#2 审查 🟡4） */
export const TALL_RATIO = 1 / 6;
/** 标题下面留几像素再切（不贴着字） */
const TITLE_PAD = 8;

/**
 * 页头太高（手机上按钮、说明换行后超过屏幕的 TALL_RATIO）时只固定标题那一行：把贴顶位置往上挪"标题下沿以下的高度"（--ph-shift），
 * 按钮、说明滑到顶栏后面去（顶栏实底、层级更高，盖得住），标题那一行仍贴在顶栏下方。不高时 --ph-shift = 0，整个页头贴顶。
 */
function useTallHead(ref: RefObject<HTMLDivElement | null>) {
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el) return;
    const set = () => {
      const h = el.offsetHeight;
      const title = el.querySelector('h1');
      let shift = 0;
      if (title && h > window.innerHeight * TALL_RATIO) {
        const keep = title.getBoundingClientRect().bottom - el.getBoundingClientRect().top + TITLE_PAD;
        shift = Math.max(0, Math.floor(h - keep));
      }
      el.style.setProperty('--ph-shift', `${shift}px`);
    };
    set();
    window.addEventListener('resize', set);
    const ro = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(set);
    ro?.observe(el);
    return () => {
      window.removeEventListener('resize', set);
      ro?.disconnect();
    };
  }, [ref]);
}

/** 顶栏下沿（贴顶的位置），读 --top-h */
export function stickyTop(): number {
  const v = parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--top-h'));
  return Number.isFinite(v) ? v : 0;
}

export function SubNav({ className, children, onClickCapture, ...rest }: HTMLAttributes<HTMLDivElement> & { children: ReactNode }) {
  const anchor = useRef<HTMLDivElement>(null);
  return (
    <>
      <div ref={anchor} className="sub-nav-anchor" aria-hidden="true" />
      <div
        className={className ? `sub-nav ${className}` : 'sub-nav'}
        data-testid="sub-nav"
        onClickCapture={(e) => {
          if (switchesTab(e.target)) keepNavAtTop(anchor);
          onClickCapture?.(e);
        }}
        {...rest}
      >
        {children}
      </div>
    </>
  );
}

/** 点的是一个还没选中的标签（标签条的链接 / 按钮、Segmented 选项、antd Tabs 标签）：点空白处、点已经选中的那个不算（审查 🟡2） */
const TAB_SEL = '[role="tab"], .ant-segmented-item, .ant-tabs-tab';
const ON_SEL = '[aria-selected="true"], .ant-segmented-item-selected, .ant-tabs-tab-active, .on';
export function switchesTab(target: EventTarget | null): boolean {
  if (!(target instanceof Element)) return false;
  const tab = target.closest(TAB_SEL);
  return !!tab && !tab.matches(ON_SEL);
}

/**
 * 点二级菜单之前已经翻过了它原来的位置 → 换完内容后滚到"二级菜单刚好贴顶"（anchor 是二级菜单原来位置上方的空 div）。
 * 新标签的内容多半要等请求回来才变长，换的那一刻页面变短、浏览器会把滚动位置夹回去。所以 KEEP_MS 内给页面垫一个最小高度
 * （够滚到贴顶的位置），页面就不会被夹；每帧核一次、能滚到就滚回贴顶的位置。
 * 不和人抢（审查 🟡2）：记下自己设的 scrollY，再核时位置变了就是别人滚的（滚轮、拖滚动条、触控板惯性、按键……都算），马上停、拿掉垫高。
 * 换完以后按页面上的第一个 .sub-nav-anchor 重新量：标签是路由链接时（员工 / 角色、设置、MT5）点完整页换了组件，原来那个 anchor 已经不在了。
 * 到时间新内容还不够一屏：拿掉垫高后浏览器停在页面最底，二级菜单照样在屏幕上。
 */
export const KEEP_MS = 1500;
export function keepNavAtTop(anchor: RefObject<HTMLDivElement | null>) {
  const a = anchor.current;
  if (!a) return;
  const top = stickyTop();
  const d0 = a.getBoundingClientRect().top - top;
  if (d0 >= -1) return;
  const root = document.documentElement;
  const oldMin = root.style.minHeight;
  root.style.minHeight = `${Math.ceil(window.scrollY + d0 + window.innerHeight)}px`;
  const until = performance.now() + KEEP_MS;
  let mine = window.scrollY;
  const tick = () => {
    if (Math.abs(window.scrollY - mine) > 1) {
      root.style.minHeight = oldMin; // 用户在滚
      return;
    }
    const now = anchor.current?.isConnected ? anchor.current : document.querySelector<HTMLElement>('.sub-nav-anchor');
    if (now) {
      const d = now.getBoundingClientRect().top - top;
      if (Math.abs(d) > 1) window.scrollTo({ top: window.scrollY + d });
    }
    mine = window.scrollY;
    if (performance.now() < until) requestAnimationFrame(tick);
    else root.style.minHeight = oldMin;
  };
  requestAnimationFrame(tick);
}

/** antd Tabs 当页面二级菜单用时：<Tabs renderTabBar={subNavTabBar} …>，标签栏放进 SubNav */
export const subNavTabBar: TabsProps['renderTabBar'] = (props, DefaultTabBar) => (
  <SubNav>
    <DefaultTabBar {...props} />
  </SubNav>
);

/** 量顶栏的实际高度写进 --top-h（手机上顶栏会换行变高） */
export function useTopBarHeight(ref: RefObject<HTMLElement | null>) {
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el) return;
    const set = () => document.documentElement.style.setProperty('--top-h', `${Math.ceil(el.getBoundingClientRect().height)}px`);
    set();
    if (typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(set);
    ro.observe(el);
    return () => ro.disconnect();
  }, [ref]);
}
