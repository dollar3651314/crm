import { render, screen } from '@testing-library/react';
import { App } from './App';
import names from '../../names.json';

test('骨架页能渲染，标题用统一的名字', () => {
  expect(names.portal).toBe('外部门户');
  render(<App />);
  expect(screen.getByRole('heading')).toHaveTextContent(names.portal);
  expect(screen.getByTestId('skeleton')).toBeInTheDocument();
});
