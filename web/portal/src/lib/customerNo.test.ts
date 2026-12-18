import java from '../../../../crm-app/src/main/java/app/crm/customer/api/CustomerNo.java?raw';
import { displayCustomerNo } from './customerNo';

test('新格式分成 4-4-4（和后端 CustomerNo.display 一样）；旧格式原样', () => {
  expect(displayCustomerNo('C8M3QZ7KD2X6')).toBe('C8M3 QZ7K D2X6');
  expect(displayCustomerNo('KH-261209-000001')).toBe('KH-261209-000001');
  expect(java).toContain('no.substring(0, 4) + " " + no.substring(4, 8) + " " + no.substring(8)');
});
