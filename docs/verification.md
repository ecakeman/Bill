# 验证与交付证据

验证日期：2026-12-05（UTC+08:00）。环境：Windows宿主的WSL Ubuntu 24.04，Docker Engine 29.6.1 / Compose 5.2.0；容器内Java21/Maven3.9；MySQL8.0.42、Redis7.4、Nacos3.0.3。所有结果针对本地演示环境，不作为生产容量承诺。

## 最终自动化构建

```bash
bash scripts/mvn-docker.sh clean -Pintegration verify
```

本轮完整构建于 2026-12-05 22:11:31（UTC+8）结束，**BUILD SUCCESS，101 项测试全部通过，0 失败、0 错误、0 跳过**。基线 `eabab38` 的 82 项全部保留。19 项新增测试包括 10 项 MySQL 并发与事务回归、5 项 HTTP 字段与类型契约测试、4 项错误映射。原始 XML 位于各模块的 `target/surefire-reports` 和 `target/failsafe-reports`。各组统计见 [tests.json](evidence/tests.json)。

|测试组|数量|实际证明的边界|
|---|---:|---|
|BillingCalendarTest|24|原始日锚点、月底、闰年、跨年、半开区间及非法日期|
|MoneyTest|9|BigDecimal分精度、正负舍入、单价与数量、一次性费用|
|ProrationTest|13|真实账期天数、剩余日、正负差额、边界与最终舍入|
|ReferenceGatewayTest|4|真实本地HTTP socket验证Feign读取超时、最多2次尝试、404不重试和熔断停止发请求|
|CustomerServiceTest|2|轻量查询成功/不存在|
|CatalogServiceTest|3|权威目录查询、浏览、无数据拒绝|
|BillingIntegrationIT|30|真实 MySQL 迁移、旧指纹重放、双请求最终占键、事务外远程读、回滚、价格历史、订阅与账单锁竞争、只确认一次、取消及分页|
|BillingApiContractTest|5|MockMvc 验证订阅、价格快照、事件、账单、明细、调整、套餐目录和计费批次 JSON，并检查控制器和响应类型边界|
|ApiErrorsTest|4|MockMvc 验证锁竞争、重复键、数据库完整性异常和未预期系统异常的状态及错误码|
|CatalogReadCacheIT|5|真实Redis命中/TTL/删除回源/坏值/暂停后回源、权威读取绕过展示缓存|
|CatalogInfrastructureIT|2|真实MySQL迁移、种子、目录变更及当前版本读取|

Billing集成测试在数据库中实际验证：同订阅同账期只产生一张账单和执行记录；失败事务不消耗幂等键；已确认原账单行及明细保持原值；换套餐与作废竞争时等待锁后能看到刚提交的调整；289期历史可分200+89条读取。跨午夜使用受控Clock，同日99→299→199→99净调整为0.00；500字作废理由正常保留。

MySQL集成测试的Customer/Catalog和时钟采用明确测试替身，Redis测试的远程目录响应也是夹具。真实跨服务链路由下一节的Compose运行独立证明。

## 完整运行与故障

标准源码镜像、Nacos 注册及配置、Gateway/Feign 业务链路、依赖停机恢复和 Billing 的 Redis 缓存验收全部通过。升级前后通过 Gateway 读取同一笔订阅，对照订阅、账单列表、4 张账单详情、套餐、两次旧键重放共 9 份响应。规范化 JSON 的字段、数组顺序、空值、金额精度和时间均一致。两次 SHA-256 及逐项结果见[平台验证记录](platform-verification.md)。

把 Redis 展示价设为 0.01 元时，创建快照使用 Catalog 的 99.00 元。Redis 停机后目录回源 99.00 元，Billing 健康检查返回 `UP`，创建仍成功。Redis 恢复后缓存 TTL 实测 299 秒。分别停止 Catalog 和 Customer 时，各 4 次全新创建尝试均返回 503，已成功的创建与换套餐按原键重放成功，更换载荷返回 409。在每个依赖停机期间激活的新订阅均按本地快照首次开出 109.00 元。恢复后用原失败请求的同一键创建成功。

验收脚本均可重放，使用独立业务请求键，数据保留在本地演示库：

```bash
docker compose up -d --build --wait
python3 scripts/nacos-config.py verify
python3 scripts/compose-smoke.py
python3 scripts/compose-faults.py
python3 scripts/compose-cache.py
```

配置验证需此前执行过 `nacos-config.py publish` 并重启Customer（完整首次启动顺序见README）。fault/cache脚本仅停止本Compose受测服务，并在finally里恢复；它们不是可在真实用户运行环境无条件执行的生产探针。

## 恢复与结构

[隔离恢复演练](recovery-verification.md)已完成：三个schema、13张表的行数与按主键排序内容SHA-256全部一致；5条Flyway记录、账单明细合计、订阅/快照与调整关系均一致；四类重复键被MySQL实际拒绝。源库全程不变，临时恢复容器已清理；非敏感证据在 [recovery.json](evidence/recovery.json)。临时含数据备份已被clean清理。

此演练针对数据库逻辑恢复，没有把应用切到恢复库，也未做生产数据规模的RPO/RTO验证。Redis无需承担账务恢复事实。

## 发现与修复

见 [独立Review](review.md)。修复覆盖旧MVCC读快照、开始日取消竞争、审计字段边界、午夜日期一致性、循环套餐变更舍入差、历史分页。运行中还修正Docker29 API兼容、Resilience4j BOM混版及非root Nacos客户端日志目录权限，最终构建和运行重新验证。

实际读取最终可执行jar的依赖，确认所有Resilience4j组件统一2.3.0，Boot/Cloud/Alibaba/Nacos版本与所选组合一致。组件兼容的官方依据和Kill Bill固定commit见 [调研记录](research.md)；没有声称运行过Kill Bill本体测试。

## 保留边界

未进行公开发布、生产压测、安全渗透、MySQL主从/高可用、跨版本数据库迁移、自动备份调度或完整灾难恢复切换。未实现BG排除的支付、通知、税务、用量、多币种、权限平台和Kubernetes。确认账单不可变由应用写入口和测试执行，数据库管理员具有直接写权限时仍能改表。

创建和换套餐从本次成功的 Catalog 读取中固定版本和价格。同键并发时允许重复只读请求，MySQL 事务决定唯一成功资源。这里验证了本地演示规模下的行为与锁竞争，生产负载下的吞吐和尾延迟仍待单独测量。
