/** 客户号显示（D14、后端 CustomerNo.display）：新格式 12 位分成 4-4-4 显示；复制时用不带空格的原样。旧格式（KH-…）原样显示 */
export function displayCustomerNo(no: string): string {
  return /^[0-9A-Z]{12}$/.test(no) ? `${no.slice(0, 4)} ${no.slice(4, 8)} ${no.slice(8)}` : no;
}
