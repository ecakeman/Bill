# Billing 整改后的全栈验收

2026-12-05 在本地 Compose 环境用源码重建四个应用镜像，沿用原有 MySQL、Redis 和 Nacos 数据卷。22:27:03（UTC+8）复核时，四个应用和三个基础服务全部健康。实际运行命令、业务 ID、故障响应、脚本 SHA-256 和健康检查结果收录在 [平台证据](evidence/platform.json)。

```bash
docker compose up -d --build --wait
python3 scripts/nacos-config.py verify
python3 scripts/compose-smoke.py
python3 scripts/compose-faults.py
python3 scripts/compose-cache.py
```

## 用已有订阅验证升级兼容

升级前在基线 `eabab38` 上通过 Gateway 读取同一订阅的详情、账单列表、套餐目录和四张账单详情，再用数据库中已成功的创建键和换套餐键重放原请求。升级后、运行新业务冒烟前，再次采集这九份响应。比较保留字段名、数组顺序、金额值和小数位、`null` 与审计时间，对 JSON 对象的键排序。

前后两次的 SHA-256 均为 `54b074c9dbf0c90b53cc22604dd802c08973cbea8d5334573479891b0777cb81`。旧创建键读回原订阅，旧换套餐键读回原调整单。对照摘要保存在平台证据的 `historicalApiCompatibility`。

## 新订阅与故障恢复

| 场景 | 实测结果 |
| --- | --- |
| 服务发现与配置 | Nacos `public/DEFAULT_GROUP` 中 Billing、Gateway、Customer、Catalog 各有 1 个健康实例。Customer `/actuator/info` 返回 `config.source=nacos`，Gateway `/actuator/health` 返回 `UP`。 |
| 并发计费 | 新建订阅的权威月价为 99.00 元。6 个并发计费请求只生成一张首期原单，含 10.00 元开通费，共 109.00 元。 |
| 调整与取消 | 升级、降级、人工调整分别生成 +100.00、−100.00、−3.00 元的独立调整单。确认后的原单和明细保持原值，重跑后仍共 4 张账单。已开始订阅安排期末取消，待激活订阅可直接取消。 |
| 错误响应 | 非法分页返回 `400 / INVALID_REQUEST`，未知资源返回 `404 / NOT_FOUND`，不支持的方法返回 `405 / METHOD_NOT_ALLOWED`。尝试作废已确认账单返回 409。 |
| Catalog 停机 | 4 次新建均返回 `503 / DEPENDENCY_UNAVAILABLE`。已完成的创建与换套餐键均重放成功，同键更换载荷返回 409。使用新键换套餐时，不存在的订阅返回 404，待激活订阅返回 409。 |
| Customer 停机 | 4 次新建均返回 `503 / DEPENDENCY_UNAVAILABLE`。已完成的创建与换套餐仍可重放，同键更换载荷返回 409。各次请求耗时保存在平台证据的 `faults` 字段。 |
| 依赖恢复 | 两次故障期间，已保存快照的订阅均成功生成 109.00 元首期账单。依赖分别恢复后，用刚刚失败的创建键重试成功。 |
| Redis 旧价 | 基础套餐首查回填 99.00 元，TTL 实测 299 秒。将展示价改为 0.01 元后浏览返回 0.01 元，新订阅的权威价格快照仍为 99.00 元。 |
| Redis 停机和恢复 | 浏览经 Catalog 回源，0.619 秒返回 99.00 元。Billing 健康检查为 `UP`，创建快照为 99.00 元。Redis 恢复后，0.551 秒检测到重新回填，TTL 为 299 秒。脚本取消了两个验证订阅并删除测试缓存键。 |

最后通过 `docker compose ps --format json` 核对 `billing-service`、`customer-service`、`catalog-service`、`gateway`、`mysql`、`redis`、`nacos` 全部为 `running / healthy`。事务边界、锁等待和回滚的真实 MySQL 检查见 [Maven 验证记录](verification.md)。
