import { render, screen } from '@testing-library/react';
import { App } from './App';
import names from '../../names.json';

test('骨架页能渲染，标题用统一的名字', () => {
  expect(names.admin).toBe('内部后台');
  render(<App />);
  expect(screen.getByRole('heading')).toHaveTextContent(names.admin);
  expect(screen.getByTestId('skeleton')).toBeInTheDocument();
});
