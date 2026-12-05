# 架构、数据归属与运行设计

本项目交付一个完整的 Billing Service，并用轻量 Customer/Catalog 和 Gateway 验证真实微服务协作。范围和业务规则以 [BG](BG.md)、[需求与验收](requirements.md) 为准；字段和约束以各服务 `src/main/resources/db/migration/` 的 Flyway SQL 为准；接口以 [API 文档](api.md) 为准。本文说明这些规则如何由模块、事务和运行环境共同落实，不复制第二套字段定义。实际通过哪些检查，以 [验证记录](verification.md) 为准。

## 1. 模块与依赖

```mermaid
flowchart LR
    caller[本机 API 调用者] --> gateway[Gateway]
    gateway -->|lb://billing-service| billing[Billing Service]
    billing -->|OpenFeign 只读 HTTP| customer[Customer Service]
    billing -->|OpenFeign 权威当前价格| catalog[Catalog Service]
    billing --> domain[billing-domain 纯 Java 规则]
    billing --> bdb[(billing schema)]
    customer --> cdb[(customer schema)]
    catalog --> pdb[(catalog schema)]
    billing --> cache[(Redis 目录缓存)]
    nacos[Nacos 注册发现与配置] -.-> gateway
    nacos -.-> billing
    nacos -.-> customer
    nacos -.-> catalog
```

| 模块 | 负责的事实与能力 | 依赖边界 |
|---|---|---|
| `billing-domain` | 月度账期、金额精度、比例计费、一次性费用 | 只依赖 JDK；不依赖 Spring、数据库或 HTTP |
| `billing-service` | 订阅及历史快照、计费执行、应收账单及调整、幂等记录、只读套餐缓存 | 独立 MySQL schema及Redis键空间；通过客户端封装调用 Customer/Catalog |
| `customer-service` | 演示客户基本资料及活跃状态 | 只访问自己的 schema；提供必要只读接口 |
| `catalog-service` | 当前有效套餐、月价、开通费、版本 | 仅自有 MySQL；提供权威只读接口 |
| `gateway` | 统一 `/api/**` 路由、服务发现、入口超时 | 不持有业务表，不执行计费规则 |

这些是四个独立应用加一个普通 Java 模块。使用一个 MySQL 进程和三个独立 schema 以控制本地资源；各应用使用只获授权访问自身 schema 的数据库用户。Billing 无 Customer/Catalog 数据库凭证，不能跨库联表。Redis 由Billing管理，用于高频套餐目录查询，miss通过Catalog权威HTTP接口回源其MySQL；Billing 的计费事实仍是自身数据库中的价格快照。

Payment 仅是下游语义边界：确认账单表示应收金额固定，后续支付服务可以按已确认账单开展收款。本期没有支付客户端、假支付成功状态、消息队列或通知服务。

## 2. 代码分层

HTTP 层用 `Requests` 中的 record 校验输入，再转换成应用层命令。持久化 Mapper 返回的 `Rows` 在 `BillingViews` 中手动投影为应用视图。Controller 使用 `Responses` 构造公开的 JSON 包装、明细和分页条目。套餐展示查询也经过应用视图到 `PlanResponse` 的转换。外部字段和既有 JSON 结构见 [API 文档](api.md)。

| Billing 应用服务 | 用例与协作 |
|---|---|
| `SubscriptionApplicationService` | 创建时获取客户资料和权威价格，初始化订阅、首个快照和事件。查询、激活、取消使用同一份订阅记录。生效中的取消先补齐当前账期，再写入取消边界。 |
| `PlanChangeApplicationService` | 取得权威价格版本后锁定订阅，校验状态，调用周期计费补账。根据原价、同日累计调整和剩余天数决定差额，再追加价格快照、关联调整和事件。 |
| `BillingApplicationService` | 获取到期待计费订阅，按原始日锚点选取账期和历史快照，委托账单服务写入周期账单与明细，随后写执行记录并推进游标。`BillingScheduler` 触发 `BillingRunner`，后者逐订阅调用、隔离失败。 |
| `InvoiceApplicationService` | 查询账单和分页摘要，确认、作废、人工调整。统一构造周期账单、比例调整单及明细，维护关联和账单状态约束。 |

`CatalogQueryService` 使用 Billing 管理的 Redis 展示缓存。四个写业务服务共享的订阅锁、快照和事件读写集中在 `SubscriptionRecords`。`IdempotentReferenceWrite` 为创建与换套餐安排幂等检查、权威资料读取和本地写事务。

`billing-domain` 中的规则入口是 `BillingCalendar`、`Money`、`Proration`、`OneTimeFee`。无需引入通用规则引擎、聚合框架或只有一份实现的多层接口。状态变更与数据一致性需要数据库，因此由 Billing 应用服务协调。

每个应用独立配置 Spring Boot、注册名称、端口、数据库连接和迁移；依赖版本集中在根 `pom.xml`。兼容性来源和 Kill Bill 的具体借鉴/简化见 [调研说明](research.md)。

## 3. 业务时间与快照

业务日期使用 `LocalDate`，运行日按 `Asia/Shanghai` 解释。账期采用 `[start,end)`；审计时间用于排序与追溯，不把跨时区小时差引入按自然日计费。

每个周期边界从创建时的原始起始日独立计算：`anchor.plusMonths(index)`。例如 1 月 31 日订阅的边界为 1/31、2/28、3/31；1 月 30 日订阅的边界为 1/30、2/28、3/30。2 月 28 日创建则保持 28 日锚点。这是原始日锚点策略，不将每个月最后一天自动视作月底锚点。

创建订阅时，Billing 保存客户基本信息和 Catalog `/current` 返回的价格版本、月价、开通费、币种、账期。套餐变更也以远程查询实际取得的版本作为本次事务输入。即便 Catalog 在查询结束与 Billing 提交之间再次改价，这份输入仍随有效日期写入新快照。历史账单沿明细中的 `snapshotId` 追溯定价依据。补账按账期开始时有效的快照取价，同日的多次变更按单订阅递增的 `revision` 选择最新版本。

套餐变更的当前周期差额由旧价与新价、剩余自然日和本期总天数求得。先精确相乘，最后除法按人民币分 `HALF_UP` 舍入。新旧套餐开通费不参加换套餐差额；开通费只在订阅第一个周期作为独立明细收取。

同一天多次变更时，应用层保留当天第一次变更前的价格作为基准，先计算“最终目标价相对基准”的已舍入总差额，再减去当天已经开出的有效比例调整净额。这使 99→299→199→99 的回圈净额恰好为零，不因每一步单独舍入产生分钱差。原有调整单保持不可变，累计舍入差由本次新增调整体现；单次明细中的比例数量仅供解释，最终 `amount` 是应收事实。变更和取消在取得订阅锁后捕获一次业务日期，跨午夜也不会在同一事务中混用两个日期。

## 4. Billing 数据关系

```mermaid
erDiagram
    SUBSCRIPTIONS ||--o{ PRICE_SNAPSHOTS : preserves
    SUBSCRIPTIONS ||--o{ SUBSCRIPTION_EVENTS : records
    SUBSCRIPTIONS ||--o{ INVOICES : generates
    SUBSCRIPTIONS ||--o{ BILLING_EXECUTIONS : tracks
    INVOICES ||--|{ INVOICE_ITEMS : contains
    INVOICES ||--o{ INVOICE_ADJUSTMENTS : original
    INVOICES ||--o| INVOICE_ADJUSTMENTS : adjustment
```

上图是逻辑关系，不替代 SQL 表名和实际外键定义。订阅保存生命周期、原始锚点、下一账期和取消边界；快照保存不可覆盖的价格事实；事件记录创建、激活、换套餐与取消。每个周期账单保存明细及总额，`billing_executions` 记录周期执行依据。独立调整账单通过 `invoice_adjustments` 关联原周期账单与调整账单；原单的金额和明细不会因调整而改写。幂等记录resourceId可引用订阅或调整账单，没有多态外键。

关键约束落在数据库：

- 周期账单有唯一 `billing_key`，对同一订阅和账期只能成功插入一次，账单作废后也不释放周期资格。
- `billing_executions` 的订阅与账期开始日组合唯一，执行记录、账单、明细和下次计费日同事务提交。
- 非自然幂等写操作的 `idempotency_records` 以请求键唯一，并保存请求指纹和成功结果引用；不能用缓存替代。
- 金额字段采用定点数，业务层使用 `BigDecimal`。业务状态、非空、金额约束按迁移定义执行。

订阅与账单没有物理删除 API。后续修正通过事件、状态转换或独立调整表达，便于从账单追到价格来源和操作原因。

## 5. 事务、锁与重试

创建与换套餐先以独立只读事务查询 `IdempotencyService.findCompleted`。相同键和指纹命中后按资源 ID 加载当前表示。指纹不匹配返回 409。已提交却没有结果 ID 的记录表示数据异常，返回 500。正常请求的占位和结果同事务提交，其他连接的普通读取只能看到提交后的结果。

```mermaid
sequenceDiagram
    participant B as 创建或换套餐用例
    participant D as Billing MySQL
    participant R as Customer 或 Catalog
    B->>D: findCompleted，短只读事务
    alt 已完成且指纹相同
        D-->>B: 原资源 ID，加载当前表示
    else 尚无已提交记录
        B->>R: 创建查客户和价格，换套餐查目标价格
        R-->>B: 返回权威资料和价格版本
        B->>D: 开始 READ_COMMITTED 写事务，claim 锁定并复核请求
        alt 同键请求已经成功
            D-->>B: 返回已提交的原资源
        else 首次成功执行
            B->>D: 写入订阅或完成持锁的换套餐操作
            B->>D: complete 保存结果 ID，提交事务
        end
    end
```

远程调用前，预检查已结束并释放数据库连接。换套餐取价失败时，先短暂只读核对订阅存在性和状态，以保留错误响应优先级。随后再查一次已完成记录，以便返回并发副本在等待期间提交的结果。仍无记录则返回相应业务或依赖错误。两个请求都查不到记录时可以同时走远程读取。之后每个写事务都会调用 `claim`，同键的第二个请求等第一个释放锁，再判断指纹和结果 ID。`claim` 和 `complete` 通过 `MANDATORY` 加入调用方事务，写入失败会连同新占位、业务数据和结果一并回滚。

已有订阅的写操作按**幂等记录锁 → 订阅行锁 → 账单行锁**取本用例需要的锁。创建在取得幂等锁后新增订阅。没有请求键的周期计费、取消、激活从订阅行锁开始。换套餐补账后用 `billing_key` 锁住当前周期原单，校验状态并写入关联调整。确认、作废和人工调整从账单 ID 开始，先普通读取 `subscription_id`，然后锁定订阅和账单。`LockedInvoiceContext` 保留这两条已锁记录，供状态校验、调整关系和事件写入直接使用。首查仅投影归属字段，避免锁前的账单状态进入账单详情查询的 MyBatis 一级缓存。

业务写事务使用 MySQL `READ_COMMITTED`。这样，等待订阅锁的事务在拿到锁后能读取此前提交的账单状态和调整关系。创建与换套餐使用 `TransactionTemplate` 显式划定写事务。其他入口由 Spring 方法事务管理。取消与换套餐调用的 `catchUpForLockedSubscription`、`generateForLockedSubscription` 都要求调用方先取得本订阅行锁，并在同一写事务内完成。

周期计费在一次本地事务内完成：

1. 锁定订阅，读取最新状态、取消边界与 `nextBillingDate`。
2. 从原始锚点计算待计账期，并选择该账期开始时有效的价格快照。
3. 插入周期账单、明细和计费执行记录。
4. 推进下一账期位置和下一计费日期，提交事务。

并发实例会在同一订阅锁处串行化；后到者看到已经推进的位置。数据库错误导致事务整体回滚，重跑仍处理相同账期。订阅之间使用独立事务，单订阅失败不会回滚同一轮中其他订阅。

人工调整全部在本地完成，直接在写事务中 `claim`，再获取订阅锁和账单锁。客户端遇到超时后应以相同键和原请求重试。激活、取消、确认和作废按已提交状态实现自然幂等。

后台任务和手动运行入口使用同一计费流程；运行日不允许超过当天。单订阅每轮最多追赶 120 期，仍到期的订阅留到下一轮。套餐变更或生效中的取消需要先补齐到当天所属周期；如果本轮上限仍无法追到当天，不能直接按新价处理剩余历史账期，也不能据未生成的当前账期确定取消结果。

## 6. 账单不可变与调整

周期账单和调整账单都从 DRAFT 开始，只允许 `DRAFT → CONFIRMED` 或 `DRAFT → VOID`。CONFIRMED 不允许变更内容、作废或回退；需要修正时新增调整单。确认不代表付款，账单不存在 PAID 或退款状态。

套餐变更可以基于当前周期的 DRAFT 或 CONFIRMED 原账单生成调整；人工调整只能针对 CONFIRMED 周期账单。确认调整单前，其原周期账单必须已确认。DRAFT 原账单存在有效调整时不可作废，否则会留下失去业务依据的应收差额。已作废原账单不能作为套餐变更依据。

取消 ACTIVE 订阅在当前账期末生效，不退本期费用、不生成边界之后的下一周期。取消安排后不能再换套餐。PENDING 或尚未开始的订阅可以直接取消。计费和取消共享订阅锁，使取消边界与下一账期推进保持一致。

## 7. 外部依赖与缓存

Billing 仅对 Customer/Catalog 的只读 GET 采用明确的连接/读取超时、Resilience4j 熔断和最多两次尝试。客户端封装把依赖不可用映射为明确失败；没有“默认客户”“默认免费价”或以旧缓存替代权威价格的降级路径。404、非活跃状态和不支持的套餐属于业务拒绝，不应被转换成成功。

Billing 的 `/api/plans/{id}` 目录读取按 Redis → Feign Catalog `/current` → Catalog MySQL → 写回 Redis 的 cache-aside 过程执行，键带版本前缀，TTL默认5分钟。缓存失效、连接失败或 JSON 损坏都经权威接口回源；缓存异常有日志。订阅创建与换套餐始终直接调用ReferenceGateway，绕过目录缓存；测试以故意过期的展示值验证写快照仍取新价格。Redis 宕机允许目录查询回源，已有快照计费完全不访问Redis，因此 Redis 不作为 Billing 整体存活的必要条件。

Nacos 同时承担服务注册发现与外置配置，应用按自身名称导入 `DEFAULT_GROUP` 对应配置。Compose 网络中通过 Nacos 发现业务服务，Gateway 使用 `lb://billing-service`。可选配置导入支持本地默认配置启动；这不意味着在缺失服务发现能力时已经证明端到端链路可用。

## 8. 迁移、配置与部署

每个有数据库的服务独立执行自己的 Flyway 迁移。MySQL 初始化脚本仅创建 schema、开发用户和授权；业务表由版本化迁移创建。演示客户和套餐由明确的演示数据迁移提供。已应用迁移不回写，后续结构变化新增版本。不得开启运行时自动建表或依赖 JPA/Hibernate 修改 schema。

构建统一使用 Java 21 和 Maven，Dockerfile 按模块生成可独立运行的应用镜像。Compose 编排 MySQL 8、Redis、Nacos 和四个应用，并以健康检查约束启动顺序。业务应用端口仅暴露到 Compose 网络，公开的本机 Gateway 和 Nacos 控制台绑定 `127.0.0.1`。本版本无公开用户认证，开发凭证和演示数据不可直接用作公网部署配置。

常用配置入口是 `.env.example`、`compose.yaml` 和各模块 `application.yml`：数据库连接、Nacos 地址、Redis 地址、业务时区、目录缓存 TTL、调用超时和任务开关分别由所属应用管理。持久数据位于命名卷；普通 `docker compose down` 保留数据，删除卷会丢失本地业务及 Nacos 数据。

健康检查只说明相应应用和依赖在检查时可用；完整业务验证仍须经过 Gateway、Feign、真实数据库和账单查询。日志和错误响应应能定位服务与用例，避免输出凭证；健康端点仅暴露必要信息。

## 9. 验证路径与交付证据

| 层级 | 检查目标 | 不能由此推断 |
|---|---|---|
| 纯 Java JUnit | 月末与闰年、半开区间、比例计算、正负舍入、一次性费用 | 数据库事务和微服务已经可用 |
| Mockito 单元测试 | 应用分支、依赖失败、客户端与缓存行为 | 真正的 MySQL 锁或 Redis 回源正常 |
| Testcontainers 集成测试 | Flyway、MySQL 唯一约束与事务、重复/并发账单、不可变调整、Redis 实际命中与回源 | Nacos 与 Gateway 已端到端接通 |
| Compose 场景验证 | 经 Gateway 创建→激活→计费→换套餐→确认/调整→取消，验证 Nacos、Feign 和持久化 | 生产容量、安全审计或灾难恢复已经认证 |
| 故障场景 | 外部服务超时/熔断、Redis 暂停后回源、事务失败后的重试 | 所有网络分区与所有故障组合均有保证 |

常规命令为 `mvn test`；真实容器集成测试为 `mvn -Pintegration verify`，执行环境必须能访问 Docker daemon。Compose 启动和端到端脚本以根 README 的实际命令为准。执行结果记录测试数量、环境、失败修复及未覆盖边界，不用“接口返回 200”代替金额、状态、唯一性和历史不变性的断言。

后续维护时，业务政策变更先更新需求主定义，再同步领域算法、迁移/契约及相应用例；依赖升级先核对官方兼容矩阵，再重跑真实组件和 Compose 验证。当前版本没有生产容量承诺、跨地域一致性或分布式事务设计，规模边界来自 BG 的单服务事务方案。
