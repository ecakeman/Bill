# HTTP API 与操作契约

本地统一入口 `http://localhost:8080`。JSON请求/响应使用UTF-8。成功为 `{"data":...}`；失败为 `{"error":{"code":"STATE_CONFLICT","message":"..."}}`，HTTP状态同时反映失败。创建返回200（包含原资源重放）；不存在404；参数/格式错误400；业务前置条件不满足422；状态/幂等/并发冲突409；远程服务不可用503；未知内部失败500。

接口没有支付状态或支付操作。确认账单只固化应收。演示环境未提供用户认证，运行于本机回环入口。

|方法与路径|请求|结果与语义|
|---|---|---|
|GET `/api/plans/{id}`|无|套餐目录；Billing自有Redis cache-aside，miss经Feign读取Catalog；展示值可能有最多5分钟缓存延迟|
|POST `/api/subscriptions`|`Idempotency-Key`；`{customerId,planId,startDate}`|`{subscription,snapshot,events}`，创建PENDING，权威客户/价格检查|
|GET `/api/subscriptions/{id}`|无|同上，当前订阅、快照和审计事件|
|POST `/api/subscriptions/{id}/activate`|无body|同上；PENDING→ACTIVE，重复ACTIVE成功|
|POST `/api/subscriptions/{id}/cancel`|无body|同上；已开始ACTIVE安排当期末取消，PENDING/未来起算立即取消|
|POST `/api/subscriptions/{id}/plan-changes`|`Idempotency-Key`；`{planId}`|`{subscription:{subscription,snapshot,events},adjustment:{invoice,items,adjustments}}`；当日换套餐|
|POST `/api/billing-runs`|`{throughDate,limit}`|`{processedSubscriptions,invoiceIds,failures:[{subscriptionId,code}]}`；limit默认100最大200，throughDate不能超过今日|
|GET `/api/invoices?subscriptionId={id}&limit=200&offset=0`|limit为1..200，offset非负|账单数组，按期间/创建时刻/ID稳定排序；offset翻页可访问全部历史|
|GET `/api/invoices/{id}`|无|`{invoice,items,adjustments}`；包含原单与调整关系|
|POST `/api/invoices/{id}/confirm`|无body|账单详情；DRAFT→CONFIRMED；调整单的原单须已确认|
|POST `/api/invoices/{id}/void`|`{reason}`|账单详情；只允许DRAFT→VOID；必须先作废相关未确认调整|
|POST `/api/invoices/{id}/adjustments`|`Idempotency-Key`；`{amount,reason}`|新调整账单详情；原单须为CONFIRMED PERIODIC，金额非零|

Billing 在 HTTP 层用 `Requests` 校验请求并构造应用命令。写服务和查询服务返回 `Models` 中的应用视图。`Responses` 将视图转换成以下公开字段。账单列表使用账单头，详情另含明细和调整关系。创建、激活、取消与订阅查询共用订阅详情结构。套餐展示使用同一套 HTTP 响应封装。

|对象|JSON 字段|
|---|---|
|订阅 `subscription`|`id`, `customerId`, `customerName`, `customerEmail`, `status`, `currentSnapshotId`, `anchorDate`, `nextBillingDate`, `cancelEffectiveDate`, `nextPeriodIndex`, `createdAt`, `updatedAt`|
|价格快照 `snapshot`|`id`, `subscriptionId`, `planId`, `planName`, `planVersion`, `currency`, `billingPeriod`, `price`, `setupFee`, `revision`, `effectiveDate`, `createdAt`|
|事件 `events[]`|`id`, `subscriptionId`, `eventType`, `oldSnapshotId`, `newSnapshotId`, `detail`, `effectiveDate`, `createdAt`|
|账单头 `invoice` 或列表元素|`id`, `subscriptionId`, `customerId`, `customerName`, `customerEmail`, `invoiceType`, `status`, `currency`, `billingKey`, `originalInvoiceId`, `voidReason`, `periodStart`, `periodEnd`, `total`, `createdAt`, `confirmedAt`, `voidedAt`|
|账单明细 `items[]`|`id`, `invoiceId`, `subscriptionId`, `snapshotId`, `feeType`, `description`, `periodStart`, `periodEnd`, `unitPrice`, `quantity`, `amount`|
|账单关系 `adjustments[]`|`id`, `originalInvoiceId`, `adjustmentInvoiceId`, `reason`, `adjustmentType`, `amount`, `createdAt`|
|套餐展示|`id`, `name`, `version`, `currency`, `price`, `setupFee`, `billingPeriod`, `active`|

重构前，数据库行的公共字段会随 Jackson 序列化进入响应。上表也纳入了原先已返回、旧文档未逐项列出的字段，例如 `currentSnapshotId`、`nextPeriodIndex`、`billingKey`、客户快照资料及审计时间。为兼容现有客户端，这些字段全部保留。可空字段返回 JSON `null`，空集合返回 `[]`。

`Idempotency-Key` 全服务共享命名空间，1..128个无空格可打印ASCII字符。相同键+相同路由及载荷重放同一个资源ID（读取资源当前表示，不保证历史响应JSON逐字不变）；键已用于其他请求则409。发生503/数据库失败后可用同键重试，因为失败事务不会保留键。客户端若超时，必须以同键重试。金额数值的JSON小数位表示参与指纹，因此重放应保持原载荷表示。写服务没有自动网络重试。

创建与换套餐先查已提交的键。命中时直接读取本地资源，因此 Customer 或 Catalog 停机期间也能重放。首次请求在本地写事务开始前读取权威资料，随后在写事务内再次申请同一键并比较指纹。换套餐以这次 Catalog 读取返回的版本和金额保存快照。两个同键请求都可能读取 Catalog，最终只提交一份资源。

`409 / STATE_CONFLICT` 表示状态或请求指纹冲突。`409 / CONCURRENT_REQUEST` 对应数据库并发冲突。已提交却缺少结果的幂等记录、金额合计不一致等账务数据异常返回 `500 / DATA_INCONSISTENCY`，由服务端排查。未预期的程序错误返回 `500 / INTERNAL_ERROR`。

对于首次换套餐请求，即使 Catalog 停机，订阅不存在仍返回 `404 / NOT_FOUND`，待激活或已安排取消的订阅仍返回 `409 / STATE_CONFLICT`。订阅满足变更条件、权威价格暂时不可用时返回 `503 / DEPENDENCY_UNAVAILABLE`。

所有日期为ISO `yyyy-MM-dd`，业务日按 Asia/Shanghai。创建允许2000-01-01至服务器当日后5年；历史起算支持分批补账。审计 `*At` 字段存UTC，JSON显示ISO本地日期时间（按UTC解释）。账期左闭右开。金额都是人民币元，BigDecimal数值，最多两位小数；人工调整最多10位整数、理由1..500字符。订阅/账单ID为UUID；客户/套餐ID最长64字符。

`invoiceType`: PERIODIC / ADJUSTMENT。`status`: DRAFT / CONFIRMED / VOID。明细 `feeType`: RECURRING、ONE_TIME、PRORATION、MANUAL。明细提供 `subscriptionId,snapshotId,periodStart,periodEnd,unitPrice,quantity,amount`；比例明细quantity为剩余天数/全期天数的18位展示值，amount按原始整数天数计算，并应用[需求中的同日累计舍入](requirements.md)，勿从展示quantity重建核心账务事实。

跨服务内部契约（不由Gateway对外路由）：

- Customer：`GET /internal/customers/{id}` → `{data:{id,name,email,active}}`。404表示不存在。
- Catalog：`GET /internal/plans/{id}` 与 `GET /internal/plans/{id}/current` 均直接读取自有数据库。两者返回 `{data:{id,name,version,currency,price,setupFee,billingPeriod,active}}`。仅支持CNY/MONTHLY。目录缓存由Billing的`GET /api/plans/{id}`负责。
- Billing创建/变更仅调用 `/current`；历史计费仅读本地快照。Customer/Catalog 的数据库不允许Billing凭证读取。
- Feign连接超时1秒、读取超时1.5秒；只读临时故障最多2次尝试，间隔100ms；4次调用后评估失败率，达到50%则熔断10秒，再允许2次半开探测；404不重试。

最短演示：

```bash
curl -sS http://localhost:8080/api/subscriptions \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-create-001' \
  -d '{"customerId":"cus_demo","planId":"plan_basic","startDate":"2026-12-05"}'
# 从 data.subscription.id 取 SUB，然后：
curl -sS -X POST "http://localhost:8080/api/subscriptions/$SUB/activate"
curl -sS http://localhost:8080/api/billing-runs -H 'Content-Type: application/json' \
  -d '{"throughDate":"2026-12-05","limit":100}'
curl -sS "http://localhost:8080/api/invoices?subscriptionId=$SUB"
```

示例日期应换为当天；完整自动验证使用 `python3 scripts/compose-smoke.py`，它会自动计算业务日并生成独立幂等键。
