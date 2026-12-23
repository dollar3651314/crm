-- 第 7 批 B7-6 证件密钥的"已知答案"校验样本（技术方案 13.6；迁移号按第 7 批任务书预排 V60，合并时按 staging 最大号续）。
-- 每个密钥版本一行：用这个版本加密一段不含客户信息的固定串（格式同证件号密文），再用 CRM_DOC_HMAC_KEY 算这段固定串的 HMAC。
-- crm-app 启动时给还没有样本的版本补一行（DocKeyCheck），并逐行校验；演练（crm restore --verify-only）只校验、不补，输出每个版本"通过 / 失败"。
CREATE TABLE doc_key_check (
  key_version    TINYINT UNSIGNED NOT NULL COMMENT '密钥版本（CRM_DOC_KEYS 里的 v<版本>）',
  sample_enc     VARBINARY(128)   NOT NULL COMMENT '这个版本加密的固定校验串（版本字节 + nonce + 密文和标签），不含客户信息',
  sample_hmac    CHAR(64)         NOT NULL COMMENT '固定校验串的 HMAC-SHA256（CRM_DOC_HMAC_KEY，十六进制）',
  created_at_utc DATETIME(3)      NOT NULL COMMENT '补样本的时刻',
  PRIMARY KEY (key_version)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '证件密钥校验样本（第 7 批 B7-6）';
