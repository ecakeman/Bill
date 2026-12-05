package dev.billing.infrastructure.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.billing.infrastructure.persistence.Rows.Idempotency;
import org.apache.ibatis.annotations.*;

public interface IdempotencyMapper extends BaseMapper<Idempotency> {
  @Insert(
      "INSERT INTO idempotency_records(idempotency_key,request_hash,created_at)"
          + " VALUES(#{key},#{hash},UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE"
          + " idempotency_key=idempotency_key")
  void reserve(@Param("key") String key, @Param("hash") String hash);

  @Select("SELECT * FROM idempotency_records WHERE idempotency_key=#{key} FOR UPDATE")
  Idempotency lock(String key);
}
