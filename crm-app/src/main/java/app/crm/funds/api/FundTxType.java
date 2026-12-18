package app.crm.funds.api;

import app.crm.common.docno.DocNo;

/**
 * 资金单类型（技术方案 5.1、说明书 30 第 3 节）。本批实现入金、钱包→MT5、MT5→钱包、互转父单 / 子单；
 * 其余类型先留枚举，{@link FundTxService} 收到会拒绝（400 TYPE_NOT_SUPPORTED）。
 */
public enum FundTxType {
  DEPOSIT(DocNo.Type.DEP, true),
  WITHDRAW(DocNo.Type.WDR, false),
  WALLET_TO_MT5(DocNo.Type.W2M, true),
  MT5_TO_WALLET(DocNo.Type.M2W, true),
  TRANSFER_PARENT(DocNo.Type.TRF, true),
  TRANSFER_CHILD(DocNo.Type.TRF, true),
  ADJUSTMENT(DocNo.Type.ADJ, false),
  MT5_BALANCE(DocNo.Type.MTA, false),
  COMMISSION_IN(DocNo.Type.COM, false),
  COMMISSION_WITHDRAW(DocNo.Type.CWD, false);

  private final DocNo.Type docNoType;
  private final boolean implemented;

  FundTxType(DocNo.Type docNoType, boolean implemented) {
    this.docNoType = docNoType;
    this.implemented = implemented;
  }

  public DocNo.Type docNoType() {
    return docNoType;
  }

  public boolean implemented() {
    return implemented;
  }
}
