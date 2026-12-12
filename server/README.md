# server 文件导航与链路阅读指南

更新于 2026-11-30，code-map-v2。先看本页确定文件职责，再打开文件顶部的中文注释；需要查看完整接口、配置参数与故障验证矩阵时，接着看[开发、接口与验证指南](../docs/DEVELOPMENT.md)。本页对应当前实际目录，不要求先读懂每个方法。

## 先认识目录

`server` 是 Java 后端工程，接收页面请求、保存训练状态、执行后台任务，并提供本机复核与评测工具。当前生产 Java 文件集中在一个 `dev.blindtalk` 包中，下文按业务职责分组；这些分组不是已经存在的子目录。

```text
server/
├─ README.md                         本页：文件位置、职责及链路
├─ pom.xml                           Java 版本、依赖、测试和打包配置
├─ mvnw / mvnw.cmd                   Maven 启动包装脚本
├─ .mvn/wrapper/                     包装脚本使用的 Maven 版本与下载配置
├─ src/main/java/dev/blindtalk/       后端生产代码，详见下面逐文件导航
│  └─ package-info.java              在 IDE 中查看整个包的职责入口
├─ src/main/resources/               配置、题库、工程样本与数据库迁移
├─ src/test/java/dev/blindtalk/       共享业务契约与各环境测试入口
├─ src/test/resources/               测试工具配置
└─ target/                          编译与打包生成目录，不是源码入口
```

完整启动方式见[项目 README](../README.md)。项目根目录的 `scripts/server.ps1` 负责加载本机配置并启动后端；`pom.xml` 不负责自动读取 `.env`。

## 一份回答怎样经过这些文件

### 训练主链路

```mermaid
flowchart TD
  A[Api 接收本轮回答] --> B[Training 校验归属与当前轮次]
  B --> C[MySQL 事务保存回答 作业 Outbox]
  C --> D[Messaging 投递阶段通知]
  D --> E[Worker 领取并执行作业]
  C -->|数据库补偿扫描| E
  E -->|音频先转写| F[AudioStorage 与 Providers]
  F -->|保存转写检查点| E
  E --> G[DiagnosisRound 诊断与选题]
  G --> H[Worker 事务保存结果并推进轮次]
  H --> I[Events 推送数据库快照]
  I --> J[页面继续下一轮或查看复练]
```

文字回答直接进入诊断阶段；录音先由 `AudioStorage` 保存，作答时引用可用录音，再由 `Worker` 转码、转写。`DiagnosisRound` 调用 `Providers` 获得并校验诊断，再调用 `FollowupPolicy` 选下一问。实际 ASR、LLM 和修复请求都经过 `CallControl`。

先按 **Api → Training → Worker → DiagnosisRound → Providers → FollowupPolicy → Worker 的结果提交 → Training 的快照查询 → Events** 阅读。受理事务在 Training，后台结果接受与推进事务在 Worker；后者复用 Training 的建轮次、写 Outbox 等辅助能力。第一次只要知道每个文件交接什么，不必先展开 HTTP、线程池和 SQL 的写法。

### 反馈、复核和评测旁路

```mermaid
flowchart LR
  A[Feedback 固定反馈证据] --> B[QualityReview 保存人工复核]
  B --> C[DatasetPublisher 冻结发布样本]
  C --> D[EvaluationLedger 建计划与台账]
  D --> E[EvaluationSingleRound 执行或续跑]
  E --> F[DiagnosisRound 共用诊断与选题]
  F --> G[EvaluationLedger 接受评测结果]
  G --> H[EvaluationReports 冻结一致性报告]
  H --> I[QualityFiles 导出不可变文件]
```

`QualityCli` 和 `EvaluationCli` 是本机维护入口。旁路复用诊断计算和调用保护，但用自己的台账接受结果，**不会把评测答案写回训练或推进用户轮次**。维护启动会关闭训练 Worker、MQ 和录音清理等自动处理，避免顺手执行用户待处理任务。

当前评测支持 `current` 和评测专用 `baseline-guidance-off`，在同一冻结输入上顺序配对，可增加独立 ASR 重放。离线评测与复核维护入口见[开发、接口与验证指南](../docs/DEVELOPMENT.md#5-数据库迁移与离线质量--评测工具)。`EvaluationRunner` 是仅限 demo 的早期入口，现行可恢复评测走 `EvaluationCli`。

## 生产代码逐文件导航

以下文件均位于 `src/main/java/dev/blindtalk/`。

### 启动、接口和公共支撑

| 文件 | 做什么 | 在链路中的位置 |
| --- | --- | --- |
| [Application.java](src/main/java/dev/blindtalk/Application.java) | 启动后端，区分训练服务与维护命令 | 所有运行模式的最前端；维护模式隔离自动后台任务 |
| [Api.java](src/main/java/dev/blindtalk/Api.java) | 用户侧 HTTP 接口，组织参数校验和业务调用 | 页面 → 本文件 → Training、AudioStorage、Feedback、Events 等服务 |
| [Auth.java](src/main/java/dev/blindtalk/Auth.java) | 注册、登录与访问令牌验证 | 接口和 SSE 确认当前用户；资源归属再由业务服务核对 |
| [ApiErrors.java](src/main/java/dev/blindtalk/ApiErrors.java) | 将异常转换为页面可读的错误响应 | HTTP 失败出口；SSE 断开单独收尾 |
| [Support.java](src/main/java/dev/blindtalk/Support.java) | 共用的标识、JSON、哈希及异常工具 | 被各业务链路使用，不持有业务状态 |
| [package-info.java](src/main/java/dev/blindtalk/package-info.java) | 整个包的职责说明与首读入口 | 在 IDE 中打开包时先看它，再回本页找具体文件 |

### 题库、训练和复练

| 文件 | 做什么 | 在链路中的位置 |
| --- | --- | --- |
| [Catalog.java](src/main/java/dev/blindtalk/Catalog.java) | 加载和读取版本化题目、参考解释、考查点及候选追问 | 创建训练和诊断选题之前提供固定内容 |
| [QuestionRow.java](src/main/java/dev/blindtalk/QuestionRow.java) | 题目表的持久化映射对象 | QuestionMapper 与题目表之间的数据形状 |
| [QuestionMapper.java](src/main/java/dev/blindtalk/QuestionMapper.java) | 题目表的 MyBatis-Plus 访问接口 | 由 Catalog 使用；不是全部业务的数据库入口 |
| [Training.java](src/main/java/dev/blindtalk/Training.java) | 会话、回答受理、作业查询重试、复练关联及无锁恢复快照 | 写入校验会话版本，MySQL 快照回源使用只读 Repeatable Read |
| [ReadCache.java](src/main/java/dev/blindtalk/ReadCache.java) | 题库、令牌和快照的 Caffeine / Redis 缓存，合并回源、负缓存和 TTL 抖动 | Auth、Catalog、Training 共用。以版本水位校验快照回填，提交后发出跨实例失效消息 |
| [JobView.java](src/main/java/dev/blindtalk/JobView.java) | 统一作业状态与恢复动作，过滤内部执行字段 | Training 的作业查询 → 页面等待或失败提示 |
| [ReviewComparison.java](src/main/java/dev/blindtalk/ReviewComparison.java) | 按同一考查点对照初练与复练的原话证据 | 复练回顾时生成“理解改善、仍需复练、待确认”等结果 |

题库访问使用 MyBatis-Plus；训练、作业和评测的一致性主要通过 `JdbcTemplate` 与显式事务实现。当前没有另一个独立的 `controller/service/repository` 分层目录，不能根据常见模板去找不存在的文件夹。

### 录音、异步执行和进度

| 文件 | 做什么 | 在链路中的位置 |
| --- | --- | --- |
| [AudioStorage.java](src/main/java/dev/blindtalk/AudioStorage.java) | 幂等上传、私有回听、转码、存储选择及无引用录音清理 | Api 上传/回听；Worker 读取音频并准备 ASR 输入 |
| [Worker.java](src/main/java/dev/blindtalk/Worker.java) | 训练作业领取、分阶段线程池、续租自隔离、优雅停机释放租约、检查点和失败处理 | 回答已受理之后执行；在本文件事务接受结果并推进，停机按 SmartLifecycle 排空并归还租约 |
| [Messaging.java](src/main/java/dev/blindtalk/Messaging.java) | Outbox 无锁读按主键投递/跳过、历史保留清理及 RocketMQ 阶段通知 | 数据库待投递记录 → MQ → Worker；消除与 Worker 的反向加锁死锁，执行去重与恢复仍归数据库作业 |
| [ReliabilityMetrics.java](src/main/java/dev/blindtalk/ReliabilityMetrics.java) | 投递、租约、缓存与熔断指标，线程池绑定，周期采样积压与时钟偏差 | Actuator 暴露 `blind.circuit.state`、`blind.circuit.rejected`、`blind.circuit.transitions`，`reliability` 健康详情含 `circuitAsr` 和 `circuitLlm` |
| [Events.java](src/main/java/dev/blindtalk/Events.java) | SSE 连接管理与已保存快照推送 | Worker 状态变化 → 本机/其他实例页面；断线不丢持久化结果 |
| [RedisFeatures.java](src/main/java/dev/blindtalk/RedisFeatures.java) | 装配 Redis 跨实例进度和缓存失效订阅 | 进度消息进入 Events，缓存失效消息进入 ReadCache |

### AI 诊断、追问与调用治理

| 文件 | 做什么 | 在链路中的位置 |
| --- | --- | --- |
| [Providers.java](src/main/java/dev/blindtalk/Providers.java) | ASR/LLM 适配、演示诊断、结构和逐字引文校验、有限修复 | Worker 或共享诊断计算 → 外部服务；实际请求经过 CallControl |
| [DiagnosisRound.java](src/main/java/dev/blindtalk/DiagnosisRound.java) | 共用一轮诊断与追问计算 | Providers → 校验 → FollowupPolicy；不自行提交训练或评测状态 |
| [TranscriptHints.java](src/main/java/dev/blindtalk/TranscriptHints.java) | 从原始转写提出有限的疑似术语候选 | 音频转写之后、诊断解释之前；不替换原文 |
| [FollowupPolicy.java](src/main/java/dev/blindtalk/FollowupPolicy.java) | 根据已问问题、覆盖情况和诊断裁决下一问 | 模型建议之后、轮次推进之前；保存建议与最终选择的差异 |
| [CallControl.java](src/main/java/dev/blindtalk/CallControl.java) | 统一执行权、熔断、双桶限流、预算和真实调用归属保护 | 实际 ASR/LLM/修复请求前授权，HTTP 返回后记录传输与熔断结果 |
| [ProviderCircuitBreaker.java](src/main/java/dev/blindtalk/ProviderCircuitBreaker.java) | 实例内按 ASR/LLM 维护滑动故障窗口、冷却与限量探针 | CallControl 请求许可，熔断等待由训练作业或评测单元持久化 |
| [RedisTokenBucket.java](src/main/java/dev/blindtalk/RedisTokenBucket.java) | 单脚本原子补充、扣减令牌和计算重试毫秒数 | Api 用户单桶，CallControl 用户及全局同槽双桶 |
| [CallObservations.java](src/main/java/dev/blindtalk/CallObservations.java) | 保存评测调用的追加观察、迟到事实及矛盾信息 | CallControl → 原 callId 的观察；不改有效结果、不重新扣预算 |

### 反馈与样本发布

| 文件 | 做什么 | 在链路中的位置 |
| --- | --- | --- |
| [Feedback.java](src/main/java/dev/blindtalk/Feedback.java) | 用户反馈、不可变证据快照、许可及审计 | 用户发现问题 → 固定训练现场 → 人工复核；不改原回答 |
| [QualityReview.java](src/main/java/dev/blindtalk/QualityReview.java) | 追加人工复核声明、独立版本、幂等导入及重开 | Feedback → 人工检查结果 → DatasetPublisher |
| [DatasetPublisher.java](src/main/java/dev/blindtalk/DatasetPublisher.java) | 冻结清单、校验录音、发布就绪、撤回与恢复 | 复核完成且许可有效 → 可供评测的版本化样本 |
| [QualityCli.java](src/main/java/dev/blindtalk/QualityCli.java) | 本机复核与发布命令 | 维护者 → QualityReview / DatasetPublisher；不是公共管理接口 |
| [QualityFiles.java](src/main/java/dev/blindtalk/QualityFiles.java) | 私有导入导出路径与不可变文件校验 | 复核包、发布清单、计划快照和报告的文件边界；数据库才是恢复依据 |

### 可恢复评测与报告

| 文件 | 做什么 | 在链路中的位置 |
| --- | --- | --- |
| [EvaluationCli.java](src/main/java/dev/blindtalk/EvaluationCli.java) | 创建、执行、续跑、重试、查询及报告命令 | 本机维护入口，分派到下列评测服务 |
| [EvaluationLedger.java](src/main/java/dev/blindtalk/EvaluationLedger.java) | 固定计划、管理 run/unit/attempt、租约、接受结果和显式重试 | 评测状态与恢复的 MySQL 事实源 |
| [EvaluationSingleRound.java](src/main/java/dev/blindtalk/EvaluationSingleRound.java) | 按计划顺序执行当前到期项、续租、停止失权调用 | 台账 → 共用诊断 → 台账；成功跳过，UNKNOWN 不默认重发 |
| [EvaluationReports.java](src/main/java/dev/blindtalk/EvaluationReports.java) | 冻结同一时点的结果和调用统计，导出及重导出 | 台账与观察 → 数据库报告快照 → QualityFiles；不重调模型 |
| [EvaluationRunner.java](src/main/java/dev/blindtalk/EvaluationRunner.java) | 早期预置样本的 demo 演示评估 | 仅供原规则样本检查；远程和可恢复评测使用 EvaluationCli |
| [EvaluationCandidates.java](src/main/java/dev/blindtalk/EvaluationCandidates.java) | 固定双臂身份、交替顺序和基线选题 | 创建计划和领取单元时使用；基线仅供评测 |
| [EvaluationComparison.java](src/main/java/dev/blindtalk/EvaluationComparison.java) | 统计同输入配对覆盖、路由差异和 ASR 字符错误率 | 执行器保存 ASR 指标，报告冻结时汇总；不输出真人原文 |

运行命令与维护模式边界见[开发、接口与验证指南](../docs/DEVELOPMENT.md#5-数据库迁移与离线质量--评测工具)。

## 配置、数据与迁移文件

| 文件或目录 | 含义及使用位置 |
| --- | --- |
| [application.yml](src/main/resources/application.yml) | 公共配置含缓存 TTL、`API_RATE_RPM`、各上游 RPM 和 `CIRCUIT_*` 熔断参数。demo 关闭 Redis 后使用本地缓存 |
| [application-demo.yml](src/main/resources/application-demo.yml) | demo 覆盖配置：H2、固定诊断、本地录音，关闭 Redis/RocketMQ 及 Redis 健康检查 |
| [questions.json](src/main/resources/questions.json) | 启动时由 Catalog 加载的版本化题目内容；进行中的训练读取固定题目版本 |
| [evaluation.json](src/main/resources/evaluation.json) | EvaluationRunner 的早期预置样本，标记为待人审，不是已完成人标的数据集 |
| [diagnosis-regressions.json](src/main/resources/diagnosis-regressions.json) | 术语、错误因果和追问回归场景，供配套验证脚本读取，不是线上题库 |
| [pom.xml](pom.xml) | 后端依赖与构建；修改库版本时看这里 |
| [.mvn/wrapper/maven-wrapper.properties](.mvn/wrapper/maven-wrapper.properties) | Maven Wrapper 的版本与下载地址；`mvnw.cmd` 用于 Windows，`mvnw` 用于类 Unix 环境 |

Flyway 迁移表示数据库结构的演进，按 V1 → V9 执行。**既有迁移保持原样**，后续结构变更增加新版本；不为补注释改写已应用迁移，否则会改变校验和。

| 迁移 | 对应链路 |
| --- | --- |
| [V1 training](src/main/resources/db/migration/V1__training.sql) | 账号、题库、训练、作业、录音、复练与早期调用记录的基础结构 |
| [V2 outbox delivery](src/main/resources/db/migration/V2__outbox_delivery.sql) | 消息投递租约、令牌及退避，支持中断后恢复投递 |
| [V3 workbench](src/main/resources/db/migration/V3__workbench.sql) | 作业等待与错误、录音生命周期、调用摘要等工作台扩展 |
| [V4 diagnosis guidance](src/main/resources/db/migration/V4__diagnosis_guidance.sql) | 术语提示及模型建议、最终追问的分别留痕 |
| [V5 feedback evidence](src/main/resources/db/migration/V5__feedback_evidence.sql) | 用户反馈、证据快照、许可及审计 |
| [V6 review and datasets](src/main/resources/db/migration/V6__review_and_datasets.sql) | 人工复核、样本冻结发布与撤回传播 |
| [V7 evaluation ledger](src/main/resources/db/migration/V7__evaluation_ledger_and_call_scope.sql) | 评测计划/单元/尝试及 TRAINING/EVALUATION 调用来源约束 |
| [V8 evaluation recovery](src/main/resources/db/migration/V8__evaluation_recovery.sql) | 等待、重试请求、追加观察与一致性报告快照 |
| [V9 reliability indexes](src/main/resources/db/migration/V9__reliability_indexes.sql) | 补充 `training_turn(audio_id)` 索引，支撑未引用录音清理查询 |

JSON 数据不能直接加注释，本页解释其用途。运行生成的 `target`、本地数据库、私有录音和报告导出不是下一轮应手工修改的源码。

## 测试文件怎样对应业务

共享契约按 **TrainingContract → FeedbackContract → QualityContract → EvaluationContract → RecoveryContract → ReliabilityContract → ReadCacheContract → ResilienceAndCacheContract** 逐层增加场景，最后由 H2 和 MySQL 两个测试类继承执行。它们不是八套独立应用，也不能把两库相同断言当作两倍独立业务场景。

| 文件 | 验证什么 |
| --- | --- |
| [TrainingContract.java](src/test/java/dev/blindtalk/TrainingContract.java) | 作答幂等、并发、阶段任务、存储、复练和资源归属 |
| [FeedbackContract.java](src/test/java/dev/blindtalk/FeedbackContract.java) | 反馈证据、许可、并发和越权 |
| [QualityContract.java](src/test/java/dev/blindtalk/QualityContract.java) | 复核版本、冻结发布、撤回和恢复 |
| [EvaluationContract.java](src/test/java/dev/blindtalk/EvaluationContract.java) | 台账、调用归属、预算和结果接受 |
| [RecoveryContract.java](src/test/java/dev/blindtalk/RecoveryContract.java) | 接管、未知重试、观察、一致性报告及旧计划兼容 |
| [ReliabilityContract.java](src/test/java/dev/blindtalk/ReliabilityContract.java) | Outbox 扫描并发去死锁、按主键跳过、停机租约释放、宽限期排空与历史清理 |
| [ReadCacheContract.java](src/test/java/dev/blindtalk/ReadCacheContract.java) | 共享验证无锁冷读、读写版本一致性、合并回源、旧回填拒绝、负缓存和回滚不失效 |
| [ResilienceAndCacheContract.java](src/test/java/dev/blindtalk/ResilienceAndCacheContract.java) | 共享验证 HTTP 503 熔断、零额外调用与预算/尝试、自动探针恢复和健康详情 |
| [CircuitBreakerTest.java](src/test/java/dev/blindtalk/CircuitBreakerTest.java) | 不启动 Spring，验证滑窗、探针并发和代次隔离 |
| [RedisTokenBucketTest.java](src/test/java/dev/blindtalk/RedisTokenBucketTest.java) | 指定本机 Redis 端口，验证单桶与双桶、精确等待、桶状态及 TTL |
| [ReadCacheRedisTest.java](src/test/java/dev/blindtalk/ReadCacheRedisTest.java) | 设置 `READ_CACHE_TEST_REDIS_PORT` 后验证本机真实 Redis Lua 与双实例 L1 失效 |
| [DemoTrainingTest.java](src/test/java/dev/blindtalk/DemoTrainingTest.java) | 用 H2 运行整条共享契约，不调用真实模型 |
| [MySqlTrainingTest.java](src/test/java/dev/blindtalk/MySqlTrainingTest.java) | 用 Testcontainers MySQL 运行同一契约，需要 Docker |
| [DiagnosticGuidanceTest.java](src/test/java/dev/blindtalk/DiagnosticGuidanceTest.java) | 不依赖数据库的术语与追问规则边界 |
| [LeaseFencingTest.java](src/test/java/dev/blindtalk/LeaseFencingTest.java) | 不依赖数据库的续租异常自隔离边界单测 |
| [MinioStorageTest.java](src/test/java/dev/blindtalk/MinioStorageTest.java) | 显式启用的真实本机 MinIO 集成验证，需要独立测试端点 |
| [MockMaker 配置](src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker) | 测试工具使用的模拟实现配置，不属于产品业务链路 |

最新 179 项全量回归与进程级停机对照入口见[项目 README](../README.md#可复现工程验证数据)及[开发、接口与验证指南](../docs/DEVELOPMENT.md#3-故障场景与可复现验证矩阵)。本页与注释仅作源码导航，不产生新的运行验收结论。

## 从一个现象找到要看的文件

| 想理解的问题 | 先看哪些文件 | 要抓住的链路 |
| --- | --- | --- |
| 重复提交或两设备争同一轮 | Api → Training | 归属、请求幂等、当前轮次与事务推进 |
| 转写成功后模型失败 | Worker → Providers → Training | 转写先存检查点，原阶段重试复用已保存产物 |
| MQ 重复、不可用或进程重启 | Messaging → Worker | 消息只唤醒；数据库作业领取、租约和扫描负责恢复 |
| 模型编造引文或一直追问同一件事 | Providers → TranscriptHints → FollowupPolicy | 原文不可重写，有限修复，建议和最终选题分开 |
| 调用次数为什么增加 | Providers → CallControl | 主请求与修复各自授权，频率、并发和预算是不同约束 |
| 页面断线或 Redis 通知丢失 | Events → RedisFeatures → Training | 通知提示变化，数据库快照恢复真实进度 |
| 用户说诊断不对 | Feedback → QualityReview → DatasetPublisher | 固定原证据，追加复核，满足许可后才能发布样本 |
| 评测中断能否重发 | EvaluationSingleRound → EvaluationLedger → CallObservations | 无授权才自动重做，有调用无有效结果保留未知，旧观察不能推进新尝试 |
| 报告被删或统计来自不同时点 | EvaluationReports → QualityFiles | 事务内冻结截止版本，事务外导出，重建不调模型 |

## server 之外的配套入口

| 文件 | 与后端的关系 |
| --- | --- |
| [client/src/main.js](../client/src/main.js) | 挂载前端应用和全局样式 |
| [client/src/App.vue](../client/src/App.vue) | 题库、录音、作答、失败恢复及历史工作台；使用 Api 和 Events |
| [client/src/FeedbackPanel.vue](../client/src/FeedbackPanel.vue) | 单轮反馈与许可面板；使用 Feedback 对应接口 |
| [client/src/ReviewComparison.vue](../client/src/ReviewComparison.vue) | 展示后端 ReviewComparison，不自行重新评分 |
| [client/src/style.css](../client/src/style.css) | 工作台及各面板的全局布局和响应式样式 |
| [scripts/server.ps1](../scripts/server.ps1) | 加载本机环境配置、选择 demo/full 后启动后端 |
| [scripts/quality.ps1](../scripts/quality.ps1) | 封装 QualityCli 的本机维护命令 |
| [scripts/evaluation.ps1](../scripts/evaluation.ps1) | 封装 EvaluationCli 的计划、续跑与报告命令 |
| [compose.yml](../compose.yml) | 完整模式的本地中间件编排；具体启动方式以项目 README 为准 |
| [.env.example](../.env.example) | 可公开的配置项示例；实际 `.env` 仅留在本机 |

## 后续怎样维护这份导航

新增或调整业务文件时，同轮维护文件顶部的中文职责注释和本页对应行。注释回答“干什么、前后接谁、必须守住什么边界”，不逐行翻译实现；容易混淆的正常、异常、恢复边界再补局部说明。

现有评测计划仍绑定原实现与运行包，续跑使用匹配的归档包。即使只修改注释，重新编译打包也可能改变包身份，不能用新包冒充旧计划的原实现。历史运行包与验收记录保留，新验收另记范围。
