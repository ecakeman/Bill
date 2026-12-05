package dev.billing.infrastructure.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.billing.infrastructure.persistence.Rows.InvoiceAdjustment;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.ibatis.annotations.*;

public interface AdjustmentMapper extends BaseMapper<InvoiceAdjustment> {
  @Select(
      "SELECT COALESCE(SUM(a.amount),0) FROM invoice_adjustments a JOIN invoices i ON"
          + " i.id=a.adjustment_invoice_id WHERE a.original_invoice_id=#{originalId} AND"
          + " a.adjustment_type='PRORATION' AND i.period_start=#{date} AND i.status<>'VOID'")
  BigDecimal dailyProrationTotal(
      @Param("originalId") String originalId, @Param("date") LocalDate date);
}
