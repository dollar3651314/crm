import { render, screen } from '@testing-library/react';
import { App } from './App';

test('骨架页能渲染', () => {
  render(<App />);
  expect(screen.getByRole('heading')).toHaveTextContent('客户门户');
  expect(screen.getByTestId('skeleton')).toBeInTheDocument();
});
