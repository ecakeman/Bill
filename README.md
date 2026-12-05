# Billing Service

面向 SaaS 月度订阅的 Java 21 计费服务，参考 Kill Bill 的日锚点、价格版本和调整语义，按 [原始 BG](docs/BG.md) 独立实现一个可运行的简化系统。重点在金额、时间、一致性与微服务协作。

包含 Gateway、Billing、轻量 Customer、轻量 Catalog 四个应用，以及纯 Java `billing-domain`。技术组合为 Spring Boot 3.5.0 / Spring Cloud 2025.0.0 / Spring Cloud Alibaba 2025.0.0.0，MyBatis-Plus、MySQL 8、Flyway、Redis、Nacos 3.0.3、OpenFeign、Resilience4j。版本证据和 Kill Bill 固定源码研究见 [调研记录](docs/research.md)。

## 启动

需要 Docker Engine + Compose；脚本需要 Python 3。Linux / WSL 中进入项目目录：

```bash
docker compose up -d --build --wait
python3 scripts/nacos-config.py publish
docker compose restart customer-service
python3 scripts/nacos-config.py verify
python3 scripts/compose-smoke.py
```

第一次源码构建需要下载 Maven 依赖和容器镜像。Nacos 配置会在首次应用启动时可选加载；发布示例配置后重启 Customer 是为了明确验证配置读取。普通运行不依赖示例配置发布。`--wait` 等待健康探针；启动日志用 `docker compose logs -f billing-service`。

如果已经通过 Maven 测试并生成 jar，可复用产物加速本地镜像构建：

```bash
bash scripts/mvn-docker.sh -Pintegration verify
docker compose -f compose.yaml -f compose.prebuilt.yaml up -d --build --wait
```

源码构建是默认路径；prebuilt 路径只复制本机 `target/*.jar`。改代码后须先重新构建 jar。可自行安装 Java 21/Maven 3.9，直接使用 `mvn -Pintegration verify`。

入口：

- Gateway：[http://localhost:8080](http://localhost:8080)，业务接口以 `/api` 开头，健康检查 `/actuator/health`。
- Nacos 控制台：[http://localhost:8848](http://localhost:8848)，此宿主端口映射到 Nacos 3 的8080控制台；容器内部 SDK 使用 `nacos:8848`。
- 演示客户 `cus_demo`；基础套餐 `plan_basic`：99元/月、10元开通费；专业套餐 `plan_pro`：199元/月、无开通费。

`compose-smoke.py` 自动使用当前业务日和唯一幂等键，经 Gateway 走创建、激活、并发计费、确认、升级、降级、调整、取消，并断言状态、金额及原账单不可变。它会在本机演示数据库保留这次真实业务记录。

## 计费约定

- 人民币 BigDecimal、精确到分、HALF_UP。按 Asia/Shanghai 自然日，区间左闭右开。
- 月度预付，保留原始日期锚点：1/31→2/28→3/31；1/30→2/28→3/30。
- 创建保存权威价格快照，Catalog 后续改价不改变已有订阅与历史账单。开通费仅首期收一次。
- 当日换套餐按剩余天数计算差额，以独立调整单表达。同日多次变更使用累计舍入，回到原套餐时不会留下舍入信用额。
- 已开始的订阅取消在当期末生效；PENDING 或未来起算订阅直接取消。已确认账单不可修改、不可作废；修正须独立调整。
- 每期数据库唯一键 + 订阅行锁 + 本地事务保证重复/并发计费不重单。非自然幂等写使用必需的 `Idempotency-Key`。

这些是当前实现的明确政策。完整边界和验收在 [需求说明](docs/requirements.md)，调用方法在 [API 文档](docs/api.md)。

## 验证

```bash
# 单元测试：日期金额规则、客户端超时/重试/熔断、轻量服务逻辑
bash scripts/mvn-docker.sh verify

# 再包含真实 MySQL/Redis Testcontainers 测试；Docker必须可用，缺失时失败而非跳过
bash scripts/mvn-docker.sh -Pintegration verify

# 已启动全栈后的 HTTP 验收
python3 scripts/compose-smoke.py
python3 scripts/nacos-config.py verify

# 本机演示故障验证，脚本会停止并恢复本Compose受测依赖
python3 scripts/compose-faults.py
python3 scripts/compose-cache.py
```

测试使用独立临时容器，不复用 Compose 业务数据库。Docker 29 要求 API≥1.40，集成测试默认使用1.44（可用 `-Ddocker.api.version=...` 覆盖）。容器内跑测试时脚本挂载Docker socket并使用host网络；Docker Desktop 非Linux环境建议在WSL执行。

实际执行范围、结果与限制见 [验证记录](docs/verification.md)。不把领域单测成功当作服务集成成功。

## 文档与维护入口

|资料|用途|
|---|---|
|[BG](docs/BG.md)|用户目标与范围原文|
|[需求与验收](docs/requirements.md)|日期、金额、状态、幂等、异常的主定义|
|[源码与版本研究](docs/research.md)|Kill Bill借鉴、主动简化、官方兼容证据|
|[架构](docs/architecture.md)|模块/数据库边界、锁序、事务、缓存、故障处理|
|[数据设计](docs/database.md)|表关系、约束、迁移与恢复|
|[接口](docs/api.md)|请求/响应、错误、示例|
|[Review](docs/review.md)|发现、修复和回归依据|
|[运行手册](docs/operations.md)|配置、诊断、停止、备份与恢复|
|[当前状态](docs/status.md)|本轮交付终点和后续工作|

本项目不实现支付/退款/催收、用量计费、税务、多币种、完整租户权限、消息队列、Kubernetes 或前端。Compose 是本地演示环境：入口绑回环，默认数据库凭证为开发示例，Nacos认证关闭。公网部署需另行配置认证、机密、TLS和备份策略。
