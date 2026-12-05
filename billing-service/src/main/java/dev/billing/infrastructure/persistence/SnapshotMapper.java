package dev.billing.infrastructure.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.billing.infrastructure.persistence.Rows.PriceSnapshot;
import java.time.LocalDate;
import org.apache.ibatis.annotations.*;

public interface SnapshotMapper extends BaseMapper<PriceSnapshot> {
  @Select(
      "SELECT * FROM price_snapshots WHERE subscription_id=#{subscriptionId} AND"
          + " effective_date<=#{date} ORDER BY effective_date DESC,revision DESC LIMIT 1")
  PriceSnapshot at(@Param("subscriptionId") String subscriptionId, @Param("date") LocalDate date);

  @Select(
      "SELECT p.* FROM price_snapshots p JOIN subscription_events e ON e.old_snapshot_id=p.id WHERE"
          + " e.subscription_id=#{subscriptionId} AND e.event_type='PLAN_CHANGED' AND"
          + " e.effective_date=#{date} ORDER BY p.revision ASC LIMIT 1")
  PriceSnapshot dayBaseline(
      @Param("subscriptionId") String subscriptionId, @Param("date") LocalDate date);
}
