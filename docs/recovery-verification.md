# MySQL 备份与隔离恢复实测

结果：**通过**。2026-12-05 20:23:49—20:25:32（UTC+08:00）从当前 `billing-demo` 的 MySQL 8.0.42 获取三个业务 schema 的一致逻辑备份，恢复到新建的独立 MySQL 8.0.42 容器。13 张表的行数及内容 SHA-256 全部相同，账单金额与关联、Flyway 历史和关键唯一约束检查通过。恢复目标从未指向现有 Compose 数据卷。

这是一次数据库级恢复演练。没有把业务应用切换到恢复库，也没有执行恢复后 Gateway 全链路；应用端到端证据单独见 [验证记录](verification.md)。本次规模为演示数据，不据此次用时承诺生产 RPO/RTO。

## 环境与边界

- 源：当前 `billing-demo` MySQL，仅导出 `billing`、`customer`、`catalog`。不导出 MySQL 系统库、数据库用户或授权。
- 备份当时写入项目 `target/backup.sql`，50,142 字节，权限 `0600`，由已有 `**/target/` 规则忽略。演练成功后该临时文件已随 Maven clean 清理，不作为交付附件保留。文档不复制客户姓名、邮箱或密码。
- 备份 SHA-256：`3d8083df725034db4672c5141fbc8a06c48f74275f0fbd01ea56f4625375f946`。
- 目标：`billing-recovery-check-de166ff1`，任务标签 `billing.recovery-run=de166ff1-593e-4b0c-8b4c-5d9c81ca608b`；无宿主端口、无网络连接，使用临时内存数据目录及临时随机数据库凭证。
- 清理：在 `finally` 中核对容器 ID、名称和任务标签后，只删除本次创建的目标容器。再次查询任务标签未发现残留容器。
- 运行期间没有停止、删除或写入源数据库。备份前、备份后及演练完成后的源库表内容摘要一致；完成后七个 Compose 服务仍为 healthy。

本次源库无同时发生的业务写入；这一点来自三次摘要比较。`--single-transaction` 提供 InnoDB 一致性备份，但摘要比较方法本身不能替代真实高写入负载下的恢复演练。运行手册中暂停业务入口后备份的方法仍适用于需要固定核对基线的操作。

## 实际步骤

1. 从源库读取 schema/table 清单；对每张表按主键稳定排序，记录 `COUNT(*)` 和查询结果 SHA-256。
2. 使用容器内部已有环境变量设置 `MYSQL_PWD`，执行下列命令。密钥没有进入日志或报告。

```bash
mkdir -p target
docker compose exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot \
   --single-transaction --routines --triggers --no-tablespaces \
   --set-gtid-purged=OFF --databases billing customer catalog' \
  > target/backup.sql
chmod 600 target/backup.sql
```

3. 重新计算源库摘要，确认备份期间数据未变。
4. 新建隔离目标，等待其最终 MySQL 服务通过 TCP 就绪检查，再使用目标自身临时凭证导入备份。
5. 对恢复后的 13 张表再次按相同主键排序计算摘要，并与源库基线逐表比较。
6. 检查迁移历史、金额一致性、关联完整性；在恢复库的可回滚事务中尝试插入重复业务键，验证唯一约束实际拒绝。
7. 再次核对恢复表摘要，确认探针没有留下数据；核对源库摘要与 Compose 健康状态，清理临时目标。

非敏感运行证据已从执行时读回的记录保存到 [recovery.json](evidence/recovery.json)，包含各表行数及 SHA-256、迁移校验和与约束结果。临时执行脚本、原始结果和 SQL 备份已随 Maven clean 清理，无需依赖已删除文件阅读本报告。日常备份及恢复边界见 [运行手册](operations.md)。

## 数据与金额结果

| 表 | 源库行数 | 恢复行数 | 按主键排序内容 SHA-256 |
|---|---:|---:|---|
| billing.subscriptions | 11 | 11 | 一致 |
| billing.price_snapshots | 17 | 17 | 一致 |
| billing.subscription_events | 42 | 42 | 一致 |
| billing.invoices | 14 | 14 | 一致 |
| billing.invoice_items | 19 | 19 | 一致 |
| billing.invoice_adjustments | 9 | 9 | 一致 |
| billing.billing_executions | 5 | 5 | 一致 |
| billing.idempotency_records | 20 | 20 | 一致 |
| billing.flyway_schema_history | 1 | 1 | 一致 |
| customer.customer | 1 | 1 | 一致 |
| customer.flyway_schema_history | 2 | 2 | 一致 |
| catalog.catalog_plan | 2 | 2 | 一致 |
| catalog.flyway_schema_history | 2 | 2 | 一致 |

账单分组统计在源和恢复库一致：

| 账单类型 | 状态 | 数量 | 合计（CNY） |
|---|---|---:|---:|
| PERIODIC | CONFIRMED | 3 | 327.00 |
| PERIODIC | DRAFT | 2 | 218.00 |
| ADJUSTMENT | CONFIRMED | 3 | 300.00 |
| ADJUSTMENT | DRAFT | 6 | -309.00 |

逐账单检查 `SUM(invoice_items.amount) = invoices.total`，不匹配数量为 **0**。检查订阅当前快照存在且属于自身、计费执行记录与账单订阅及区间一致、调整关系同时指向原单和独立调整单且金额一致，不匹配数量均为 **0**。

## 迁移与约束结果

| schema | Flyway 版本/脚本 | 已恢复 checksum | success |
|---|---|---:|---:|
| billing | V1__billing.sql | -147937539 | 1 |
| customer | V1__customer.sql | -163831569 | 1 |
| customer | V2__demo_customer.sql | 70394328 | 1 |
| catalog | V1__catalog.sql | 1467455611 | 1 |
| catalog | V2__demo_plans.sql | -944531877 | 1 |

迁移历史的版本、脚本、checksum、成功状态和整表内容均与源库一致。本次读取恢复后的 Flyway history，没有另外启动应用执行 `Flyway validate`；最终应用版本的迁移验证由集成测试与 Compose 启动记录提供。

以下探针只在恢复库执行，每个都开启独立事务并要求回滚/连接关闭后无残留：

| 探针 | 实际结果 |
|---|---|
| 新 ID、已有周期 `billing_key` 的账单 | MySQL `ERROR 1062`，重复键拒绝 |
| 新 ID、未占用调整单 ID、已有 `(subscription_id, period_start)` 的执行记录 | MySQL `ERROR 1062`，重复周期拒绝 |
| 新快照 ID、已有 `(subscription_id, revision)` | MySQL `ERROR 1062`，重复快照版本拒绝 |
| 已有 `idempotency_key` | MySQL `ERROR 1062`，重复请求键拒绝 |

探针后再次计算 13 张表摘要，全部与导入后相同。此次结果支持“逻辑备份保留业务数据、迁移记录和所测结构约束，并可导入同版本空实例”；不扩展为跨版本升级、应用切换、时间点恢复或灾难恢复体系已经完成。
