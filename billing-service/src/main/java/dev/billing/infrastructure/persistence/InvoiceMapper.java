package dev.billing.infrastructure.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.billing.infrastructure.persistence.Rows.Invoice;
import org.apache.ibatis.annotations.Select;

public interface InvoiceMapper extends BaseMapper<Invoice> {
  @Select("SELECT subscription_id FROM invoices WHERE id=#{id}")
  String subscriptionIdOf(String id);

  @Select("SELECT * FROM invoices WHERE id=#{id} FOR UPDATE")
  Invoice lock(String id);

  @Select("SELECT * FROM invoices WHERE billing_key=#{key}")
  Invoice byBillingKey(String key);

  @Select("SELECT * FROM invoices WHERE billing_key=#{key} FOR UPDATE")
  Invoice lockByBillingKey(String key);

  @Select("SELECT COUNT(*) FROM invoices WHERE original_invoice_id=#{id} AND status<>'VOID'")
  long activeAdjustments(String id);
}
