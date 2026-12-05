# 本地运行与恢复

入口步骤见[README](../README.md)。Compose项目名`billing-demo`，只管理该项目容器；不要停止或删除其他项目。`docker compose down`会停止并移除项目容器/网络，具名数据库卷仍保留。再次启动复用历史数据。不要为了修业务错误删除数据库卷。

## 配置与诊断

应用通过环境变量配置 `DB_URL/DB_USER/DB_PASSWORD`、`NACOS_ADDR`、`NACOS_ENABLED`，Billing另有 `REDIS_HOST/REDIS_PORT`。Gateway默认宿主8080，Nacos控制台8848，可在`.env`以 `GATEWAY_PORT/NACOS_CONSOLE_PORT`调整。数据库各schema凭证由初始化SQL和compose环境保持一致；它们只在MySQL空数据卷首次初始化时建立。不要以为只改环境变量能更改已有库密码。

Billing的 `BILLING_SCHEDULER_ENABLED` 控制定时计费，默认true；`BILLING_SCHEDULER_DELAY_MS`默认60000。历史追赶每订阅每次最多120期；单次批量最多200个订阅。失败返回 `failures` 并记日志，其他订阅照常提交。更改套餐/取消若仍有超过120期欠账会409且整体回滚，先用计费运行接口分批追赶。

```bash
docker compose ps
docker compose logs --tail=100 billing-service
docker compose logs --tail=100 nacos
curl -fsS http://localhost:8080/actuator/health
```

Nacos配置示例在 `infra/nacos/customer-service.yaml`，发布/验证脚本通过实际Nacos3接口；应用读取`customer-service.yaml` DEFAULT_GROUP。修改配置后本版本采用重启应用使配置确定生效，不承诺所有参数动态刷新。Nacos不可用会影响注册/发现，已注册实例和客户端缓存的短暂存活行为依赖组件实现，不据此承诺零中断。

业务错误不要用数据库修改账单来绕过。503表示权威远程读取失败，使用原Idempotency-Key稍后重试；同键不同载荷409需检查客户端。确认账单不可作废，创建独立调整；DRAFT原单若有有效调整须先处理调整。

## 备份和恢复

本版本未提供自动备份调度。可停业务写入口后获取一致快照，示例在WSL/Linux执行；备份文件包含客户和账单信息，应保存在受控目录。

```bash
mkdir -p backups
docker compose stop gateway billing-service
docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot --single-transaction --routines --triggers --databases billing customer catalog' > backups/billing.sql
docker compose start billing-service gateway
```

恢复到**新的隔离验证环境**，先按初始化SQL建立对应schema和账号，再导入该备份；随后启动相同版本应用，检查Flyway history/checksum、订阅快照、周期唯一键、账单明细总额和人工抽样。不要向仍接受写入的当前库直接灌入备份，也不要在演示脚本自动恢复现有库。数据库恢复演练是否实际完成以[验证记录](verification.md)为准。

Redis只有目录缓存，可丢弃后经Catalog HTTP回源其MySQL；恢复业务事实依赖MySQL，不依赖Redis。Nacos配置保存于nacos-data卷，可用版本库中的配置示例重新发布。版本升级前备份，迁移只向前；回退应用需核对新结构与旧代码兼容，不能把删表当作回滚。已完成的本地隔离恢复结果见[恢复演练](recovery-verification.md)。

## 集成边界

Payment未来可按已确认账单ID查询应收金额，实际收款状态由Payment拥有。本期没有支付调用、Webhook或伪造成功响应。对外通知不实现。本地演示没有全租户鉴权和TLS，不作为公网生产发布声明。
