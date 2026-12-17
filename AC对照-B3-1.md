# B3-1 AC 对照

| AC | 用例 | 说明 |
|---|---|---|
| AC-04-02 | `DepositAddressDbTest#kycRequired`、`web/portal/src/pages/DepositPage.test.tsx`、`e2e/tests/b3-1-deposit.spec.ts` | 未认证：后端 409 不给地址；门户 `/deposit` 不给地址（真界面 e2e 里客户是已认证的，覆盖正面） |
| AC-04-03（开关部分） | `DepositAddressDbTest#switchHidesAddress`、`web/admin/src/pages/MtPage.test.tsx`、`e2e/tests/b3-1-deposit.spec.ts` | 后台开关在「设置 › 应急开关」第三行「入金」；回调入账部分归 B3-3（`outsource/b3-3-callback`） |
| AC-04-04 | `DepositAddressDbTest#providerErrorThenRecover`、`e2e/tests/b3-1-deposit.spec.ts` | 后端 502 + 恢复；真界面上关掉再打开地址不变 |

契约测试 A：按现有 22 条验收（没有新版，`read` 已在接口里），用例是 `crm-app/src/test/java/app/crm/payment/WalletOps*ContractTest.java`。
