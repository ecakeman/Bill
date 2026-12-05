# 最终全栈验证记录

2026-12-05 在 Ubuntu 24.04 / Docker Compose 环境，以最终源码重新构建四个 Java 应用镜像并启动。最终复核时间为 **2026-12-05 20:44:48（UTC+8）**。所有检查通过，七个服务保持运行且健康，可经 `http://localhost:8080` 演示。

机器可读证据保存在 [platform.json](evidence/platform.json)，包含实际业务 ID、故障请求耗时、缓存结果、服务状态、Nacos 注册信息及脚本 SHA-256。完整 Maven 测试结果由[主验证记录](verification.md)和 [tests.json](evidence/tests.json)记录；本文件只记录实际全栈验收。

## 实际执行命令

以下命令在项目根目录 `/home/sancho/workspace/projects/Bill` 执行。标准源码 Dockerfile 是本次构建入口；源码镜像构建使用已预热的 Maven 依赖缓存。

```bash
docker compose build > /tmp/bill-final-compose-build.log 2>&1
docker compose up -d --wait > /tmp/bill-final-compose-up.log 2>&1
python3 scripts/nacos-config.py verify > /tmp/bill-final-nacos-config.log
python3 scripts/compose-smoke.py > /tmp/bill-final-smoke.json
python3 scripts/compose-faults.py > /tmp/bill-final-faults.json
python3 scripts/compose-cache.py > /tmp/bill-final-cache.json
```

最后读取 `docker compose ps --format json`、Gateway `/actuator/health`、Customer `/actuator/info`，并通过 Nacos 容器内 `http://127.0.0.1:8848/nacos/v3/admin/ns/service/list` 查询 `DEFAULT_GROUP/public` 注册信息。汇总另外保存在 `/tmp/bill-final-platform.json`、`/tmp/bill-final-services.json` 和 `/tmp/bill-final-nacos.json`；持久证据以仓库内 JSON 为准。

## 构建、启动与注册

| 检查 | 实际结果 |
| --- | --- |
| `docker compose build` | 成功生成 billing-service、customer-service、catalog-service、gateway 四个最终镜像 |
| `docker compose up -d --wait` | 成功；七个服务全部通过容器健康检查 |
| Gateway 健康端点 | `status=UP` |
| Nacos 3.0.3 注册 | 四个应用各有一个健康实例 |
| Customer 外置配置 | `config.source=nacos`；本轮验证已发布的 `customer-service.yaml` 被新应用读取 |

最终服务状态为：billing-service、catalog-service、customer-service、gateway、mysql、nacos、redis 均为 `running / healthy`。MySQL 版本为 8.0.42，Redis 镜像为 7.4-alpine。外置配置证据直接覆盖 Customer 的实际读取；本轮未把它等同于所有应用的动态刷新验收。

## 业务与错误契约

`compose-smoke.py` 通过 Gateway 完成创建、激活、六个并发计费请求、确认、升级、降级、独立调整、取消与历史查询。新订阅价格快照为 99.00，首期月费与开通费合计 109.00；六个并发计费请求只产生一张原始账单。确认后的原账单与项目保持不变，升级与降级分别产生 100.00 和 -100.00 的独立调整，人工修正为 -3.00。最终该订阅有四张账单，重复计费不增加账单数量。

幂等请求复用原结果，同键不同内容返回 409；已确认账单作废返回 409。新增错误契约实测均通过：`limit=abc` 返回 `400 / INVALID_REQUEST`，未知 `/api` 资源返回 `404 / NOT_FOUND`，订阅资源不支持的 DELETE 返回 `405 / METHOD_NOT_ALLOWED`。PENDING 订阅取消后为 CANCELLED 且没有账单。

## Customer / Catalog 故障与恢复

`compose-faults.py` 分别停止 Catalog、Customer，每个依赖故障期间的四次创建请求均返回 `503 / DEPENDENCY_UNAVAILABLE`。Catalog 请求耗时依次为 2.137、2.128、1.131、0.023 秒；Customer 为 2.124、2.124、1.125、0.018 秒。快速失败路径与已有超时、重试、熔断策略一致。

两个依赖停止期间，已有订阅仍依据本地价格快照成功计费，首期总额 109.00，没有依赖远程默认价格。脚本在 `finally` 中恢复服务并等待健康，再用故障期间同一个幂等键成功创建，验证失败事务未占用成功结果、依赖恢复后能够继续处理。恢复验证产生的 PENDING 订阅立即取消。

## Billing 缓存、价格权威与 Redis 恢复

缓存由 **Billing** 持有。`GET /api/plans/{id}` 使用 cache-aside，Redis 键为 `billing:catalog:v1:plan_basic`，配置 TTL 为 300 秒。Catalog 的 current 接口提供金融操作的权威套餐数据。缓存验收的实际结果如下。

| 步骤 | 实际结果 |
| --- | --- |
| 清除缓存后浏览基础套餐 | 展示价格 99.00；Redis 写入同价，读取 TTL 为 299 秒 |
| 将该缓存 JSON 的价格设为 0.01 | 浏览接口返回 0.01，证明实际命中缓存 |
| 保持旧缓存并创建订阅 | 价格快照仍为权威价格 99.00 |
| 停止 Redis 后浏览 | 回源 Catalog 得到 99.00，请求耗时 0.620 秒 |
| Redis 停止期间健康与创建 | Billing `UP`，创建快照仍为 99.00 |
| 恢复 Redis 后再次浏览 | 缓存重新写入，TTL 为 299 秒；恢复检测耗时 0.527 秒 |
| 清理 | 两个验证用 PENDING 订阅均已取消且无账单；人为设置的缓存键已删除 |

首次执行在 Redis 容器已健康后立即断言缓存回填，观察到 TTL=-2：容器就绪和应用 Redis 客户端异步重连之间存在时间差。业务回源、价格隔离与健康检查当时均已通过。验收脚本因此在恢复阶段对只读浏览和 TTL 加入最多 60 秒的有界等待，随后完整重跑通过；应用代码没有为此修改。Redis 停止与恢复由 `finally` 保证，最终服务健康状态已再次检查。

旧缓存的金融隔离在本脚本中直接验证创建快照。换套餐使用权威读取的实现及规则测试见[架构](architecture.md)和[主验证记录](verification.md)，正常升级、降级已包含在本轮冒烟中。

本轮保留真实冒烟与故障验收的业务记录作为审计证据，未清空业务数据库。所有故障注入均已恢复，最终七个服务可继续演示。
