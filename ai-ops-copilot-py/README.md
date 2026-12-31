# LabFlow AI Ops Copilot (`ai-ops-copilot-py`)

面向 **LabFlow 高校实验室设备预约与故障工单平台** 的独立 Python 科学计算、机器学习与 AI 运维副驾驶微服务（`FastAPI` + `Pydantic v2` + `SciPy HiGHS MILP` + `scikit-learn IsolationForest` + `LangGraph`）。

> **双栈协同、零侵入设计**：
> - 本服务拥有独立 `.venv`、配置与测试套件；
> - Java 主后端（Spring Boot 3.5 / Java 21）已通过零额外 Maven 依赖的 `com.arthur.labops.aicopilot` 模块（JDK 21 `HttpClient` + `NO_PROXY` 直连）正式打通 4 条跨语言业务链路，默认 `labops.ai-copilot.enabled=false` 确保普通 CI 100% 绿灯；
> - 所有调用均遵守 LabFlow 高并发红线：**Java 短只读事务查库并立刻释放数据库连接 -> 事务/锁临界区外发 HTTP 调用 Python -> 绝不绕过原预约分片锁或工单/资金状态机写路径**。

---

## 1. 为什么必须拆 Python Sidecar？（Java 生态真干不了的硬核能力）

```mermaid
flowchart LR
    Client["前端 / 网关 / 运维终端"] -->|Bearer JWT| JavaCore["LabFlow Java 21 / Spring Boot 3.5<br/>分片锁 · 强一致事务 · 延迟队列 · 资金账本"]
    JavaCore -->|"JDK HttpClient (NO_PROXY)<br/>X-LabFlow-User-Id / Role 服务端身份透传<br/>+ 真实数据库业务快照"| PyCopilot["LabFlow AI Ops Copilot (Python 3.11)<br/>FastAPI · Pydantic v2 · SciPy · scikit-learn · LangGraph"]

    subgraph SciEngine["科学计算与机器学习引擎（非 Python 生态不可）"]
        MILP["POST /v1/solver/milp-schedule<br/>scipy.optimize.milp (HiGHS C++ 求解器)<br/>NP-Hard 0-1 混合整数线性规划全局排期"]
        ML["POST /v1/ml/predictive-maintenance<br/>scikit-learn IsolationForest + scipy.stats.weibull_min<br/>多维无监督异常检出 + 威布尔 7 天故障风险预测"]
    end

    subgraph AgentEngine["LangGraph 状态图与多级流式对账"]
        Triage["POST /v1/workorders/triage<br/>故障分诊 + 冲突/退款冲击波 + 人工确认卡"]
        Reconcile["POST /v1/reconciliation/stream-audit<br/>三级 yield 流式 T+1 对账归因 (Admin Only)"]
        SSE["POST /v1/copilot/stream<br/>async def + yield SSE 实时节点流"]
    end

    PyCopilot --> SciEngine
    PyCopilot --> AgentEngine
```

### 两大科学计算 / 机器学习数学建模原理

#### (1) `POST /v1/solver/milp-schedule` —— `SciPy HiGHS` 0-1 混合整数线性规划全局排期
- **痛点**：Java 的分段锁（`equipment:{id}:day:{epochDay}`）与数据库 `FOR UPDATE` 行锁解决的是**在线单次请求先到先得**的并发安全；但学期初/科研高峰期面对 $N$ 条批量实验申请（各自带候选时间窗、连续时长、科研优先级权重 $w_r$、经费预算上限 $B_r$，以及多台设备已有不可动的 `APPROVED`/`AWAITING_PAYMENT`/`PAID` 占时段和维护窗）时，单靠贪心或逐条抢锁极易陷入局部最优（例如 1 个 2 小时中等权重任务卡死 2 个 1 小时高总权重任务）。
- **0-1 MILP 数学建模**：将排期窗口离散化为时间槽 $t \in \{0,\dots,T-1\}$，引入 0-1 决策变量 $x_{r,e,t} \in \{0,1\}$（申请 $r$ 是否分配给设备 $e$ 在槽位 $t$ 启动），通过 `scipy.sparse.csc_matrix` + `scipy.optimize.milp`（底层 C++ HiGHS）求解：
  $$\max \sum_{r,e,t} \big(1000 w_r + 20 h_r - 0.01 t - 10^{-6} \text{cost}_{r,e}\big) x_{r,e,t}$$
  受三大刚性线性约束：
  1. **每项申请至多排一次**：$\forall r,\ \sum_{e,t} x_{r,e,t} \le 1$；
  2. **设备时间片零冲突**：$\forall (e, \tau),\ \sum_{(r,e,t): \tau \in \text{cover}(r,t)} x_{r,e,t} \le 1$，且严格屏蔽 `OCCUPIED`（`APPROVED`/`AWAITING_PAYMENT`/`PAID`）与维护窗，**`REFUNDING` 与 `PENDING` 不作为硬障碍**；
  3. **LabFlow 精确计费与预算硬约束**：按亚秒级每开始一分钟向上取整计费，严格过滤超预算候选变量，并满足单次 $\le 12\text{h}$、开始时间晚于 `now` 且不超提前 30 天。

#### (2) `POST /v1/ml/predictive-maintenance` —— `IsolationForest` 孤立森林 + `Weibull` 威布尔寿命分布
- **痛点**：业务表只有静态的 `AVAILABLE` / `IN_USE` / `MAINTENANCE` 状态，无法在故障爆发造成大面积预约取消与退款前提前预警。
- **双模型融合**：
  1. **多维特征矩阵与无监督异常检测**：Java 实时聚合每台在册非退役设备的 6 维特征（近 7 天排期饱和度、近 30 天 $\ge 4\text{h}$ 超长运行频次、近 90 天真实 `FAULT` 工单数与未结工单数、MTBF 倒数、距上次维护运行时长、近 30 天异常取消/退款频次），经 `numpy` Z-score 标准化后输入 `sklearn.ensemble.IsolationForest` 计算离群得分 `anomaly_score`；
  2. **可靠性工程威布尔条件失效率**：使用 `scipy.stats.weibull_min` 生存函数 $S(t)$，基于动态疲劳形状参数 $k>1$ 与尺度参数 $\lambda$ 计算已运行 $t_0$ 小时设备在未来 $\Delta t = 7\text{d}$ 内的条件失效率：
     $$P(T \le t_0 + \Delta t \mid T > t_0) = 1 - \frac{S(t_0 + \Delta t)}{S(t_0)}$$
  3. **零冲突/最小退款冲击维护窗口**：结合未来 7 天真实占时段日历自动搜寻零冲突检修窗口（若全满则输出预计退款影响最小的维护时段）。

---

## 2. Java Spring Boot ↔ Python Sidecar 4 条跨语言业务链路

| Java Spring Boot 端点 | 允许角色（Spring Security + Python 双层鉴权） | Python Sidecar 端点 | Java 实时装配的真实数据库快照 |
| --- | --- | --- | --- |
| `POST /api/ai-copilot/schedule/milp-optimize` | 全部已登录角色 | `POST /v1/solver/milp-schedule` | 目标 `Equipment` 真实状态/小时单价 + 窗口内全部 `OCCUPIED` `Reservation` |
| `GET /api/ai-copilot/equipment/predictive-maintenance` | `TEACHER` / `TECHNICIAN` / `ADMIN`（学生 403） | `POST /v1/ml/predictive-maintenance` | 在册非退役设备近 7/30 天负载、`FAULT` 工单历史（排除财务差账单）与未来占时段日历 |
| `POST /api/ai-copilot/workorders/{workOrderId}/triage` | `TECHNICIAN` / `ADMIN` | `POST /v1/workorders/triage` | 指定 `FaultWorkOrder` + 关联 `Equipment` + 全部 `OPEN` 预约 + 关联 `PaymentOrder` |
| `POST /api/ai-copilot/reconciliation/diagnose` | 仅 `ADMIN`（其他角色 403） | `POST /v1/reconciliation/stream-audit` | 真实 `PaymentOrder`、`PaymentTransaction`、`PaymentRequest`（含 `ABANDONED`/`OBSOLETE`）与 `Reservation` 账本 |

> **安全与优雅降级**：
> - `PythonAiCopilotClient` 从 Spring Security `CurrentUserService` 获取真实 `PlatformUser`，通过 `X-LabFlow-User-Id` / `X-LabFlow-Role` / `X-LabFlow-Username` / `X-LabFlow-Display-Name` 透传服务端校验身份；
> - `labops.ai-copilot.enabled=false` 或 Python 服务宕机/超时时，统一返回结构化 HTTP `503`（`AI_COPILOT_DISABLED` / `AI_COPILOT_UNAVAILABLE`），绝不泄露堆栈、绝不影响主交易接口。

---

> Java 和 Python 必须通过部署环境注入相同的、仅服务端可见的随机密钥 `LABFLOW_SIDECAR_SHARED_SECRET`。Java 通过 `X-LabFlow-Service-Secret` 发送密钥；Python 先认证服务端，再信任身份头。密钥未配置或不匹配时拒绝业务调用。`/health` 不读取业务数据，无需密钥。请保持 Sidecar 监听内网/回环，跨主机部署需采用 TLS，切勿将密钥传给前端或提交到仓库。
>
> 财务对账必须显式提供该账期的渠道账单（`billLines`，真实空账单可传 `[]`；省略会返回 400）。Java 只读取 `occurred_at` 落在 UTC 账期当日 [00:00, 次日 00:00) 的交易，Python 对两侧流水再次限定日期。真实请求不会自动混入沙箱演示账单；独立的出站退款卡单仍使用当前订单、预约与出站状态检测。

## 3. 本地双栈一键联调与测试命令

### 1) 启动 Python Sidecar（一键绕过本机代理）

先在可信终端生成一次随机密钥并通过私有环境配置供两个进程使用。例如在同一 PowerShell 父进程中设置变量后，启动继承它的 Python 和 Java 子进程；不同终端需注入同一个值而非各自生成。

```powershell
cd C:\code\LabFlow-main\ai-ops-copilot-py
# 只生成一次，不在日志或公开配置输出该值：
$env:LABFLOW_SIDECAR_SHARED_SECRET = python -c "import secrets; print(secrets.token_hex(32))"
.\start-sidecar.ps1
# 默认监听 http://127.0.0.1:18081，可加 -Port 18081 -Reload
```

### 2) 启动 Java Spring Boot 并开启 AI Copilot 开关

```powershell
cd C:\code\LabFlow-main
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--labops.ai-copilot.enabled=true --labops.ai-copilot.base-url=http://127.0.0.1:18081"
```

### 3) 自动化测试（Python + Java）

```powershell
# Python 全量测试（含 SciPy MILP 最优性/约束/预算 + IsolationForest/Weibull 异常检出 + LangGraph + SSE）
cd C:\code\LabFlow-main\ai-ops-copilot-py
.\.venv\Scripts\pytest.exe -v

# Java 全量测试（无需启动 Python，默认 enabled=false 与本地 HttpServer 集成测试全绿）
cd C:\code\LabFlow-main
.\mvnw.cmd -B --no-transfer-progress test
```

---

## 4. 面试官高频追问王炸话术：“为什么这块不用 Java 写而要拆 Python Sidecar？”

1. **核心一句话定调（生态不可替代性 + 架构隔离）**：
   > “Java 21 + Spring Boot 是**强一致交易底座**（分片锁、MySQL `Equipment → Reservation → PaymentOrder` 防死锁、RabbitMQ 延迟队列、两层支付幂等），但它解决的是**在线单次请求先到先得**；而高校实验室的**批量全局排班（NP-Hard 0-1 MILP）**、**多维无监督设备故障预测（IsolationForest + Weibull）** 以及 **LangGraph 智能运维编排**，在 Python 侧可以直接调用底层 C++/Fortran 优化的 `SciPy HiGHS` 求解器、`scikit-learn` 和 `LangGraph` 原生生态，工程效率与算法上限远超在 Java 里造轮子或拼 JNI。”
2. **高并发与稳定性红线（临界区无外部 IO + 故障完全隔离）**：
   > “我把 AI 能力拆成独立 Sidecar 并用配置开关 `labops.ai-copilot.enabled` 控制：Java 侧先用极短的 `@Transactional(readOnly = true)` `AiCopilotSnapshotReader` 查完真实设备/预约/工单/账本快照立即释放数据库连接，**在事务与锁临界区之外**通过 JDK 21 原生 `HttpClient`（强制 `NO_PROXY` 绕过本地代理）调用 Python；哪怕 Python 进程 OOM 或超时，Java 立刻优雅降级返回 503，主系统的预约抢锁、支付回调与工单流转零影响。”
3. **企业级安全边界（双层 RBAC + 服务端身份透传 + Human-in-the-Loop）**：
   > “Java 侧先由 Spring Security 拦截越权（如学生调预测性维护/财务对账直接 403），再由服务端 `CurrentUserService` 通过 HTTP Header 透传真实登录用户与角色给 Python，Python 侧 `Depends` + `@require_roles` 二次校验并审计；所有高危变更（设备下线取消预约退款、关闭差账工单释放 `REFUNDING` 配额）只由 LangGraph `human_confirmation_gate` 签发带幂等键的确认卡，绝不绕过 Java 分片锁与状态机静默写库。”
