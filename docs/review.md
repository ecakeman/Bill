# 独立审查记录

审查日期：2026-12-05。范围：`billing-service` 的 Controller、Application、Mapper、远程客户端、Flyway SQL，以及 `requirements.md` 的业务不变量。审查方式为逐条推演实际代码，并检查数据库读取、锁和提交顺序；运行验证结果以 `verification.md` 和测试报告为准。开发与审查并行进行，以下记录保留发现、修复及回归状态，不把发现时的旧代码当作最终代码。

基线 `eabab38` 的 Billing MySQL 集成组有 20 项。下文 RV01–RV06 保留初版发现及修复经过。本轮在 Testcontainers MySQL 8.0.42 上执行了该组的全部 31 项测试，客户、目录和时钟使用替身。真实跨服务结果见[平台验收](platform-verification.md)。

## 本轮整改报告

|发现|修改与验收|
|---|---|
|`BillingService` 同时管理订阅、换套餐、周期计费和账单|`SubscriptionApplicationService` 协调创建、查询、激活、取消。`PlanChangeApplicationService` 决定补账、比例金额、快照和调整。`BillingApplicationService` 选取到期订阅、补最多 120 期、写执行记录、推进日期。`InvoiceApplicationService` 写账单和明细，管理确认、作废及独立调整。`BillingRunner` 逐订阅隔离异常。|
|Customer/Catalog 延迟会占用写事务和订阅锁|`IdempotentReferenceWrite` 先调用 `IdempotencyService.findCompleted`，在短只读事务结束后读取权威资料。`READ_COMMITTED` 写事务重新 `claim` 并校验锁后状态，业务和成功资源 ID 一起提交。远程读取遇到业务或依赖异常时会再查一次已提交结果。MySQL 测试在远程调用入口检查活动事务及线程绑定的数据库连接，并让并发赢家在慢请求等待 Catalog 时完成提交。|
|账单写入重复获取订阅锁，等锁后的详情可能命中 MyBatis 一级缓存中的旧账单|`InvoiceMapper` 首查只取所属订阅 ID。`InvoiceApplicationService` 依次锁定订阅和账单，用 `LockedInvoiceContext` 复用锁定记录。两个确认请求等待同一订阅锁后都返回 `CONFIRMED`，库中只有一个确认事件。换套餐和作废竞争时，后到的请求能看到已提交的调整。|
|`Rows` 公共字段和远程 `Plan` 隐式决定 JSON 结构|`BillingViews` 将行数据转为 `Models` 应用视图。两个 Controller 使用 `Requests` 和 `Responses` 手动转换，`CatalogQueryService` 返回 `PlanView`。保留旧版已返回的审计时间、关联 ID、客户字段和分页结构。详见 [API 契约](api.md)。|
|不同失败原因需要可区分的响应|`ApiErrors` 区分请求校验、状态冲突、并发冲突和依赖不可用。已提交却缺失结果的幂等记录、金额不一致和数据库完整性错误对应 `500 / DATA_INCONSISTENCY`。其它系统异常对应 `500 / INTERNAL_ERROR`。|
|换套餐取价前移后，Catalog 停机可能遮盖不存在订阅的 404 或待激活订阅的 409|`PlanChangeApplicationService.readTargetPlan` 在权威读取失败后，用一次只读查询核对订阅。已提交的同键结果仍优先重放，合法的新变更在目录停机时收到 503。MySQL 集成测试与网关故障脚本均覆盖此分支。|

`BillingIntegrationIT` 保留 20 项基线用例，新增 11 项。`BillingApiContractTest` 新增 5 项 JSON 与类型契约测试，`ApiErrorsTest` 新增 4 组错误映射，`CatalogReadCacheIT` 的原 5 项继续验证真实 Redis。`compose-faults.py` 增加依赖停机期间重放、冲突及按快照首次开账的断言。本轮全部命令、结果与验证边界见[验证记录](verification.md)。

本轮验收范围内没有已知阻断问题。两个相同请求在第一次只读检查时都可能尚未看到对方的提交，因此允许重复读取权威资料。最终由数据库锁决定唯一成功的资源。生产负载下这类重复读取的频率、吞吐量和尾延迟尚未测量。

## 已发现、完成代码修复并通过回归

### RV01：等待行锁期间建立的旧读快照可能遗漏调整单

**发现时行为：** `BillingService.lockInvoice` 先普通 SELECT 读取发票所属订阅，再获取订阅行锁。MySQL 默认 REPEATABLE READ 下，第一个普通 SELECT 先建立一致性快照。若套餐变更事务已经持有该订阅锁并创建调整单，作废事务在等待期间取得旧快照；等待结束后 `activeAdjustments` 的普通 SELECT 可能仍看到 0，从而把已有有效调整单的原账单作废。

**影响：** 违反 R07/R08 的关联与作废规则；应用层使用相同行锁仍不足以防止旧快照读取。

**修复：** BillingService 的八个写事务均显式设置 `Isolation.READ_COMMITTED`，继续保持“订阅行锁→发票行锁”的统一顺序。已读回修改，原风险路径的后续查询可以看到等待期间已提交的调整单。

**回归通过：** `BillingIntegrationIT.concurrentPlanChangeAndVoidObserveAdjustmentCommittedWhileVoidWaitedForSubscriptionLock` 使用锁闩控制变更持锁时机，并通过 MySQL processlist 确认作废请求进入订阅锁等待。作废返回 409，原账单仍 DRAFT，调整单可以在原单确认后确认。原始 XML 确认该测试通过。

### RV02：开始当天取消是否收费曾取决于调度先后

**发现时行为：** 已 ACTIVE、开始日等于今天、但 `nextPeriodIndex==0` 的订阅取消时直接 CANCELLED 且不收费；若定时计费任务先运行，则产生完整月费并安排期末取消。

**影响：** 同一业务场景的费用由调度竞争决定，违反 R10 中“已开始 ACTIVE 先补账、期末取消”的实施约定。

**修复：** 只有 PENDING 或 `today < anchorDate` 的订阅允许免计费立即取消；开始当天已 ACTIVE 统一先开当前期并在期末取消。已读回代码修改。

**回归通过：** `BillingIntegrationIT.cancellingOnStartDayHasSameChargeAndBoundaryBeforeOrAfterScheduledBilling` 对比开始当天在调度前后取消，两者均产生 109.00 的第一期账单和同一取消边界。原始 XML 确认该测试通过。

## 后续发现与修复读回

### RV03：合法的 500 字作废理由超出审计字段长度

**发现时行为：** `Reason` 与 `requireReason` 均接受 500 字理由，但审计 detail 将 `Invoice `、36 字 ID、分隔符与原理由拼接后写入 `subscription_events.detail VARCHAR(500)`。最大合法输入变为 545 字，数据库拒绝导致 500 和回滚。

**修复与回归通过：** 原理由完整写入 `invoices.void_reason`，审计 detail 改为固定说明及发票 ID，不重复拼接原理由。`maximumLengthVoidReasonIsAcceptedAndPreservedWithAuditEvent` 已在真实 MySQL 集成测试中通过。

### RV04：同一次变更多次读系统日期可能横跨午夜

**发现时行为：** `changePlan` 在账期选择、差额计算、快照生效日、剩余天数和明细开始日处重复调用 `today()`。若操作跨 Asia/Shanghai 午夜，金额可能按前一天比例计算，而新快照/明细从后一天生效；恰好跨账期边界时可能异常回滚。`cancel` 有相似的多次日期读取。

**修复与回归通过：** 每次变更/取消捕获一个业务日期，计算、快照及事件全部使用该日期；数据库审计时间仍独立取真实瞬间。`crossingMidnightDuringPlanChangeKeepsOneBusinessDateForTheWholeOperation` 已通过。

**追加锁边界修复与最终回归：** 若在排队等待锁之前捕获“昨天”，而另一个“今天”的变更先提交，后来执行的旧日期命令可能生成倒序生效快照，造成 `currentSnapshotId` 和按日期取价不一致。实施者已把一次性捕获点移到 `locked(id)` 成功之后，仍复用同一业务日；已静态读回，并在20:31:34完成的最终clean verify中重新通过该集成测试组。完整结果见[验证记录](verification.md)。

### RV05：同日循环换套餐存在累计分差

**发现时行为：** R06 的“每次差额单独 HALF_UP”与 R07 的“同日多次变更”结合后：29 天账期剩余 14 天，月价 99→299→199→99，各次调整为 +96.55、−48.28、−48.28，回到原套餐却净产生 −0.01。这个结论是精确十进制规则推演，不依赖数据库故障。

**采用的实施规则：** 同一生效日累计应调目标先舍入，再减去当日已开有效比例调整净额，分配本次尾差。第一次变更前的快照价格为基准；通过当日首个 PLAN_CHANGED 的 `old_snapshot_id` 查找，排序使用快照 revision。已开金额按原周期单、业务日期、PRORATION 类型、调整单非 VOID 状态过滤。所有查询和追加操作均持有该订阅锁，人工调整不纳入比例净额。

**修复与回归通过：** 三次差额变为 +96.55、−48.27、−48.28，净值 0.00。需求、架构及 API 已记录累计舍入和展示数量不能替代最终金额的语义；`sameDayPlanRoundTripHasExactlyZeroNetProrationAfterCumulativeRounding` 已在真实数据库集成测试中通过。后续作废当日调整再换套餐时，会按仍有效的金额重建净目标，这是明确实施约定。该规则是本项目补充，不冒充 Kill Bill 原行为。

### RV06：账单列表截断为最早 200 条且无法翻页

**发现时行为：** `invoices` 按 `period_start,created_at,id` 升序查询并固定 `LIMIT 200`，API 没有 offset/cursor。项目同时允许从 2000 年起算并分批补账，超过 200 期后新账单会永久不出现在列表中。

**修复与回归通过：** GET `/api/invoices` 新增 `limit` 和 `offset`，限制 limit 为 1..200、offset 非负，保留 `period_start,created_at,id` 稳定排序；API 文档已同步。SQL 拼接的是经过数值边界校验的整数，没有接受客户端 SQL 文本。`catchUpIsBoundedAndCannotChangePriceUntilHistoricalPeriodsAreCompleted` 对 289 期历史分页为 200+89、ID 不重复、最后一期可见进行了真实数据库断言，已通过。

## 已核对的关键路径

- 周期账单由订阅行锁串行化，业务 billing key 唯一，执行记录另有 `(subscription_id,period_start)` 唯一约束；账单、明细、执行记录和下一计费日期在同一事务提交。
- 创建/换套餐/人工调整先占幂等键，再读取资源锁；指纹包含操作和资源 ID，不同请求复用同键返回冲突。幂等记录与业务写一起回滚。
- 价格快照为追加记录，历史账期按有效日期和 revision 选择；周期生成不回调 Catalog，不受 Redis 目录缓存变化影响。
- 确认和作废采用状态前置检查；已确认账单没有编辑入口；调整创建新单并关联原单，不直接改原金额或明细。
- 取消边界在生成循环中先检查，边界当日不能再开新周期；到期后状态转 CANCELLED。
- 外部读调用设定超时与最多两次尝试；客户端故障不会产生默认客户或价格，业务异常使数据库事务回滚。

基线中的持锁 Catalog 请求已移到写事务前。数据库锁序、事务外取价和快速重放的当前实现见[架构说明](architecture.md)。
