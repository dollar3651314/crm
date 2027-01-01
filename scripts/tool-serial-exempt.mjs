// deploy/crm 里名字带安全前缀（restore_、backup_、tool_、compose_、operators_、loadtest_、ops_）、但不算安全相关的函数（名字 → 为什么不算，对着函数体写）。
// scripts/paste-block.test.mjs ⑩ 用：带这些前缀的函数要么在它的 SECURITY_FUNCS 里（改了要升 TOOL_SERIAL），要么在这里。
// 只许删（scripts/check-shrink-only.mjs 登记）：新函数带这些前缀就进 SECURITY_FUNCS（#333 审查 crm-review#54 🔴1）。单独放一个文件，是因为 check-shrink-only 的词法读不了 paste-block.test.mjs 里的正则。
// #333 复审 crm-review#62 🔴1：第一版 22 条里 loadtest_ip 写成"只读"、loadtest_node 没提挂 docker.sock 等，理由没对着函数体核；拿不准的一律挪进 SECURITY_FUNCS，只留下面两个只打印的。
export const TOOL_SERIAL_EXEMPT = {
  loadtest_usage: '函数体是 say 打印用法、再 exit 2，不读不写任何东西、不调别的命令（调它的 cmd_loadtest 在名单里）',
  restore_export_note: '函数体只有一句：RESTORE_AUDIT_EXPORT 非空就 say 打印这个路径；路径的值在 restore_export_audit_plain 里定（在名单里），RESTORE_ 变量也在名单里',
};
