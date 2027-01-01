-- crm-batch-b#1 资金 1 / 通知 1 第二步（#347 审查 crm-review#78 🟡1）：审批单 payload 里的 parentCustomer 是 #177（2026-12-23）才加的。
-- 更早建的、还开着的 IB 申请（选了上级）审批时 lockSubject 锁不到上级客户行，通过事务里给上级写"新下级"站内信会因"本事务没锁这位客户"抛错、整个回滚。
-- lockSubject 在审批事务里不能先普通读（规则 15），所以在这里把还开着的单补上 parentCustomer（上级节点的客户）和 parentIb（申请单当前的拟定上级）。
-- 只补 IB_APPLY、还开着（待审核 / 已领取 / 挂起中，挂起的解挂后还能通过）、payload 里没有 parentCustomer 的；已经有的不动，可以重复跑。
-- 申请单没选上级、或上级节点查不到（JOIN 不上）的不写。
UPDATE approval a
  JOIN ib_application x ON x.order_no = a.ref_id
  JOIN ib_node n ON n.id = x.parent_ib_id
SET a.payload_json = JSON_SET(a.payload_json, '$.parentCustomer', n.customer_id, '$.parentIb', x.parent_ib_id)
WHERE a.type = 'IB_APPLY'
  AND a.status IN ('PENDING', 'CLAIMED', 'SUSPENDED')
  AND a.payload_json IS NOT NULL
  AND JSON_CONTAINS_PATH(a.payload_json, 'one', '$.parentCustomer') = 0;
