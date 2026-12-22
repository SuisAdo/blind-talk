# BlindTalk · 盲讲训练场

> **合上答案，用自己的话讲一遍。**
> 面向 Java 后端面试准备的 AI 多轮语音训练平台 —— 聚焦高并发读链路与高延迟外部调用下的**多级缓存与版本化防脏写、并发一致性、InnoDB 死锁治理、租约执行权、Lua 令牌桶与上游熔断、以及 `SmartLifecycle` 优雅停机恢复**。

![Java 21](https://img.shields.io/badge/Java-21-orange)
![Spring Boot 3.5.9](https://img.shields.io/badge/Spring%20Boot-3.5.9-brightgreen)
![MySQL 8.0](https://img.shields.io/badge/MySQL-8.0-blue)
![Caffeine](https://img.shields.io/badge/Caffeine-L1%20Cache-yellow)
![Redis 7.4](https://img.shields.io/badge/Redis-7.4-red)
![RocketMQ 5.3](https://img.shields.io/badge/RocketMQ-5.3-blueviolet)
![MinIO](https://img.shields.io/badge/MinIO-Private%20Audio-C72E49)
![Vue 3](https://img.shields.io/badge/Vue-3.5-42b883)
![Tests 196 Passing](https://img.shields.io/badge/Tests-196%20Passing%20%7C%200%20Deadlocks-success)

---

## 面试项目分享与全解入口

> 本仓库不仅包含可运行的完整工程源码，也整理了完整的 **Java 后端面试项目讲解、简历写法、高频连环追问与工程演进记录**，方便直接用于面试复盘与项目分享：
>
> - **[全解-BlindTalk](docs/interview/全解-BlindTalk.md)**：按「开场总述 → 11 张核心表与小明语音实战串联 → Redis 全流程表 → 读写全链路总览 → 6 条核心亮点逐章追问 → 实测口径与避坑」展开的完整面经。
> - **[离线交互式备考手册（全解-BlindTalk.html）](docs/interview/全解-BlindTalk.html)**：零外链单文件交互手册（克隆/下载后双击即开），集成 8 张离线彩色 SVG 图表、5 大后端全流程动画演示、一键遮答案自测与彩色 PDF 导出。
> - **[面试考前速查卡](docs/interview/面试考前速查卡.md)**：考前 10 分钟速览，含 2 分钟总述、30 秒口述骨架、Top 19 连环拷打与精准参数/雷区表。
> - **[项目简历模板](docs/interview/项目简历.md)**：最终定稿版 6 条精炼简历、章节映射表与「简历明写 / 口述补充 / 诚实边界」实测对照表。
> - **[分模块专题资料](docs/interview/面试资料/README.md)**：`01`～`14` 分模块深度拆解（并发、Outbox、租约、限流熔断、私有存储、AI 诊断与可恢复评测）。
> - **[工程改进历程](docs/interview/改进历程.md)**：从初始设计到并发、死锁治理、多级缓存、限流熔断与双实例压测的完整演进索引。

---

## 为什么做这个项目？

很多背过八股文的同学，换一个场景题面就讲不清底层原理。**BlindTalk** 围绕「**独立作答 → 逐字原话证据诊断 → 最多 2 轮针对性追问 → 变式题迁移 → 次日换题复练对照**」构建训练闭环，内置集合、并发、数据库 15 道版本化 Java 核心题，并按稳定考查点对比初练与次日复练的原话证据。

在后端工程上，ASR 转写与 LLM 诊断是**秒级高延迟且不可靠的外部 I/O**。本项目的核心工程实践不在于简单封装模型 API，而在于解决真实异步链路中的六类经典难题：

1. **网络重发与双端同时提交**不能跳轮、不能重复创建作业；
2. **事务 Outbox 扫描与状态推进并发**不能触发 InnoDB 反向加锁死锁；
3. **长耗时外部调用期间**必须续租保活，续租失败或进程宕机时要能安全自隔离与接管，迟到结果不得污染状态；
4. **服务发布/重启时**不能让正在运行的任务苦等 3 分钟租约过期，必须在连接池关闭前优雅排空并即时释放租约；
5. **慢外部调用**不能拖垮 Web 线程或打穿 API 预算与频控；
6. **私有录音上传、引用与清理**并发时不能误删已关联回答的音频，且页面刷新/断线后必须无损恢复进度。

---

## 系统架构与核心链路

### 1. 整体架构拓扑

```mermaid
flowchart LR
    Client["Vue 3 工作台<br/>HTTP + SSE"] --> API["Api / Auth<br/>Lua 令牌桶 + 缓存鉴权"]

    subgraph ReadPath["高并发读链路"]
        API --> ReadCache["ReadCache<br/>Caffeine L1 + Redis L2<br/>Single-flight + 版本单调 Lua"]
        ReadCache -. "miss -> RR 只读快照" .-> MySQL
    end

    subgraph Sync["受理短事务 · 202"]
        API --> Training["Training<br/>FOR UPDATE / version<br/>requestId 幂等"]
        Training --> MySQL[("MySQL 8.0<br/>Flyway V1-V9")]
        Training -. "afterCommit PubSub 失效 L1" .-> ReadCache
    end

    subgraph Async["异步调度与执行"]
        MySQL --> Outbox["Messaging<br/>无锁读按主键投递<br/>7d 分批清理"]
        Outbox --> MQ["RocketMQ 5.3<br/>ASR / DIAGNOSE"]
        MySQL -. "5s 扫描补偿" .-> Worker
        MQ --> Worker["Worker<br/>SynchronousQueue 池<br/>心跳自隔离 + SmartLifecycle"]
    end

    subgraph Guard["调用韧性与存储"]
        Worker --> CallControl["CallControl<br/>滑窗熔断 + 双令牌桶 Lua<br/>MySQL 预算事务"]
        CallControl --> Providers["Providers<br/>ASR / LLM + 引文校验"]
        API --> Audio["AudioStorage<br/>MinIO 私有桶 + 状态机"]
        Worker --> Audio
    end

    Worker --> Events["Events / Redis PubSub<br/>跨实例快照推送"]
    Events --> Client
```

### 2. 一次回答从提交到故障恢复的边界

```mermaid
sequenceDiagram
    autonumber
    participant U as Vue 3 工作台
    participant T as Api / Training
    participant DB as MySQL (InnoDB)
    participant M as Outbox / RocketMQ
    participant W as Worker + Heartbeat
    participant C as CallControl + Providers

    U->>T: POST /answers (requestId, version, text/audioId)
    T->>DB: 短事务: 会话 FOR UPDATE + 唯一键/指纹校验 + 写回答/作业/Outbox
    DB-->>T: Commit
    T-->>U: 202 Accepted (jobId)

    M->>W: 投递阶段通知 (或 5s DB 补偿扫描兜底)
    W->>DB: 条件 UPDATE 领取作业 (写入 UUID lease_token)
    loop 每隔 lease/3 独立心跳池续租
        W->>DB: 校验 token + stage + 状态续租 (异常触边界即 fenced 自隔离)
    end

    alt 语音回答 (ASR 阶段)
        W->>C: Redis Lua 限流 + 短事务预占预算 -> 调用 ASR
        C-->>W: 转写文本
        W->>DB: 事务保存转写 Checkpoint + 推进至 DIAGNOSE + 新插 Outbox
    end

    W->>C: Redis Lua 限流 + 短事务预占预算 -> 调用 LLM (支持 1 次引文修复)
    C-->>W: 校验通过的结构化诊断与追问
    W->>DB: 核对 lease_token + 当前轮 -> 事务保存诊断、生成下一轮并更新游标
    W-->>U: Redis Pub/Sub -> SSE 推送最新数据库快照
```

---

## 核心后端工程亮点

所有机制均在源码中落地，点击右侧路径可直接阅读带中文职责注释的对应实现：

| 模块 | 解决的工程问题与核心机制 | 源码入口 |
| --- | --- | --- |
| **高并发读链路与多级缓存** | 拆除 `Training.snapshot()` 读行锁，改为 MySQL `REPEATABLE READ` 无锁一致性快照读；引入 **Caffeine L1 + Redis L2 多级缓存**（覆盖题库、访问令牌与会话快照）、进程内 **Single-flight** 防击穿、短 TTL 负缓存防穿透与随机 TTL 防雪崩；基于会话单调 `version` 以 **Redis `ver/min_ver` 双 Lua 脚本**拒绝旧读脏写，全部写路径在 **`afterCommit`** 推进水位并经 Pub/Sub 跨实例失效 L1。 | [`ReadCache.java`](server/src/main/java/dev/blindtalk/ReadCache.java)<br>[`Training.java`](server/src/main/java/dev/blindtalk/Training.java) |
| **轮次并发控制与幂等** | 以 MySQL `SELECT FOR UPDATE` 行锁、`version` 乐观校验、`(user_id, request_id)` 联合唯一索引及 SHA-256 内容指纹区分超时重发与双端并发；短事务原子提交诊断、下一轮与会话游标，防止跳轮或重复推进。 | [`Training.java`](server/src/main/java/dev/blindtalk/Training.java) |
| **Outbox 死锁治理与可靠投递** | 基于 RocketMQ 双阶段 Topic 与事务 Outbox 解耦 ASR/诊断；定位并根除原批量子查询 `UPDATE outbox ... EXISTS (SELECT ... FROM job)` 与阶段事务反向加锁导致的 InnoDB 死锁，改为**无锁读 `LEFT JOIN` + 按主键单行跳过/领取**、令牌回写、指数退避（上限 60s）与 7 天按主键分批清理。 | [`Messaging.java`](server/src/main/java/dev/blindtalk/Messaging.java) |
| **租约执行权与优雅停机** | MySQL 条件更新领取 + UUID `lease_token` + 独立心跳池（`lease/3` 续租与独立查询超时），更新 0 行明确失权、异常且 `now + interval >= leaseUntil` 时本地自隔离（`fenced`）取消在途 HTTP；ASR 落库为 Checkpoint 供重试复用；实现 **`SmartLifecycle`（`DEFAULT_PHASE - 4096`，Tomcat 停流后、HikariPool 关闭前）**，宽限期排空后取消在途请求并事务释放租约（`SHUTDOWN_RELEASED`，不额外消耗 `attempts`）。 | [`Worker.java`](server/src/main/java/dev/blindtalk/Worker.java) |
| **双阶段线程池与容量保护** | ASR 与诊断分别配置 `ThreadPoolExecutor` + `SynchronousQueue` + `AbortPolicy` 隔离每实例并发，拒绝后由持久化作业扫描兜底；限流/熔断等待落库释放线程；OkHttp 配置多级超时（10s/40s/45s）并禁用连接失败自动重试。 | [`Worker.java`](server/src/main/java/dev/blindtalk/Worker.java)<br>[`Providers.java`](server/src/main/java/dev/blindtalk/Providers.java) |
| **Lua 原子令牌桶、上游熔断与预算归属** | 单脚本 `1/60000` 整数计量 **Redis Lua 令牌桶**（入口单桶 + 上游 `{ASR}`/`{LLM}` 同槽双桶，拒绝不扣原值并返回精确退避毫秒）；按提供方维护纯 Java 环形滑窗 **三态熔断器（`CLOSED/HALF_OPEN/OPEN` + 代次隔离）**，503 熔断在预算与 `attempts` 前直接 `CIRCUIT_OPEN` 退避释线程；MySQL 短事务条件预占日额度并以 CHECK 互斥与复合外键固定调用归属。 | [`CallControl.java`](server/src/main/java/dev/blindtalk/CallControl.java)<br>[`RedisTokenBucket.java`](server/src/main/java/dev/blindtalk/RedisTokenBucket.java)<br>[`ProviderCircuitBreaker.java`](server/src/main/java/dev/blindtalk/ProviderCircuitBreaker.java) |
| **私有录音生命周期与跨实例恢复** | MinIO 私有桶授权回听，上传按 `(user_id, request_id)` + SHA-256 指纹与租约去重；通过 MySQL 行锁、`UPLOADING`/`READY`/`CLEANING`/`DELETED` 状态互斥与 `V9` `training_turn(audio_id)` 索引协调引用与 24h 残留清理；Redis Pub/Sub + 独立有界通知池 + SSE 版本化快照保障断线刷新无损恢复；Micrometer 暴露投递、冲突、缓存、熔断、失权与时钟偏差指标。 | [`AudioStorage.java`](server/src/main/java/dev/blindtalk/AudioStorage.java)<br>[`Events.java`](server/src/main/java/dev/blindtalk/Events.java)<br>[`ReliabilityMetrics.java`](server/src/main/java/dev/blindtalk/ReliabilityMetrics.java) |

---

## 工作台实拍界面

以下截图均在本地运行最新代码实时截取（无密钥演示模式）：

### 1. 题库工作台（15 道版本化 Java 核心题，按集合 / 并发 / 数据库筛选）

![BlindTalk 题库工作台](docs/assets/01-question-bank.png)

### 2. 多轮盲讲与原话证据诊断（逐字引文校验、缺陷判定与针对性追问）

![BlindTalk 多轮诊断与逐字引文](docs/assets/02-training-diagnosis.png)

### 3. 次日变式复练前后对照（同一考查点 `可见性与原子性`：需纠正 → 已说明 · 理解改善）

![BlindTalk 同一考查点复练前后对照](docs/assets/03-review-comparison.png)

<details>
<summary>点击展开：复练计划页截图（支持按日期调整待复练任务）</summary>

![BlindTalk 复练计划](docs/assets/04-review-plan.png)

</details>

---

## 可复现工程验证数据

> **声明**：所有结果均基于本机与可控容器/替身环境实测，标注具体前置条件，**不代表线上生产吞吐、生产 SLA 或大模型整体准确率提升结论**。

### 1. 双实例 Before vs After 调优实测对比（`scripts/bench-cluster.mjs`）

> 本机 Docker `MySQL 8.0.44 + Redis 7.4 + RocketMQ 5.3.4` + 固定 80ms 可控 HTTP 替身，2 台实例（`:8188`/`:8189`），完全相同参数（15s 混合读写：12 活跃会话 + 12 条 SSE 长连接 + 24 路并发读 + 持续写提交）：

| 观测指标 | Before（去读锁与多级缓存前） | After（多级缓存 + 令牌桶 + 熔断后） | 实测变化 |
| --- | --- | --- | --- |
| **读快照 QPS / 总完成量** | 117.6 req/s（1,764 次） | **848.0 req/s（12,720 次）** | **7.21×（+621%）** |
| **读快照延迟 p50 / p95 / p99** | 161.0 / **384.3** / 535.3 ms | 15.8 / **72.9** / 123.9 ms | **p50 -90.2%，p95 -81.0%，p99 -76.9%** |
| **题库读 QPS / p95** | 29.4 req/s / 168.9 ms | **212.0 req/s / 34.7 ms** | **7.21×，p95 -79.5%** |
| **写提交完成量 / p95** | 49 单 / 679.0 ms | **63 单 / 422.2 ms** | **+28.6%，写 p95 -37.8%** |
| **MySQL `Innodb_row_lock_waits`** | 1,216 次 | **62 次** | **-94.9%** |
| **MySQL `Innodb_row_lock_time`** | 77,427 ms（77.4s） | **1,723 ms（1.7s）** | **-97.8%** |
| **MySQL `Com_select`** | 16,831 条 | **4,586 条** | **-72.8%（单读请求 SQL -96.2%）** |
| **缓存命中 / 击穿合并 / 脏写拦截** | — | 命中率 **90.7%** · Single-flight **2,496 次** · `stale_rejected` **90 次** | 0 错误，跨实例零旧版本脏读 |

### 2. 全量回归与故障演练矩阵

| 验证项 | 实测结果 | 实验范围与复现入口 |
| --- | --- | --- |
| **全量自动化契约与单测** | **196 项执行通过**（0 失败 / 0 错误 / 0 死锁） | H2 88 + Testcontainers MySQL 8.0.44 88 + 规则 11 + 熔断单测 5 + 真实 Docker Redis 令牌桶 2 & 缓存失效 1 + 续租 1（另真实本机 MinIO 3 项已在既有基线验收） |
| **上游 503 熔断与令牌桶验证** | 4 次 503 触发 `OPEN`，打开期 **`callsWhileOpen=0`、`attempts=0`**，冷却后自动半开自愈 `CLOSED` | 双实例 `scripts/bench-cluster.mjs --label after` + `ResilienceAndCacheContract` + `RedisTokenBucketTest` |
| **MySQL Outbox 并发死锁前后对照** | 修改前 **5.53s 稳定复现 `Deadlock found`** → 修改后 **0 死锁** | 4 写线程高频推进阶段 + 1 扫描线程紧密轮询 5s（`MySqlTrainingTest#outboxScanAndStageTransitionsDoNotDeadlock`） |
| **进程级优雅停机与重启恢复** | 30s 租约重启恢复 **`28.36s` → `5.51s`**（新包回归 4.88s 干净退出、就绪后 **38ms** 恢复） | 独立 H2 + 本机可控 HTTP 桩，30s 租约、3s 宽限期（`node scripts/verify-graceful-shutdown.mjs`） |
| **转写 Checkpoint 强杀恢复** | 强杀重启后 **ASR 仅执行 1 次**，仅生成一个下一轮 | 独立库 + 受控桩强杀验证转写复用与过期执行者拒写（`node scripts/verify-recovery.mjs`） |

---

## 3 步快速启动

> 前置要求：**JDK 21+**、**Node.js 22.12+**（`npm` 或 `pnpm`）；使用完整中间件模式时额外需要 **Docker Desktop**（启动前请确保 Docker 引擎处于运行状态）。  
> **终端提示**：Windows 请在 **PowerShell**（而非 CMD）中进入仓库根目录执行以下命令；未安装 PowerShell 7（`pwsh`）时，使用系统自带的 `powershell` 即可。

### 方式一：无密钥演示模式（推荐，1 分钟体验）

无需 Docker、Redis、RocketMQ 或任何 AI API Key，使用内置 H2 文件库与固定演示诊断。

**第 1 步：启动后端（默认监听 `127.0.0.1:8088`）**

- **方式 A（推荐，直接运行已打包 JAR，秒级启动）**：

```powershell
# Windows PowerShell
java -jar server\target\blind-talk-0.1.0.jar --spring.profiles.active=demo
```

```bash
# macOS / Linux
java -jar server/target/blind-talk-0.1.0.jar --spring.profiles.active=demo
```

- **方式 B（从源码编译启动；首次运行会往 `.maven/repository` 下载依赖）**：

```powershell
# Windows PowerShell 5.1（已安装 PowerShell 7 可改用 pwsh）
powershell -ExecutionPolicy Bypass -File scripts\server.ps1
```

```bash
# macOS / Linux
cd server && ./mvnw spring-boot:run -Dspring-boot.run.profiles=demo
```

**第 2 步：启动前端工作台（默认监听 `127.0.0.1:5188`）**

新开一个终端标签页进入 `client` 目录：

```powershell
cd client
npm install
npm run dev
# 如本机已配置 pnpm，也可使用：pnpm install --frozen-lockfile; pnpm dev
```

**第 3 步：浏览器体验完整闭环**

1. 打开 `http://127.0.0.1:5188`，注册一个本地账号。
2. 选择 **「为什么 volatile 修饰的 count++ 仍会丢更新？」**：
   - 尝试先答 `volatile 修饰的 count++ 就是原子的` → 系统标出 `需纠正` 与原话引文，并触发底层机制追问；
   - 继续答完追问与库存变式题，即可在 **「复练计划」** 中看到生成的复练任务；
3. 点击 **「开始复练」**，在库存变式题中回答 `检查库存和扣减必须一起完成` → 完成页将展示 **「同一考查点 · 复练前后对照（理解改善）」**。

---

### 方式二：完整中间件模式（MySQL + Redis + RocketMQ + MinIO + 可选真实 ASR/LLM）

> 由于 Docker Hub / Quay 公开仓库已不再提供免费 `minio/minio` 镜像，推荐将 **MySQL / Redis / RocketMQ（Docker）** 与 **MinIO（本机源码编译版）** 分别启动；若所在环境有可用的私有 MinIO 镜像，也可直接运行 `docker compose up -d`。

**第 1 步：确保 Docker Desktop 已启动，生成 `.env` 并启动 MySQL + Redis + RocketMQ**

打开第 1 个 PowerShell 窗口，进入项目根目录：

```powershell
cd <项目根目录>

# 1. 复制环境变量模板（密钥仅留在本机 .env，已被 .gitignore 忽略）
Copy-Item .env.example .env

# 2. 启动 MySQL 8.0.44 / Redis 7.4 / RocketMQ 5.3.4
docker compose up -d mysql redis broker
docker compose ps
```

确认 `mysql`（`healthy`）、`redis`、`namesrv`、`broker` 均为 `Up` 状态。

**第 2 步：启动本机 MinIO（监听 `127.0.0.1:9018`，控制台 `http://127.0.0.1:9019`）**

新开第 2 个 PowerShell 标签页运行（保持该窗口开启）：

```powershell
cd <项目根目录>

# 如首次使用尚未编译 .data/recovery/tools/minio.exe，先执行一次：
# powershell -ExecutionPolicy Bypass -File scripts\minio.ps1 -Mode build

powershell -ExecutionPolicy Bypass -File scripts\minio.ps1
```

> 若无需演示 MinIO 控制台，也可跳过本步，直接在 `.env` 中增加 `STORAGE=local` 回退到本地私有目录存储。

**第 3 步：以 `full` 模式启动后端（监听 `127.0.0.1:8088`）**

新开第 3 个 PowerShell 标签页运行（保持该窗口开启）：

- **方式 A（推荐，加载 `.env` 后直接运行已打包 JAR）**：

```powershell
# Windows PowerShell
cd <项目根目录>
Get-Content .env | ForEach-Object { if ($_ -match '^([A-Z][A-Z0-9_]*)=(.*)$') { [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process') } }
java -jar server\target\blind-talk-0.1.0.jar --spring.profiles.active=full
```

```bash
# macOS / Linux（在项目根目录执行）
set -a && source .env && set +a
java -jar server/target/blind-talk-0.1.0.jar --spring.profiles.active=full
```

- **方式 B（从源码编译启动）**：

```powershell
# Windows PowerShell 5.1（已安装 PowerShell 7 可改用 pwsh）
cd <项目根目录>
powershell -ExecutionPolicy Bypass -File scripts\server.ps1 -Mode full
```

看到 Flyway 迁移完成且日志出现 `Started Application` 即启动成功。

**第 4 步：启动前端工作台（监听 `127.0.0.1:5188`）**

新开第 4 个 PowerShell 标签页运行：

```powershell
cd <项目根目录>\client

# 首次启动前先安装依赖（已安装过可跳过这行）
npm install

npm run dev
```

看到 `http://127.0.0.1:5188` 后，用浏览器打开 **`http://127.0.0.1:5188`** 即可开始完整中间件模式演示。

- **接入真实模型**：默认 `.env` 中 `AI_MODE=demo`（走完整中间件但保留可控固定诊断）；如需真实模型，在 `.env` 设置 `AI_MODE=remote`，填入 `LLM_URL` / `LLM_KEY` / `LLM_MODEL`（已验证 DeepSeek `deepseek-flash`）与 `ASR_URL` / `ASR_KEY` / `ASR_MODEL`（已验证硅基流动 `FunAudioLLM/SenseVoiceSmall`）。
- **语音录音与 FFmpeg**：在前端点击「录音回答」需要本机可用 `ffmpeg` 将浏览器录音转码为 16 kHz WAV；若提示「重新上传录音」且无法提交，请确认 MinIO（或 `STORAGE=local`）已就绪，并执行 `winget install Gyan.FFmpeg` 后将 `ffmpeg.exe` 绝对路径写入 `.env` 的 `FFMPEG=`，再重启后端。

---

## 项目结构与延伸文档

```text
blind-talk/
├─ server/                         Java 21 + Spring Boot 3.5.9 后端工程
│  ├─ README.md                    后端 39 个源码文件、16 个测试与 V1-V9 迁移逐文件导航
│  ├─ pom.xml                      Maven 依赖与打包配置
│  └─ src/
│     ├─ main/java/dev/blindtalk/  核心业务、并发事务、Outbox、Worker、限流与评测实现
│     ├─ main/resources/           application*.yml、题库 JSON 与 Flyway V1-V9 迁移
│     └─ test/java/dev/blindtalk/  H2 / Testcontainers MySQL / MinIO 共享业务契约测试
├─ client/                         Vue 3 + Vite 7 训练工作台前端
│  └─ src/                         App.vue / ReviewComparison.vue / FeedbackPanel.vue
├─ scripts/                        启停、冒烟、压测、停机恢复对照与离线维护脚本
├─ docs/
│  ├─ DEVELOPMENT.md               完整 API 清单、配置参数、故障验证矩阵与评测 CLI 指南
│  ├─ interview/                   Java 面试项目分享、全解、速查卡、简历与分模块资料
│  └─ assets/                      工作台实时截图
├─ compose.yml                     MySQL / Redis / RocketMQ / MinIO 本地编排
├─ broker.conf                     RocketMQ Broker 本地配置
└─ .env.example                    公开环境变量模板
```

- **源码逐文件导读**：[`server/README.md`](server/README.md)（含训练主链路与反馈评测旁路图，所有生产与测试文件顶部均有中文职责注释）
- **完整接口、参数与故障验证手册**：[`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md)
