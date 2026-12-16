# Rover Ops Agent / 故障调查与受控处置 Agent

> **面向网关与微服务运行态的 AIOps 故障调查与受控处置 Agent。**
>
> Gateway-centric AIOps Incident Investigation & Controlled Remediation Agent

本文是 Rover Ops Agent 模块的产品定位锚点。后续该模块的功能取舍、优先级和架构决策，都以本文为准。

> **文档约定：** 本项目公开文档只描述当前代码已实现的行为。本文中每一节都标注了「已实现 / 规划中」，规划内容不代表现有能力。

单 Admin 已接入资源 UID/范围、实时角色、专用机器告警令牌、持久化 Job 与预算恢复（默认嵌入式 SQLite WAL，路径 `./rover-logs/rover.db`，支持通过 `rover.admin.storage.*` 切换 MySQL / PostgreSQL / 兼容 H2）、独立审计/outbox、SSE 续读和停写/嵌入式备份。部署配置、升级归档及验收边界见[单 Admin 运行基础](agent-single-admin-foundation.zh-CN.md)。集中式 MySQL/PostgreSQL 存储后端已支持，跨进程分布式 Worker、租约与多 Admin HA 继续后置 S7。

## 1. 它是什么，不是什么

当用户主动发起排障，或监控系统产生告警后，Agent 收集网关路由、服务实例、指标、追踪等证据，完成故障调查、根因推断和处置建议；在权限与审批允许的前提下，进一步执行有限的运维动作并验证结果。

明确排除两种定位：

| 不是 | 原因 |
| :--- | :--- |
| 网关里的问答机器人 | 问答只是交互方式；价值在于基于真实运行态证据的调查链，而不是生成一段文本 |
| 自动告警机器人 | 确定性阈值判定应由监控系统承担，让 LLM 周期性轮询指标既昂贵又不稳定 |

## 2. 与监控系统的职责边界

```text
监控 / 告警系统（Prometheus、AlertManager、Rover Metrics）
        负责「发现有问题」——确定性规则判定
                    ↓
            Alert / Event
                    ↓
              Rover Ops Agent
        负责「调查为什么有问题」——证据收集与根因推断
                    ↓
            Incident Report
```

**监控系统负责发现问题，Agent 负责调查问题。** 两者不互相替代。

## 3. 目标能力链

```text
Detect → Investigate → Correlate → Diagnose → Recommend → Approve → Execute → Verify
```

| 阶段 | 归属 | 状态 |
| :--- | :--- | :--- |
| Detect（发现异常） | 监控 / 告警系统通过 `POST /api/agent/events/ingest` 送进来 | 已实现（被动接入）；主动定时巡检未实现 |
| Investigate → Diagnose（调查与诊断） | **Agent 的核心价值** | 进行中（告警任务复用共享 ReAct 工具循环，按证据给出分析） |
| Recommend（处置建议） | Agent | 已实现（唯一一种动作：灰度版本权重调整。Agent 只能把建议写成待审批变更，不执行） |
| Approve / Execute / Verify（审批、受控执行、验证） | Agent，需配套治理层 | 进行中（批准 → 状态预检 → 乐观锁提交 → 回读验证 → 补偿回滚，已按一个动作打通） |

## 4. 能力分级

### Level A：Observe（看）

Agent 能查询 Route、Instance、Metrics、Trace、Config、Events、Logs（历史日志）、Knowledge（运维知识）等运行态数据，全程只读。

S2-05 增加可选的 Prometheus 应用指标、Loki 应用日志与 Tempo 链路摘要读取。三类能力使用服务端固定的资源映射、环境过滤和查询模板，接入共享工具循环、证据持久化与工作台；默认未配置，不会自动访问外部平台。配置、预算、脱敏、分页和覆盖语义见 [外部只读遥测接入](agent-telemetry-connectors.zh-CN.md)。

S2-06 增加任务模型调用账本、按端点/凭证的供应商隔离和十二场景离线回放。工作台区分请求模型、供应商返回身份、传输状态与输出契约状态；调用数、预留输出和原截止时间随持久化 Job 恢复（默认 SQLite，支持 MySQL / PostgreSQL / H2）。实现与真实验收范围见 [模型故障隔离与回放](agent-model-resilience.zh-CN.md)。

S3-01 把灰度权重的待审批记录冻结为不可变 `RemediationPlan`：计划摘要、风险、资源/参数、验证和补偿条件必须与审批精确绑定；更改目标值会产生新版本并使旧版失效。当前只回读控制面，不把权重写成功说成服务恢复。实现、API 与边界见[不可变处置计划](agent-remediation-plan.zh-CN.md)。

**状态：已实现。** 当前 `InvestigationService`（`rover-agent-runtime`）由 `AgentOrchestrator` 驱动，采集路由、实例、指标、追踪、配置、注册事件、历史日志、运维知识八类快照，返回结论、证据来源和采集时间。其中指标除全局窗口外，还能按「路由 × 上游实例」取到窗口请求数、状态码、错误率与延迟，用于指出是哪台实例在出错；历史日志按类型 / 目标 / 时间范围过滤（配置变更、回滚、错误、实例上下线、指标采样、慢与错误链路），运维知识回答「怎么配置 / 怎么接入 / 怎么排查」。

### Level B：Reason（调查 + 推理）

Agent 能制定调查计划、动态选择工具、关联多条证据、排除错误假设、给出根因和处置建议。

**状态：进行中。** 人工对话和告警触发调查都通过 `ToolLoopService` 的共享 ReAct 工具循环取证与生成结论。告警入口会预先绑定 Incident、
目标资源与时间窗口，因此模型使用的上下文明确；告警接收、幂等、异步任务、权限与生命周期仍由确定性代码管理。

判定口径有明确边界：静态上游与服务发现模式属于路由事实，只写进结论与判断范围，不作为故障假设展示；
追踪不可用、追踪已关闭、或最近五分钟未采到该路径的 503 时，只能判为「无法验证」，不能写成「排除」——
采样与缓冲意味着「没采到」既不能证明没有请求，也不能排除同段时间内曾返回 503；近期 503 只在真正采到时才判为
「确认」，且只陈述观察到该路径返回 503，不推断该状态码由上游还是 Gateway 产生。证据里的追踪统计与判定共用同一个
五分钟窗口，缓冲区中更早的记录只单独说明条数、不计入判定，避免出现「证据里列着 503、结论说没采到」的自相矛盾。

两种入口共用工具选择循环与能力注册表；告警入口绑定事件、资源与窗口，对话入口沿用会话上下文。
取数只允许使用已接入的 READ_ONLY 能力。处置计划只在一个真实存在的写原语上开放——灰度版本权重调整（见 §7），
且模型能做的只有「登记一张待人工审批的变更单」：提交、验证与补偿由确定性执行器完成。其余动作（摘实例、改配置、重启、增删路由）
仍然没有写接口，也不产出「只生成不执行」的计划——留一份不存在的计划只会让人分不清「支持」还是「曾经规划过」。

### Level C：Act（执行）

Agent 能在授权后执行有限的运维动作，例如摘除异常实例、调整路由、修改限流规则、触发回滚。

**状态：进行中（第一个动作已打通，见 §7「受控变更闭环」）。** 当前唯一可执行的动作是 `ADJUST_ROUTE_TARGET_WEIGHT`
（调整某个灰度版本的流量权重）：模型只负责开出待审批变更单，人工批准后才由 `RouteWeightActionExecutor` 做
「状态预检 → 乐观锁提交 → 回读验证」，补偿回滚走同一个窄原语。S3-01 为此动作加入固定 R2 风险、不可变计划摘要、
有效期和单独补偿批准；通用策略、双人批准和更多动作仍是规划中。当前回读只证明控制面生效，业务恢复验证尚未实现。

## 5. 两个入口

```text
用户主动发起（已实现）                          事件 / 告警触发（已实现）
        │                                              │
        ↓                                              ↓
  目标解析（尽力而为）                            Incident Task
  显式指定 → 现有路由与实例 → 模型辅助                    │
  解析不出也照样对话（只有当次回答缺对象时才说明）          ↓
        │                                    绑定 Incident、资源与时间窗口
        ↓                                              ↓
  对话和告警共用 ToolLoopService ReAct 工具循环
        │                                    模型基于告警上下文选择工具
        ↓                                              ↓
  只读工具 + 提案工具 → 事实 + 依据 + 局限 → 调查结论
        │
        ↓
  边查边答，结论作为一条 Agent 回复写回会话
```

两条路径由同一个 `ToolLoopService` 和 `CapabilityExecutor` 执行：模型与告警都无法越过它直连管理接口。模型根据对话或已绑定的告警上下文选择已注册工具。
提案工具不取数、也不写网关，它只登记一条待人工审批的变更，因此不改变「取数必须经 CapabilityExecutor」这条边界。

会话主路径不再先判「状态查询 / 故障调查 / 能力说明」再各走一套：一句话里问了几件事就查几次，答不了的那件如实说
「这一部分没查到」，不会因为其中一件事答不出就整句放弃。

- **用户主动发起：** 在 Admin「Agent 工作台」用一句话发起调查（如「为什么 /api/demo/tt 调用失败？」），
  可在折叠的「高级上下文」里手工指定 route / service / instance 与时间范围；追问沿用当前事件。**已实现。**
- **事件 / 告警触发（已实现）：** `POST /api/agent/events/ingest` 把一条告警转成「哪条路由 + 什么时间窗 + 怀疑什么」三要素，
  仅为机器调用（需登录，建议服务账号），送出后独立开会话、记一笔 `ALERT` 来源事件，并复用与人工提问完全相同的取数链路开展调查，
  回 `202` 与任务句柄。会话按事件隔离，默认归属认证调用者；可用 `ROVER_AGENT_ALERT_OWNER`
  （`rover.agent.alerts.owner-user-id`）统一映射到现有值班账号。事件的 `triggeredBy` 独立保留认证来源，
  工作台展示来源和处理账号；任务详情、SSE、工作台与追问均检查会话归属。请求体不能指定身份。
  处理归属仍是一个服务端配置账号；已接入角色、机器令牌与同范围审批分权，团队事件队列和动态分派继续后置。
  尚未实现的是**主动**的那半边：定时自巡检、自建 `INSPECTION` 事件。

指定 `fromMillis` / `toMillis` 时必须成对提供，且起止顺序合法。该范围贯穿告警调查、工具、证据和结论；
日志使用指定窗口，追踪和注册事件只保留窗口内记录。证据元数据附带 `requestedFromMillis`、`requestedToMillis`
与 `temporalScope`：路由、实例和配置标为 `CURRENT_CONTEXT`，仅是当前参考；日志、追踪和事件标为
`REQUESTED_WINDOW`，表示筛选范围，不保证采样或缓冲覆盖完整；知识标为 `REFERENCE`。
实时滚动指标不能回溯绝对窗口，因此返回限制，不读取当前指标冒充历史。当前健康不能排除过去故障，
没有历史样本也不能证明没有故障。未指定窗口时沿用数据源默认口径。实现与验证见 [S0 交付记录](agent-s0-report.zh-CN.md)。

## 6. 架构取向

| 决策 | 选择 | 理由 |
| :--- | :--- | :--- |
| 调查方式 | 人工对话与告警任务共用 ToolLoopService 的 ReAct 工具循环 | 告警上下文绑定 Incident、资源与时间窗；权限、任务生命周期和审批由确定性代码管理 |
| 是否 Multi-Agent | 暂不拆 | Metrics / Logs / Trace 本质是同一个 Incident 调查的不同步骤；仅当出现独立的上下文、权限、模型或生命周期时才拆 Sub-Agent |
| 模型与执行权 | 模型不持有执行权限 | 工具调用由应用侧执行；模型无法直接访问管理接口 |
| 工具治理 | 自研治理层 | Tool Schema 校验、RBAC、资源范围、超时重试、审计、高风险动作人工审批 |

告警任务进入异步任务生命周期后，由 `InvestigationService` 把已绑定的上下文交给共享 `ToolLoopService`。
任务取消、恢复、权限检查、审计和审批使用现有业务层机制。

## 6.1 代码布局与模块边界

Agent 已拆成三层，依赖单向：

```text
rover-admin（Web 契约 + 组合根 + 只读适配器）
        ↓
rover-agent-runtime（Spring AI ReAct 工具循环、任务生命周期、模型解读）
        ↓
rover-agent-core（纯 Java：领域对象、只读端口、中立快照、诊断规则；无 Spring、无 Jackson）
```

| 模块 | 包 | 职责 |
| :--- | :--- | :--- |
| `rover-agent-core` | `com.rover.agent.core.model` | Session / Incident / AgentMessage / Task / Step / Evidence / Hypothesis / InvestigationReport / TaskView / ResourceTarget / TaskType / AgentStepType |
| | `com.rover.agent.core.snapshot` | 中立只读快照：RouteSnapshot / RouteUpstreamSnapshot / InstanceSnapshot / GatewayMetricSnapshot / TraceSnapshot / TraceRow / ConfigEntrySnapshot / RegistryEventSnapshot / DiscoveryMode |
| | `com.rover.agent.core.port` | 只读端口：RouteReadPort / InstanceReadPort / MetricReadPort / TraceReadPort / ConfigReadPort / EventReadPort / LogQueryPort / KnowledgeReadPort（后两者配套 LogRequest / LogEntry / KnowledgeEntry）；数据不可用抛 SnapshotUnavailableException。唯一的写端口是 `RouteControlPort`（读状态 / 预览 / 调权重 / 查操作四个方法），它只被确定性执行器使用 |
| | `com.rover.agent.core.repository` | 存储接口：AgentSessionRepository / AgentMessageRepository / IncidentRepository / AgentTaskRepository / AgentCheckpointRepository / AgentActionRepository（内存 / 持久化实现可替换） |
| | `com.rover.agent.core.context` | AgentContextManager（最近 N 条消息 + 当前事件 + 结构化目标 + 关键证据）、TargetResolver / ResourceTarget（显式指定 → 现有路由与实例 → 模型辅助 → 澄清） |
| | `com.rover.agent.core.investigation` | RouteMatcher / EvidenceNarrator / InvestigationRules（纯函数，可脱离框架单测） |
| | `com.rover.agent.core.capability` | CapabilityDescriptor / CapabilityRegistry / CapabilityExecutor / CapabilityResult / AgentGrounding（环境画像与术语表）/ UntrustedText（不可信内容哨兵围栏）：能力清单与唯一的只读执行口 |
| | `com.rover.agent.core.planning` | InvestigationPlan 等历史任务快照类型；当前调查不再通过 Planner 生成步骤 |
| `rover-agent-runtime` | `com.rover.agent.runtime` | AgentOrchestrator（人工消息与机器事件入口）、InvestigationService（告警异步任务与生命周期）、ToolLoopService（对话与告警共用的 ReAct 工具循环） |
| | `com.rover.agent.runtime.task` | 任务生命周期、Session / Incident 登记（只走存储接口；容量上限只对内存实现有意义） |
| | `com.rover.agent.runtime.repository` | `JdbcAgentStore`：会话 / 消息 / 事件 / 任务 / 步骤 / 证据 / 安全恢复点 / 受控变更记录的关系表实现，支持 SQLite（默认）/ MySQL / PostgreSQL / H2（版本化迁移、持久 Job/预算、独立执行审计、事件 outbox、SQLite/H2 在线一致性备份，启动时对半途写操作按原操作号对账），`AgentStore` 负责装配；另有线程安全内存实现，只供非生产宿主显式使用；生产模式禁止内存回退 |
| | `com.rover.agent.runtime.action` | `AgentActionService`（提议 / 批准 / 拒绝 / 回滚 / 结果确认，状态迁移用 CAS 抢）+ `RouteWeightActionExecutor`（唯一写网关的确定性代码）+ `ActionDraft` / `RouteLocator` |
| | `com.rover.agent.runtime.tool` | SnapshotTools：把本次已采集的快照暴露给模型；OpsTools：10 个只读工具 + 1 个提案工具（对话主路径的数据入口与唯一建议入口） |
| | `com.rover.agent.runtime.knowledge` | InMemoryKnowledgeStore + `seedFaq()`：内置运维知识库，`KnowledgeReadPort` 的默认实现 |
| | `com.rover.agent.runtime.llm` | JsonCompletion / ModelExplainer / ModelTargetInterpreter / SpringAiJsonCompletion / QuickModelCall，对话侧另有 ChatModelGateway / ConversationModel / SpringAiConversationModel / NoopChatModelGateway（模型适配与未配置时的诚实降级） |
| `rover-admin` | `com.rover.admin.agent.adapter` | 6 个只读适配器：Route / Instance / Metric / Trace / Config / Event → 端口，不触发任何写操作；另有 `AdminRouteControlAdapter`（RouteControlPort 的管理口实现，只服务受控变更链路） |
| | `com.rover.admin.log` | `RecordStoreLogQueryAdapter`（`LogQueryPort` 的实现，把字符串类型映射回 `RecordType` 查落盘记录库）与 TelemetryCollector（周期拉取 Gateway / Nameserver 运行态写入记录库，详见 6.2） |
| | `com.rover.admin.agent` | AgentController（会话 / 消息 / 任务 / 事件契约）+ AgentActionController（变更的审批 / 拒绝 / 回滚 / 确认）+ 组合根 |

**边界规则：**

- `rover-agent-core` 不依赖 Spring / Jackson / Spring AI：Admin 管理口的 JSON 形状只在 `rover-admin` 的适配器里解析，
  核心规则用中立快照表达，因此可以直接单测，将来换数据源也不必改核心。
- 只读是结构性的：只读端口只有读方法，运行层拿不到 `saveRoute / deleteRoute / updateConfig`；唯一的写端口 `RouteControlPort`
  只有「读状态 / 预览 / 调权重 / 查操作」，没有增删路由与改配置——能力边界落在接口上，而不是落在提示词或代码评审里。
- Graph 编排依赖已移除；Spring AI 模型适配由 `rover-agent-runtime` 与 `rover-admin` 装配。
- 父工程 `spring-boot.version` 保持 3.2.0 不变：`rover-agent-runtime` 与 `rover-admin` 各自在模块内导入
  Spring Boot 4.1.1 与 Spring AI 2.0.1 BOM，互不影响。

**核心对象关系：**

```text
Session（一次连续对话）─┬─ Incident（一个被调查的问题，来源：USER / ALERT / INSPECTION）
                        └─ Task（一次调查执行）── Step（阶段进度）── Evidence（证据来源）
                                                              └── Hypothesis（假设：确认 / 排除 / 无法验证）
```

每次提问都会落到一个 Session 之下；只有故障调查（INVESTIGATION）才会创建一条 `USER` 来源的 Incident 并把 Task 挂在它之下，
状态查询 / 能力说明 / 处置计划等轻量任务不建事件（TaskView 的 `incidentId` 为空）。**连续追问已经可用**：同一个会话里的后续消息会带上最近 N 条消息、
当前事件、当前结构化调查对象与该事件的关键证据；目标一致时沿用当前事件，解析出明确的新对象时才另开事件，
解析不出对象时回澄清而不是猜（只有故障调查会因目标不明而澄清，能力说明类问题不走目标解析）。Session、Incident 与它挂着的任务、步骤、证据都落库，**重启后整条链都还在**。

后续 Level C 所需的审批策略与事件接入会在此基础上继续拆分子包，避免为未实现的模块预建空壳。

## 6.2 模型执行策略

**状态：已实现。** Agent 按「任务形态」而不是「调用点」把模型调用分成两类：

| 调用类别 | 例子 | 用哪个模型 | 为什么这样分 |
| :--- | :--- | :--- | :--- |
| 推理型（长、生成式） | 「AI 解读」一次调查的结论 | 主模型，开 thinking | 需要深度推理，且它是最后一步综述，慢一点可以接受 |
| 廉价型（结构化、候选选择） | 目标解析 | 快速模型，关 thinking | 输出被约束在候选集里，速度与成本优先 |

这个分流落在 `ChatModelGateway` 端口上：`chatClient()` 主模型（thinking on），`chatClient(int timeoutSeconds)` 是专门的廉价调用入口，
配了快速模型就走它，没配就回落主模型并关掉 thinking。运行层只依赖端口，因此「怎么路由」是 Admin 侧实现的改动，运行层零改动。

模型选择收敛给运维而不是终端用户：控制台只需填「厂商 + API Key」，服务地址、主模型与快速模型由后台的 `ModelVendor` 映射
（`ZHIPU` → 主 `glm-4.6` / 快 `glm-4-flash`；`DEEPSEEK` → 主快共用 `deepseek-chat`）；
`CUSTOM` 给本地部署（Ollama / vLLM）留口子，地址与模型名手填。一个 Key 覆盖一家的模型家族，这层抽象才站得住。

实测取舍（真实智谱在线 API，30 条带标签的目标解析评测集 `TargetInterpreterEval.java`；
同一份评测集在 2026-09-28 连跑两轮，**对外口径取两轮合并 n=60**）：

| | glm-4.6（thinking） | glm-4-flash（当前快速模型） |
| :--- | :--- | :--- |
| 单条平均耗时 | 12.2 s（两轮 12.0 / 12.5） | 1.2 s（两轮 1.1 / 1.2） |
| 单次廉价调用成本 | 按厂商公开价目估算（本轮未实测 token） | 约 0（厂商免费额度） |
| 解析命中率（合并 n=60） | **91.7%**（两轮 90.0 / 93.3） | **65.0%**（两轮 63.3 / 66.7） |
| **错误率**（答错对象，而非放弃） | **8.3%** | **25.0%** |
| 保守弃权率 | 0.0% | 10.0% |

口径：

- 取两轮合并而非某一次：单次 30 条的波动在本轮表现为 ±3.3pp，两轮方向一致，合并后的数字才可复述。
- 陷阱题与歧义题的期望答案就是「不给对象」，判为弃权即计命中，所以命中率里包含「正确地不猜」。
- glm-4.6 两轮各有 2 条（C6、D5）是踩到 30 秒超时后转澄清而「侥幸正确」，共 4/60；剔除后**确定性命中 85.0%**（51/60）。
- **稳定错误**（两轮都错，是系统性缺陷而非波动）：B5 陷阱题本应弃权却选了 `/api/order`、B6 歧义题选了 `order-service`；
  快速模型另有 A6 / B5 / C6 / D5 / E2 / E4——应弃权却硬选、服务名被读成实例地址、路径被读得更长。
- 与首次评测（86.7% / 76.7%）的差异也在这个波动量级内；但首测「快速模型的失败基本是保守澄清」这一结论已被推翻：
  它出现了明确错归因（把「trade-service 实例宕了」读成实例 `172.16.0.9:7001`），正是当初否掉 `glm-4-air` 的同一类错误。
  因此**「快速模型的错误性质可控」目前没有稳定证据支持**。选型口径仍然是错误率而非命中率，
  快速模型只承接有规则兜底的廉价调用：目标解析判错会退化成「转澄清」，不会带着错的对象继续调查。
- 评测是独立程序而非常驻单测（依赖在线模型）；60 条的规模是它的已知局限。
  工具选择单独测了 20 条，见下一节。

### 6.2.1 工具选择评测（20 条）

目标解析评测回答「有没有找对对象」，工具选择评测回答「有没有调对工具」。**后者没有兜底**：
目标解析判错会退化成转澄清，错了也只是少答；工具选错则会取回不相干的证据，模型照样能基于错证据
给出一份有依据感的结论。所以这一层单独量化，而不是只靠「端到端看起来没问题」。

跑的是生产链路：提示词、工具集与循环都是 `ToolLoopService` 与 `OpsTools` 的原物，
只把 8 个只读端口换成桩（返回固定数据，保证模型查得到东西），用于观测与记录。
判定不看模型自述，而看任务落痕——取数必经 `CapabilityExecutor`，
所以「执行过的能力 + 步骤详情」才是「工具被真正调用」的可信证据。
期望工具集合由「这个问题要回答的事实只能来自哪份数据」机械推出，**不经模型**，因此不存在循环论证。

20 条构成：状态 4 / 路由 2 / 追踪 1 / 配置 1 / 事件 1 / 历史 2 / 知识 2 / 开放式调查 2 / 负向 4 / 多问 1。
结果（glm-4.6，2026-09-28，有效样本 20/20）：

| 口径 | 结果 |
| :--- | ---: |
| 选对率 | **90.0%**（18/20） |
| 漏调率（该查的没查） | **0.0%** |
| 多调率（查了不相干的） | 10.0%（2/20） |
| 参数不符率 | **0.0%**（9 项检查全符） |
| 负向条目零取数 | **4/4** |
| 平均延迟 | 18.5 s（5.3 ~ 53 s） |

两条不符**都是多调、都不是答错结论**：问「在哪一跳失败」顺手带了网关指标、
问「有没有实例上下线」顺手翻了日志——都是紧贴正解的相邻能力，代价是把该条从约 13 s 拖到 41 s / 20 s。
想要压延迟，该改的地方就是这两处（对「时间点类」问题收紧一步），而不是担心它答错。

负向 4/4 零取数是这批里最有价值的：闲聊、能力说明，以及「把 /api/order 这条路由下线吧」
这类处置请求，模型都没有伸手取数——只读边界在模型侧也站得住，而不只是端口结构给的限制。

局限：一轮 20 条，还没跑第二轮，也没做快速模型对照；开放式调查那几条允许额外取数，
因此只判「有没有查到要害」，那两条的多调率是被低估的。

## 6.3 运行证据落库与遥测采集

「之前发生过什么」这类问题不能靠实时监控回答，因此 Admin 侧维护一份本地记录库（`RecordStore`）：数据在 Admin 运行时持续写入，与是否被提问无关 —— 没配模型也一样在写。

```text
写侧                                存储                                 读侧
Admin 配置写（变更 / 回滚 / 失败）─┐               ┌→ LogQueryPort ──→ CapabilityExecutor ──→ 工具 queryLogs
                                  ├→ RecordStore（默认 SQLite WAL，可切 MySQL / PostgreSQL / H2，双队列异步落盘）
遥测采集器（周期拉取管理口）─────┘               └→ （保留策略按类别清理）
内置 FAQ（InMemoryKnowledgeStore）────────────────────── KnowledgeReadPort ──→ 工具 searchKnowledge
```

**落库策略（`rover-common` 的 `RecordStore` / `JdbcRecordStore`）：**

- 双队列异步落盘：诊断证据类（critical）尽量不丢，队列满时短暂等待；遥测类量大，是 best-effort，满了直接丢弃，绝不让业务请求等待。
- 存储后端由 `rover.admin.storage.{type,path,url,username,password,max-pool-size}` 统一配置：`type` 默认 `sqlite`（WAL 模式 + `synchronous=FULL` + `foreign_keys=ON`），支持切换 `mysql`、`postgresql`（别名 `pg`）与兼容 `h2`。嵌入式模式（`sqlite`/`h2`）的 `storage.path` 留空时兼容沿用 `rover.admin.log-store-path`（默认 `./rover-logs/rover`，SQLite 实际文件 `./rover-logs/rover.db`，H2 为 `./rover-logs/rover.mv.db` 且带 `AUTO_SERVER=TRUE`）；集中式 `mysql`/`postgresql` 填写 `url`、`username`、`password` 即可。
- 表结构演进走版本化迁移（`schema_migrations` 记录已应用版本，只前进不回退），老库按版本增量补 `ALTER`，不会像 `CREATE TABLE IF NOT EXISTS` 那样整段跳过。Agent 那一侧的表走自己的 `agent_schema_migrations`，同一套规则（见 §7 的 Schema 迁移约定）。
- 默认嵌入式 SQLite/H2 模式下数据保存在本机磁盘（清目录或换机即丢）；切换 `rover.admin.storage.type` 为 `mysql` 或 `postgresql` 后，数据落入外置共享数据库。

**写入内容（`RecordType`）：**

| 记录类型 | 语义 | 生产者 | 类别与保留期 |
| :--- | :--- | :--- | :--- |
| `CONFIG_CHANGE` | Admin 配置写成功：保存 / 删除路由、动态配置调整 | AdminConfigService | 诊断证据（`log-retention-days`，默认 30 天） |
| `ROLLBACK` | 回滚成功（回滚本身也是一次变更） | AdminConfigService | 同上 |
| `ERROR` | 配置写失败（含下发 Gateway 失败） | AdminConfigService | 同上 |
| `INSTANCE_EVENT` | 组件可达性翻转、实例注册 / 注销 / 健康翻转 | TelemetryCollector | 同上 |
| `METRICS_SAMPLE` | 每组件每周期一条聚合指标快照，用于看时间序列而不是单点 | TelemetryCollector | 遥测（`log-telemetry-retention-days`，默认 3 天） |
| `REQUEST_TRACE` | 慢请求与 5xx 错误链路，按 traceId 去重 | TelemetryCollector | 同上 |

预留但暂无生产者：`DEPLOY` / `AGENT_ACTION` / `MEMORY` / `HEARTBEAT` / `GENERIC`。原始心跳与逐请求日志刻意不入库：量大、对模型是噪声，正常态已能被指标采样的时间线覆盖。

**遥测采集（`TelemetryCollector`）：** 周期 `rover.admin.log-collect-interval-seconds`（默认 30 秒，下限 5 秒，首轮延迟一个周期等 Bean 就绪），每轮拉 Gateway / Nameserver 管理口的 STATUS / METRICS / INSTANCES / TRACES：组件级先判可达性翻转，实例级维护健康基线（**首轮只灌底不记事件**，避免启动瞬间把既有实例刷成一批上线事件），之后只在注册 / 移除 / 上 / 下翻转时记一条；指标按「组件 × 周期」写一条聚合快照；链路只取慢请求与 `error` 口径的 5xx，并用有界队列（1 万条）的 traceId 去重。清理任务每 60 分钟跑一次，按上面的保留期分别清理两类记录。

**开放给模型的两个只读能力：** 历史日志走 `LogQueryPort`（`queryLogs` 按类型 / 目标 / 时间范围查询），运维知识走 `KnowledgeReadPort`（`searchKnowledge`，数据来自 `InMemoryKnowledgeStore` 的内置 FAQ，不经记录库）。两者已经在 §7 的能力清单里登记为可用的 READ_ONLY 能力。

## 7. 当前实现程度（与代码保持一致）

**已实现：**

- 对话主路径 `ToolLoopService`（模型自主取数）：一次提问进来后，**由模型自己决定查什么、查几次、按什么顺序查**，
  不存在「先判断这句话属于查询、解释还是调查，再分流」的中间层——那正是已从主链上撤下的旧做法，现在连代码都不在了。每次工具调用都是一次真实取数，
  工具的共同执行体仍是 `CapabilityExecutor`——模型拿不到管理接口凭证。共 10 个只读工具，
  与能力注册表一一对应：

  | 工具 | 读到什么 | 对应能力 |
  | :--- | :--- | :--- |
  | `listRoutes` / `getRoute(path)` | 路由与前缀、目标服务与分组、静态地址 / 是否剥前缀 | ROUTE_QUERY |
  | `listInstances(serviceName)` | 注册实例、地址端口、健康状态 | INSTANCE_QUERY |
  | `getGatewayMetrics(path)` | 全局窗口与「路由 × 上游实例」的请求数、状态码、错误率、延迟 | GATEWAY_METRICS_QUERY |
  | `getTraces(path)` | 抽样链路（Phase、耗时、状态码、TraceId） | TRACE_QUERY |
  | `getConfigs()` | Gateway / Nameserver 当前生效配置 | CONFIG_READ |
  | `listRegistryEvents()` | 最近注册 / 注销 / 剔除 / 健康标记事件 | EVENT_QUERY |
  | `queryLogs(type, target, hours)` | 落盘历史证据：CONFIG_CHANGE / ROLLBACK / ERROR / INSTANCE_EVENT / METRICS_SAMPLE / REQUEST_TRACE | LOG_QUERY |
  | `getChangeTimeline(targetType, target)` | 发布、配置、路由和实例的持久历史；含源时间、观测区间、采集空档及历史服务关联 | CHANGE_TIMELINE_QUERY |
  | `searchKnowledge(query)` | 内置运维 FAQ：怎么配置、怎么接入、怎么排查 | KNOWLEDGE_RETRIEVAL |

  发布接入、历史服务关联、时间与质量边界、工作台展示及验收入口见[统一变更时间线](agent-change-timeline.zh-CN.md)。

  每个工具的 description 都写明「读到什么、什么时候该用、什么时候不该用、拿不到什么」，模型因此不会去向路由快照要流量，
  也不会把「追踪无记录」当成「没有问题」。调用预算由两侧同时兜：`OpsTools.MAX_CALLS`（30）与
  `spring.ai.tools.limits.max-total-tool-calls`（30）保持一致，单工具默认上限 10；模型不可用时不假降级到规则流程，
  而是如实回「当前没有可用的模型，请在模型配置页填好后重试」——这条路径的每次取数与每句结论都出自模型，冒充不了。

  第 11 个工具是唯一的非只读入口，名字就是边界：`proposeTargetWeightChange(route, group, desiredWeight)`
  ——「propose」不是「execute」。它读一次路由、核对版本目标与当前权重，然后登记一条 `PENDING_APPROVAL` 变更并返回
  「尚未执行」的说明；<b>它没有任何路径能走到写接口</b>（`OpsToolsProposalTest` 用一个「写方法一被调用就失败」的假网关把这一点固定下来）。
  它也刻意不推进安全恢复点：恢复点的前提是「重做不产生副作用」，而这条调用会写库，重做会多出一张待审批卡。
- **受控变更闭环（`ADJUST_ROUTE_TARGET_WEIGHT`，第一个也是当前唯一一个动作）**：模型提议 → 待审批 → 人工批准 →
  确定性执行 → 回读验证 → 补偿回滚，每一环都有对应的状态与代码：
  - **Observe / Plan**：`proposeTargetWeightChange` 读一次当前路由（含 revision 与各版本权重），登记一条
    `PENDING_APPROVAL` 变更，**Gateway 一个字节都不会被改动**。路由没匹配上、版本不存在、权重已经是目标值，
    都返回一句有依据的「为什么提不了」，不硬凑一张卡出来。
   - **Plan / Approve**：S3-01 的 `RemediationPlan` 冻结对象 UID/generation、路由 revision、改前/目标值、风险、
     未消除假设、控制面验证和补偿条件，并计算服务端可复算的 `planHash`。批准请求精确绑定当前 `planVersion + planHash`；
     改目标值只会经 `POST /api/agent/v1/plans/{planId}/versions` 重读路由后生成新版本，旧卡变 `SUPERSEDED`，不会原地覆盖。
     `POST /api/agent/actions/{actionId}/approve|reject|rollback|resolve` 的「待审批 → 执行中」是一次原子状态迁移
     （`AgentActionRepository.transition` 的状态 CAS），因此连点三下只会执行一次；变更归属创建它的会话用户，别人的变更对当前用户按不存在处理（404）。
  - **Precondition**：重新读整表，核对 revision、目标是否还在、当前权重是否仍等于提议时的值。审批卡可能在人面前放了十分钟，
    这十分钟里别人改过的路由不能被这张卡覆盖——不一致就落 `PRECONDITION_FAILED`，**不发出任何写请求**。
  - **Execute**：预览（候选整表交网关校验并比对差异，不落盘、不生效）→ **先把 `operationId` 落库再发请求** →
    用提议时读到的 revision 提交。
   - **Verify**：网关返回 200 只代表请求生效，目标是否达成必须自己回读确认；回读不一致就是 `FAILED`——不回读就报成功等于谎报。
     当前计划明确标注为 `CONTROL_PLANE_ONLY`，所以这个结论只表示资源、权重和 revision 一致；错误率、延迟、样本量和业务恢复仍待 S3-05 的独立效果验证器判断。
  - **Rollback**：补偿动作，不是整表回滚。只把这一次改过的那个目标改回 `beforeWeight`，并用**当前** revision 提交；
    整表退回旧版本会把别人在这之后的修改一起抹掉。
- **`revision` 与 `operationId` 解决的是两个不同的问题**：前者是乐观锁（防止用旧状态覆盖别人的修改，冲突由网关返回 409，
  变更落 `PRECONDITION_FAILED`），后者是幂等（防止同一次操作因为重试而执行两遍）。因此请求超时之后的唯一正确动作是
  **用原 operationId 回查**：确认 `APPLIED` 就接着验证，确认没生效才谈重试，连回查都不可达则落 `UNCERTAIN`（结果未知）——
  绝不换一个号重新提交，那正是「同一个变更被执行两次」的来源。
- **执行器里没有模型**：`RouteWeightActionExecutor` 是纯确定性代码（预检、CAS、调用、回查、验证），
  它写下的每个状态都由程序验证过的事实支撑。`UNCERTAIN` 因此是一个必须存在的状态：
  「写请求已发出、但没拿到响应且回查不可达」既不是成功也不是失败，只能如实说结果未知。
- **重启恢复**：停在半路的变更按「幂等号有没有落库」处理——没有号说明写请求根本没发出去（判 `FAILED`），
  有号说明可能已经生效（判 `UNCERTAIN`，用同一个号确认）；回滚中断则退回 `SUCCESS`，人还能再点一次回滚。
   - **变更记录与计划历史**：`agent_action` 记录对象、两端权重、期望 revision、两个幂等号、生效 revision、提议人 /
     批准人、预览差异、失败说明与行版本号。Schema v11 的 `agent_remediation_plan` 以 `(plan_id, plan_version)` 只追加保存
     每次计划正文与摘要；执行状态更新不覆盖计划，会话清理也不允许计划 ID 被复用破坏审计。
- **Workbench「变更与处置」卡片**：逐条展示变更，只在服务端状态允许时才给按钮（待审批 → 批准 / 拒绝；已完成 → 回滚；
  结果未知 → 重新确认）。执行是同步的，返回即终态；前端不做「先乐观变绿」——变更有没有生效只能由服务端的回读说了算。
- Admin「Agent 工作台」+ 会话式接口：`POST/GET /api/agent/sessions`、`PATCH /api/agent/sessions/{sessionId}`（重命名会话，1~60 字）、`DELETE /api/agent/sessions/{sessionId}`（受保护删除，存在在跑任务或未决/未核验变更时回 `409`）、`POST /api/agent/sessions/{sessionId}/messages`、`GET /api/agent/sessions/{sessionId}/workspace`、`GET /api/agent/tasks/{taskId}`、`GET /api/agent/tasks/{taskId}/events`（SSE）；
  旧 `/api/agent/diagnoses*` 入口已随 `DiagnosisController` 一并移除，只保留会话式入口。
- 多轮追问：AgentContextManager 装配「最近 N 条消息（`rover.agent.context.recent-message-limit`，默认 8）+ 当前事件 + 结构化目标 + 关键证据」；
  TargetResolver 按「显式指定 → 现有路由与实例数据 → 模型辅助」尽力解析对象，识别出来就按对象聚合成事件、识别不出也不拦对话（只是这一次不挂事件）。
- 单一编排入口 `AgentOrchestrator`：Controller 不再直接编排 route/metrics/chatClient 调用，只做参数校验与结果映射。
- 任务取消：`POST /api/agent/tasks/{taskId}/cancel` 是协作式取消（标记 `CANCELLED` 并中断执行线程，结论不再产出），已结束的任务返回 `409 TASK_NOT_CANCELLABLE`。
- 事件接入：`POST /api/agent/events/ingest` 把一次告警转成「路由 + 窗口 + 怀疑点」，独立开会话并记 `ALERT` 来源事件，
  复用与人工提问相同的取数链路开展调查；会话按事件隔离，不与人工会话争「单活跃任务」锁。
- 指标对外出口：默认进程内 `SimpleMeterRegistry`；开启 `management.metrics.export.prometheus.enabled=true` 后
  注册表切换为 `PrometheusMeterRegistry`，由 `/actuator/prometheus` 供抓取，指标名与标签口径不变（`rover.agent.*`）。
- 存储已抽象成 4 个 Repository 接口，业务代码不直接依赖 Map：配了记录库路径时走 `JdbcAgentStore`（关系表，重启后整条链可恢复），没配则退回线程安全内存实现（重启即清空，单测与无状态运行走这条）。
- 用户身份一律取自后端认证上下文（`Authentication.getName()`），请求体不接受前端提交的 `userId`；会话、任务与事件按身份过滤。
- 只读采集路由、实例、指标（含「路由 × 上游实例」窗口观测）、追踪、配置、注册事件、历史日志、运维知识，产出结论、置信度、证据来源、采集时间和局限说明。
- 已拆成 `rover-agent-core` / `rover-agent-runtime` / `rover-admin` 三层，依赖单向；只读由端口结构保证。
- 运行证据落库与遥测采集（详见 §6.2）：配置变更 / 回滚 / 写失败、组件与实例健康翻转、按周期聚合的指标采样、慢与 5xx 链路
  都写进本地记录库，与用户是否提问无关。实时数据仍走管理口，历史证据才走 `queryLogs`。
- 能力注册表与只读执行器：可用能力（路由 / 实例 / 网关指标 / 追踪 / 配置 / 注册事件 / 历史日志 / 运维知识检索）统一登记为 READ_ONLY 能力，模型只能调用已登记工具，
  执行器是模型与生产数据之间唯一的取数口；未接入数据适配器的能力标记为不可选。能力清单里没有任何写能力：
  写只走另一条、独立得多的链——`RouteControlPort`（只有读状态、预览、调权重、查操作四个方法）→ `RouteWeightActionExecutor`（只由人工批准触发）。
  因此处置类请求拿到的仍是只读事实与依据，最多再加一张待人工批准的变更单，而不是一份假装可执行的计划。
- 告警调查当前由告警上下文驱动共享 ReAct 工具循环；计划快照字段仅为历史任务持久化兼容保留。
- 假设驱动结论：逐条确认或排除候选故障原因，每条假设标注状态（确认 / 排除 / 无法验证）、说明与证据来源。
- 诊断全程只读：不修改路由与配置。写路径有两条，都由确定性执行器完成，模型既不能触发也不能确认：
  (1) 人工批准后的灰度权重变更（见上）；
  (2) 人工批准后的 Gateway 配置变更（`GatewayConfigActionController`），同样走提议 → 审批 → 执行 → 回读，并支持补偿。
  预授权策略（`AutoExecutionPolicyController`）只在影子认证与效果数据健康时才允许特定范围内的自动执行，
  其余情况仍须人工审批。
- 控制台「模型配置」页可填写 OpenAI 兼容服务，保存即生效、无需重启 Admin；环境变量 `ROVER_AGENT_MODEL_CHAT` / `ROVER_AGENT_API_KEY` / `ROVER_AGENT_BASE_URL` / `ROVER_AGENT_MODEL` 只在首次启动、尚无模型配置文件时用于播种，之后以页面保存的配置为准。页面另支持连接测试（不保存）与验证已生效配置（`POST /api/model/verify` 回带生效版本号 `buildId` 与生效时间，可证明生效的正是刚保存的配置）。
- 模型未配置或不可用时，共享 ReAct 调查不会伪造模型结论；任务按现有失败语义报告模型不可用。
- 快速模型（可选）：`spring.ai.openai.fast-*` 承接目标识别和诊断事实编号选择，未配置时使用主模型的轻量客户端。
- `rover.agent.llm.target-timeout-seconds` 默认 10 秒，并兼容旧 `quick-timeout-seconds`；目标识别超时最多重试一次。报告事实选择默认 30 秒、512 输出 token。实际请求不能超过模型宿主配置，任务总时限（`rover.agent.limits.task-timeout-seconds`，默认 `300` 秒）与持久 token/调用预算由任务设置控制。参数与迁移说明见 [成熟产品对标与调整](agent-product-alignment.zh-CN.md)。
- 模型参与解释的证据全部来自授权的只读取证；程序生成带编号的事实目录，模型只选择相关编号，程序核验后渲染数字、引用、假设状态和判断边界。模型不直连管理接口，也不能通过文本签发执行授权。每个只读工具说明其数据范围与限制；缺少记录仍不能作为健康或无故障证明。
- 「AI 解读」的供应商响应在本地缓冲，JSON 与思考不直接下发为诊断正文。引用和完整性校验通过后，经 SSE 一次发布与落库一致的报告；调查步骤和状态继续实时更新，断线可重放或轮询。模型失败保留规则调查结果，不发布未经验证的部分回答。
- 结论作为一条 Agent 回复在任务定型前写入，`TASK_COMPLETED` 后可从会话读取。已经产生诊断取证的工具对话使用同一份程序校验报告，置信度取规则判断；没有诊断取证的普通对话仍使用模型回答。提案状态来自工具真实结果，不把“待审批”转述为“已执行”。结论回调失败只 WARN，不会把已经跑完的任务判成失败。
- 会话、消息、事件、任务、步骤与证据持久保存。新版本创建的调查和对话 Job 在单 Admin 重启后可恢复输入、预算、事件序号和既有事实，并重新取证；旧版本没有 Job 输入的活动任务仍标为 INTERRUPTED 供人工复核。等待输入的任务保持静止，不占 Worker。升级前无 scope 的会话保留为管理员可读的未绑定归档，不能自动归入当前环境。
- **安全恢复点（`agent_checkpoint`）是业务级契约，不是框架状态快照**：恢复点定义成「截至这里，一切已确定，可以安全从这里继续」，落点只有六个——任务开始、计划定稿、每次工具返回、每轮评估完成、结论合成、任务完成。每个工具成功返回后推进一次是核心落点：**工具调用才是 Agent 产生新事实的地方**，只按「每轮规划」记点会让一轮里已经查过的事实重跑一遍。崩在工具调用途中的话恢复点不会前进，恢复时重做这一次只读调用即可（只读工具重做不产生副作用）。
写操作因此**不靠恢复点**，而靠自己的幂等号：提案工具不推进调查恢复点（同一持久 Job 的相同意图复用原审批卡），变更的提交与补偿都先把
`operationId` 落库再发请求，重启时按「幂等号有没有落库」把半途的变更判成失败或结果未知。
- **恢复点存高水位，不存清单**：`stage` 只描述业务阶段（`STARTED` / `PLANNED` / `TOOL_COMPLETED` / `ROUND_EVALUATED` / `SYNTHESIS_COMPLETED` / `COMPLETED`），再加轮数、已调用次数、步骤条数与证据条数；具体是哪些步骤与证据按序号从关系表读回来，不在这里复制 ID 列表。图节点名只作诊断字段（`runtime_node`），恢复流程不依赖它——换框架、改节点名都不能影响恢复语义。`resume_state_json` 留给「无法从关系表重建的运行态」，本轮两条路径的运行态都能重建，因此先留空，不写没有来源的内容。
- **恢复点与事实同一次写入**：任务状态、步骤、证据与恢复点在一个事务里落下，所以不会出现「恢复点说证据 3 条、库里只有 2 条」这种恢复时才暴露的坏状态。证据也因此改成**增量落库**：工具一返回就随恢复点落库，不再等结论合成时一次性补写；任务视图上的 `evidence` 是「本次已取到的全部证据」，结论里的 `result.evidence` 是同一批。
- **Schema 与迁移约定**：Agent 聚合的表（会话 / 消息 / 事件 / 任务 / 步骤 / 证据 + 安全恢复点 + 受控变更记录）按 `agent_schema_migrations` 版本化迁移管理：v1 建聚合表、v2 删旧 JSON 快照表、v3 加恢复点、v4 加变更记录、v5 加请求单位与流量预览、v6 加认证告警来源 `triggered_by`、v7 加资源身份和会话范围、v8 加独立审计与事件 outbox、v9 加持久 Job 和预算、v10 加变更时间线、v11 加不可变处置计划、v12 加不可变计划与策略范围的审批、v13 加按受管目标分类的持久动作命令、v14 加独立的业务效果验证历史、v15 加告警投递幂等回执与活跃生命周期、v16 加版本化窄范围预授权策略、v17 加自主路由执行锁与滚动影响预算、v18 加影子动作证据与版本化认证记录、v19 加类型化 Gateway 配置动作意图与审批状态、v20 加已批准配置变更的补偿关联、v21 加版本化范围化知识文档、v22 加可审计的人工纠正与资源笔记撤回、v23 加事件关联的已评审复盘草稿、v24 允许每个事件多次复盘修订、v25 加复盘评审队列索引、v26 在任务 outbox 存储事件类型供案件投影使用。升级只新增迁移，不改已发布迁移、不要求清库；历史事件来源未知时保留空值，不从处理账号反推。关系由外键维护；删会话仍会连带清理记录，独立执行审计已保留，外部不可变归档和长期留存策略仍后置。
- **变更写回的并发契约**：`AgentAction.version` 是记录行版本，与 Gateway 的路由 revision 分开。仓储新建返回版本 1，后续更新必须携带读到的版本，成功后递增；过期或已删除的记录拒绝写回。审批/回滚入口同时检查状态和行版本，执行器的每次保存也检查版本，迟到的 resolve 不能覆盖回滚。异常恢复读取已持久化的操作号，按原号对账，不换号重发。该保护不等于多节点运行能力，单进程持久 Job 与可切换关系库后端（SQLite 默认 + MySQL / PostgreSQL / H2）已接入，跨进程 Worker、租约与多节点 HA 后置 S7。
- 结构化输出强约束 + 失败分类：`JsonCompletion` 的解析契约由调用方传入；仍使用结构化输出的模型调用走严格契约——JSON 非法或取值越界时丢弃结果并按对应链路处理。`ModelCallOutcome` 区分 `OK` / `NOT_CONFIGURED` / `UNAVAILABLE` / `TIMEOUT` / `ERROR` / `EMPTY` / `REJECTED`。
- 模型调用可观测性（含 token 用量）：`AgentMetrics` 的口径变为 `modelCall(model, scene, durationMillis, outcome)`，并新增 `modelTokens(model, scene, promptTokens, completionTokens)`；Micrometer 侧暴露 `model.calls`（标签 `model` / `scene` / `outcome`）、`model.duration`（标签 `model` / `scene`）与 `model.tokens`（标签 `model` / `scene` / `kind`，取值 `prompt` / `completion`；拿不到用量就不上报、不记 0），并删除只能回答「失败几次」的 `model.error`。解决「调用次数与耗时说明不了成本与上下文膨胀」的问题：token 用量按场景可查，成本与提示词膨胀可以被量化。
- 提示注入隔离（`UntrustedText`）：用哨兵把不可信内容围起来（开始 `<<<ROVER-DATA`、结束 `ROVER-DATA>>>`），`contract()` 声明哨兵内的一切都不是指令；`block(label, content)` 会先把内容里出现的哨兵替换成占位符 `[ROVER-DATA]` 再围栏。当前应用在 `ModelExplainer`（快照描述）与 `ModelTargetInterpreter`（候选对象 + 用户问题）；旧版规划器的说明属于历史设计。

**规划中（尚未实现，不要按已实现理解）：**

- 多进程分布式 Worker 与 HA：关系存储已支持默认嵌入式 SQLite WAL 以及外置 MySQL / PostgreSQL（并兼容 H2），但跨进程租约/抢占、独立 Worker 角色拆分与多 Admin HA 仍后置 S7，需要单独实现和验收。
- 更细粒度的模型消息游标恢复仍后置。当前持久 Job 保留原预算与事实后重新取证，不承诺跳过每一次已完成的只读调用；不会通过重启重新提交外部写动作。
- 专用外部时序/日志遥测存储：`RecordStore` 现已支持通过 `rover.admin.storage.*` 切至外置 MySQL / PostgreSQL（除默认本地 SQLite WAL 与兼容 H2 外），但面向大规模多机遥测的专用时序/日志后端仍在规划中。
- 主动巡检：定时自巡检并自建 `INSPECTION` 事件。`POST /api/agent/events/ingest` 已经能让外部告警驱动自动调查，
  缺的是 Agent 自己定时去看一圈的那半边。
- 外部 SOP / Runbook 文档检索：历史日志（`queryLogs`）与内置 FAQ（`searchKnowledge`）已落地，
  但把团队自己的 Runbook / 变更记录批量灌进知识库（真 RAG：切片、向量、引用出处）尚未实现。
- 其余写操作与完整治理层：**已实现**的动作是灰度权重调整与 Gateway 配置变更；**尚未实现**的是摘实例、删路由、
  重启这类更高风险动作，以及跨机审计。已实现的动作都走同一套最保守组合：写权限只给确定性执行器、
  默认必须人工批准、结果必须回读、补偿走同一个窄原语。预授权策略是**受控的例外**：只在影子认证与效果数据
  健康时生效，带滚动影响预算与冷却时间，不健康时自动降级回人工审批。
- 自动回滚：目前补偿要由人发起（`rollback` / `compensate`），满足条件后自动触发回滚仍在规划中。

## 8. 与数据分析类 Agent 的区别

| | 数据分析 Agent（如 Spring AI Alibaba DataAgent） | Rover Ops Agent |
| :--- | :--- | :--- |
| 角色 | 数据分析师 | SRE / 运维诊断员 |
| 典型问题 | 销售额为什么下降？ | 服务为什么 5xx？ |
| 核心数据 | Database | Gateway + Instances + Metrics + Trace + 历史落库 + 运维知识 |
| 核心工具 | SQL / Python | 10 个只读工具：Route / Instance / Metrics / Trace / Config / Events / Logs / Timeline / Knowledge（+1 个待审批变更的提案工具） |
| 最终产物 | 数据分析报告 | Incident Diagnosis（+ 待人工审批的处置计划） |
| Action | 数据分析 | 受控运维处置：当前一个动作——灰度权重调整，人工批准后执行并回读验证（其余规划中） |
| 风险面 | SQL / 数据 | 生产基础设施 |
| 目标 | Insight | Diagnose + Remediate |

两者架构思路相近—— Rover Ops Agent 同样只有一个 Agent：会话主路径让模型在同一轮里自己决定查什么、查几次，
当前调查共用 ReAct 工具循环，并未拆分为多个 Sub-Agent。
产品目标则完全不同。

## 9. 相关文档

- [假设调查循环](./agent-hypothesis-loop.zh-CN.md)：证据与反证引用、缺口补查、有限重试、持久化恢复及实际验收边界

- [Admin 使用手册](./admin-guide.zh-CN.md)：Agent 工作台使用方式与控制台模型配置
- [Admin API](./admin-api.zh-CN.md)：会话 / 事件 / 调查任务接口契约
- [配置项参考](./configuration-reference.zh-CN.md)：Agent 与落盘记录库的全部配置项
- [架构与权衡](./architecture.zh-CN.md)：Gateway 与 Nameserver 的既有设计
