# 交接文档

> 面向「上下文已丢失、需要接着干」的人（也可能是几周后的你自己）。
> 读完这一篇就能动手；细节再查 [README](README.md) 与 [docs/](docs/)。

---

## 1. 这是什么，从哪来

一套多维分析（OLAP）查询协议的**参考实现**：协议定义 + 双语言校验器 +
gRPC 服务端 + HTTP 网关 + SQL 方言层 + 跨语言一致性套件。

**缘起**：最初是评审 `zesus-data-center` 依赖的 `com.fliggy.olap.client.service.OlapAdHocService`
接口设计，随后对比了 Bean Searcher，再从零设计了这套协议并实现。
所以文档里反复出现的「反面教材」都有具体出处，不是假想敌。

**它不是**：ORM、SQL 代理、通用查询 DSL。它是「在受治理的语义层之上，
让不可信调用方安全发起分析查询」的协议。适用边界见 [适用场景](docs/use-cases.md)。

**位置**：`/Users/ivan97/workspace/semantic-query-protocol`，独立 git 仓库，
**刻意不在** `zesus-data-center` 里 —— 两者无关。

---

## 2. 当前状态

```
Java   248 项测试   Python 263 项测试   全绿
129 条一致性用例，两个实现逐字节一致
56 个错误码 / 6 个告警码，55 个被用例覆盖
11 篇文档（README + HANDOFF + docs/ 9 篇），内部链接零失效
工作区干净，全部已提交
```

| 模块 | 状态 |
|---|---|
| 协议定义（proto + JSON Schema） | ✅ |
| 规范形式绑定（Canonical JSON） | ✅ 双语言 |
| 紧凑形式绑定（query string） | ✅ 双语言 + HTTP 网关 |
| protobuf 绑定 | ✅ Python（gRPC 服务端） |
| 校验器 | ✅ 双语言，结构 + 语义两趟 |
| 引擎能力三态 | ✅ |
| 执行提示白名单 | ✅ |
| 分区裁剪约束 | ✅ |
| 模型定义 lint | ✅ 双语言 |
| SQL 方言层 | ✅ **仅 Java**（MySQL / MaxCompute） |
| 真实执行引擎 | ❌ 见 §8 |

---

## 3. 五分钟上手

```bash
cd /Users/ivan97/workspace/semantic-query-protocol
scripts/setup.sh      # 建 venv、装依赖、生成 protobuf 绑定
scripts/test.sh       # 跑两侧全部测试
```

**Java 需要 JDK 21**（用了 sealed interface + record）。本机是
`~/.sdkman/candidates/java/21.0.7-amzn`；`java -version` 默认可能是 1.8，
跑 Maven 前记得 `export JAVA_HOME=~/.sdkman/candidates/java/21.0.7-amzn`。
Maven 用 `/opt/homebrew/bin/mvn`（3.9.16），仓库里的 mvnw 是别的项目的。

看协议在挡什么：

```bash
cd python && ./.venv/bin/python -m sqp.gateway     # 紧凑绑定网关 :8080
curl "localhost:8080/v1/models/hotel_trade/rows?select=city&mobile.op=like&mobile=138%25&mobile.escape=%5C&tenant=t&actor=a&purpose=p"
# 400  OP_NOT_ALLOWED_ON_FIELD @ mobile.op
```

---

## 4. 仓库地图

```
schema/          JSON Schema —— 可执行契约，不是文档摆设
engines/         引擎画像，由 Java Dialect 导出
proto/sqp/v1/    protobuf 定义 + gRPC 服务
conformance/     129 条跨语言用例 + 3 个模型 fixture      ← 核心资产
java/            DTO / 服务接口 / 校验器 / 紧凑绑定 / SQL 方言
python/          校验器 / protobuf 适配 / gRPC 服务端 / HTTP 网关
docs/            9 篇设计文档
scripts/         setup / test / gen-proto
```

**要改协议，先改 `conformance/`。**见 §6。

---

## 5. 不要重新讨论的决定

这些都论证过、写进文档、并有测试守着。除非有新证据，别推翻。

| 决定 | 理由（一句话） | 出处 |
|---|---|---|
| **所有默认值倾向拒绝与报错** | 宽松默认在检索接口上的失败是**静默的** —— 结果多了些不该有的行，没人会报障 | [取舍](docs/tradeoffs.md) |
| 字段能力 `allowedOps` 默认全禁 | 机制学自 Bean Searcher，默认值反过来；一份声明同时是安全边界与 UI 契约 | [数据模型](docs/data-model.md) |
| 协议中没有恒真运算符 | 那是过滤器绕过原语。要「不过滤」就别传条件 | [数据模型](docs/data-model.md) |
| 运算符 = 核心闭集 + `x:` 声明式扩展 | 要的是「校验器此刻能判定」，不是「列表永不变」 | [取舍](docs/tradeoffs.md) |
| 值带类型标签，decimal 用字符串 | JSON number 是 double，金额过一遍必丢精度 | [数据模型](docs/data-model.md) |
| 键缺失 ≠ 显式无界 | 静默降级是「过滤没生效但结果正常」的经典形态 | [数据模型](docs/data-model.md) |
| 游标分页，不是 offset | 防深分页只是次要收益，**跨方言适配才是主因** —— MaxCompute 没有 offset 语义 | [方言适配](docs/dialect.md) |
| 严格模式：未知字段一律报错 | 拼错字段名被静默忽略 = 过滤没生效但结果看着正常 | [取舍](docs/tradeoffs.md) |
| 能力三态，没有第四种「静默降级」 | 引擎自作主张换近似实现是最难查的 bug | [方言适配](docs/dialect.md#capabilities) |
| hint 白名单 + 中立命名，绝不自由透传 | 绑死引擎 / 无法审计 / 是注入面 | [方言适配](docs/dialect.md#hints) |
| 引擎画像由 Dialect 给出，不手写 | 声明与实现同一份代码负责，不会漂移 | [方言适配](docs/dialect.md) |
| Dialect 只在 Java 侧 | 它是 Executor 内部的一层，不是协议的一部分 | 本文 §2 |
| 行级安全声明式，不是命令式钩子 | 漏配的是模型（数量少两个数量级），不是调用点 | [架构](docs/architecture.md) |
| 每端点一方法，零重载 | 对照 `OlapAdHocQueryService` 9 重载与 Bean Searcher 20 方法 | [接口定义](docs/api.md) |

**两处刻意的绑定差异**（不是不一致，别去「修」）：

- 字面量类型：JSON 用 `{"t","v"}` 显式标签，proto 用 `oneof` case
- 列别名：JSON 叫 `as`，proto 叫 `alias`（`as` 是 Python/Kotlin/Rust/Swift 保留字）

---

## 6. 一致性纪律：怎么加一条规则

**先加用例，两边跑红，再各自修绿。** 顺序不能反。

1. 选文件：
   - 规范形式规则 → `conformance/cases.json`
   - 紧凑形式 → `compact-cases.json`
   - 能力 / 分区 / 提示 / lint → 各自的文件
2. 加错误码：`java/…/validate/ErrorCode.java` + `python/sqp/validator/errors.py`
3. 实现：
   - **结构性**（不需要模型元数据）→ `json/QueryReader.java` + `validator/reader.py`
   - **语义性**（需要模型）→ `validate/QueryValidator.java` + `validator/core.py`
4. `scripts/test.sh` 必须绿
5. 若改了规范形式的形状，**同步改 `schema/query.schema.json`** ——
   有测试逐条比对 schema 与读取器的裁决，不改就红

**一条硬约束**：一条用例不能同时期望结构错误和语义错误。
结构趟报错就不跑语义趟（此时 AST 可能残缺，推导出的 JSON Pointer 会对不上）。

**验证不要只看「两边都绿」**：把两边逐条输出 dump 出来 `diff`。
这个仓库历史上每一批都这么验的。

---

## 7. 已知的坑（我踩过的）

| 坑 | 说明 |
|---|---|
| **默认拒绝会抓住你的 fixture** | 踩过 3 次：写用例时用了一个不允许该运算符的字段，报错是对的，错的是 fixture |
| Jackson `IntNode(50) ≠ LongNode(50)` | 比较 JSON 时要用数值感知比较器，见 `CompactConformanceTest.NUMERIC_AWARE` |
| 断言 SQL 无注入要写准 | 别名 `gmv_vip` 含 `vip`（按子串查误报）；`DATETRUNC(x,'dd')` 的 `'dd'` 是方言常量（按「无字符串字面量」查误判）。**断言对象是「请求来的值」** |
| `fromWire(x)` 返回 null 的 API 形状 | 天然诱导静默降级。这个仓库因此出过 7 个洞，现已堵上并有用例 |
| classpath glob 匹配到 sources jar | 手写 `-cp` 时要排除 `*-sources.jar` |
| 带圈数字开头的 Markdown 标题 | 不同渲染器锚点不一致，已改用 `<a id>` 显式锚点 |
| Python venv | 一律用 `python/.venv`，别装全局（历史上装崩过一次 protobuf，已修复） |

---

## 8. 没做的事，以及为什么

**没有一项会固化成协议兼容包袱** —— 都可以随时做。

| 项 | 为什么没做 |
|---|---|
| 真实执行引擎 | `EchoExecutor` 按 select 形状造结构正确的假数据。接真引擎需要集群和授权 |
| 异步任务生命周期 | `Get`/`Watch` 走内存字典，无调度、无超时回收 |
| `Explain` 成本预估 | 返回固定值 |
| Arrow 结果编码 | 协议已定义，是纯工程量 |
| SDK 代码生成 | schema 已就位，接生成器即可 |
| 除零与 decimal 舍入的实际计算 | 语义已在 [语义细则](docs/semantics.md) 规范，等引擎 |
| `OFFSET_EXCEEDS_MAX` | 唯一未覆盖的错误码。协议用游标分页，请求里没有 offset，该限制只能由引擎解码游标时执行。**保留码而非删除**，是为了让引擎侧报错有同族标识 |

**时区库差异**是已知的跨实现边界：Java 21 有 604 个时区、Python 3.12 有 598 个。
常用时区一致，冷门时区可能一边认一边不认。要彻底消除需内置白名单，
本仓库选择不做，把边界写在 [语义细则 §5](docs/semantics.md)。

---

## 9. 下一步的候选

按「决策成本」排，不是按工作量：

1. **接一个真实引擎跑通端到端** —— 需要你的环境与授权，这是唯一卡在外部条件上的
2. **SDK 生成** —— schema 已就位，纯工程
3. **Arrow 编码** —— 纯工程
4. **异步生命周期** —— 需要决定用什么做任务存储

如果目标是**在现有系统上落地**而不是继续完善这个参考实现，
[适用场景 · 引入路径](docs/use-cases.md) 里那四步更值得看：
前三步在旧接口上就能做，收益已拿到大半，第 4 步（换协议）最贵也最可推迟。

**单独抄一样东西的话，抄 `FieldSpec` + 默认拒绝那一层。**

---

## 10. 一句话总结

> 分析查询协议里，所有默认值都应当倾向「拒绝」和「报错」。
> 便利可以通过显式声明获得，正确性一旦默认丢失就找不回来 ——
> 因为宽松默认的失败是静默的，没有人会来报障。

审查任何一个默认值时问自己：**这里失败的话，会不会没人发现？**
