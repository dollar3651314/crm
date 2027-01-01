-- crm-batch-b#1（遗留部署运维第 1 条，Amos 01-01 定）：恢复数据后、确认前每小时一封的提醒单独一个模板键 RESTORE_PENDING（以前借用运行监控的 MONITOR_ALERT）。
-- 只读（TemplateKey 归 SECURITY）；变量同 MONITOR_ALERT：level（高级 / 普通）、what（一句话）、detail（详情）。标题"数据已恢复，等待确认"；正文最后一行主会话 01-01 定（#333 审查 crm-review#54 🟡3）。只插新键，中英各一行。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('RESTORE_PENDING', 'zh', 1, '【{level}提醒】数据已恢复，等待确认', '{what}\n{detail}\n负责人在服务器上执行 crm restore-confirm 确认后，这封提醒自动停止。请到后台 MT5 › 提醒查看。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('RESTORE_PENDING', 'en', 1, '[{level} alert] Data restored, awaiting confirmation', '{what}\n{detail}\nThis reminder stops automatically once the person in charge runs crm restore-confirm on the server. See the admin console under MT5 › Alerts.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
