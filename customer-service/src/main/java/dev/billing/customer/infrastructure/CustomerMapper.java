package dev.billing.customer.infrastructure;

import dev.billing.customer.domain.Customer;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CustomerMapper {
  @Select("SELECT id, name, email, active FROM customer WHERE id = #{id}")
  Customer findById(String id);
}
