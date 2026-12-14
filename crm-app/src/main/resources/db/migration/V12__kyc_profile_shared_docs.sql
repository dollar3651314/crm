-- 第 2 批 B2（PR-③ 方案第 4 版 6.2 的 G5、G7、居住国家；8.2 的 D11）。
-- ① 这一版资料里的姓名、居住地址、手机、居住国家（G7；居住国家以前只校验不存）。NULL = B2 之前提交的旧版本（没收这些）。
--    姓名、地址、手机是个人信息：清理证件资料时要一起清（KycService.purgeCustomerDocs 置空）；回滚到 B2 之前的旧镜像时旧代码不认识这三列，
--    回滚期间不执行清理，要清先升回新镜像（项目地图"回滚：第 2 批 B2"）。
ALTER TABLE kyc_application
  ADD COLUMN full_name VARCHAR(100) NULL COMMENT '姓名（与证件一致，G7）；清理证件资料时置空',
  ADD COLUMN address VARCHAR(255) NULL COMMENT '居住地址（G7）；清理证件资料时置空',
  ADD COLUMN phone VARCHAR(32) NULL COMMENT '手机（G7）；清理证件资料时置空',
  ADD COLUMN residence_country CHAR(2) NULL COMMENT '居住国家（这一版填的）；审核通过时回写 customer.country_code';

-- ② 证件文件被清理的时刻（D11 ①：只按客户整体清理，不按版本删）。清理后文件已从磁盘删掉，这一行留着记"传过什么"。
ALTER TABLE kyc_doc ADD COLUMN purged_at DATETIME(3) NULL COMMENT '清理证件资料的时刻；非空 = 磁盘上的文件已删';

-- ③ 每一版用到哪些文件（G5 补件、D11 共用文件）：补件时没被驳回的项不重传，新版本直接指向上一版那一份文件（同一行 kyc_doc、同一个加密文件），
--    不复制、不重新加密。kyc_doc 一行对应磁盘上一个文件，kyc_doc.application_id 是"第一次传它的那一版"。
CREATE TABLE kyc_doc_use (
  application_id BIGINT UNSIGNED NOT NULL,
  kind           VARCHAR(24)     NOT NULL COMMENT '这一版里这个文件当哪一项用（ID_FRONT / ID_BACK / PASSPORT / SELFIE / ADDRESS_PROOF）',
  doc_id         BIGINT UNSIGNED NOT NULL,
  PRIMARY KEY (application_id, kind),
  KEY idx_kyc_doc_use_doc (doc_id),
  CONSTRAINT fk_kyc_doc_use_application FOREIGN KEY (application_id) REFERENCES kyc_application (id),
  CONSTRAINT fk_kyc_doc_use_doc FOREIGN KEY (doc_id) REFERENCES kyc_doc (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '每一版认证资料用到的文件（补件共用上一版的文件，D11）';

-- B2 之前的每个文件都只属于上传它的那一版
INSERT INTO kyc_doc_use (application_id, kind, doc_id) SELECT application_id, kind, id FROM kyc_doc;
