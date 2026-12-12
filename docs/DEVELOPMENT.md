# 开发、接口与验证指南

本文档承接 [项目首页 README](../README.md) 中的开发运维细节，汇总完整 HTTP 接口、环境变量默认参数、故障复现矩阵、自动化测试与离线评测工具命令。后端 35 个生产源码文件与 11 个测试文件的逐文件职责索引见 [server 文件导航](../server/README.md)。

---

## 1. 完整 HTTP 接口清单

除注册、登录与运行配置外，其余接口均需携带 `Authorization: Bearer <token>` 请求头。本地前端开发服务（`127.0.0.1:5188`）默认将 `/api` 代理至 `http://127.0.0.1:8088`（可通过环境变量 `API_TARGET` 覆盖）。

### 账号、题库与会话

| 方法与路径 | 说明与关键边界 |
| --- | --- |
| `POST /api/auth/register` | 注册本地账号（`username` 3–40 字符，`password` 8–60 字符），返回用户 ID 与 Bearer Token |
| `POST /api/auth/login` | 登录并返回 Bearer Token |
| `GET /api/config` | 返回运行模式（`demo`）与单段录音时长上限（`maxAudioMinutes=5`） |
| `GET /api/questions` | 返回版本化题库（15 道 Java 集合/并发/数据库题目）；启用 Redis 时缓存 5 分钟，异常回退 MySQL |
| `POST /api/sessions` | 创建训练会话（`questionId`，复练时附 `reviewId`），锁定当前题目版本并生成首轮 |
| `GET /api/sessions` | 查询当前账号历史训练会话列表 |
| `GET /api/sessions/{id}` | 返回当前轮次、会话版本 `version`、历史诊断与作业快照；复练完成时附带 `reviewComparison` |
| `GET /api/sessions/{id}/events` | SSE 实时推送版本化会话快照；断线或跨实例时结合数据库快照恢复 |

### 作答、作业恢复与调用摘要

| 方法与路径 | 说明与关键边界 |
| --- | --- |
| `POST /api/sessions/{id}/turns/{turn}/answers` | 提交 `requestId`、`version` 以及 `text` 或 `audioId`，短事务写入回答、作业与 Outbox 后返回 `202`；同 `requestId` + 同指纹幂等复用，不同内容或旧版本返回 `409` |
| `GET /api/jobs/{id}` | 查询作业阶段、状态、错误码、等待原因、耗时与恢复动作（`WAIT` / `WAIT_BUDGET` / `RETRY` / `CONFIGURE_RETRY` / `RESTART`） |
| `GET /api/jobs/failed` | 查询当前账号最近 100 条可恢复失败作业（仅限当前轮次） |
| `GET /api/jobs/{id}/calls` | 返回当前用户该作业的 `TRAINING` 范围外部调用摘要（阶段、模型、修复标记、耗时、HTTP 状态、传输结果），不泄露凭据或原始响应 |
| `POST /api/jobs/{id}/retry` | 原阶段重试失败作业；转写已落库时直接从 `DIAGNOSE` 阶段继续 |

### 私有录音与次日复练

| 方法与路径 | 说明与关键边界 |
| --- | --- |
| `POST /api/audio` | `multipart/form-data` 上传录音（最大 20MB，可选 `requestId`）；同账号同 ID + 同 SHA-256 幂等返回同一录音 ID，不同内容返回冲突 |
| `GET /api/audio/{id}` | 校验录音归属后流式回听（`Cache-Control: no-store`）；匿名返回 `401`，跨账号访问返回 `404` |
| `GET /api/reviews` / `GET /api/reviews/due` | 查询当前账号全部或已到期复练任务 |
| `PATCH /api/reviews/{id}` | 提交 `{ "date": "YYYY-MM-DD" }` 调整待复练计划日期 |

### 旁路反馈与运行观测

| 方法与路径 | 说明与关键边界 |
| --- | --- |
| `POST /api/sessions/{id}/turns/{turn}/feedback` | 提交单轮反馈（转写不对 / 诊断有疑问 / 追问重复）并固定不可变证据快照；首次 `201`，幂等重放 `200`，不改原回答、不调用模型 |
| `GET /api/feedback` / `GET /api/feedback/{id}` | 游标分页查询或查看本人反馈详情（`limit` 1–50） |
| `PATCH /api/feedback/{id}/evaluation-permission` | 基于版本号 `version` 开启或撤回该条反馈的评测许可，并记录审计事件 |
| `GET /actuator/health` / `GET /actuator/metrics` | 仅默认绑定 `127.0.0.1`；暴露 `reliability` 健康详情（始终 `UP`，附积压与时钟偏差）及 Micrometer 指标（投递、冲突、接管、失权、停机释放、线程池状态、10s 采样 `blind.clock.skew`） |

---

## 2. 环境变量与默认配置

完整模式通过项目根目录的 `.env`（由 [.env.example](../.env.example) 复制，**切勿提交到仓库**）向后端注入环境变量；`demo` 模式由 [application-demo.yml](../server/src/main/resources/application-demo.yml) 自动覆盖为 H2、固定诊断和本地录音，无需任何密钥或容器。

| 分类 | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- |
| 数据库与存储 | `DB_URL` / `DB_USER` / `DB_PASSWORD` | `jdbc:mysql://127.0.0.1:3318/blindtalk` / `blindtalk` / `blindtalk-local` | 完整模式 MySQL 8 连接配置 |
| | `STORAGE` | `minio`（demo 为 `local`） | 录音存储后端（`minio` 或 `local`），切换仅影响新录音，旧记录按入库后端读取 |
| | `MINIO_URL` / `MINIO_USER` / `MINIO_PASSWORD` / `MINIO_BUCKET` | `http://127.0.0.1:9018` / `blindtalk` / `blindtalk-local-storage` / `blindtalk-audio` | MinIO 私有桶配置，经后端授权回听 |
| 中间件开关 | `REDIS_ENABLED` / `REDIS_HOST` / `REDIS_PORT` | `true`（demo 为 `false`） / `127.0.0.1` / `6388` | 入口/外部调用 Lua 限流、题库缓存与跨实例 SSE Pub/Sub 通知 |
| | `MQ_ENABLED` / `MQ_ADDRESS` | `true`（demo 为 `false`） / `127.0.0.1:9888` | RocketMQ NameServer 地址；启用时通过事务 Outbox 投递 ASR/DIAGNOSE 双 Topic |
| 外部 AI 模型 | `AI_MODE` | `remote`（demo 为 `demo`） | `demo` 使用内置固定诊断；`remote` 调用外部 ASR 与 LLM |
| | `LLM_URL` / `LLM_KEY` / `LLM_MODEL` | 空 | Chat Completions 风格完整地址、密钥与模型名（如 DeepSeek `deepseek-flash`） |
| | `ASR_URL` / `ASR_KEY` / `ASR_MODEL` | 空 | Multipart 转写接口完整地址（接收 `file` 与 `model`，读取响应 `text` 字段） |
| | `FFMPEG` | `ffmpeg` | 服务端音频转码（16 kHz 单声道 16-bit PCM WAV）可执行文件路径 |
| 并发与恢复 | `ASR_THREADS` / `DIAGNOSIS_THREADS` | `2` / `2` | 分阶段独立 `ThreadPoolExecutor`（`SynchronousQueue` + `AbortPolicy`）线程数 |
| | `RECOVERY_DELAY_MS` | `5000` | 数据库补偿扫描周期（毫秒） |
| | `SHUTDOWN_GRACE_MS` | `20000` | `SmartLifecycle` 优雅停机排空宽限期（毫秒）；超时后取消在途 HTTP 并事务释租约 |
| | `OUTBOX_RETENTION_HOURS` | `168` | 已投递 Outbox 记录保留时长（默认 7 天），按主键分批清理 |
| 读链路缓存 | `CACHE_ENABLED` | `true` | 启用 Caffeine L1 + Redis L2 多级缓存、Single-flight 与版本单调 Lua 防脏写 |
| | `SESSION_CACHE_TTL_SEC` / `TOKEN_CACHE_TTL_SEC` / `QUESTION_CACHE_TTL_SEC` | `30` / `30` / `300` | 会话快照、访问令牌与题库缓存基础 TTL（秒；Redis 写入附加随机抖动） |
| 限流与预算 | `API_RATE_RPM` | `30` | 入口按用户限流，每分钟补充数同时为桶容量 |
| | `ASR_USER_RPM` / `ASR_GLOBAL_RPM` | `5` / `30` | ASR 用户桶和全局桶的容量与每分钟补充数 |
| | `LLM_USER_RPM` / `LLM_GLOBAL_RPM` | `10` / `30` | LLM（含修复调用）用户桶和全局桶的容量与每分钟补充数 |
| 上游熔断 | `CIRCUIT_ENABLED` | `true` | 启用实例内、按提供方独立的熔断器 |
| | `CIRCUIT_WINDOW_SIZE` / `CIRCUIT_MINIMUM_CALLS` | `10` / `5` | 滑窗样本数与判断故障率的最小样本数 |
| | `CIRCUIT_FAILURE_RATE_THRESHOLD` | `0.5` | 打开熔断器的故障率阈值 |
| | `CIRCUIT_OPEN_DURATION_MS` / `CIRCUIT_HALF_OPEN_PROBES` | `30000` / `2` | 冷却毫秒数与半开要求的成功探针数 |
| | `DAILY_CALL_BUDGET` | `100` | 单用户每日外部调用额度上限（训练与评测同事务共享预占） |
| 离线评测 | `EVALUATION_LEASE_MS` / `EVALUATION_BACKOFF_MS` | `180000` / `1000` | 评测运行租约时长与 429/5xx 自动退避基数 |

> **DeepSeek `deepseek-flash` 适配说明**：将 `LLM_URL` 填为 `https://api.deepseek.com/chat/completions`。后端默认对其启用 `response_format=json_object`、关闭思考模式并限制输出 2048 tokens，诊断结果仍须通过结构与逐字引文校验（允许最多 1 次修复调用）。

---

## 3. 故障场景与可复现验证矩阵

以下核心工程边界均已沉淀为共享契约测试（同时在 H2 与 Testcontainers MySQL 8 上执行）及独立进程级脚本：

| 故障场景 | 后端机制 | 验证入口 | 通过条件 |
| --- | --- | --- | --- |
| 超时重发与双端并发提交 | `(user_id, request_id)` 唯一键 + SHA-256 请求指纹 + 会话 `SELECT FOR UPDATE` 与 `version` 校验 | `TrainingContract` / `scripts/smoke.mjs` | 相同重发复用原作业；不同内容或旧版本返回 `409`，只推进一次 |
| 高并发读锁竞争与旧缓存脏写 | 对外快照改为 MySQL `REPEATABLE READ` 无锁读；Caffeine L1 + Redis L2 + Single-flight + `ver/min_ver` 版本单调 Lua + `afterCommit` Pub/Sub 跨实例失效 | `ReadCacheContract` / `ReadCacheRedisTest` / `scripts/bench-cluster.mjs` | 持写锁时不阻塞冷读；双实例压测读 QPS 7.21×、行锁等待 -94.9%，实测拦截 90 次旧缓存脏写 |
| 上游 503 故障与令牌桶边界突刺 | `ProviderCircuitBreaker` 环形滑窗三态熔断（`CIRCUIT_OPEN` 退避不扣预算/尝试）+ `RedisTokenBucket` `1/60000` 整数计量单/双桶 Lua | `CircuitBreakerTest` / `RedisTokenBucketTest` / `ResilienceAndCacheContract` / `scripts/bench-cluster.mjs` | 4 次 503 触发熔断后 `callsWhileOpen=0, attempts=0` 且半开自愈；令牌桶精准毫秒补充、拒绝不扣原值 |
| Outbox 扫描与阶段事务死锁 | 删去子查询批量更新，改为无锁读 `LEFT JOIN job` 后严格按主键单行跳过/领取，单行冲突不中断整批 | `ReliabilityContract#outboxScanAndStageTransitionsDoNotDeadlock` | MySQL 并发压力用例（4 写 + 1 扫描）修改前 5.53s 复现 `Deadlock found`，修改后 0 死锁 |
| 转写完成后进程强杀 | 转写产物与阶段更新同事务落库形成 Checkpoint，租约过期或重启后从 `DIAGNOSE` 接续 | `TrainingContract` / `scripts/verify-recovery.mjs` | 重启恢复不重跑 ASR，仅重新执行诊断且只生成一个下一轮 |
| 旧执行者迟到写回与续租异常 | 写入前核对 `lease_token`、`lease_until` 与当前轮；续租 0 行明确失权，异常且 `now + interval >= leaseUntil` 本地自隔离 | `LeaseFencingTest` / `TrainingContract` | 失权立即取消在途 HTTP，迟到结果被拒写，无双推进 |
| 优雅停机与秒级重启恢复 | `SmartLifecycle`（`DEFAULT_PHASE - 4096`，Tomcat 停流后、HikariPool 关闭前）排空并在宽限期满后取消在途请求、事务释租约（`SHUTDOWN_RELEASED`，不额外消耗 `attempts`） | `ReliabilityContract` / `scripts/verify-graceful-shutdown.mjs` | 30s 租约进程级实验：旧包重启恢复 28.36s → 新包 5.51s（就绪后 15ms 完成） |
| 模型虚构引文或结构错误 | 逐字校验引文是否回指原回答/转写，失败允许 1 次结构修复，两次仍无效保留可见失败状态 | `TrainingContract` | 首次无效结果不推进轮次；修复通过后推进并独立记录两次调用 |
| Broker 不可用或消息重复投递 | 事务 Outbox 令牌领取 + 指数退避（上限 60s）+ 数据库补偿扫描 + 消费侧作业条件领取 | `TrainingContract` / `ReliabilityContract` | Broker 故障期间作业可被扫描接管，重复消息不会重复推进 |
| 录音引用与未引用清理并发 | MySQL 行锁 + `UPLOADING` / `READY` / `CLEANING` / `DELETED` 状态互斥 + `V9` `training_turn(audio_id)` 索引 | `TrainingContract` / `MinioStorageTest` | 已关联回答的录音不会被清理误删；跨账号回听返回 `404` |

---

## 4. 自动化测试与验证脚本

### 全量后端测试（H2 + Testcontainers MySQL 8）

需要本机已启动 Docker（用于 Testcontainers MySQL 8.0.44 契约测试）：

```powershell
# Windows PowerShell（自动定位本机 JDK 与项目内 Maven 缓存）
pwsh -File scripts/server.ps1 -Test
```

macOS / Linux：

```bash
cd server
./mvnw test
```

若本机额外运行了真实 Redis（默认 `127.0.0.1:6388`）或真实 MinIO 测试服务（默认 `127.0.0.1:9018`），可一并开启对应真实中间件集成测试：

```powershell
$env:READ_CACHE_TEST_REDIS_PORT = '6388'
$env:TOKEN_BUCKET_TEST_REDIS_PORT = '6388'
$env:MINIO_INTEGRATION = 'true'
pwsh -File scripts/server.ps1 -Test
```

> 若官方 MinIO 容器镜像拉取受限，可使用 `pwsh -File scripts/minio.ps1 -Mode build` 与 `-Mode run` 从源码在本地 `.data/` 目录构建并启动仅监听 `127.0.0.1:9018/9019` 的测试实例。

### 冒烟、压测与进程级故障脚本

```powershell
# 1. 四轮训练与重发幂等冒烟（需后端运行在 8088）
node scripts/smoke.mjs

# 2. 并发提交压测（默认 10 路，可通过参数调整，结果写入 .data/load-result.json）
node scripts/load.mjs

# 3. 进程级优雅停机与重启恢复对照（自动拉起/停止受控桩与测试后端）
node scripts/verify-graceful-shutdown.mjs

# 4. 进程强杀转写 Checkpoint 恢复与存储切换验证（需先打包并启动完整模式依赖）
node scripts/verify-recovery.mjs

# 5. 双实例混合读写、跨实例 SSE/缓存失效、停机接管与令牌桶/熔断验收（需 Docker compose 运行 mysql/redis/rocketmq）
node scripts/bench-cluster.mjs --label after --jar server/target/blind-talk-0.1.0.jar --out .data/perf/after-result.json
```

---

## 5. 数据库迁移与离线质量 / 评测工具

### Flyway 迁移演进（V1 → V9）

所有结构变更通过 Flyway 管理（位于 `server/src/main/resources/db/migration/`），已应用迁移保持只读不可改写：

- `V1__training.sql`：账号、版本化题库、训练会话、轮次、作业、Outbox、音频、复练任务与调用记录基础表
- `V2__outbox_delivery.sql`：Outbox 投递令牌、租约、尝试次数、退避时间与最近错误
- `V3__workbench.sql`：作业等待原因/耗时、音频存储后端与生命周期状态、调用摘要扩展
- `V4__diagnosis_guidance.sql`：术语提示（保留原文不改写）与追问路由决策留痕
- `V5__feedback_evidence.sql`：旁路用户反馈、类型化不可变证据快照、评测许可版本与审计
- `V6__review_and_datasets.sql`：人工复核版本、两阶段冻结发布清单与许可撤回传播
- `V7__evaluation_ledger_and_call_scope.sql`：评测台账（`eval_run`/`eval_unit`/`eval_attempt`）及 `TRAINING`/`EVALUATION` 互斥外键约束
- `V8__evaluation_recovery.sql`：评测数据库租约接管、显式幂等重试、迟到追加观察与报告冻结快照
- `V9__reliability_indexes.sql`：补充 `training_turn(audio_id)` 索引，支撑未引用录音清理查询

### 本机维护与可恢复评测 CLI

项目内置两条维护模式命令行入口（启动时自动关闭训练 Worker、Outbox 投递、RocketMQ 与录音清理，避免干扰用户正常训练队列）：

- **人工复核与冻结样本发布**：`scripts/quality.ps1`（封装 `QualityCli`），支持导出待复核包、幂等导入人工复核、按 MySQL 清单两阶段发布不可变数据集、校验与撤回传播。
- **可恢复离线评测与成对对照**：`scripts/evaluation.ps1`（封装 `EvaluationCli`），默认 `demo` 模式零远程调用，支持 `create`、`execute`、`resume`、`retry-unknown`、`retry-failed`、`inspect`、`report`、`export-report`。支持 `plan-v3` 同输入双候选配对与独立 ASR 重放，并在数据库锁下冻结一致性报告。
- **早期预置样本演示入口**：先在 `server/` 下打包 `mvnw package -DskipTests`，再运行：
  ```bash
  java -jar target/blind-talk-0.1.0.jar \
    --spring.profiles.active=demo \
    --spring.main.web-application-type=none \
    --blind.worker-enabled=false \
    --blind.evaluate=true
  ```
  该旧入口仅用于本地 `demo` 规则回归检查，远程调用统一由 `EvaluationCli` 经真实用户日预算与运行额度控制。
