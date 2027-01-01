import { act, render, screen } from '@testing-library/react';
import { StrictMode, useCallback, useEffect, useState } from 'react';
import { LatestRequest } from '../../shell/latestRequest';
import { useLatestRequest } from './useLatestRequest';

// crm-latest-request#1：只认最后一次请求（web/shell/latestRequest.ts）。页面各自的"后发先至"用例在各页的 .test.tsx 里
test('begin：新的一次让之前的票作废；join 接在当前这一轮后面，下一次 begin 才作废；dispose 后全部作废，revive 后旧票仍作废', () => {
  const r = new LatestRequest();
  const a = r.begin();
  expect(a()).toBe(true);
  const b = r.begin();
  expect(a()).toBe(false);
  expect(b()).toBe(true);
  const more = r.join();
  expect(more()).toBe(true);
  expect(b()).toBe(true);
  const c = r.begin();
  expect(more()).toBe(false);
  expect(b()).toBe(false);
  r.dispose();
  expect(c()).toBe(false);
  r.revive();
  expect(c()).toBe(false);
  expect(r.begin()()).toBe(true);
});

/** 测试用的小页面：按 q 加载，回应写进 text；请求由外面手动放行，造先后 */
function Probe({ q, pending }: { q: string; pending: Map<string, (v: string) => void> }) {
  const latest = useLatestRequest();
  const [text, setText] = useState('');
  const load = useCallback(async () => {
    const live = latest.begin();
    const v = await new Promise<string>((res) => pending.set(q, res));
    if (!live()) return;
    setText(v);
  }, [q, latest, pending]);
  useEffect(() => { void load(); }, [load]);
  return <div data-testid="t">{text}</div>;
}

test('后发先至：q=a 的回应压住，换成 q=b 先回来；a 再回来不盖掉 b（严格模式下一样）', async () => {
  const pending = new Map<string, (v: string) => void>();
  const { rerender } = render(<StrictMode><Probe q="a" pending={pending} /></StrictMode>);
  rerender(<StrictMode><Probe q="b" pending={pending} /></StrictMode>);
  await act(async () => { pending.get('b')!('B'); });
  expect(screen.getByTestId('t')).toHaveTextContent('B');
  await act(async () => { pending.get('a')!('A'); });
  expect(screen.getByTestId('t')).toHaveTextContent('B');
});

function Ticket({ onTicket }: { onTicket: (live: () => boolean) => void }) {
  const latest = useLatestRequest();
  useEffect(() => { onTicket(latest.begin()); }, [latest, onTicket]);
  return null;
}

test('卸载后票作废：卸载前是最新的票，卸载后 live() 为 false（回来的回应不写状态）', () => {
  let live: () => boolean = () => true;
  const { unmount } = render(<Ticket onTicket={(l) => { live = l; }} />);
  expect(live()).toBe(true);
  unmount();
  expect(live()).toBe(false);
});
