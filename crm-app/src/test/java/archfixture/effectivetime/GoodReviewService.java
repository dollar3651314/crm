package archfixture.effectivetime;

import app.crm.common.time.EffectiveTime;

/** B152 正例：经 EffectiveTime 取生效时刻，交给写段的仓库 */
public class GoodReviewService {
  private final EffectiveTime effective;
  private final SegmentRepo repo = new SegmentRepo();

  public GoodReviewService(EffectiveTime effective) {
    this.effective = effective;
  }

  public void apply(long ib, long plan, long oldId) {
    EffectiveTime.Stamp s = effective.forReview();
    repo.close(oldId, s.mt5Utc());
    repo.open(ib, plan, s.mt5Utc(), s.server(), s.offset(), s.crmAtUtc());
  }
}
