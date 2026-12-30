-- crm-proto-gap-2 H16（原型 mt5 › 产品）：MT5 产品列表加"合约大小"列，统计卡加"新增、有变化"。
-- contract_size：MT5 品种的 ContractSize（1 手是多少基础货币 / 盎司），每次同步覆盖；旧行等下一次同步补上，之前为空。
-- first_seen_at：这个品种第一次同步进来的时刻（镜像里一个品种都没有时的第一次建档不记，和"新增用户组"同一规矩）；旧行为空。
-- changed_at：最近一次同步发现说明、路径、小数位、合约大小有变化的时刻；从没变过为空。
ALTER TABLE mt_symbol ADD COLUMN contract_size DECIMAL(20,4) NULL COMMENT 'MT5 ContractSize（1 手的合约大小）；旧行等下一次同步补',
  ADD COLUMN first_seen_at DATETIME(3) NULL COMMENT '第一次同步进来的时刻（第一次建档不记）',
  ADD COLUMN changed_at DATETIME(3) NULL COMMENT '最近一次同步发现说明 / 路径 / 小数位 / 合约大小变了的时刻';
