# 当前交付状态

目标：按用户给定 BG 连续完成需求、Kill Bill 研究、设计、实现、Review、真实组件验证和本地交付。用户已明确“一次性走完”，阶段检查在本轮内完成，不逐步索取审批。

当前：**本地完整实现与交付验收完成（2026-12-05）**。工作区从空目录建立；按需求、固定源码调研、架构/契约、实现、独立Review、真实组件与Compose联调、故障及隔离恢复依次完成。入口为[README](../README.md)，证据主定义为[验证记录](verification.md)。

代码交付分支为 [ecakeman/bill 的 main](https://github.com/ecakeman/bill/tree/main)。按工程骨架、领域规则、平台服务、计费服务、部署脚本、项目文档六部分组织独立提交；测试随对应实现提交。构建产物、参考源码、本地工具、日志及本地环境配置不入库。

主定义：`BG.md` 保存用户原文；`requirements.md` 定义行为和验收；`research.md` 保存 Kill Bill 源码及兼容性证据；`architecture.md` 解释边界与事务；`api.md` 定义交互；Flyway SQL 定义数据库；`verification.md` 保存实际执行证据。

已完成切片：

1. 需求/架构与核心领域算法：原始日锚点、比例计费、金额精度，46个纯领域测试通过。
2. 订阅创建→激活→账单：快照、Flyway、MySQL事务、幂等键和行锁，真实数据库验证通过。
3. 套餐变更→调整单→确认/作废→取消：原账单不可变、审计、并发旧快照、同日舍入闭环与午夜边界已修复并回归。
4. 服务协作：四应用经Nacos注册发现，Gateway/Feign调用正常；Nacos外置配置已实测读取。
5. Billing管理自己的Redis目录缓存，创建/变更只读Catalog权威价格；真实缓存旧价隔离、Redis故障回源和恢复通过。
6. 独立Review、标准源码Docker构建、7服务健康、业务冒烟、Customer/Catalog停止恢复、数据库隔离恢复与交付说明完成。

最终干净构建：`bash scripts/mvn-docker.sh clean -Pintegration verify`，82测试、0失败/错误/跳过。HTTP验收见[平台记录](platform-verification.md)，13张表的隔离恢复见[恢复记录](recovery-verification.md)。运行环境保留，可直接演示；未来修改后按验证记录重跑受影响检查。

当前无阻断本地交付的待办。实施约定包括按自然日月度预付、原始日锚点、当期末取消、独立调整单及同日累计舍入；它们保留为工作约定，不冒充用户逐项确认的商业政策。对外发布、生产容量/安全、高可用与自动灾备不在本次已验证声明内；后续维护从具体缺口进入，不重做BG。
