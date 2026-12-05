# Kill Bill 机制借鉴与技术选型依据

本项目保留 Kill Bill 的订阅计费思路：以订阅事件和价格版本决定收费，以固定账期锚点切分服务期间，以实际天数计算不足整期的费用，并保留调整与原收费的关联。实现采用 BG 指定的 Spring Cloud、MyBatis-Plus 和单服务数据库事务，不搬入 Kill Bill 的插件、账户信用余额、支付、通知队列或历史项目树框架。

研究日期：2026-12-05。Kill Bill 来源为 [killbill/killbill](https://github.com/killbill/killbill)，固定快照 **`66ad03152702c821b36693c3c92d06f3947618ca`**，提交时间 2026-12-04。本文的上游行为均来自此快照。读取过源码与相关测试断言，**没有构建或运行 Kill Bill**；下面标为静态推演的例子不表示上游实测通过。本项目的运行证据另见交付记录。

## 1. 技术版本决定

| 组件 | 本次确定值 | 原始依据与适用范围 |
|---|---|---|
| Java | 21 | 用户 BG 的明确要求；所选 Alibaba 构建声明最低编译级别 17，目标使用 21 |
| Spring Boot | 3.5.0 | Alibaba 官方 `2025.0.0.0` tag 顶层 POM 明确声明 |
| Spring Cloud | 2025.0.0 | 同一 POM 明确声明，避免独立挑选 Cloud 版本 |
| Spring Cloud Alibaba BOM | 2025.0.0.0 | 官方固定 tag；仅引入 Nacos discovery/config 等本期组件 |
| Nacos client | 3.0.3 | 同版本 dependencies BOM 的 `nacos.client.version` |
| Nacos server | 3.0.3 | 与客户端版本对齐的实施选择；仍需通过本项目实际注册、发现、配置读取验证 |
| MyBatis-Plus | 3.5.12 | 根 POM 的统一持久层依赖约束，实际 Billing 可执行 JAR 同版本 |
| Resilience4j | 2.3.0 | 显式导入 `resilience4j-bom`，统一全部组件版本，避免仅 pin starter 却混用 Cloud 管理的其他版本 |
| Testcontainers | 1.21.1 | 根 POM 导入 testcontainers BOM；Docker 29 测试客户端 API 明确使用 1.44 |

原始资料：

- [Alibaba 2025.0.0.0 顶层 POM](https://github.com/alibaba/spring-cloud-alibaba/blob/2025.0.0.0/pom.xml)：`spring.cloud.version=2025.0.0`、`spring-boot.version=3.5.0`。
- [Alibaba 2025.0.0.0 dependencies BOM](https://github.com/alibaba/spring-cloud-alibaba/blob/2025.0.0.0/spring-cloud-alibaba-dependencies/pom.xml)：`nacos.client.version=3.0.3`。
- [Nacos 3.0.3 默认配置](https://github.com/alibaba/nacos/blob/3.0.3/distribution/conf/application.properties#L19)：服务主端口 8848；控制台端口在第 202 行为 8080，控制台 context path 为空。
- [Nacos Docker v3.0.3 启动脚本](https://github.com/nacos-group/nacos-docker/blob/v3.0.3/build/bin/docker-startup.sh#L103)：即使关闭鉴权，镜像仍要求显式提供 token、identity key、identity value 三项环境变量，否则进程退出。
- [Nacos 3.0.3 控制台健康检查](https://github.com/alibaba/nacos/blob/3.0.3/console/src/main/java/com/alibaba/nacos/console/controller/v3/ConsoleHealthController.java#L39)：容器内 `http://localhost:8080/v3/console/health/readiness`；未就绪返回 HTTP 500。客户端仍连接 `nacos:8848`，不使用控制台端口。

Boot/Cloud/Alibaba/Nacos client 组合来自 Alibaba 同一次发布的声明；MyBatis-Plus、Resilience4j 和 Testcontainers 是本项目额外锁定并验证的组件。不声称上述均为最新版本。版本升级应整体更新 BOM、重跑编译与真实联调；不要仅替换某个 starter 的版本。Nacos 源码另固定到 tag 3.0.3 对应提交 `d14ae0cae67507272fa67a9cb9f290afd555561c`，Docker 启动脚本核对的是固定 tag `v3.0.3`。

组装产物核对：在新增 Billing 缓存后读取 `billing-service/target/billing-service-1.0.0-SNAPSHOT.jar` 的 `BOOT-INF/lib`，实际包含 Boot 3.5.0、OpenFeign/LoadBalancer 4.3.0（Cloud 2025.0.0 管理的组件版本）、Alibaba starters 2025.0.0.0、Nacos client 3.0.3、MyBatis-Plus 3.5.12、Spring Data Redis 3.5.0 / Lettuce 6.5.5.RELEASE；所有打包的 `resilience4j-*` 均为 2.3.0。依赖组合不仅依据 POM 字面声明，也检查了此轮实际打包结果；后续改依赖后需重新核对。

## 2. 选中的源码处理链

一条周期计费请求在已读路径中依次经过：

1. `InvoiceDispatcher.processAccount` 在非 dry-run 情况下获得账户级全局锁。
2. `processAccountInternal` 读取已有账单，再取得订阅计费事件及账期日 BCD。
3. `DefaultInvoiceGenerator.generateInvoice` 建立本次账单容器，调用固定费和周期费生成器。
4. `FixedAndRecurringInvoiceItemGenerator` 按订阅事件的生效日期、下个事件日期、月价、数量和账期日产生候选明细。
5. 候选明细与已存在的明细合并，留下新增收费或修正项；通过数据库事务持久化，并安排下一次计费通知。

入口依据：[InvoiceDispatcher.java:305](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/InvoiceDispatcher.java#L305)、[DefaultInvoiceGenerator.java:78](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/generator/DefaultInvoiceGenerator.java#L78)、[FixedAndRecurringInvoiceItemGenerator.java:91](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/generator/FixedAndRecurringInvoiceItemGenerator.java#L91)。

这条链说明计算依赖的事实及并发边界，并不意味着本项目应采用相同的账户聚合、事件总线或通知队列。

## 3. M1：固定日锚点与月末处理

**源行为。** 月度或年度周期有独立的 billing cycle day，候选日期进入某个月后，重新对齐为 `min(BCD, 该月最后一天)`。`BillingIntervalDetail` 在计算未来账期和下一次计费日期时都会调用对齐函数。因此短月份只是临时截断日号，不会把永久锚点改成 28 或 29。日/周周期不做这种对齐。

决定性源码：[BillCycleDayCalculator.java:74](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/util/src/main/java/org/killbill/billing/util/bcd/BillCycleDayCalculator.java#L74)、[BillingIntervalDetail.java:76](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/generator/BillingIntervalDetail.java#L76)。上游测试 [TestInAdvanceBillingIntervalDetail.java:191](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/test/java/org/killbill/billing/invoice/generator/TestInAdvanceBillingIntervalDetail.java#L191) 明确断言 BCD=31、起点 2012-04-30 时，下一边界是 2012-05-31；本次只读断言，未执行它。

**静态推演。** 锚点 2024-01-31、BCD=31：

| 月份 | 候选月最后一天 | 对齐结果 | 与上一边界之间的自然日数 |
|---|---|---|---|
| 2024-01 | 31 | 2024-01-31 | 起点 |
| 2024-02 | 29 | 2024-02-29 | 29 |
| 2024-03 | 31 | 2024-03-31 | 31 |
| 2024-04 | 30 | 2024-04-30 | 30 |

**本项目规则。** 只支持从订阅开始日对齐的月度预付周期：`boundary(n) = originalStartDate.plusMonths(n)`，每次从原始锚点计算。第 n 期为 `[boundary(n), boundary(n+1))`。不能将上一期截断后的开始日反复 `plusMonths(1)`。1 月 30 日的锚点应回到 3 月 30 日；“原始日号策略”与“任何月末都永远保持月末策略”不同。本项目采用前者，2 月 28 日开始的订阅通常在 3 月 28 日续期。

目标纯函数已落在 [BillingCalendar.java](../billing-domain/src/main/java/dev/billing/domain/BillingCalendar.java)。取消生效边界、补账上限和业务时区的当前定义见 [需求 R03、R10](requirements.md)，不从上游默认配置推断本项目政策。

## 4. M2：按实际天数比例计费

**源行为。** 在 `prorationFixedDays=0` 的分支中，比例为服务期间自然日数除以完整计费期间自然日数。上游使用 BigDecimal、比例中间精度 9 位、HALF_UP，然后将周期数乘以月价和数量，最终按币种小数位舍入。上游还支持固定月天数、预付/后付等可配置模式，这些不属于本项目范围。

决定性源码：[InvoiceDateUtils.java:75](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/generator/InvoiceDateUtils.java#L75)、[FixedAndRecurringInvoiceItemGenerator.java:258](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/generator/FixedAndRecurringInvoiceItemGenerator.java#L258)、[KillBillMoney.java:25](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/util/src/main/java/org/killbill/billing/util/currency/KillBillMoney.java#L25)。

**上游断言参照，未运行。** [TestInvoiceDateUtilsWithoutFixedProration.java:42](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/test/java/org/killbill/billing/invoice/generator/TestInvoiceDateUtilsWithoutFixedProration.java#L42) 中，2023-02-23 至 2023-03-15 为 20/28=`0.714285714`；闰年 2024-02-23 至 2024-03-15 为 21/29=`0.724137931`。这些例子证明所读断言使用实际天数，并区分闰年。

**本项目规则与主动差异。** 已经预开当前完整周期账单时，立即换套餐只追加差额：

```text
要求 period.start <= effectiveDate < period.end
totalDays = DAYS.between(period.start, period.end)
remainingDays = DAYS.between(effectiveDate, period.end)
adjustment = ((newMonthlyPrice - oldMonthlyPrice) * remainingDays)
             / totalDays
最终 adjustment 保留 2 位，HALF_UP
```

本项目先乘后除、仅在最终差额舍入，避免先舍入每日单价造成累计分差。同一天多次换套餐时，以当日首次变更前价格为基准计算当前目标价的累计净调整，再减去当日已存在且未作废的比例调整；这样 99→299→199→99 的循环净值为零，后续单笔允许通过一分尾差补偿累计舍入。这是明确的独立算法，不承诺与 Kill Bill 的“分别生成、修正、舍入多个项目”逐分等价。当前精确定义以 [需求 R06 的补充约定](requirements.md) 为准。若未来要求与 Kill Bill 账单逐项对账，应重新采用相同的项目拆分及舍入顺序。

**设计推演。** `[2024-01-31,2024-02-29)` 共 29 天，2 月 15 日从 100.00 元升级为 200.00 元，剩余 14 天：`100 × 14 / 29 = 48.275862... → 48.28` 元。原周期账单的 100.00 元不改，新建 +48.28 元调整单。同条件从 200.00 降为 100.00 得到 -48.28 元；有效日若恰好是 2 月 29 日，应先选择下一期，不能把它归入上一期的零天变更。

目标纯函数为 [Proration.java](../billing-domain/src/main/java/dev/billing/domain/Proration.java)；金额校验与舍入为 [Money.java](../billing-domain/src/main/java/dev/billing/domain/Money.java)。

## 5. M3：价格版本与收费快照

**源行为。** 上游目录按生效日期排序；订阅选价还考虑请求日期、订阅创建/换套餐日期。它从可用版本中由新向旧查找适用套餐：对创建/换套餐前已经生效的目录直接适用；对已有订阅，后续版本只有满足 `effectiveDateForExistingSubscriptions` 等条件才替换原价。计费事件保存计划、阶段、目录生效日期和周期单价，账单项目又保存 rate、amount、catalog_effective_date 等值。

决定性源码：[DefaultVersionedCatalog.java:91](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/catalog/src/main/java/org/killbill/billing/catalog/DefaultVersionedCatalog.java#L91)、[SubscriptionCatalog.java:168](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/subscription/src/main/java/org/killbill/billing/subscription/catalog/SubscriptionCatalog.java#L168)、[DefaultBillingEvent.java:70](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/junction/src/main/java/org/killbill/billing/junction/plumbing/billing/DefaultBillingEvent.java#L70)、[invoice/ddl.sql:49](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/resources/org/killbill/billing/invoice/ddl.sql#L49)。

**静态推演。** 目录 V1 自 1 月 1 日生效，月价 100；订阅 1 月 31 日建立。V2 自 2 月 1 日生效，月价 200，未设置对已有订阅的生效时间。2 月 15 日为这条旧订阅取价时，V2 比订阅变更时间新且无强制迁移日期，继续回溯 V1；当天新建订阅则适用 V2。这里的前提是 V1/V2 均含同名套餐；缺失计划和最早版本兜底是上游额外分支，不能概括为任何情况下旧订阅永不变价。

**本项目规则。** 为满足 BG 的更强承诺，创建/主动变更时通过 Catalog 权威接口读取当前有效版本并复制套餐 ID、版本、月价、周期、币种、开通费及生效日期；以后周期计费只读 Billing 自己的历史快照。Catalog 价格变化不自动迁移已有订阅，不实现 `effectiveDateForExistingSubscriptions`。

Redis 展示缓存由 Billing 独立管理：`GET /api/plans/{id}` 按 `billing:catalog:v1:{id}` 读取缓存，默认 TTL 五分钟；未命中、JSON 损坏、引用 ID/金额/币种等结构不合法或 Redis 故障时，通过 `ReferenceGateway.plan` 调用 Catalog 权威 `/current`，成功后尽力写回。Catalog 保留自己的 MySQL 目录事实，不叠加第二层 Redis 缓存。创建/换套餐直接调用权威接口，完全不经过展示缓存；远程超时或熔断拒绝写业务，不用旧缓存或默认价格生成收费快照。缓存可展示 TTL 内旧值，因此展示价格不等于已经取得新的收费承诺。

当补历史账期时，应选择该账期开始日有效的快照；不能把现在的快照应用于之前的服务期。同日多次变更的顺序与幂等语义由 [需求文档](requirements.md) 定义。

## 6. M4：不可变收费事实与关联调整

**源行为。** Kill Bill 的调整 API 会校验目标账单不为 VOID、币种相符，再生成 `ITEM_ADJ` 项目，以 `linked_item_id` 关联原项目，原金额通过追加调整表达修正。已提交账单在特定条件下仍可追加调整项目，也允许对未付款、未被修复等符合条件的已提交账单作废。因此不能把“已确认账单任何内容与状态完全不可变”写成 Kill Bill 原有的绝对保证。

决定性源码：[DefaultInvoiceUserApi.java:410](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/api/user/DefaultInvoiceUserApi.java#L410)、[DefaultInvoiceUserApi.java:773](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/api/user/DefaultInvoiceUserApi.java#L773)、[DefaultInvoiceDao.java:1362](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1362)。

**本项目的主动收紧。** 状态只允许 DRAFT→CONFIRMED 或 DRAFT→VOID。CONFIRMED 的状态、金额和明细都不再修改；套餐差额和人工修正创建独立调整账单/调整记录，并关联原周期账单。调整单也有自己的确认过程，不把“已确认”解释为“已收款”。可以从原账单查询关联调整，但查询结果中额外出现的关联单据不代表原明细被更新。

**设计推演。** 确认周期单 A 的总额为 100.00。发现多计 10.00 后创建调整单 B=-10.00，B 引用 A；确认 B 后可解释的净应收为 90.00，但 A 仍为 CONFIRMED/100.00，原明细相同。重复提交同一业务幂等键返回 B；将 A 直接改为 90.00 或 VOID 都应被拒绝。

## 7. M5：幂等、并发与持久化边界

**源行为。** 上游以账户为锁粒度串行化计费；加载已有明细后建立订阅区间树，将已有收费反向表示为待抵消项，再合并按订阅事件重新计算的候选项。同种计划和相同区间会抵消；变更导致未覆盖区间时产出修正项目；最终只持久化差量。创建账单和其明细等操作在 DAO 事务内完成。

决定性源码：[InvoiceDispatcher.java:322](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/InvoiceDispatcher.java#L322)、[FixedAndRecurringInvoiceItemGenerator.java:99](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/generator/FixedAndRecurringInvoiceItemGenerator.java#L99)、[AccountItemTree.java:136](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/tree/AccountItemTree.java#L136)、[SubscriptionItemTree.java:147](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/tree/SubscriptionItemTree.java#L147)、[ItemsNodeInterval.java:238](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/tree/ItemsNodeInterval.java#L238)、[DefaultInvoiceDao.java:473](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L473)。

读取的 [invoice DDL:123](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/invoice/src/main/resources/org/killbill/billing/invoice/ddl.sql#L123) 是账户账单模型，并没有本项目要求的“订阅+账期唯一”键。不能把这一数据库约束归因于 Kill Bill。

**静态推演。** 已存在订阅 S 在 `[1/1,2/1)` 的 100 元周期项目。再次执行同一目标日期时，上游重算候选仍为相同计划、相同区间的 100 元，既有项目的反向项与候选项匹配，不应产生第二笔相同收费。计划中途改变则会得到不同的候选区间并生成相应修正。这是源码机制推演，不是此次并发运行证据。

**本项目规则。** 采用更小的每订阅周期模型，由 MySQL 承担必要的串行化与唯一性：

```text
开启事务
  SELECT subscription ... FOR UPDATE
  读取最新状态、计费游标与取消边界
  计算一个到期账期及该期有效价格快照
  若该订阅/账期已有周期账单：返回既有结果，不重复收费
  插入周期账单（数据库业务唯一键）
  插入周期明细；第一期才插入开通费明细
  插入计费执行记录
  推进下一计费日期
提交事务
```

锁与唯一键互为补充；仅在应用里“先查不存在再插入”不能抵御并发。账单和游标必须在同一事务里提交，失败后一起回滚。创建/变更/人工调整还需要请求幂等记录与业务写同事务，重复键必须比较请求指纹；冲突键不同载荷不能被静默当成成功。多订阅批处理应隔离单订阅失败；周期生成只读取已落库快照，持锁期间不做外部 HTTP 读取。套餐变更另需读取权威新价，当前实现将该读取置于订阅锁内并依赖有界超时；其连接占用取舍见 [审查记录](review.md)。

## 8. 源行为到本项目责任的映射

| 源行为 | 独立规则 | 目标责任与当前依据 | 取舍 |
|---|---|---|---|
| M1：月度 BCD 对齐 | 每个边界从原始订阅日算，短月截断不改变日锚点 | `billing-domain/BillingCalendar`；R03 | 保留月度，删除日/周/年与账户对齐模式 |
| M2：实际天数比例 | 当期剩余自然日/总自然日，金额 BigDecimal | `billing-domain/Proration`、`Money`；R05、R06 | 保留实际天数，改为直接算换套餐差额、一次舍入 |
| M3：目录版本和事件价格 | 创建/主动变更取得权威价格后固化；历史账单读历史快照；展示读独立使用 Billing 缓存 | Billing 应用事务、`CatalogQueryService`/`CatalogReadCache`、Catalog `/current`；R01、R07、R12 | 不搬旧订阅自动重定价和目录阶段规则，不将缓存提升为收费事实 |
| M4：带来源关联的调整项 | 新调整单关联原单，已确认账单不可变 | Billing 账单/调整事务；R08、R09 | 收紧状态转换，使用独立调整单 |
| M5：锁、既有收费去重、事务 | 行锁+周期唯一键+原子游标；写请求幂等键 | Billing 持久化和计费任务；R04 | 不搬项目树、账户全局锁和内部通知队列 |
| 固定价格项目 | 开通费单独明细，只随第一周期收一次 | `billing-domain/OneTimeFee`、第一周期生成事务；R05 | 不搬阶段切换固定费和任意外部收费 |

目标纯规则文件在撰写时已存在并核对；应用层和部署的最终状态以本项目实现及 [状态记录](status.md) 为准。上表是责任映射，不代替实际编译、数据库与端到端验证。

## 9. 贯通实施用例与检查点

**性质：本项目设计用例，保留 M1/M2/M3 的关键规则，M4/M5 使用上述主动简化；不称为本次实测。**

1. Catalog 的 Basic V1 为每月 100.00、开通费 10.00；创建 2024-01-31 开始的订阅，验证 Customer 后落权威快照，初态 PENDING。
2. 激活并计费，第一期 `[2024-01-31,2024-02-29)` 生成周期费 100.00 和开通费 10.00，总额 110.00，游标推进至 2 月 29 日。重复/并发运行只有一张该期账单。
3. 2 月 15 日切换到 Pro 当前有效版本、月价 200.00。应用先保证当前期已存在；生成 +48.28 调整单，追加新快照及变更历史；原周期账单仍 110.00。
4. Catalog 后来把 Pro 公布价改成 300.00。2 月 29 日下一期仍按订阅快照 200.00 计费，结束 3 月 31 日，不再加开通费。
5. 当前期内安排期末取消，则最终生效边界为当前期末；边界当天不再生成后续周期。确认过的收费出现错误，只能通过独立调整处理。

必须能区分正确与错误实现的验收：

| 场景 | 判定 | 依据 |
|---|---|---|
| 1/31 经过平年、闰年 2 月 | 回到 3/31；1/30 回到 3/30 | M1 + 目标政策 |
| 剩余日比例产生超过两位小数 | 最终差额一次 HALF_UP；负数信用额符号正确 | M2 + 目标政策 |
| Redis 残留旧目录，权威数据库价格已更新 | 新订阅快照读取权威有效版本；老订阅原快照不变 | M3 + BG |
| 原账单已确认，换套餐或人工调整 | 原金额、明细、状态不变，新增关联单据 | M4 + BG |
| 两个实例同时生成同一周期 | 唯一周期账单、唯一开通费，游标与账单一起提交 | M5 + BG |
| 事务中断后重试；同幂等键不同请求 | 失败不留半成品；不同指纹返回冲突 | 目标事务契约 |
| Customer/Catalog 超时或熔断 | 请求失败，无默认事实和部分订阅写入 | BG 容错要求 |

研究已形成独立实施依据。目标项目运行验证还需区分 MySQL 的真实锁/唯一约束/事务回滚、Redis 故障回源、Feign 超时与熔断、Nacos 注册与配置、Gateway 全链路；最终结果由实施与交付阶段记录。本研究代理随后执行了 Billing 缓存的 `CatalogReadCacheIT`：真实 Redis 7.4 容器，五项测试全部通过（零失败、错误、跳过），覆盖命中/删除回源/TTL、坏 JSON 与错误字段、容器暂停时读取及写回超时、远程权威失败无默认价、权威 Gateway 绕过已有展示缓存。这里远程接口为测试夹具，不能据此声称真实 Catalog/Feign 端到端通过。

## 10. 来源与续研范围

本项目独立编写实现，不复制上游业务源码。Kill Bill 源码文件的授权标记为 Apache-2.0，原作者及版权归属以其 [LICENSE](https://github.com/killbill/killbill/blob/66ad03152702c821b36693c3c92d06f3947618ca/LICENSE) 和源文件头为准。工作区 `.reference/` 仅为被忽略的研究快照，不是构建依赖或运行组件。

当前已回答：月锚点、比例计费计算、目录版本与价格事实、关联调整、并发去重及官方版本组合。没有研究用量、支付、税、插件、多租户、账户信用余额或所有计费配置。后续如要求与 Kill Bill 逐分兼容、支持任意历史回溯改价或合并账户账单，应重新检查项目树和版本选择机制，不能仅扩展本项目现有差额公式。
