// deploy/crm 里名字带安全前缀（restore_、backup_、tool_、compose_、operators_、loadtest_、ops_）、但不算安全相关的函数（名字 → 为什么不算）。
// scripts/paste-block.test.mjs ⑩ 用：带这些前缀的函数要么在它的 SECURITY_FUNCS 里（改了要升 TOOL_SERIAL），要么在这里。
// 只许删（scripts/check-shrink-only.mjs 登记）：新函数带这些前缀就进 SECURITY_FUNCS（#333 审查 crm-review#54 🔴1）。单独放一个文件，是因为 check-shrink-only 的词法读不了 paste-block.test.mjs 里的正则。
export const TOOL_SERIAL_EXEMPT = {
  loadtest_admin_off: '压测收尾停用压测管理员的 SQL 文字（和 run.mjs 逐字相同另有用例）',
  loadtest_finish: '压测 finish 子命令流程，调的核对函数都在名单里',
  loadtest_ip: '取容器网络地址，只读',
  loadtest_net: '取 crm 网络名，只读',
  loadtest_node: '起 node 容器的参数拼装，镜像 digest 在 LOADTEST_NODE_IMAGE（变量在名单里）',
  loadtest_range: '算白名单网段，只读',
  loadtest_rows: '查白名单里 loadtest 开头的行，只读',
  loadtest_stop: '停压测容器',
  loadtest_usage: '打印用法',
  ops_flush: '把排队的审计、告警补发给 crm-app（调 ops_call）',
  ops_flush_one: '同上，一条',
  ops_flush_snapshot: '同上，取快照',
  ops_json: '拼 JSON 文字',
  ops_pend_stale_count: '数排队太久的行，只读',
  ops_queue_add: '告警队列加一行',
  ops_queue_locked: '告警队列加锁写',
  ops_queue_merge: '告警队列合并同类',
  ops_rejected_add: '记被拒的行',
  ops_rejected_count: '数被拒的行，只读',
  ops_result: '解析 crm-app 回的状态码',
  restore_export_note: '恢复报告里列出导出文件名，只打印',
  restore_pending_notice: 'crm update 提醒恢复待确认，只打印',
};
