package dev.billing.catalog.infrastructure;

import dev.billing.catalog.domain.Plan;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PlanMapper {
  @Select(
      """
      SELECT id, name, version, currency, price, setup_fee, billing_period, active
      FROM catalog_plan WHERE id = #{id}
      """)
  Plan findCurrent(String id);
}
