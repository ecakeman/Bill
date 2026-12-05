package dev.billing.infrastructure.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.billing.infrastructure.persistence.Rows.Subscription;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.*;

public interface SubscriptionMapper extends BaseMapper<Subscription> {
  @Select("SELECT * FROM subscriptions WHERE id=#{id} FOR UPDATE")
  Subscription lock(String id);

  @Select(
      "SELECT id FROM subscriptions WHERE status='ACTIVE' AND (next_billing_date <= #{through} OR"
          + " cancel_effective_date <= #{through}) ORDER BY next_billing_date,id LIMIT #{limit}")
  List<String> due(@Param("through") LocalDate through, @Param("limit") int limit);
}
