# 数据模型、约束与迁移

结构主定义是各应用 `src/main/resources/db/migration/` 下的 Flyway SQL。Billing 的当前结构见 [V1](../billing-service/src/main/resources/db/migration/V1__billing.sql)。不使用Hibernate，不自动同步生产表结构。数据库每服务独立账号与schema；同实例只是本地资源优化。

```mermaid
erDiagram
    subscriptions ||--|{ price_snapshots : versions
    subscriptions ||--o{ subscription_events : history
    subscriptions ||--o{ invoices : receivables
    invoices ||--|{ invoice_items : lines
    invoices ||--o{ invoice_adjustments : original
    invoices ||--o| invoice_adjustments : adjustment
    invoices ||--o| billing_executions : cycle
```

|表|事实与关键约束|
|---|---|
|subscriptions|客户账单资料副本、PENDING/ACTIVE/CANCELLED、原始anchor、下次账期索引/日期、取消边界；现有订阅全部写操作先锁该行|
|price_snapshots|套餐ID/版本/价格/月度周期/CNY/开通费/生效日；每订阅revision唯一且递增，历史补账按生效日+revision选有效价格|
|subscription_events|创建、激活、套餐变更、取消、账单确认/作废/调整的不可覆盖历史；快照关联保留前后版本|
|invoices|PERIODIC或ADJUSTMENT，应收总额与客户资料固化；周期billing_key唯一；调整original_invoice_id指向原单；status CHECK，半开区间CHECK|
|invoice_items|订阅、价格快照、明细类型、区间、单价、数量和金额；调整金额可负|
|invoice_adjustments|原单→独立调整单关系、类型、金额和原因；adjustment_invoice_id唯一|
|billing_executions|每订阅每period_start唯一，invoice_id唯一；与账单和nextBillingDate同事务成功|
|idempotency_records|大小写敏感128字符key唯一、SHA-256指纹、成功resourceId；声明/业务/结果同事务，不留失败占位|

账单周期唯一键为 `subscription UUID + ':' + ISO period start`，不会依赖应用层先查的结果。VOID周期账单保留这个键，避免作废后重复周期重开。必要历史错误在已确认单上用调整修正。

金额列按语义为DECIMAL(12,2)套餐价或DECIMAL(14,2)应收；数量DECIMAL(28,18)用于显示比例。核心比例计算以原始天数为准。时间审计使用UTC DATETIME(6)，业务区间使用DATE。每条请求固定业务日期，避免跨午夜把费用与区间分到两天。

写事务显式READ_COMMITTED。幂等key锁→订阅锁→账单锁的统一顺序防止竞争写和锁反转；确认/作废读取归属后获取订阅锁，再重读状态。READ_COMMITTED确保等待订阅锁后关联调整检查看到刚提交的数据。普通只读接口使用MySQL默认一致性视图。单服务事务不涉及跨服务数据库。

已确认不可变由应用层的封闭写入口与回归测试执行；数据库约束保证引用、类型、周期唯一等结构不变量。数据库管理员仍能直接改数据，因此生产运维须限制写权限；本项目不声称使用数据库触发器强制财务审计防篡改。

开发空库运行V1（Customer/Catalog另有V2示例种子）。后续任何已部署版本的修改新增V2/V3脚本，不能编辑已应用V1；Flyway checksum不匹配时应修复发布过程，不执行repair掩盖差异。脚本已通过真实MySQL8运行验证，恢复步骤见 [运行手册](operations.md)。
