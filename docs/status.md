# 当前交付状态

**2026-12-05，Billing 代码质量整改及本地全栈验收完成。** 初版基线为 `eabab38`。本轮拆分了订阅、换套餐、周期计费和账单管理，权威 HTTP 读取移到写事务外，账单写操作复用已锁订阅，接口显式定义请求与响应 DTO。改动、测试和交付取舍见[整改报告](review.md)。

交付分支为 [ecakeman/bill 的 main](https://github.com/ecakeman/bill/tree/main)。运行入口见 [README](../README.md)，验收入口见[验证记录](verification.md)。

主定义：`BG.md` 保存用户原文；`requirements.md` 定义行为和验收；`research.md` 保存 Kill Bill 源码及兼容性证据；`architecture.md` 解释边界与事务；`api.md` 定义交互；Flyway SQL 定义数据库；`verification.md` 保存实际执行证据。

已完成切片：

1. 需求/架构与核心领域算法：原始日锚点、比例计费、金额精度，46个纯领域测试通过。
2. 订阅创建→激活→账单：快照、Flyway、MySQL事务、幂等键和行锁，真实数据库验证通过。
3. 套餐变更→调整单→确认/作废→取消：原账单不可变、审计、并发旧快照、同日舍入闭环与午夜边界已修复并回归。
4. 服务协作：四应用经Nacos注册发现，Gateway/Feign调用正常；Nacos外置配置已实测读取。
5. Billing管理自己的Redis目录缓存，创建/变更只读Catalog权威价格；真实缓存旧价隔离、Redis故障回源和恢复通过。
6. 独立Review、标准源码Docker构建、7服务健康、业务冒烟、Customer/Catalog停止恢复、数据库隔离恢复与交付说明完成。

本轮运行 `bash scripts/mvn-docker.sh clean -Pintegration verify`，102 项测试全部通过。源码重建后的 7 个服务健康，升级前后的 9 份历史响应一致。停机重放、快照计费、Redis 恢复及 Nacos 配置读取结果见[平台记录](platform-verification.md)。13 张表的隔离恢复演练属于初版验收，记录见[恢复记录](recovery-verification.md)。

当前无阻断本地交付的待办。实施约定包括按自然日月度预付、原始日锚点、当期末取消、独立调整单及同日累计舍入；它们保留为工作约定，不冒充用户逐项确认的商业政策。对外发布、生产容量/安全、高可用与自动灾备不在本次已验证声明内；后续维护从具体缺口进入，不重做BG。
