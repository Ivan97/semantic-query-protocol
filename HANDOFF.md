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
Java   860 项测试   Python 528 项测试   全绿
313 条一致性用例（231 条跨语言 + 82 条执行，执行侧跑两个引擎）
94 个错误码 / 7 个告警码，93 个被用例覆盖（未覆盖的只有 OFFSET_EXCEEDS_MAX，见 §8）
Java 拆成四个 Maven 模块，依赖单向
```

| 模块 | 状态 |
|---|---|
| 协议定义（proto + JSON Schema） | ✅ |
| 规范形式绑定（Canonical JSON） | ✅ 双语言，读写双向。指纹算的就是 writer 的输出，两个语言逐字节相同 |
| 紧凑形式绑定（query string） | ✅ 双语言 + HTTP 网关 |
| protobuf 绑定 | ✅ Python（gRPC 服务端） |
| 校验器 | ✅ 双语言，结构 + 语义两趟 |
| 引擎能力三态 | ✅ |
| 执行提示白名单 | ✅ |
| 分区裁剪约束 | ✅ |
| 模型定义 lint | ✅ 双语言 |
| SQL 方言层 | ✅ **仅 Java**（MySQL / Postgres / MaxCompute） |
| **JDBC 执行器** | ✅ 接 MySQL 与 Postgres 两个引擎，82 条用例各跑两遍 |
| **计算字段（`expr`）** | ✅ 双语言。列别名 + 中性函数闭集 7 个 + 逐方言原生绑定逃生口 + 7 条装载期 lint |
| **控制台服务端** | ✅ 开发用，非生产组件（无鉴权、无限流、只绑回环） |
| **React 前端** | ✅ 构建通过、契约对齐、端点逐个验证过，界面也被人眼看过一遍（见下） |
| 生产级执行引擎 | ❌ 见 §8 |
| **函数支持（JSON / 字符串 / 日期时间）** | ✅ 三个 Phase 全部完成，见 [§9](#functions) |
| **语义层：粒度与关系** | ✅ `grain` + `relations` + 扇出三态。基数<b>推导</b>不声明；半连接改写；join 消除。见 [设计稿](docs/design/semantic-layer.md) |
| **预聚合表** | ✅ 选表 + 上卷算子<b>推导</b>。默认是「不选」——选错表不会报错，只会给一个看着合理的错数 |
| **控制面** | ✅ `LintModel` + 写入三方法 + `ModelStore`（MySQL / Postgres / 内存三实现跑同一套用例） |
| **控制面 → 数据面** | ✅ 已接通。快照隔离（一次请求只看见一个版本的模型）+ 响应带 `modelVersion` |

### 前端的验证边界

`npm run build` 过（tsc strict + vite build），每个端点也都经 Vite 代理
对真实后端验过响应形状。**界面也被人眼看过一遍，没发现问题。**

但把这句话说准：那是一次**整体观感确认**，不是逐项核对。
下面这三处仍然没有自动化测试盯着，它们是最容易「类型对但行为错」的地方，
改到相关组件时要重新用眼睛过一遍：

- **校验错误有没有定位到具体控件**（靠 `violations[].target` 这个 JSON Pointer）
- **AST 视图里 WHERE / HAVING 是不是两种颜色**
- **结果表格的 NULL 单元格有没有和空字符串区分开**

前端<b>一个测试都没有</b>（没有 vitest、没有 Playwright）。补组件测试与
一条 E2E 冒烟是明确的待办，只是优先级低于协议侧 —— 前端不是这个仓库的论点所在。

跑起来看：

```bash
docker compose -f docker/compose.yaml up -d --wait
scripts/console.sh                     # :8090
cd web && npm run dev                   # :5173
```

### Java 模块划分

拆模块不是为了好看，是为了让一条设计决定**在结构上无法被违背**。
`HANDOFF §5` 写着「Dialect 只在 Java 侧，它是 Executor 内部的一层，不是协议的一部分」——
以前这是注释，现在是依赖方向：

```
console  ->  engine-jdbc  ->  sdk  ->  protocol
```

`protocol` 不依赖 `engine-jdbc`，所以协议层**永远不可能**引用到某个具体方言。
反向引用直接编译失败。注释会漂移，依赖方向不会。

---

## 3. 五分钟上手

```bash
cd /Users/ivan97/workspace/semantic-query-protocol
scripts/setup.sh      # 建 venv、装依赖、生成 protobuf 绑定
docker compose -f docker/compose.yaml up -d --wait   # MySQL :13306 + Postgres :15432
scripts/test.sh       # 跑两侧全部测试
```

**执行用例需要两个容器**。没起容器时它们**跳过而不是失败** ——
不该让没起容器的人以为代码坏了。但反过来：只看到 PASS 不代表执行用例跑过了，
要看 Skipped 计数。

想看界面（模型浏览 / 查询构建 / SQL 预览 / AST 视图）：

```bash
scripts/console.sh                     # Java 服务端 :8090（会顺带拉起 MySQL）
cd web && npm install && npm run dev    # 前端 :5173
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

**闭集取值的执行覆盖率**（哪些取值从没被真引擎跑过）：

```bash
cd java && mvn -pl engine-jdbc test -Dtest=ExecutionCoverageTest
```

它守的是一条没人管过的维度。上一轮 `count` 就是零覆盖，第一次考它就掉出
一个 bug（输出 schema 是 `decimal` + `CNY`）。**新增枚举值时它会红。**

**引擎画像的诚实性**（声明为 native 的能力，生成器真的产得出来吗）：

```bash
cd java && mvn -pl engine-jdbc test -Dtest=CapabilityHonestyTest
```

它抓到过 `scopeAll`：三个方言都声明 `native`，而生成器直接抛 ——
于是 Validate 说行、Submit 说不行。**改画像或改生成器时它会红。**

**文档对账**（这个仓库的文档里有大量定量声明，它们会安静地过时）：

```bash
python3 scripts/check-docs.py     # 数字 + 全部 md 的相对链接与锚点
python3 scripts/check-usecases.py # 用例目录对 schema 推导出的协议面的覆盖
```

它抓到过的：执行用例早已从 38 涨到 52 而 §2 还写着 38、`DatePart` 早已做完
而 §2 还标着「待做」、加了 11 条 lint 用例之后总数改对了而
`docs/architecture.md` 里的逐文件计数原地留着。**改完东西记得跑一遍。**

---

## 4. 仓库地图

```
schema/          JSON Schema —— 可执行契约，不是文档摆设
engines/         引擎画像，由 Java Dialect 导出
proto/sqp/v1/    protobuf 定义 + gRPC 服务
conformance/     231 条跨语言用例 + 82 条执行用例 + 11 个模型 fixture   ← 核心资产
java/            四个 Maven 模块（见 §2）
  protocol/        协议层。不知道任何引擎的存在
  sdk/             接口与信封 DTO
  engine-jdbc/     方言 + JDBC 执行器。不是协议的一部分
  console/         测试用 HTTP 服务端，非生产组件
python/          校验器 / protobuf 适配 / gRPC 服务端 / HTTP 网关
web/             React 控制台
docker/          本地 MySQL + Postgres：compose + 建表 + 种子数据
docs/            9 篇设计文档
scripts/         setup / test / console / gen-proto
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
| Dialect 只在 Java 侧 | 它是 Executor 内部的一层，不是协议的一部分。**已由模块边界强制**：protocol 不依赖 engine-jdbc | 本文 §2 |
| 结果列式而非行式 | 行式结构把列名按「行数 × 列数」重复传输，宽结果集下体积差 3–10 倍 | `Column` 类注释 |
| 结果值统一用字符串承载 | 类型由 schema 给出。中途经过一次 double 就再也回不来了 | `Column` 类注释 |
| 行数上限兜底在 Executor，不在 SqlBuilder | `page` 可选，不写 limit 时生成的 SQL 里没有 LIMIT。**别去 SqlBuilder 里补** —— 那是为保护一个消费者改所有人共用的生成语义。上限落在会撑爆的那一层（`ps.setMaxRows`），且撞上时报 `truncatedBy: policyLimit` 而非静默截断 | `JdbcExecutor` 类注释 |
| 行级安全声明式，不是命令式钩子 | 漏配的是模型（数量少两个数量级），不是调用点 | [架构](docs/architecture.md) |
| 每端点一方法，零重载 | 对照 `OlapAdHocQueryService` 9 重载与 Bean Searcher 20 方法 | [接口定义](docs/api.md) |
| **中性函数是闭集，不追求覆盖各引擎函数库** | 三个引擎各有几百个内建函数，穷举做不到也没意义 —— 绝大多数函数的参数**由模型决定**，走计算字段就够了。入场券三条全满足才给中性名字：两个引擎有**语义等价**原生实现、模型作者真的需要跨引擎、语义能精确写死 | [方言适配](docs/dialect.md#computed) |
| **逐方言原生绑定是显式逃生口，不是补丁** | 没有跨引擎形式的东西硬造中性名 = 抽象错了，将来所有引擎都得围着这个错误的名字适配。用它把模型**明确标成引擎绑定**，linter 拒绝装到别的引擎上 —— 比假装可移植诚实 | [方言适配](docs/dialect.md#computed) |
| **JSON 路径只能在模型里，永不进请求** | 允许查询期传路径，字段就不再可枚举，而 `FieldSpec` / `allowedOps` 整套机制的前提正是「有限、已声明的字段集」—— 等于把默认拒绝那一层整个拆掉 | [方言适配](docs/dialect.md#computed) |
| **模型常量内联进 SQL 文本，请求值仍然绑参** | 不变量准确的说法是「**请求来的**值不进 SQL 文本」。模型常量与表名、列名同属被治理配置，那两样本来就内联。技术上也必须：Postgres 的 JSON 路径要在生成期拆成变长 key 列表，且同一表达式在 SELECT 与 GROUP BY 复用同一个字符串，含占位符就得复制参数，漏掉就是参数错位 | `Dialect.constant` 注释 |
| **计算字段不能引用计算字段** | 会有环。默认拒绝，于是环不可能存在；嵌套用嵌套的调用表达，表达力没有损失 | `FieldExpr.FieldRef` 注释 |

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
   - **SQL 生成对不对 → `execution-cases.json`**（断言结果集，仅 Java）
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

### 关于 SQL 生成，字符串断言是不够的

`SqlGenerationTest` 的断言全是字符串比对。字符串对能证明的只有
「生成的字符串长这样」，证明不了这串 SQL 引擎能解析，更证明不了它算得对。

引入 `execution-cases.json`（真连 MySQL、逐行比对结果）时，
立刻抓出三个此前**全绿**的缺陷：

| 缺陷 | 为什么字符串断言看不见 | 表现 |
|---|---|---|
| MySQL 方言忽略 `PartitionKey.format` | SQL 文本里那个位置只是 `?`，格式化发生在参数值上 | `ds = '2026-01-05'` 打在 `'20260105'` 上，**静默返回空集**；带聚合时更隐蔽，返回的是一行 NULL 而不是零行 |
| HAVING 用裸列名 | 别名恰好等于字段名时 MySQL 会解析成 SELECT 别名，蒙混过关 | 别名一改就 `Unknown column 'gmv' in 'having clause'` |
| 优化器提示放在 `SELECT` 之前 | 文本里确实有那串提示 | MySQL 当成普通注释，提示走完「白名单 → 校验 → 中立名映射」整条链路后**无声作废** |

三个都是同一类：**失败是静默的**。这正是协议反复要挡的东西，
而它们能活到今天，恰恰因为验证手段停在了字符串层面。

**新增方言时，务必给它配执行用例**，别只加字符串断言。

### 第二轮：修 bug 会引入 bug

上面第二条（HAVING 用裸列名）的修复本身又引入了一个更糟的：
改成按「同名字段的默认聚合」拼 `SUM(col)`，于是**带条件的度量**在 select 里是
`SUM(CASE WHEN channel='app' THEN gmv END)`、在 HAVING 里却是 `SUM(gmv)` ——
过滤打在一个用户根本看不见的数上。结果里那一列写着 1400，筛选条件写着 ≥2000，
而它通过了，因为它未过滤的总和是 2300。

而且是**倒退**：旧代码那个「别名碰巧对」的写法在这个场景下语义反而是正确的。

教训值得单记：去掉「依赖别名」之后，正确的依赖对象是**投影本身**，
不是「同名字段的默认聚合」。现在的规则是三段式 ——
有同名输出列就用它；只有一种聚合形态就用那一种；
多种形态又没有同名列就**报错**（`AmbiguousMeasureException` → `INVALID_REQUEST`），
因为「均值 ≥ 1500」和「总和 ≥ 1500」是两个不同的问题，挑一个是在替调用方做决定。

**同一批还查出几处同类形状**，都已修，列在这里是因为它们的形状会反复出现：

| 形状 | 具体表现 |
|---|---|
| `default ->` 吃掉 sealed 的穷尽性保护 | `PartitionValues.raw` 把 record 的 toString 当分区值绑进去，`ds >= 'Relative[expr=-P1D, ...]'`。改成穷尽 switch：加新字面量类型会**编译失败**，而不是运行时悄悄错 |
| 解不出来就当默认值 | 游标解析失败返回 `offset=0`，也就是「回到第一页」，而调用方以为在翻第 51 页。现在报错 |
| 缓存键少了维度 | 幂等键只按调用方给的字符串查，不比对 tenant / actor / 查询指纹 —— 两个前端都用 `"retry-1"` 就会拿到对方的结果集，且校验与行级安全全在那个 return 之后 |
| 二选一写成了三元表达式 | 模型声明了 rowFilter 时，主体级 provider 再也不会被调用。加一条过滤等于摘掉另一条 |
| 端点自己拼 SQL 就在管道之外 | 候选值联想绕过了 `allowedOps`（`mobile` 不许前缀匹配，却能从联想接口一个字符一个字符试出来）也没有行级安全。已改成走 `ValidatingQueryService` —— **只要一个端点自己拼 SQL，它就永远在那条「不可绕过的链」之外，漏掉哪一条只是时间问题** |

**一致性套件的覆盖缺口也是真的**：这些能被执行用例抓到的问题之所以没被抓到，
是因为 27 条用例恰好绕开了它们（filtered measure 从不与 HAVING 同时出现、
没有一条对同一度量用两种聚合、执行套件直接调 executor 因而完全绕开了
`ValidatingQueryService`）。已补齐。

**推论：新增 SQL 生成分支时，和新增方言一样要配执行用例。**

### 第三轮：一个引擎绿只证明「和自己一致」

接上 Postgres 之后，29 条用例在两个引擎上各跑一遍。**27 条逐字节一致**，
2 条分歧，都是单引擎永远看不见的：

| 分歧 | 性质 | 处置 |
|---|---|---|
| `LIKE ... ESCAPE '\\'` 在 Postgres 上报 `22025 invalid escape string` | **翻译 bug**。`SqlBuilder.literalEscape` 是个 static 方法，把反斜杠写死成 MySQL/Hive 的加倍形式；Postgres 在 `standard_conforming_strings=on` 下 `'\\'` 是两个字符，而 ESCAPE 只收单字符 | 已修：白名单留在 SqlBuilder（与方言无关），**字面量渲染下放给 Dialect**（与方言强相关） |
| `AVG` 的标度：MySQL 6 位、Postgres 16 位 | **协议空缺**，不是 bug。协议规定 decimal 用字符串承载以避免 double 精度损失，却**没规定标度** —— 同一查询换个引擎，调用方按字符串比对就失配 | 记录在 `expectBy` 里，未修：修它要为每种聚合定义 decimal 标度语义 |

`expectBy.<engine>` 就是为这个准备的：**每出现一次覆盖，就是一处已查明的
引擎差异**，这份清单本身是产出。覆盖应当罕见，且必须在 `why` 里写明理由。

另外两条 MySQL 走不到、接上 Postgres 才第一次被执行的路径：

- **`SqlStatement.preamble`**。MySQL 的提示是语句内部成分，preamble 恒为空串，
  那段代码此前从没跑过（我上一轮甚至用「拒绝」把它搪塞了过去）。
  Postgres 的 `SET statement_timeout` 是真前置语句，逼着把它做实。
  注意验证方式：`hint/max-execution-time` 那条用例通过<b>只证明查询返回了
  正确结果</b>，前置语句被静默丢掉时它照样绿 —— 所以另配了一条测试直接
  `SHOW statement_timeout` 查会话设置。
- **`nullsOrdering: native`**。此前两个方言都是 `emulated`，「模拟得语义等价」
  这句声明没有对照物可以证伪。Postgres 原生支持，同一条用例两边给出相同结果，
  那句话才算被验证过。

### 第四轮：同名函数不同义

计算字段接进来的时候，两个引擎又抓到两处 —— 这一轮的形态和前三轮都不同：
**不是写错了，是「照着函数名翻译」这个动作本身错了**。

| 分歧 | 后果 | 处置 |
|---|---|---|
| `CONCAT` 的 NULL 语义相反：MySQL 遇 NULL 返回 NULL，Postgres 的 `concat()` **忽略 NULL**（当空串） | NULL 分组被并进别的分组。**总额不变**（7500 还是 7500）、分组数从 6 变 7、没有任何报错 | Postgres 侧改用 `\|\|` 操作符；闭集把语义钉死为「有 NULL 则结果 NULL」 |
| JSON 抽取的返回形态：MySQL 的 `JSON_EXTRACT` 返回 JSON 值（字符串**带引号**），Postgres 的 `jsonb_extract_path_text` 返回 text | 结果列每个值多两个引号 | 闭集钉死「一律去引号的字符串」，MySQL 侧自己补 `JSON_UNQUOTE` |

两条都配了跨引擎执行用例。**并且验证过用例真的会红**：把 `PostgresDialect`
临时改回 `concat()`，`computed/concat-propagates-null` 立刻失败并打印出
`bronze/`、`gold/` 两个凭空多出来的分组。**一条不会失败的用例什么都没证明** ——
这一步别省。

这一轮的方法论收获：闭集里每个函数的**返回类型、NULL 行为、边界行为**都必须写死，
写不死就说明它不该进闭集。「两个引擎都有同名函数」离「语义等价」还差得远。

### 第五轮：规则被抄了三份，唯独没在它该在的那一层

`groupable` 这条空缺的形态和前四轮都不同 —— 它不是翻译错、也不是引擎差异，
是**声明存在、检查缺席**：

`QueryValidator` 投影那一趟只查 `selectable`，从不查 `groupable`。于是模型把
手机号标成 `groupable:false` 来防枚举，而一次普通的 `select=mobile` 就把整列倒出来了。

最能说明问题的不是漏了检查，是**别处补了三份**：

| 谁 | 怎么补的 |
|---|---|
| 前端 `LiteralInput.tsx` | `field.groupable === false` 时不请求候选值 |
| 前端 mock | 同样的判断再写一遍 |
| 控制台 `FieldValues` | 403 + 手打的字符串 `"FIELD_NOT_GROUPABLE"` |

那个 code **在协议里根本不存在**，是控制台自己起的名字。三处都知道这条规则该存在，
三处都各自实现了一遍，而唯一能拦住 SDK / gRPC / 紧凑绑定 / `/api/query` 的那一层没有。
**客户端做检查、服务端不做**，是这类洞的经典形态。

修法就是把它放回该在的地方：`FIELD_NOT_GROUPABLE` 成为双语言声明的协议错误码，
`FieldValues` 改引用常量（打错名字编译不过），前端那份留着 —— 它是 UI 契约，
本来就该在客户端也有一份，只是不能<b>只有</b>那一份。

### 第六轮：「校验通过」证明不了「跑得起来」

补 OR 跨层那条规则时，它立刻把 `cases.json` 里的 **`valid/full-query` 判红了** ——
那是这个仓库的旗舰用例，一条把 AND / IN / NOT / OR / 粒度 / 两种聚合全用上的
「全都能用」展示，标着 `valid: true`。

拿它生成的 SQL 去两个引擎上跑：

```
MySQL     ERROR 1054  Unknown column 'member_level' in 'having clause'
Postgres  ERROR       column "hotel_trade.member_level" must appear in the GROUP BY clause
```

**它从来就跑不起来。** 它 OR 了一个自己没投影的维度，而它<b>从来没进过
`execution-cases.json`</b> —— 于是「校验通过」这个绿灯一直亮着，
底下压着一条任何引擎都不接受的查询。

这条的教训不是「少写了一条检查」，是**断言的对象选错了**：
`cases.json` 断言的是「校验器怎么裁决」，那是关于校验器的事实，
不是关于这条查询能不能跑的事实。§6 开头那句「字符串断言证明不了 SQL 是对的」，
在这里换了个马甲又出现了一次 —— **「valid 断言」同样证明不了 SQL 是对的**。

修法：把 `member_level` 补进投影（它于是成为分组键，OR 跨层变合法），
并且给这条合法形态**配了执行用例**跑两个引擎。展示用例尤其该跑起来，
因为它是别人照着抄的那一份。

### 第七轮：删掉一个声明，比留着一个不生效的声明好

`groupable` 是「规则抄了三份、唯独没在该在的那层」，`cluster` 更彻底：
**一份都没有。**

`Cluster{auto,true,false}` 在 proto / schema / 双语言里都有，`ModelJson` 还把它
发给前端当 UI 契约，文档写着「推断不了时的逃生口」—— 而读它的只有
`FieldSpec.isClustered`，那个方法两侧都零调用。实测 `cluster:"true"` 的维度谓词
照样进 WHERE。那段死代码的 `AUTO` 分支本身还是错的（它认为「不在 GROUP BY 里的
维度」属于组级，照此 `SELECT SUM(gmv) WHERE city='北京'` 会生成没有 GROUP BY 的
`HAVING city=?`）—— **幸亏它是死的**。

选了删而不是补，理由是<b>它想解决的问题其实是查询期的</b>：有用的那一半是
`cluster:false`，即「按单笔 gmv ≥ 500 过滤」而不是「按组内总额过滤」。
那是调用方每次查询的决定，不该由模型一次性定死。模型级 flag 是
**对的问题、错的形状**，补上去只会把错误的形状固化成兼容包袱。

那个表达力缺口是真的，已单独记进 §8 等待处置。proto 字段号 12 已 `reserved`。

**这一轮的通用教训**：判断一个声明有没有活着，别看它有没有被解析、有没有出现在
响应里、文档写没写 —— 看**有没有代码读它并据此改变行为**。
前两样在这三个洞里都齐全，唯独最后一样没有。

### 第八轮：规定写好了，只是没人实现

`AVG` 的标度跨引擎不一致（MySQL 6 位、Postgres 16 位），执行用例里一直挂着一条
`expectBy` 覆盖，`why` 写的是「协议层的一个真实空缺，因此记录而不修」。

**那句话是错的。** 协议早就规定了这件事怎么办 ——
[语义细则 §3.2](docs/semantics.md) 明写「聚合结果的 scale 由引擎声明，
不由协议规定……取而代之的要求是**结果必须自述**」，连 `proto` 里
`ColumnSchema` 的字段 6 / 7（`scale` / `rounding_mode`）都定义好了，还带着一段注释。

没实现的只有代码：Java 的 `ColumnSchema` record 两个字段都没有，
`JdbcExecutor` 不填，控制台不发，前端类型里也没有。**规定写在两处，实现零处。**

这是本 worktree 第四个同形状的洞，而且是最讽刺的一个 —— 前三个至少还能说
「没人想清楚该怎么办」，这个是想清楚了、写下来了、连字段号都占好了，然后没接线。

修法就是照着 §3.2 实现。**实现时踩到一个必须记下来的坑**：

> `ResultSetMetaData.getScale()` **不能用**。pgjdbc 对无约束 `numeric` 一律报
> `precision=0, scale=0` —— 连真的是 2 位小数的 `SUM(gmv)` 也报 0。
> MySQL 那侧准，但一处准一处不准就等于不能用：照抄元数据会给调用方一个
> **自信的谎话**，比不说更糟。

所以 scale 从**送出去的那串字符**里数出来 —— 协议承载的就是字符串，
描述对象和承载形态对齐。各行不一致时报 `null`（说不清）而不是最大值。
`roundingMode` 由方言声明，因为 JDBC 根本没有这个信息。

`agg/avg-and-max` 那条 `expectBy` 覆盖**留着**，但性质变了：
现在两边的 `scale` 各自钉在 `expect` 里，那处差异是**被 schema 解释过的**，
不再是没人管的。

### 第九轮：诊断错了，正确的补法比记下来的那个小得多

删 `cluster` 时记了一条缺口：「协议说不出『只统计单笔 ≥ 500 的订单』」，
并写下补法是「**在度量谓词上加一个查询期标记**」。

**那个诊断是错的**，而且错得很典型 —— 它把「协议表达不了行级过滤」
当成了问题，实际上协议一直能表达行级过滤（维度谓词就是行级的）。
真正缺的窄得多：**模型没有一个可移植的办法说「这个字段就是那一列」**。

验证只花了一个探针：不改一行协议代码，用现有的逐方言绑定
`{"bindings":{"mysql":"gmv","postgres":"gmv"}}` 声明一个维度，
`WHERE (gmv) >= ?` 立刻就跑通了，北京从 3000 掉到 2600。
**缺口本来就是能关的，只是不可移植、还会把模型判成引擎绑定的。**

于是正确的补法是给 `FieldExpr` 加第三种形态 `{"column": "gmv"}` ——
让列别名成为一等形态。代价对比：

| | 记下来的方案 | 实际做的 |
|---|---|---|
| 谓词的 6 个 record | 每个加字段 | 不动 |
| 查询期语义 | 新增一个开关 | 不动 |
| `allowedOps` 治理粒度 | **丢一半**（同字段两种含义没法分别授权） | 不变 |
| UI | 一个字段配一个易看错的开关 | 两个名字清楚的字段 |
| 「落 WHERE 还是 HAVING 由字段性质推导」 | 要开例外 | 一个字不改 |

**教训**：记在待办里的「补法」是当时的判断，不是结论。真动手之前先用探针
确认缺口的边界 —— 这次探针把改动面从「谓词层协议变更」缩到「模型层加一个形态」。

### 第十轮：三个都叫 queryHash，三个都不一样

做规范形式 writer 时顺手看了一眼 `queryHash` —— 它在文档里叫
「规范形式的确定性指纹」，用途写着结果缓存、并发查询合并、审计。
实际上仓库里有<b>三套</b>互不相干的算法：

| 在哪 | 指纹算的是什么 |
|---|---|
| Java `ValidatingQueryService` | `q.model() + "\|" + q.select() + ...` —— **Java record 的 `toString()`** |
| Python `server.py` | protobuf `SerializeToString(deterministic=True)` 的字节 |
| 两侧紧凑解析器 | 各自构建了规范 JSON，但没人拿它算指纹 |

字段名一样、`sha256:` 前缀一样、文档一样，值永远对不上。三个问题：

1. **跨实现对不上** —— 同一个查询走 Java 网关和走 Python gRPC，缓存键不同
2. **不是规范形式的指纹** —— 一个是 Java 实现细节，一个是 protobuf 绑定细节
3. **给 record 改个字段名，全世界的指纹就变了** —— 而幂等键是
   `tenant + actor + key + hash`，指纹一变，重试就会重新执行

writer 正好是缺的那块：指纹应当算<b>规范形式串</b>的 SHA-256，那个串两个语言
必须逐字节相同。契约钉在 `conformance/hash-cases.json`，三个字段都能用
`sha256sum` 手工复核 —— 指纹不该是只有实现自己知道的魔数。

**验证方式值得记**：两个 writer 是分别照着同一份规则写的，没有互相抄。
Java 侧第一次跑就与 Python 侧逐字节相同 —— 如果是先写一个再让另一个对齐，
这个测试就只证明了「抄对了」。

另外一条：writer 的判据也不是新编的。紧凑绑定脱糖出来的规范形式
（`compact-cases.json` 里的 `canonical`）必须是 writer 的<b>不动点</b> ——
那 12 条向量早就在，两个语言早就对着它们跑绿。拿它当判据，
等于让 writer 与已经立住的契约对齐，而不是自己发明一个「规范」。

### 第十一轮：种子数据让一个真 bug 无法被发现

做 [`DatePart`](#functions) 时先探了一次引擎，结果比预想的糟：
**星期几的编号有四套基准同时活着**，两两不同。

| 同一个周日 `2026-01-04` | 取值 |
|---|---|
| MySQL `DAYOFWEEK()` | 1（周日 = 1） |
| MySQL `WEEKDAY()` | 6（周一 = 0） |
| Postgres `EXTRACT(DOW)` | 0（周日 = 0） |
| Postgres `EXTRACT(ISODOW)` | 7（周一 = 1） |

最朴素的翻译 —— 两边各取名字里带 `DAYOFWEEK` / `DOW` 的那个 —— 会让同一条查询
在两个引擎上返回不同的数字，**而两边都执行成功、都返回整数**。

真正的收获不是这个差异本身，是接下来那一步：**现有的种子数据一条都测不出它。**
`hotel_trade` 那 10 行的日期只落在**周一和周二**上，而在这两天
`EXTRACT(DOW)` 与 `EXTRACT(ISODOW)` 取值恰好相同（1 和 2）。
也就是说，方言里写错哪一个，全套用例都不会红。

于是这一轮真正做的事是**先造能证伪的数据**（`conformance/model.hotel_visit.json`
+ 一张 9 行的表），再写实现。这张表是按「能让错误的翻译变红」反推出来的：
跨 2025/2026 年界、覆盖全部七个星期几、含两个周日（各在一年）、
**每个抽取桶的合计值互不相同**。

最后一条最容易被忽略。把 MySQL 方言改成直觉上「应该用」的 `DAYOFWEEK()` 之后，
桶标签 `1` 看着完全正常，里面装的却是周日的 110 而不是周一的 30 ——
**错得完全像对的**。合计值要是碰巧相等，这个 bug 就又溜过去了。

> 为什么不往 `hotel_trade` 加行：38 条执行用例里有 32 条不带日期过滤，
> 加行会把它们的预期值全部打翻。那些值是手工核过的，
> 不该为了新特性重新钉一遍 —— **改 fixture 的代价要算在新特性头上**。

还有一条同源的：`hourOfDay` 打在 `date` 字段上，每一行都会落进 0 点那个桶。
SQL 合法、执行成功、图画得出来，全部堆在第一根柱子上。
现在它是 `DATE_PART_REQUIRES_TIMESTAMP`。

### 第十二轮：不变量写得比实现强，而真正的边界从没被钉过

README 的不变量表里有一行「值永不进入 SQL 文本」。它<b>是假的</b> ——
或者说，它漏了唯一一个例外：**输出别名**。

别名是标识符，`SELECT ... AS ?` 不是合法 SQL，绑不了参数。而 `as` 是请求来的。
所以整个仓库的注入免疫，在这一处依赖的不是绑定参数，是更弱的
「**引号翻倍转义正确**」—— 而一致性套件里此前<b>一条相关用例都没有</b>。

拆掉翻倍会发生什么，是实测出来的：

| 拆掉之后 | 引擎的原话 |
|---|---|
| MySQL | `Parameter index out of range (1 > number of parameters, which is 0)` —— 别名里的 `--` 把 WHERE 连同占位符一起注释掉了 |
| Postgres | `syntax error at or near "AS"` |

**但探针给出的结论和待办里记的不一样。** §8 记着「已实测转义是对的，补用例即可」，
真去探才发现：转义确实是对的，风险<b>不在转义</b>，在两处别的地方。

**一、空别名。** 省略 `as` 会继承字段名，所以空别名只能是显式写的
`"as": ""`。MySQL 收下并给出一个无名列，**Postgres 直接报
`zero-length delimited identifier`**。校验器此前完全放行 ——
一条查询在一个引擎上跑得通、在另一个上跑不通，而这跟数据、跟模型都没关系。
现在是 `ALIAS_EMPTY`。

**二、长别名。Postgres 把标识符静默截到 63 字节，MySQL 不截**
（22 个汉字 = 66 字节，会被截成 21 字 —— 限制是字节不是字符）。
乍看是个大洞，探下去反而<b>变小了</b>：

- 单个长别名：两边结果完全相同。执行器按下标读列（`rs.getString(c + 1)`），
  列名取的是请求里写的那个 —— **截断漏不进协议的契约**。
- 两个别名前 63 字节相同：`DUPLICATE_ALIAS` 比精确字符串所以放行，
  Postgres 截成同名；不带 ORDER BY 时结果仍然对，一旦 ORDER BY 引用其中一个
  就撞上 `is ambiguous`。

**那是响亮的失败，不是静默的错结果。** 所以最终<b>没有</b>加别名长度限制 ——
加了就等于替 MySQL 用户发明一条引擎并不施加的限制，收益只是把一个
已经会报错的情形提前报错。真要做它属于引擎画像，不是协议层的硬编码。

> 这一轮和第九轮是同一课的两面：**探针可能让洞变小，也可能让它换个地方。**
> 第九轮是补法比记的小一个数量级，这一轮是记着要补的那处本来就是对的，
> 真正该补的是旁边两处没人想到的。

### 第十三轮：不变量守不住，是因为形状装不下它

「一次报全部问题」列在 README 的协议不变量表里。校验器确实守着它 ——
`Violations` 是个收集器，不是首个即抛。但 `submit` 这条路上它<b>是假的</b>。

根因不是有人写漏了，是**信封的形状不允许**：

| 消息 | 形状 |
|---|---|
| `ValidateResponse.violations` | `repeated` —— proto 里就写着「一次返回全部问题，而不是首个」 |
| `ExplainResponse.violations` | `repeated` |
| `QueryResponse.error` | **单数** |

两个参考实现<b>都已经把全部问题算出来了</b>，然后各自 `[0]` 一下丢掉其余的：

```java
QueryResponse.failed(qid, hash, SqpError.from(vr.violations().get(0), qid));
```
```python
first = violations[0]
return service_pb2.QueryResponse(..., error=_error_pb(first))
```

这不是两处独立的疏忽，是同一个形状逼出来的同一个动作。**一条不变量要落地，
得先有一个装得下它的槽位** —— 否则每个实现都会在同一个地方做同样的截断，
而且看起来完全合理。

**控制台看不出这个问题**，因为它自己另外跑了一遍校验器取 violations，
信封里那一份压根没读（那行代码是 `out.set("violations", Json.arr())`，
写死的空数组）。「界面上是对的」再一次不能作为证据 —— 这是第五轮的回响。

补法是加 `repeated Error violations = 8`，而不是把 `error` 改成 `repeated`：

- 老客户端只读 `error`，加字段不破坏它们；
- 「查询写错了 5 处」与「集群挂了」不该被压成同一种形状 ——
  前者要逐条改，后者只能重试。

代价是两个字段之间多了一条不变量（`violations` 非空时 `error` 必须是它的第一条）。
**那条不变量由构造器强制，不是靠工厂方法自觉** —— 写不一致直接抛，
非法状态不可表示。不然读 `error` 的和读 `violations` 的会看到两个不同的故事。

### 第十四轮：一条用例可以把谎话钉牢

`stats.bytesScanned` 声明是 `long`，而且<b>恒为 0</b> —— 没有任何执行器量过。
于是「这次扫了 0 字节」与「我不知道扫了多少」在结构上是同一个值。

真正的代价不是少一个指标，是**一整条治理链默默失效**：

| 环节 | 状态 |
|---|---|
| `options.maxBytesScanned` / `limits.maxBytesScanned` | 只在校验期互相比较（请求预算不得超过模型天花板） |
| 事后闸门「扫超了就停」 | 要读 `bytesScanned`，而它恒为 0 → **一律放行** |
| `TruncatedBy.BYTE_BUDGET` | 于是**整个仓库一处都产生不出来** |

三样东西声明齐全，一条链上没有一处是活的。而且它是<b>无声</b>的：
闸门看起来在工作，只是永远不拦。

**顺着同一族字段查下去，发现了更糟的一处。** `ExplainResult` 的成本预估
两个实现<b>各错各的</b>：

| | 返回 | 前端会显示 |
|---|---|---|
| Java | `0` | 「将扫描 0 字节」—— 看着像个便宜查询 |
| Python | 写死的 `4_200_000_000` | 「将扫描 4.2 GB」—— **一个凭空编出来的具体数字** |

同一个字段、两个实现、两种错法 —— 与第十轮的 `queryHash` 是同一个形状。
编出来的那个比 0 更危险：0 还有点可疑，一个具体数字看着就像真的算过。

**而这一轮最值得记的是它是怎么被钉牢的**：

```python
def test_explain_estimates_before_executing(stub):
    assert resp.estimated_bytes_scanned > 0     # ← 钉住的正是那个 4_200_000_000
```

`docs/examples.md` 里也印着 `print(ex.estimated_bytes_scanned)  # 4200000000`，
把一个服务端写死的常量当成真实输出展示。**一条断言写成「必须大于 0」，
那个编出来的数字就永远不会被改掉** —— 测试在保护它，文档在推广它。

补法：三个字段一律可空（proto 侧加 `optional`，没有它 proto3 标量的
默认值不上线，两种状态在 wire 上分不开），`null` = 不知道。
外加一条构造器不变量：**说不出扫了多少，就不能说是「因为扫超了才停」** ——
`BYTE_BUDGET` 现在是<b>连贯地</b>不可达，而不是悄悄不可达。

> 与第八轮（decimal 精度自述）是同一课：**自述字段的默认值必须是「说不清」，
> 不能是某个看着合理的具体值。** 那一轮是 pgjdbc 理直气壮地报 `scale=0`，
> 这一轮是我们自己理直气壮地报 `bytesScanned=0`。

### 第十五轮：按类型清点，会漏掉伪装成别的类型的那个

[语义细则](docs/semantics.md#enum-holes)里写着：「未知枚举值不得静默丢弃」这条
补上了 7 个洞（`granularity` / `agg` / `scope` / `direction` / `nulls` /
`fill.mode` / `compare.output`），「**现已全部堵住**」。

那个统计漏了一个。`fill.range` 的取值也是封闭集合 —— 写在 proto 的注释里：

```protobuf
string   range = 2;  // "queryBounds" | "dataBounds"
```

**注释里的封闭集合，零处执行。** 两个读取器都是 `str(n, "range", "queryBounds")`
取到就用，JSON Schema 只写 `type: string`。探针一试，`range: "totalNonsense"`
和空串都一路绿灯。

它躲过那一轮清点的原因很具体：**清单是按「类型是 enum 的字段」列的**，
而它在类型上是 `string`。按名字找、按类型找，都会漏掉伪装成别的东西的那个。

> 这也是这个仓库自己的规矩没被遵守的一处 —— CLAUDE.md 写着
> 「可枚举的值就该是 enum，不要散落字符串字面量」。现在它是
> `FillRange`，proto 侧 `reserved 2` 换新字段号（改类型不改号会让旧客户端
> 把 varint 当 length-delimited 读）。

**顺着 `fill` 查下去，还有两处同族的。**

**一、`SqlBuilder` 的类注释断言了一件不成立的事：**

> 本仓库两个方言都把这三项声明为 unsupported，**校验期就已拒绝，因此这里永远见不到**。

后半句只在**模型声明了引擎画像**时成立。没有画像的模型会整体跳过能力检查
（刻意的，「存量模型不受影响」），于是 `fill` / `compare` / `scope=all`
能走到生成器，然后被<b>静默丢掉</b>。三种后果各不相同，共同点是都很像对的：

| 丢掉的 | 结果 |
|---|---|
| `fill` | 时间序列带着窟窿返回，折线图断开 |
| `compare` | 同环比那一列不存在，而 schema 里还写着它 |
| `scope=all` | 「全量合计」悄悄变成「本页合计」，数字小一截且完全说得通 |

控制台碰不到（`Catalog.withEngine` 会注入画像），但 Python 那边**根本没有方言层，
模型永远是裸的**。补法不是改策略，是<b>让那句注释变成真的</b>：生成不出来就抛，
与 `MySqlDialect.function(SPLIT_PART)` 同一条原则。

**二、`proto_adapter` 压根没读 `fill`**，两个字段写死 `None`。gRPC 调用方传的
`fill` 在进校验器之前就没了 —— 既不会补齐，也不会报 `CAPABILITY_NOT_SUPPORTED`。

> **这一轮的方法论收获**：「已全部堵住」这类总结句，值得回头按<b>语义</b>
> 而不是按<b>类型</b>重数一遍。同样，「因此这里永远见不到」这种断言，
> 要问的是它的前提在不在 —— 而不是它当初写下时对不对。

### 第十六轮：推导出来的东西不会漂移，声明出来的会

做[语义层](docs/design/semantic-layer.md)的 ①②③ 三个阶段
（grain / relations / 扇出）时，最大的一个判断是<b>什么该声明、什么该推导</b>。

最初的设计里 `cardinality` 是模型作者手写的：

```jsonc
{ "table": "trade_tag", "cardinality": "toMany" }   // ← 放弃了
```

放弃的理由是这个仓库已经数清楚的那件事：**手工声明的东西写错了没人知道**。
它会是下一个 `cluster`、下一个 `BYTE_BUDGET`。改成从粒度推导：

| 关系 | 目标 grain | 连接键 | 推导 |
|---|---|---|---|
| `dim_seller` | `{seller_id}` | `{seller_id}` | ⊇ → **toOne** |
| `trade_tag` | `{mobile, tag}` | `{mobile}` | ⊊ → **toMany** |

推导比声明强在两处：**可验证**（grain 本身有执行用例守着 ——
`GROUP BY grain HAVING COUNT(*) > 1` 必须为空，两个引擎都跑）、
**不可能漂移**（没有第二处声明可以和它不一致）。

同一条判断也否掉了「`on` 写成逐方言 SQL 片段」：那样既验不了、又不可移植、
还推不出基数。`expr.bindings` 存在的理由是「有些计算没有跨引擎形式」，
而 join 条件不属于那一类。

### 判定只写一处，falsification 时会替你把两层一起点亮

`Fanout.plan()` 被<b>校验器和 SQL 生成器共用</b>（与 `Clustering` 同一个理由）。
把半连接改写关掉之后，**一致性用例先于执行用例变红** ——
`FANOUT_RISK @ /where` 直接冒了出来，因为两层读的是同一个判断。

两边各写一份的话，校验器说「会放大」而生成器改写成了半连接（或反过来），
告警就成了噪音或者漏报，而且<b>没有任何测试会发现</b>。

### 「非法状态不可表示」要分清是哪一层

`Relation.kind` 一开始在构造器里 `requireNonNull` —— 按 §5 那条原则，
这看着完全正确。结果是：模型漏写 `kind` 时<b>整份文档读不出来</b>，
退化成一条 `MODEL_UNPARSEABLE @ /`，模型作者<b>看不出问题在哪</b>。

真正想要的是 `MODEL_RELATION_KIND_MISSING @ /physical/relations/0/kind`。
所以：

> **绑定层要宽到能构造出「有问题的对象」，lint 才有话可说；
> 拒绝发生在 lint 和生成器，不在构造器。**

这与「非法状态不可表示」不矛盾 —— 那条针对的是<b>运行期会被用到的对象</b>
（`Predicate`、`Bound`、`QueryStats` 的 BYTE_BUDGET 不变量）。
模型定义是<b>待审的文档</b>，不是运行期对象。
`SqlBuilder` 那一侧仍然拒绝：遇到 `kind == null` 直接抛，不替他挑一个 ——
替他挑等于替他决定「会不会丢行」。

（这处 Java/Python 分歧是跨语言 lint 用例抓到的：Python 允许 null 所以先绿了。）

### 告警的默认是「不响」

给「模型没声明 grain」加过一条 `MODEL_GRAIN_UNDECLARED`，结果两边同样的
30 条 lint 用例一起红 —— 它对每个存量模型都响。而我引的先例是错的：
`MODEL_CAPABILITY_INCOMPLETE` 是在「声明了画像**但不完整**」时响，
完全没声明 engine 时它是静默的。

**判据是「会不会恒响」**：恒响的告警是噪音，噪音会让真正该看的告警被忽略。
删掉了。而 `MODEL_RELATION_GRAIN_UNDECLARED` 留着 ——
它只在模型真的声明了关系、且那条关系缺 grain 时才发。

### 第十七轮：契约要照着实测的分歧挑，不是照着「怎么写顺手」

做 [⑤ 控制面写入](docs/design/semantic-layer.md#control-plane) 时，
动手写 `ModelStore` 之前先拿探针在两个引擎上量了一遍。
**六处分歧，其中四处两边都不报错**：

| 探针 | MySQL | Postgres |
|---|---|---|
| JSON 列往返 | `1.50`→`1.5`、键重排 | `jsonb` 重排但**保留 `1.50`** |
| 名字同一性 | `Trade`、`tràde` 判为 `trade` 的重复 | 是三个不同的模型 |
| `ORDER BY name` | `[a_b, ab, ab_c, ab0c]` | `[a_b, ab, ab0c, ab_c]` |
| `TIMESTAMP` | 精度到**秒**，静默截断 | 微秒 |
| `affectedRows` | `useAffectedRows=true` 时内容没变返回 0 | 恒为匹配行数 |
| `RETURNING` | 不支持 | 支持 |

头两条最狠。JSON 列那条意味着「同一份模型在两个存储上读回来是两串<b>不同的字节</b>」——
版本号如果是对存回来的字节做散列，两个实现会给出不同的版本号。
名字那条意味着 `CreateModel("Trade")` 一边是版本冲突、一边新建了个模型。

于是契约是<b>照着这六处挑出来的</b>：不用 JSON 列、不用 `RETURNING`、
不用 `ORDER BY name`、不用 `version = version + 1`、不用数据库时钟。
结果是两个 JDBC 实现只在 DDL 与判重两处不同，其余 SQL 逐字相同 ——

> **可移植的子集大，是因为不可移植的部分被逐条挑出去了。**
> 顺着每个引擎最顺手的写法写，两个实现会几乎没有共同点，
> 那时接口就只是两段各写各的代码上面糊的一层名字。

### 「加一条规则」和「让歧义压根不合法」是两种修法

名字那条本来可以修在存储层：把 MySQL 的列钉成 `utf8mb4_0900_as_cs` 就完了。
**放弃了** —— 那只是把「谁决定两个模型是不是同一个」从一个隐式的地方
挪到另一个隐式的地方，下一个实现（文件、etcd、某个 KV）又会自己发明一套。

改成让 `Trade` 这种名字<b>在协议层就不合法</b>：名字里根本没有大写和重音，
折叠与否就无从谈起。与 [`kind` 不给默认值](docs/design/semantic-layer.md#relations)
是同一条思路 —— 与其替调用方挑一个解释，不如让那个需要解释的输入压根不合法。

（存储层的排序规则<b>仍然</b>钉着。规则保护新写入，排序规则保护存储自己的
同一性概念：万一将来规则放宽，存储的语义不该跟着<b>静默</b>改变。两层都有用例。）

### 证伪脚本本身也会说谎

写完 16 条存储用例，48 项（3 个实现 × 16）一次就全绿 —— 而<b>一条不会失败的
用例什么都没证明</b>。于是写了个脚本，把实现逐条改回「每个引擎最顺手的写法」，
看声称守着它的用例是不是真的会红。

七条变异里<b>两条没红</b>：

1. **`list()` 加 `ORDER BY name`** —— 因为应用层那次排序还在，SQL 的顺序被盖掉了。
   变异写错了，真正的「信任 SQL」是<b>同时</b>去掉 Java 排序。
2. **判重只看 SQLState** —— 这条是真没覆盖。`sqp_model` 上唯一的唯一约束就是主键，
   所以只看 `23000` 今天恰好也对。注释把「防御性选择」写成了「必需」。

第二条的修法不是删注释，是<b>给它一个真会红的用例</b>：直接拿真实的错误码对
（1062 重复键 / 1452 外键 / 1048 非空，SQLState 全是 23000）造异常。

而脚本自己还有个 bug：同一文件改两处时按正序还原，把「改了一半」的中间态
写回了盘上。**发现它是因为工具提示文件变了** —— 不是因为测试红了，
那次全绿正是因为残留的那处改动被应用层排序盖掉了。
> 证伪工具没有第二个证伪工具守着，只能靠盯着它的副作用。

### 第十八轮：一个够不到的洞，在接上新东西的那一刻变成每次都发生

把数据面接到 `ModelStore` 上时，第一件事不是写代码，是发现
`ValidatingQueryService` 里<b>本来就有</b>一个缝：

```java
ValidationResult vr = validator.validate(q);              // 第一次读注册表
ModelSpec model = registry.get(q.model()).orElseThrow();  // 第二次读
```

模型从文件加载、进程一辈子不变的时候，这两次读<b>必然</b>一致，
所以这个缝从来没被在意过。接上会重载的存储之后，它从「理论上存在」
变成「<b>每次重载都在发生</b>」—— 这条查询是按 A 校验、按 B 执行的。

> **一个够不到的洞不是不存在的洞。** 它只是在等一个能够到它的调用方。

### 让必然发生，而不是靠并发碰运气

测这种东西的直觉做法是开两个线程反复跑，希望撞上。**那会漏，而且漏掉的
正是它要防的那次。** 改成一个<b>每次调用都返回不同快照</b>的测试替身：
实现只要多取一次，两次就一定不同 —— 用例变成确定的。

写完之后先看它红：`validationAndExecutionSeeTheSameModel` 红，
`aModelDeletedMidRequestDoesNotBlowUpTheRequest` 红成
`NoSuchElementException`（模型在校验之后被删，直接 500 而不是错误信封）。
四条红，然后才修。

### 改个名字并不能让编译器帮你

`ModelRegistry.register()` 改成返回新实例时，我判断「这五处循环用法会全部
编译不过」，于是照着改了。**编译过了。** Java 允许丢弃返回值 ——
`reg.with(m);` 照样编译得过、照样什么都没做，注册表永远是空的。

真正拦住它的是一致性用例：注册表空了，查询报 `MODEL_NOT_FOUND`，整片变红。

改名换来的不是编译期检查，是<b>读的时候看得出不对</b>：一个不接返回值的
`with` 一眼可疑，而 `register` 不会。这个区别值钱，但它不是编译器。

### 「说不出来」和「说了个假的」

`modelVersion` 可空，而且空必须看得见 —— 模型从文件加载的部署给不出版本。
填个 `""`、`"1"` 或者文件 mtime，缓存就会<b>以为自己能安全分键</b>。

这是这个仓库第三次撞上同一个形状：`bytesScanned` 恒为 0、
`estimatedBytesScanned` 恒为 4.2 GB、现在是模型版本。

> **一个看着像答案的非答案，比一个明说「不知道」危险得多。**

proto 里因此用 `optional string` 而不是裸 `string`：proto3 的裸 string 里，
「没有」和「空串」长得一模一样。

### 第十九轮：一条看着显然的规则，实测下来是不安全的

设计稿 §4 早就写好了预聚合的选表规则：

> 请求的分组键 ⊆ 某张表的 grain，就能用那张表。

动手前按惯例先量一遍，量出这条规则会<b>静默算错</b>。它只管了「维度够不够细」，
漏掉两件事：

| 漏掉的 | 明细的答案 | 按那条规则会得到 |
|---|---|---|
| 谓词落在被汇总掉的维度上（`channel='app'`） | 北京 <b>1800</b> | 北京 <b>3000</b> |
| 聚合能不能上卷（`avg`） | 北京 <b>750</b> | 北京 <b>666.67</b> |

3000 看着完全合理。<b>设计稿自己写的规则，是被自己的探针推翻的</b> ——
这也是为什么那篇文档每一节都要标清「已实现」还是「设计」：
<b>设计那一档没有被任何东西检验过</b>。

### 上卷算子不等于原算子

`count` 能上卷，但用的是 <b>`SUM`</b>。再 `COUNT` 一次数的是<b>组数</b>（8），
不是行数（10）。「上卷算子等于原算子」这个想当然的写法，
在六个聚合里<b>只有这一个</b>会翻车 —— 而它翻得很安静。

所以「能不能上卷、用什么上卷」是<b>推导</b>的（`Agg.rollupAgg()`），
不让模型作者逐表声明：那等于给他一个写错就静默算错的地方。
与 [cardinality 从 grain 推导](docs/design/semantic-layer.md#cardinality) 同一条。

### 选对的时候结果是一样的 —— 于是要两层测试

预聚合表<b>选对</b>时，答案和明细表逐字相同，那正是它对的意思。
于是执行用例<b>证明不了「用了预聚合」</b>，它只证明数字对。

这不是理论。第一版实现里，选表因为一个默认值判断写错
（`scope` 的默认值是 `PAGE`，我判成了 `!= null`）而<b>一次都没生效</b>，
而 128 条执行用例<b>全绿</b> —— 因为走明细表答案也对。

是后补的 SQL 字符串断言把它揪出来的，紧接着又揪出第二个：
改写时按字段名取列、忽略了聚合，于是 `max(gmv)` 变成了 `MAX(gmv_sum)`。

> <b>一个「两种走法都会绿」的测试，对你新加的那件事什么都没证明。</b>

证伪时这一点看得最清楚 —— 八条变异里，<b>四条只有 SQL 断言那一层抓得到</b>：

| 变异 | SQL 层 | 执行层 |
|---|---|---|
| 维度覆盖不检查 / COUNT 上卷写错 / 取列忽略聚合 | ✓ | ✓ |
| 上卷不了的聚合放行、过滤度量放行、度量谓词放行、并列取最宽 | ✓ | — |
| 计数聚合的输出类型 | — | ✓ |

### 加了第一条用例，才发现旧洞

`count` 之前<b>一条执行用例都没用过</b>（52 条里零）。第一次考它就发现
`count(gmv)` 那一列的输出 schema 是 `decimal` 且带着 `unit: CNY` ——
前端会把「10 单」渲染成 <b>10.00 CNY</b>。

修法在同一个方法里早有先例（时间分量抽取 → `INT` 且清掉 unit），
只是没人走到过计数这条路。<b>没被用例碰过的路，写没写对是不知道的。</b>

### 第二十轮：错误码的覆盖率有人管，闭集取值的没有

上一轮给 `count` 补第一条执行用例，立刻掉出一个 bug。顺着这条线量了一遍
<b>闭集取值的执行覆盖率</b> —— 也就是「哪些取值从没被真引擎跑过」：

| | 覆盖 |
|---|---|
| `CompareOp` | 6 个里只跑过 <b>2</b> 个（`ne`/`gt`/`lt`/`lte` 零覆盖） |
| `Granularity` | 6 个里只跑过 <b>2</b> 个 |
| `Agg` | 缺 `min` |
| `TextOp` | 缺 `endsWith` |
| `NullOrder` | 缺 `first` |
| `Fn` | 缺 `splitPart` |

<b>12 个取值的逐方言翻译，从来没在真数据库上跑过。</b> 而协议的全部价值主张
就是「翻译得对」—— 错误码的覆盖率早就有人管（`ErrorCodeDocTest`），
这一维度没人管。

补齐之后把审计做成了常驻测试（`ExecutionCoverageTest`），
并且带一张<b>豁免表加一条「豁免是不是已经过期」的检查</b>：
过期的豁免会把真正的缺口藏起来，而那正是这类审计最容易腐烂的方式。
现在豁免表是<b>空的</b>。

### 审计算错比不审计更糟

第一版审计在 JSON 文本里搜字符串，把 `sum` 报成「未覆盖」——
因为它多数时候是 `defaultAgg` 被省略了。

这种错法很坏：它会让人去补一批<b>本来就有</b>的用例，
而真正的缺口混在噪音里看不出来。改成走真正的读取器
（`QueryReader` / `ModelSpecReader`），聚合解析复用 `Measures.aggOf` ——
与 SQL 生成器读同一份，于是「审计以为跑了什么」与「实际跑了什么」不会漂移。

（同一轮里证伪脚本也犯过一次同类错误：从全文而不是 `[ERROR]` 行里抓用例名，
把跑过的用例全算成了红的。<b>验证工具自己也需要被验证。</b>）

### 一条用例可能连自己考的是什么都没考

`endsWith` 的第一版用例写的是「note 以『早餐』结尾」。跑绿了。

但这份种子数据里<b>每个 note 的前缀和后缀匹配的是同一批行</b>
（含早餐 / 协议价 / 连住三晚 …）—— 也就是说把 `endsWith` 翻译成
`startsWith`，那条用例<b>照样全绿</b>。

换成两条配对的：

| | 期望 | 排除的错法 |
|---|---|---|
| 后缀「晚」 | 2900 | `startsWith「晚」` 匹配 0 行 |
| 后缀「住」 | <b>空</b> | 「住」在词中间，`contains` 会得到 2900 |

单独任何一条都不够。<b>写完一条用例要问：哪种错法能让它照样绿？</b>

### 第二十一轮：引擎画像声明了一件生成器做不到的事

顺着上一轮的覆盖率审计往下查，问了一个新问题：<b>画像里每一条声明，
是真的吗？</b>

{@code native} 的定义是「原生支持，<b>直接下推</b>」—— 说的是<b>这个实现在
这个引擎上做得到</b>。而 `scopeAll` 三个方言都声明 `native`，
`SqlBuilder` 遇到它<b>直接抛</b>：

```
Validate  → valid: true       （能力检查通过了）
Submit    → IllegalArgumentException
```

这不是「结果错」那种静默失败，但它把一个本该在校验期说清楚的拒绝，
推迟成了执行期的意外 —— 而 `Validate` 存在的全部意义就是<b>提前预测 Submit</b>。

最能说明它是漏改的是：`SqlBuilder` 里三条拒绝的理由<b>一字不差</b>
（都要窗口函数，而这个生成器不产出），而 `timeFill` / `comparePeriod`
老老实实声明了 `unsupported`，只有 `scopeAll` 声明成 `native`。

一致性用例里还有一条 `cap/filtered-measure-and-scope-all-are-native`
<b>明确断言它合法</b> —— 一致性套件祝福了一个执行不了的东西，
因为它只考校验器，而没有任何东西检查「声明为 native 的能力生成器产不产得出来」。

### 一条不变量能守住什么，要证伪出来而不是想出来

`CapabilityHonestyTest` 查两个方向。证伪之后发现<b>两个方向的强度差很多</b>：

| 方向 | 证伪结果 |
|---|---|
| native/emulated → 生成器产得出来 | 每个声明都真的去生成一次 SQL，<b>抓到了 scopeAll</b> |
| unsupported → 校验器拒绝 | <b>只对「至少有一个方言声明它 unsupported」的能力有效</b> |

第二个方向对 `orPredicate` 这种「处处 native」的能力是<b>走不到的分支</b> ——
把校验器里那一行 `require(...)` 删掉，这条用例照样全绿。
（对 `timeFill` / `comparePeriod` 删同样一行则会红。）

这条限制写进了那个用例自己的注释。<b>假装覆盖全了，比覆盖不全更糟</b>：
下一个人会以为这里守住了，然后把校验器改坏。

### 顺手又量出两个没跑过的取值

同一条线上还发现：

- <b>`Scope.all`</b> —— 现在全引擎 unsupported，执行不到，进了豁免表（写清了原因）
- <b>`WeekStart.sunday`</b> —— 七个 fixture <b>全是 monday</b>，而 sunday 在 MySQL 上是
  <b>完全不同的函数</b>（`DAYOFWEEK` 周日为 1 vs `WEEKDAY` 周一为 0，基准差 1）。
  补了 `hotel_trade_sun` fixture：同一份数据按周日起算，四个桶的标签<b>整体前移一天</b>
  （01-04 / 01-11 / 02-01 / 03-08），金额不变

`weekStart` 是<b>模型级</b>声明、不出现在查询里，所以上一轮按「查询里的闭集」
清点时漏掉了它 —— 与第十五轮那条同源：<b>按类型清点会漏掉伪装成别的类型的那个</b>。

### 第二十二轮：一句照抄来的话，把三件事说成了一件

上一轮修 `scopeAll` 时我写下「三条同因：都要窗口函数」，
依据是 `SqlBuilder` 里那三条报错文案。**其中一条是错的。**

| | 真正要的是 |
|---|---|
| `scopeAll` | 窗口函数 `SUM(SUM(x)) OVER ()` |
| `comparePeriod` | 窗口函数（`LAG` 或自连接） |
| `timeFill` | <b>造出不存在的行</b> —— `generate_series` / 递归 CTE |

`fill` 要的根本不是窗口函数。那句报错文案写得不准，而我照抄了它，
于是「一件事解锁三条能力」的估算直接大了一半。

> <b>照抄一句现成的话，等于把它的错误一起继承过来。</b>
> 这一轮只做了 `scopeAll`。

### 合并算子只写一处，两个地方读

`scope=all` 的算法是「分组算一遍，再把各组的结果<b>合一次</b>」——
这和[预聚合上卷](docs/design/semantic-layer.md#multi-binding)是<b>同一个问题</b>：
已经聚合过一次的值，怎么再聚一次。

所以 `Agg.rollupAgg()` 被两处共用，`count → SUM` 这个反直觉的映射也就只写了一次。
Python 侧顺手把那张本地的 `_ROLLS_UP` 表挪到了 `Agg` 枚举上 ——
它原来在 `lint.py` 里，而 `core.py` 也要用，<b>两份表迟早会漂</b>。

### 部分支持：三态表达不了，就换一个码

`avg` / `countDistinct` 配 `scope=all` 算不出来，而引擎的窗口函数好好的。
如果报 `CAPABILITY_NOT_SUPPORTED`，调用方会去<b>换个引擎试</b> ——
而换哪个引擎都一样。所以给了专用码 `SCOPE_ALL_AGG_NOT_COMPOSABLE`。

> 三态说的是<b>引擎能不能</b>，说不了<b>这个组合能不能</b>。
> 硬塞进三态会让错误码指向错误的方向。

（我当初把这件事问成了「给新码 vs 只支持四个」的二选一 —— <b>那是个假的二选一</b>：
只支持四个，剩下两个照样得有个说法，否则就是静默算错。）

### 「产得出来就别抛」也要有人守

`SqlGenerationTest` 里有一条用例断言 `fill` / `compare` / `scope=all`
一律被拒。做完之后它红了 —— 这是对的，但值得注意的是：
如果只是把 `scope=all` 从那条用例里删掉，那么<b>把实现改回「一律拒绝」也会全绿</b>。

所以补了一条正面的：没有引擎画像的裸模型上，`scope=all` 必须<b>产得出来</b>，
且 SQL 里有 `SUM(SUM(\`gmv\`)) OVER ()`。
<b>一条不变量有正反两面时，删掉反面那一半不等于换成了正面那一半。</b>

### 第二十三轮：把一件事做对，会制造出一个新盲区

上一轮记下的盲区是「五条能力处处 native，拒绝分支永远走不到」。
这一轮堵它，顺手把那份名单<b>重新量了一遍</b> —— 名单错了两处。

| 能力 | 交接文档记的 | 实测 |
|---|---|---|
| `nullsOrdering` | 盲 | **不盲** —— maxcompute 声明 `emulated`，删掉 require 连 warning 一起没，`cap/emulated-passes-with-warning` 当场红 |
| `scopeAll` | 没提 | **盲** —— 它是**上一轮才变盲的** |

第一处错在<b>量的范围</b>：上一轮只在 `CapabilityHonestyTest` 里删 require 看红不红，
而那个类只看 valid 不看 warning。<b>换个套件量，同一个变异的结论就不一样。</b>

第二处更值得记：`scopeAll` 原本处处 `unsupported`，拒绝分支满地都是用例守着；
上一轮把窗口函数补上、三个方言改声明 `native` 之后，那些用例<b>全部变成了放行用例</b>。

> **把一件事做对，会让守着它「做不到」的那些用例一起消失。**
> 能力从 unsupported 改成 native 的那一刻，就该问一句：
> 原来守着拒绝分支的是谁，现在还在不在。

### 堵法：一个什么都不支持的画像

`conformance/model.hotel_trade_none.json` —— family `none`，九项<b>全部显式声明
unsupported</b>（不靠「未声明即不支持」的默认，那条另有用例）。
`capability-cases.json` 里每项一条 `cap/none/<wire>`，
两个语言各一条覆盖率守卫盯着「加第十项能力就得补它的拒绝用例」。

放在 conformance 而不是放在 `CapabilityHonestyTest` 里，是因为
<b>Python 侧有一模一样的盲区</b>，而那个类只跑 Java。

还多加了一条 `cap/none/nested-predicate-is-walked`：度量自己的 `where` 里套
`not(or(...))`。它一次证明两件事 —— 能力检查会<b>递归下去</b>，
而且<b>`measure.where` 也是一个入口</b>（不是只走 `query.where`）。

### 验证工具连着两版都是错的

这一轮的变异脚本自己错了两次，两次都<b>报的是「全绿」</b>：

1. 第一版变异多了一个右括号 → 编译失败 → 没有任何测试输出 → 脚本把
   「没看到红」当成绿。**没跑起来的一次运行是无效运行，不是通过的运行。**
2. 第二版修了编译，但失败判定的正则写成在 `[ERROR]` 之后找用例名 ——
   而 JUnit 把用例名印在行<b>中间</b>（`violations mismatch: cap/xxx ==> expected`）。

两次都是「看不到红就当没红」。第三版加了两道自检：先断言真的跑到了测试，
再按 `mismatch: (cap/\S+) ==>` 找失败用例。

> 这已经是第二次记同一件事了（第十九轮记过一次）：**验证工具自己也需要被验证**。
> 区别是这次它的失败方向是<b>漏报</b> —— 漏报比误报危险，
> 因为误报会逼你去看，漏报让你直接收工。

### 第二十四轮：lint 全绿，而数据说那句话是假的

`ModelLinter` 查的是<b>内部一致性</b> —— 模型自己说的话有没有互相矛盾。
它查不了模型说的话跟仓库里的数据对不对得上。`grain` 恰恰是这样一句声明：

```
"grain": ["mobile"]     合法的列名数组，lint 通过
实际                     13800000001 在 trade_tag 里有两行
后果                     连接键覆盖了粒度 → 基数推导成 toOne
                        →「最多匹配一行」是假的 → 关联后度量翻倍
```

而这是这套系统里<b>唯一一类会静默算错</b>的东西：数字变大了，没人会来报障。
schema 自己的注释早就写着「校验器只能查结构」——
这一轮把那句「由执行用例真跑一遍」做成了一个能用在<b>任意模型</b>上的机制。

`dev.sqp.checkup.ModelCheckup` 量三件事：粒度唯一性、粒度列的 NULL、孤儿行。

### 必须有一个故意写错的模型

`conformance/` 里的模型都是对的。对着它们跑，体检器永远返回「没有 VIOLATION」——
而<b>一个把什么都放行的体检器也会返回同一个结果</b>。

所以加了 `model.hotel_trade_badgrain.json`：与 `hotel_trade_rel` 只差一处，
`tags` 关系的粒度从 `["mobile","tag"]` 改成 `["mobile"]`。
有一条用例专门断言<b>这份模型 lint 全绿</b> —— 那不是顺带一提，
那是这个体检器存在的全部理由。

### 探针刻意不用 `COUNT(DISTINCT a, b)`

两个理由，第二个更重要：

| | |
|---|---|
| 写法不统一 | Postgres 多列去重要行构造器，三个引擎写法不一样 |
| <b>它丢 NULL</b> | 而我们恰恰想知道 NULL 那几行 —— 维表侧的 NULL 键永远匹配不上，是死行 |

换成 `GROUP BY` 之后一段 SQL 三个引擎通用，NULL 自成一组，
语义正好是「这几列能不能唯一确定一行」。
「通用」这句话有一条用例守着：<b>两个引擎的报告必须逐条相同，包括量出来的数字</b>。

### 我的断言错了，体检器是对的

第一版用例断言「`hotel_trade_rel` 上正好一条 inner 丢行」。实际有<b>两条</b>：

| 关系 | kind | 孤儿行 | 后果 |
|---|---|---|---|
| `seller` | left | 3 | 保留，商家字段为 NULL —— INFO |
| `seller_required` | inner | 3 | 丢 3 单（`dim_seller` 故意缺一个商家）—— WARNING |
| `tags` | inner | <b>5</b> | 丢 5 单（那 5 单一个标签都没有）—— WARNING |

第三行是我没想到的，而它恰恰是这个体检最该说出来的一类事：
<b>「按标签筛选」会悄悄丢掉所有没打标签的订单。</b>
用例现在把这三个数字全钉死了 —— 它们是产品要给模型作者看的东西。

### 分档由码自带，所以孤儿行是两个码

`inner` 丢行是 WARNING，`left` 只是列变 NULL 是 INFO。
一个码带个 kind 字段做不到这件事 —— 分档是「发布还是拒绝」的唯一依据，
同一个码就没法一边一种。

分档的依据只有一条：<b>这件事错了，会不会静默地把数字算错。</b>
不按「严重程度」的直觉分，是因为直觉会把「丢了 1500 块钱」排在
「多算了 1500 块钱」前面，而后者才是没人会来报障的那一个。

### 一个取舍，写在代码里而不是藏着

连接键是 `fn` / `native` 计算字段时验不了。「没被证伪过的声明不许发布」
严格执行的话，`NOT_CHECKABLE` 应该是 VIOLATION ——
但那会挡住所有用计算字段做连接键的合法模型。

选了 WARNING，<b>代价是这一类声明确实没被验过</b>，而报告上说了这件事。
默默跳过才是不能接受的：报告上少一条，读的人不会发现少了。

### 第二十五轮：平移空气的同环比，恒等于 1

同环比的做法是<b>把查询的时间过滤按 offset 平移一份再扫一遍</b>。
那么查询里一个时间边界都没有的时候，平移的是什么？

<b>空气。</b>两期扫的是同一批行 —— `ratio` 恒等于 1、`delta` 恒等于 0，
而查询成功、图表正常、没有任何报错。这不是「算不出来」，
是<b>算出了一个看着完全正常的错答案</b>，所以在校验期就拒
（`COMPARE_REQUIRES_TIME_BOUND`）。

多个时间字段都被限定时同样拒：平移「下单时间」还是「入住时间」
是<b>两个不同的问题</b>，挑一个是在替调用方做决定
（`COMPARE_TIME_AXIS_AMBIGUOUS`）。与 `AmbiguousMeasureException` 同一条裁决。

### 判定复用分区裁剪那一份

「谓词树有没有限定这个字段」这个问题，分区约束已经回答过一次
（`QueryValidator.covers`）。在同环比这里重写一遍就等于埋一个两处规则漂移的洞 ——
比如 OR 那条（有一支不限定就不算覆盖）改错一处，两个检查的结论就不一样。

用例里专门有两条盯着这个复用：`compare/or-with-one-unbounded-branch-does-not-count`
与 `compare/not-does-not-count-as-a-bound`。

### 为什么不用 LAG

`LAG` 取的是<b>上一行</b>，不是<b>上一期</b>。中间有空洞时它静默给错答案 ——
二月没数据，三月的「上期」就成了一月。所以走自连接（把过滤平移一份再扫）。

（顺带纠正一个更早的措辞：`comparePeriod` 确实要窗口函数，
但<b>不是</b>因为它和 `scopeAll` 同一套机制 —— 见第二十二轮。）

### 策略开在模型上，理由比 weekStart 多一条

`comparePolicy: strict | lenient`，默认 `strict`。它拦的<b>不是</b>
「某个分组的上期没数据」（那是真实答案，该给 NULL），而是
<b>整个对比期一行都没有</b> —— 业务 2025 年才开张却问 2025 各月同比，
一整列 NULL 被前端当成「0% 增长」画出来。

开在模型上除了 `weekStart` 那条通用理由（不能随请求变），这里还多一层：

> <b>放进请求参数的话，调用方永远可以自己选宽松，那这条保护就等于不存在。
> 能放松的保护不是保护。</b>

### 三次同一类错：验证脚本的失败判定

这一轮的证伪脚本第一版又报了「Java 全绿」。原因是我按 `mismatch: (\S+) ==>`
写正则，而各套件的失败文案不一样：

```
CapabilityConformanceTest   violations mismatch: cap/xxx ==>
ConformanceTest             violation set mismatch for case: compare/xxx ==>
```

跟着前缀写正则，换个套件就漏报。现在只认用例名，不认前缀。

> 这是第三次栽在同一个地方了（第十九、二十三轮各一次）。
> 三次的<b>失败方向都是漏报</b> —— 漏报比误报危险，
> 因为误报会逼你去看，漏报让你直接收工。

### 还有一次自伤：脏工作区里 `git checkout <file>`

证伪脚本恢复文件时我用了 `git checkout` 去还原 `QueryValidator.java` ——
而那个文件的改动<b>还没提交</b>，于是我把自己刚写的 `checkCompare` 一起还原掉了。

> 恢复文件要用脚本里存下来的原始内容，不要用 `git checkout` ——
> 后者的「原始」是索引里的版本，不是你开始改之前的版本。

### 这一刀做到哪

<b>校验侧完整、两个语言对称、四条变异逐条证伪。</b>
SQL 生成还没做 —— `comparePeriod` 三个方言仍然声明 `unsupported`，
`CapabilityHonestyTest` 与 `cap/none/*` 继续盯着这句话是真的。

### 第二十六轮：同环比落地 —— 自连接，以及一个「永不生效的闸门」

`comparePeriod` 是协议里最后一个没实现的查询特性。做法是<b>当期 LEFT JOIN 上期</b>：

```
SELECT sqp_cur."ds", CASE WHEN sqp_prev0."yoy" IS NULL OR sqp_prev0."yoy" = 0
                          THEN NULL ELSE sqp_cur."yoy" / sqp_prev0."yoy" END AS "yoy"
  FROM ( 当期 ) sqp_cur
  LEFT JOIN ( 上期：过滤回移、桶标签前移 ) sqp_prev0
    ON sqp_cur."ds" = sqp_prev0."ds"
```

<b>不用 `LAG`</b>：它取的是「上一行」不是「上一期」——
二月没数据，三月的「上期」就成了一月，而且偏移不是粒度整数倍时它根本表达不了。

<b>LEFT 不是 INNER</b>：上期取不到值时当期那一行必须留下。用 INNER 的话
「去年这个月没生意」会让今年这个月<b>整行消失</b>，而消失的行不会报错。

### 两半平移，落在两个地方

| 哪一半 | 怎么移 | 在哪 |
|---|---|---|
| 过滤边界 | 回移 offset | <b>Java 里算好当参数绑</b> —— 零方言分歧 |
| 时间轴的桶标签 | 前移 offset，与当期对齐 | `Dialect.shift`，绕不开 SQL 日期算术 |

第一半是这一轮最省事的一个决定：字面量本来就走绑参，相对时间本来就在生成期
求值，于是「回移一年」在 Java 里用现成的钳位规则算完即可，三个引擎一个字都不用改。
<b>只有桶标签绕不开</b> —— 那才加了 `Dialect.shift` 这一个新原语。

拆时长时刻意做成「先月、再日、最后秒」三步，与 `Period.plus` 的分组方式一致：
它<b>不是</b>逐单位依次加，而是先把年月合成总月数。不一致的话平移后的桶标签
与 Java 算出来的过滤边界会错开一个桶 —— <b>数字全都在，而且全都是错的</b>。

### 一个永不生效的闸门

`comparePolicy` 的执行期判据第一版写作
`columns.get(i).values().stream().allMatch(Objects::isNull)`。

而 `Column` 里 NULL 是用<b>平行的 `nulls` 布尔列表</b>表示的，值那一侧是空串。
所以那个判据<b>永远不成立</b>，闸门一次都不会触发。

它不是被测试抓到的 —— 是我跑探针时看到「本该拒绝却返回了行」才发现。
> <b>「声明了没人执行」这件事，可以发生在实现内部</b>：
> 字段有了、分支写了、代码也跑了，只是那个条件永远是 false。
> 这个 worktree 就叫 declared-but-unenforced，而我在它里面又造了一个。

### `ratio` 带着 CNY

顺手抓到的：`ratio` 原样继承了字段的 `unit: CNY`。倍数是无量纲的 ——
前端照着自述会把「0.27 倍」渲染成<b>「0.27 元」</b>。

> 自述撒谎和结果算错一样糟，<b>而且更难发现：数字本身是对的</b>。

与第二十轮那次（`count` 报成 DECIMAL 带单位）是同一类。

### 钳位会让两个桶并成一个

`2024-01-29 + P1M` 与 `2024-01-31 + P1M` 都是 `2024-02-29` ——
上期这两天会合并成同一个桶。这不是取巧，是日历算术的固有结果，
换成「不钳位」会让 `2024-01-31 + P1M` 无解。写进
[语义细则 §2.6](docs/semantics.md#compare-policy)，<b>知道它存在比假装它不存在好</b>。

### 翻声明的连锁

`comparePeriod` 从三个方言的 `unsupported` 翻成 `native` 之后，
四处用例连锁失败 —— 每一处都是<b>该失败的</b>：

| 失败的 | 为什么 | 怎么改 |
|---|---|---|
| `CapabilityHonestyTest` | 声明 native 而校验器拒（探测查询没带时间边界） | 探测查询补时间边界 |
| `cap/compare-unsupported` | 靠 maxcompute 声明 unsupported，那句话不成立了 | 改打在「什么都不支持」的画像上 |
| `cap/multiple-...-all-reported` | 少了第二个能力问题 | 换成同样不支持的 `ignoreCase` |
| `SqlGenerationTest` 两条 | 断言 compare 产不出来 | 删掉，<b>并补上正面那一半</b> |

最后一条是第二十二轮的教训在起作用：删掉「反面」不等于换上了「正面」。
新增的 `compareIsProducibleWithoutAnEngineProfileAndUsesASelfJoin`
断言 SQL 里真的有 `LEFT JOIN` / `sqp_prev0` / `INTERVAL 12 MONTH` / 除零守卫，
把实现改回「一律拒绝」它就红。

### strict 与 lenient 必须成对

`compare/lenient-returns-nulls-for-an-empty-period`（照常返回、全 NULL）与
`strictComparePolicyRefusesAnEntirelyEmptyComparisonPeriod`（拒绝）
是<b>同一条查询、同一批数据</b>，只有模型上那一句声明不同。

> 没有这一对，两种策略可以被实现成同一件事而两条用例都绿。

五条变异逐条证伪：INNER 替 LEFT、过滤不回移、桶标签不前移、除零不挡、
strict 不生效 —— 每一条都有用例变红。

---

## 7. 已知的坑（我踩过的）

| 坑 | 说明 |
|---|---|
| **默认拒绝会抓住你的 fixture** | 踩过 4 次：写用例时用了一个不允许该运算符的字段（或漏了 `like` 的 `escape`），报错是对的，错的是 fixture |
| **MySQL 容器的中文是双重编码的，而且看起来是对的** | 镜像自带客户端默认 `character_set_client=latin1`，init 脚本的 UTF-8 被按 latin1 读入再转 utf8mb4；因为 `character_set_results` 也是 latin1，用同一个客户端 SELECT 出来又对称解回去，**显示完全正确**。第一次核对 fixture 就是这么被骗过去的。验证中文要看 `HEX()` 与 `LENGTH()`，不要看显示的字。详见 [docker/README](docker/README.md#charset) |
| MySQL 8.4 移除了 `--skip-character-set-client-handshake` | 连变量形态也没了，服务端堵不住，只能在 init 脚本里 `SET NAMES utf8mb4` |
| `mvn exec:java` 用的是本地仓库的 jar | 改完 engine-jdbc 后不 `install` 就起 console，跑的还是旧代码。现象是「代码明明改了但行为没变」。`scripts/console.sh` 里已经带上 install |
| 字符串断言证明不了 SQL 是对的 | 三个此前全绿的缺陷都是执行用例抓出来的，见 §6 末尾 |
| **闸门可以「写了但永远不触发」** | `comparePolicy` 的判据用 `values().allMatch(Objects::isNull)`，而 NULL 在 `Column` 里是平行的 `nulls` 布尔列表，值那一侧是空串。条件恒假，闸门一次都没跑过 |
| **结果自述会撒谎，而数字是对的** | `ratio` 继承了 `unit: CNY`，前端会把「0.27 倍」渲染成「0.27 元」。比算错更难发现 |
| **脏工作区里 `git checkout <file>` 会还原掉未提交的改动** | 证伪脚本用它恢复文件，把我刚写完还没提交的检查一起抹了。恢复要用脚本存下的原文 |
| **失败判定的正则跟着套件走** | 各套件的断言文案不一样，跟着前缀写正则换个套件就<b>漏报</b>。只认用例名 |
| **「对的模型全绿」证明不了体检器在工作** | 一个把什么都放行的体检器也全绿。必须有一个<b>故意写错且 lint 通过</b>的 fixture |
| **变异脚本报「全绿」，可能是它自己没跑起来** | 编译失败 → 无测试输出 → 脚本找不到红 → 报通过。判定「没红」之前必须先断言「真的跑了」 |
| **同一个变异，换个套件量，结论会不一样** | `nullsOrdering` 在 `CapabilityHonestyTest` 里删掉 require 是绿的（那个类不看 warning），在整个套件里是红的。说「量过了」得说清<b>量的是哪个范围</b> |
| **照抄一句现成的报错文案，等于继承它的错误** | `SqlBuilder` 说 `fill` 「needs window functions」，我照抄进了设计判断，于是把「一件事解锁三条能力」估算大了一半 —— `fill` 要的是造出不存在的行，不是窗口函数 |
| **一致性用例可能祝福一个执行不了的东西** | `cap/filtered-measure-and-scope-all-are-native` 断言 `scope=all` 合法，而生成器根本产不出来 —— 那组用例只考校验器。**校验通过 ≠ 执行得了** |
| **一条用例可能连自己考的是什么都没考** | `endsWith` 用「早餐」写的用例全绿，而这份数据里每个 note 的前缀后缀匹配同一批行 —— 翻译成 `startsWith` 也绿。写完要问：<b>哪种错法能让它照样绿？</b> |
| **读取器会填默认值，判 `!= null` 就等于全拒** | `Projection.Measure.scope` 缺省被填成 `PAGE`，而预聚合选表判的是 `scope != null` —— 于是它一次都没生效，128 条执行用例照样全绿。判默认值要判<b>具体的值</b>，不是判空 |
| **Java 不会因为丢弃返回值报错** | 把 `register()` 改成返回新实例、指望编译器指出全部调用点 —— 编译过了，五处循环静默变成空注册表。拦住它的是一致性用例，不是编译器 |
| **两张 `ErrorCategory` 映射表不会因为漏改而变红** | Python 侧 `_GRPC_STATUS` 与 `_CATEGORY_PB` 按类别取值，新增 `CONFLICT` 时两张都得改 —— 漏一张要等真出这类错误才在生产上炸成 `KeyError`，而那时它已经把一个本该 409 的响应变成了 500。补了一条断言两表覆盖全部枚举值的用例 |
| **`docs/architecture.md` 的逐文件用例数只有总数有人对** | 加 11 条 lint 用例时总数改对了，`lint-cases.json ... 44 条` 那一行原地留着。`scripts/check-docs.py` 现在逐行对 |
| **构造器 `requireNonNull` 会让 lint 说不出话** | `Relation.kind` 漏写时整份文档读不出来，退化成一条 `MODEL_UNPARSEABLE @ /`，模型作者看不出问题在哪。**模型定义是待审的文档，不是运行期对象** —— 绑定层要宽到能构造出「有问题的对象」，拒绝发生在 lint 和生成器。见 §6 第十六轮 |
| **改了 record 的形状之后，`mvn` 不 `clean` 会骗你两次** | 加 `ModelSpec` 的第 10 个组件时，(1) `mvn compile` 用旧的 `.class` 报 BUILD SUCCESS，而源码里还有 9 参数调用；(2) 修完之后 `mvn test` 又报一堆 `Unresolved compilation problem: XxxReader cannot be resolved`，指向的类根本没动过。**两次都是 `clean` 之后才看到真相。** 改公共 record / 接口形状时一律 `mvn -o clean test` |
| **「已全部堵住」这类总结句要按语义重数** | `fill.range` 是第 8 个枚举洞，躲过了当初那次清点，因为清单是按「类型是 enum」列的而它是 `string`。同理「因此这里永远见不到」要问前提在不在 —— 见 §6 第十五轮 |
| **断言写成「必须大于 0」会把编出来的数字钉牢** | `assert resp.estimated_bytes_scanned > 0` 保护的正是服务端写死的那个 `4_200_000_000`，而 `docs/examples.md` 还把它当真实输出印出来。**给「自述类」字段写断言时，先问这个值是量出来的还是编出来的** —— 见 §6 第十四轮 |
| **两个引擎都会静默截断标识符，阈值和单位都不同** | Postgres 63 <b>字节</b>（22 个汉字就超），只发一条 NOTICE；MySQL 列别名 256 <b>字符</b>，超了<b>一声不吭</b>地截。「MySQL 不截」是我上一轮量得不够远得出的错结论 —— 当时只试到 65。这个差异漏不进协议契约（执行器按下标读列），但两个别名前 63 字节相同时，`ORDER BY` 会撞上 `is ambiguous` —— 见 §6 第十二轮 |
| **`tsc --noEmit` 在这个前端上什么都不检查** | `web/` 用 project references，根 `tsconfig.json` 只有 `references` 没有 `files`，所以 `--noEmit` 是空转、**永远绿**。要用 `npx tsc -b --force`（即 `npm run typecheck`）。我拿空转的绿报过一次「类型检查干净」，实际有 4 个未导入的类型错误 |
| **fixture 测不出的差异等于不存在** | `hotel_trade` 的日期只有周一周二，而 Postgres 的 `DOW` 与 `ISODOW` 恰好在这两天取值相同 —— 方言用错也全绿。**发现一处引擎差异之后，第一件事是确认现有数据能不能把它区分开**，见 §6 第十一轮 |
| **同名字段不代表同一个东西** | 三处 `queryHash`、同样的 `sha256:` 前缀、同样的文档，算法完全不同。**跨实现的契约要有用例钉，光有文档不算数** |
| **待办里写的「补法」不是结论** | 是记录当时的判断。`cluster` 那条记着「在度量谓词上加查询期标记」，真去做才发现诊断错了、正确补法小一个数量级。**动手前先用探针确认缺口边界** |
| **驱动的元数据会理直气壮地说错** | pgjdbc 对无约束 `numeric` 报 `scale=0`，连真的是 2 位的 `SUM` 也报 0；MySQL 同样的查询报得准。**一处准一处不准就等于不能用** —— 照抄会给调用方一个自信的谎话。要自述精度就从送出去的字符串里数 |
| **`valid: true` 不等于「跑得起来」** | `cases.json` 断言的是校验器的裁决，不是查询的可执行性。旗舰用例 `valid/full-query` 因此绿了很久，而它生成的 SQL 两个引擎都不接受。**展示性的用例尤其要配执行用例** —— 它是别人照着抄的那一份 |
| **「客户端已经拦了」不等于拦住了** | `groupable` 那条洞就是这么留下来的：前端不给按钮、控制台端点返回 403，看起来处处都拦着，而 `/api/query` 完全敞开。判断一条规则有没有落地，看的是**协议校验器里有没有**，不是界面上点不点得到 |
| **同名函数不同义，而且不报错** | `CONCAT` 在 MySQL 传染 NULL、在 Postgres 忽略 NULL。照名字翻译得到的是一个合法、成功、**结果不同**的查询。见 §6 第四轮 |
| **端口被上一轮的进程占着** | 控制台起不来时不会大声报错，`curl` 打到的是**上一个会话遗留的旧进程**，于是「代码明明改了但行为没变」。判断依据：`fieldCount` 之类的数字对不上。先 `lsof -ti :8090 \| xargs kill` |
| Jackson `IntNode(50) ≠ LongNode(50)` | 比较 JSON 时要用数值感知比较器，见 `CompactConformanceTest.NUMERIC_AWARE` |
| 断言 SQL 无注入要写准 | 别名 `gmv_vip` 含 `vip`（按子串查误报）；`DATETRUNC(x,'dd')` 的 `'dd'` 是方言常量（按「无字符串字面量」查误判）。**断言对象是「请求来的值」** |
| `fromWire(x)` 返回 null 的 API 形状 | 天然诱导静默降级。这个仓库因此出过 8 个洞，现已堵上并有用例。**第 8 个（`fill.range`）躲了很久**：清点时是按「类型是 enum 的字段」列的，而它在 proto 里是 `string` —— 按类型找洞会漏掉伪装成别的类型的那个 |
| classpath glob 匹配到 sources jar | 手写 `-cp` 时要排除 `*-sources.jar` |
| 带圈数字开头的 Markdown 标题 | 不同渲染器锚点不一致，已改用 `<a id>` 显式锚点 |
| Python venv | 一律用 `python/.venv`，别装全局（历史上装崩过一次 protobuf，已修复） |

---

## 8. 没做的事，以及为什么

**没有一项会固化成协议兼容包袱** —— 都可以随时做。

| 项 | 为什么没做 |
|---|---|
| 生产级执行引擎 | **MySQL 与 Postgres 已接通**（`JdbcExecutor` + Docker）。MaxCompute 这类仍需集群与授权，因此它的方言只能继续靠字符串断言 + 人工审 —— 这个不对称是要接受的 |
| Python 侧执行 | `EchoExecutor` 仍按 select 形状造假数据。Python 没有方言层（这是刻意的），要执行就得先决定方言层是否跨语言 |
| **MySQL 游标是 offset，且不要求 ORDER BY** | 游标里编的就是行偏移，把 offset 的全部不稳定性继承了（并发写、优化器换计划都会让两次 LIMIT/OFFSET 的行序不同），只是套了层 base64。改成 keyset 分页要求游标编排序键值、且拒绝无全序 ORDER BY 的查询 —— 是设计变更，不该顺手做 |
| **`MaxComputeDialect.quote` 没被验证过** | 别名转义这块已经补齐（见 §6 第十二轮）：文档措辞对齐了、两个引擎各有执行用例、空别名成了 `ALIAS_EMPTY`。剩下的是同一处的不对称 —— MaxCompute 那份 `quote` 是 MySQL 的逐字复制，「反引号翻倍」在它上面**从没被执行验证过**，只有 `SqlGenerationTest` 的字符串断言钉住当前行为。这不是「已确认正确」，是「已确认与 MySQL 那份一致」|
| **别名长度不受协议约束** | Postgres 静默截到 63 字节、MySQL 不截。已确认这个差异漏不进协议契约（执行器按下标读列），唯一会出事的情形是<b>响亮</b>报错而非静默错结果，所以刻意<b>没有</b>加限制 —— 加了就是替 MySQL 用户发明一条引擎并不施加的限制。要做的话它属于引擎画像（能力差异），不是协议层硬编码 |
| **逐方言绑定的内容验不了** | `expr.bindings` 是不透明 SQL，装载期只能检查「当前引擎有没有这一份」。返回类型对不对、引用了哪些列，一概验不了。这不是实现偷懒，是这种形态的固有代价 —— 也正是它应当罕见的理由。要缓解只能靠执行用例（已配）或者接引擎做 `EXPLAIN` |
| **前端没有任何测试** | 没有 vitest、没有 Playwright。目前的保证只有 `tsc strict` + 构建 + 一次人眼确认。三处「类型对但行为错」的高风险点见 §2。优先级低于协议侧，但改前端时要知道自己没有网 |
| 异步任务生命周期 | `Get`/`Watch` 走内存字典，无调度、无超时回收 |
| `Explain` 成本预估 | 参考实现估不出来，因此**明说估不出来**（字段不设）。要给出真估算得先有成本模型或引擎的 `EXPLAIN`，那需要接生产引擎 |
| **`TruncatedBy.BYTE_BUDGET` 仍然产生不出来** | 但现在是**连贯地**不可达：没有引擎报得出字节数，而「说不出扫了多少却说是字节预算截的」会被构造器直接拒。要让它活起来，得有一个真的会报字节数的执行器 —— 不是协议的事 |
| Arrow 结果编码 | 协议已定义，是纯工程量 |
| SDK 代码生成 | schema 已就位，接生成器即可 |
| 除零的实际计算 | 语义已在 [语义细则](docs/semantics.md) 规范，等引擎。decimal 的精度自述已实现，见 §6 第八轮 |
| `OFFSET_EXCEEDS_MAX` | 唯一未覆盖的错误码。协议用游标分页，请求里没有 offset，该限制只能由引擎解码游标时执行。**保留码而非删除**，是为了让引擎侧报错有同族标识 |

### 那个协议层空缺已经补上

OR 里混合**行级谓词**与**组级谓词**、且那个维度不在 GROUP BY 里时，校验期曾经放行，
执行期由引擎报错。现在校验期就拒绝：`DIMENSION_NOT_IN_GROUP_BY`。

**之前记的「两种规则拒绝的集合不一样、需要你拍板」是错的。** 拿真实查询逐条跑过之后，
那两种表述在所有情形下给出同一个答案 —— 「OR 两侧层级一致」是「组级谓词只能引用分组键」
的一个特例，而后者多出来的那部分在当前实现下是空集（维度叶子只有在被 OR/NOT
和度量绑在一起时才会落进 HAVING）。**没有取舍，只有一条规则。**

判定依据不是推理，是两个引擎的原话：

| 查询 | MySQL | Postgres |
|---|---|---|
| OR 混层 / 不分组 | `Unknown column 'city' in 'having clause'` | `must appear in the GROUP BY clause` |
| OR 混层 / 按 seller 分组 | 同上 | 同上 |
| OR 混层 / **按 city 分组** | ✅ 正常返回 | ✅ 正常返回 |

第三行很要紧：**OR 跨层不是一律非法**。维度本身就是分组键时它完全说得通 ——
「这一组的总额 >= 3000，或者这一组的会员等级是 bronze」。校验器只拒绝说不清的那一种。

一个容易漏的边角：**带粒度的维度投影不算分组键**。`order_time@month` 分组的是
`DATE_FORMAT(order_time,'%Y-%m-01')` 这个表达式，不是 `order_time` 这一列，
在 HAVING 里引用裸列名两个引擎都报错。

其余边界组合已验证正常：`NOT` 套度量生成 `HAVING NOT (SUM(...) >= ?)`；
同一度量在 select 里用两种聚合时，HAVING 取列序上第一个（确定且与结果列一致）。

---

**时区库差异**是已知的跨实现边界：Java 21 有 604 个时区、Python 3.12 有 598 个。
常用时区一致，冷门时区可能一边认一边不认。要彻底消除需内置白名单，
本仓库选择不做，把边界写在 [语义细则 §5](docs/semantics.md)。

---

## 9. 函数支持（JSON / 字符串 / 日期时间）

<a id="functions"></a>

起因是两个问题：**不同数据库的 JSON、字符串、日期时间函数怎么支持？**
以及紧接着的那个 —— **各引擎都有几百个内建函数，协议不可能穷举，做到什么程度？**

第二问的答案决定了整块的形状：**不穷举，而且不该穷举。**
中性函数闭集只有 7 个且几乎不会长，覆盖率不靠它靠逃生口。
Phase 1、2、3 均已完成。

### 结论：函数不是第五类方言差异

[方言四分法](docs/dialect.md)（① 纯语法 ② 能力 ③ 提示 ④ 物理绑定）已经够用。
函数按**参数由谁决定**拆开之后，分别落进这四类里：

| 参数由谁决定 | 例子 | 归属 |
|---|---|---|
| **模型决定** | `JSON_EXTRACT(profile,'$.city')` 里的路径、拼接规则、大小写归一 | ④ 物理绑定 → **计算字段** |
| **调用方每次查询决定**，且跨引擎有共同语义，且真有引擎缺它 | 按天还是按月汇总 | ② 能力差异 / 进协议 |
| 调用方决定，但人人都有 | `LIMIT` vs `FETCH` | ① Dialect 内部消化 |
| 只有某个引擎有，且是布尔谓词 | `x:geo:within` | `x:` 扩展运算符 |

**绝大多数函数是第一种**，因此一个都不进协议。

三层结构，各自职责不同：

| 层 | 规模 | 谁能改 | 代价 |
|---|---|---|---|
| 中性闭集（`Fn`） | 7 个 | 往 Dialect 提 PR | 每个引擎画像多一行 |
| 逐方言绑定（`expr.bindings`） | **无限** | 模型作者自己写 | 模型显式绑死引擎，linter 拒绝装到别处 |
| 引擎不支持 | — | — | **加载期**报错，不是运行期 |

一个函数要挣到中性名字，三条必须**全部**满足：两个引擎有**语义等价**的原生实现
（是「等价」不是「能凑出来」）、模型作者真的需要同一份模型跨引擎、
语义能被精确写死（返回类型 / NULL 行为 / 边界行为）。

**拿不准就不进。** 代价不对称：进闭集是永久的协议兼容包袱（发布了撤不掉，
每个引擎画像永远多一行），而逐方言绑定是局部的、可回收的。

### 三条不能让步的

1. **JSON 路径必须留在模型里。** 允许调用方在查询时传路径，**字段就不再可枚举**，
   而 `FieldSpec`/`allowedOps` 整套机制的前提就是有限、已声明的字段集。
   路径能任意写，默认拒绝那一层就没有东西可以挂靠 —— 等于把它整个拆掉。
2. **请求里永远不出现表达式或自由函数名。** 那是
   `OlapAdHocService` 的失败模式：字段不可枚举 → `gmv` 不再只有一个口径 →
   语义层存在的理由没了，外加注入面与成本不可控。
3. **`x:` 的声明式扩展只解决校验，不解决翻译。** 模型声明 arity 与 valueTypes，
   校验器就能判定请求是否合法；但模型没法用声明教会 Dialect 一段新 SQL。
   所以函数集的增长永远是往 Dialect 层提 PR，不是模型自助。

### Phase 1：第二个可执行引擎 —— ✅ 已完成

排在最前面的理由：计算字段的**全部价值主张是「Dialect 翻译得对」**，
只有一个可执行引擎时这个主张对其余每个引擎都是未验证的 ——
而这个仓库已经为「验证手段停在字符串层面」付过一次代价了（见 §6）。

结果见 §6 第三轮：27/29 逐字节一致，2 处分歧（1 个翻译 bug、1 个协议空缺）。

### Phase 2：计算字段 —— ✅ 已完成

**这一块解决了「不同数据库的 JSON / 字符串函数怎么支持」的绝大部分。**
完整设计见 [方言适配 · 计算字段](docs/dialect.md#computed)，这里只记结论与踩点。

落地形状：

```jsonc
{ "name": "traffic_source", "kind": "dimension", "type": "string",
  "allowedOps": ["eq", "in"],
  "expr": { "fn": "lower",
            "args": [ { "fn": "jsonExtract",
                        "args": [ { "field": "profile" },
                                  { "const": { "t": "string", "v": "$.source" } } ] } ] } }
```

调用方看到的仍是一个普通字段，`expr` **不出现在 `GetModel` 的响应里**
（`ModelJsonTest` 盯着，连「是不是计算字段」都不说）。

**两层都做了：**

- **中性函数闭集 7 个** —— `jsonExtract` / `concat` / `substring` / `lower` /
  `upper` / `coalesce` / `splitPart`。入场券写在 `Fn` 的类注释里，三条全满足才给。
- **逐方言原生绑定** `expr.bindings` —— 无限覆盖，代价是模型显式绑死引擎。
  本仓库的 `hotel_trade` 因为一个 `tag_count` 字段（JSON 数组长度）
  **真的装不到 MaxCompute 上**，控制台启动时会说出来，
  `/api/models` 的 `unloadableOn` 带上原因。**代价必须看得见，否则人会当它没代价。**

**`splitPart` 是刻意放进来的活体反例**：Postgres / MaxCompute 原生有，
MySQL 只能用 `SUBSTRING_INDEX` 凑，而越界时 `split_part` 给空串、那套凑法给最后一段。
**不等价就该是 `unsupported` 而不是 `emulated`。** 没有它的话，
七个函数在三个引擎上全是 `native`，「函数三态」就没有任何东西可以证伪 ——
这和 Postgres 接进来之前 `nullsOrdering` 两边都是 `emulated` 是同一个问题。

**装载期 lint 6 条**（全部双语言，`conformance/lint-cases.json` 新增 11 条用例）：
`MODEL_FUNCTION_NOT_SUPPORTED` / `MODEL_FUNCTION_ARITY_MISMATCH` /
`MODEL_FUNCTION_ARG_INVALID` / `MODEL_EXPR_TYPE_MISMATCH` /
`MODEL_EXPR_BINDING_MISSING`，外加分区键指向计算字段落 `MODEL_PARTITION_FIELD_UNUSABLE`。

**另有三样直接让模型加载失败**，不是产生 violation：函数名拼错、
`fn` 与 `bindings` 同时出现或都不出现、常量用了 date/timestamp/relative。
理由是宽松处理会让 `expr` 变成 null，字段静默退化成同名裸列 ——
查出来是另一列的值，而且一路绿着。本仓库为 `fromWire` 返回 null 这种形状出过 8 个洞。

**踩到的两处见 §6 第四轮**（同名函数不同义）。方法论收获：闭集里每个函数的
返回类型、NULL 行为、边界行为都必须写死，写不死就说明它不该进闭集。

**关于「协议不免费」这句，实测的账是**：`schema/model.schema.json` +
`ModelSpecReader` + `ModelLinter` 三处是双语言共享契约，Python 侧全部同步实现；
只有翻译（`Dialect` + `SqlBuilder`）是 Java 独有。Java +37 项测试、Python +13 项。

### Phase 3：`DatePart` 抽取 —— ✅ 已完成

日期时间大部分已经被 `Granularity` 解决了（它就是「查询期日期函数、中性枚举、
按方言翻译」的模板）。缺的是**截断之外的抽取**：`Granularity.MONTH` 给的是
`2026-01-01`（保留年份），而「哪个月最旺」需要跨年把两个一月并成一个桶。

落地形状与 `Granularity` 完全同构：`Projection.Dimension` 上的一个枚举，
与 `granularity` **互斥**，紧凑形式共用 `:` 槽位（名字集合不重叠，
所以互斥是语法保证的）。六个值对齐 `Granularity` 的六个：
`hourOfDay` / `dayOfWeek` / `dayOfMonth` / `dayOfYear` / `monthOfYear` / `quarterOfYear`。
完整语义见 [语义细则 · 时间分量抽取](docs/semantics.md#date-part)。

**这一块的难点全部不在「加个枚举」上，在三处值层面的裁决：**

1. **`dayOfWeek` 的编号必须由协议钉死**（ISO，周一 = 1）。四套引擎基准两两不同，
   直译会让同一条查询在两个引擎上返回不同的数字而两边都成功。见 §6 第十一轮 ——
   那一轮真正的发现是**现有种子数据一条都测不出这个差异**。
2. **结果列自述是 `int`，不是那个字段声明的 `date`/`timestamp`**，且单位清掉。
   照抄 `f.type()` 会让 `monthOfYear` 那一列自称 date 而里面装着 1..12，
   前端按 date 去格式化 —— 与第八轮的 decimal 精度自述是同一个形状。
3. **Postgres 的 `EXTRACT` 返回 `numeric`**，MySQL 返回整数。不显式 `::int`，
   两边列类型自述就不一致 —— 与 `PostgresDialect.truncate` 里那个 `::date`
   同一条原则：**方言应当产出协议承诺的类型**。

**`weekOfYear` 是刻意挡在外面的活体反例**，作用同 Phase 2 里的 `splitPart`。
它的入场券过了前两条（两个引擎的 ISO 周序实测逐值相同），挡它的是：
ISO 周恒以周一为界，与模型级的 `weekStart` 声明冲突；且不配 `isoYear` 就是陷阱
（`2027-01-01` 的周序是 53，那一周属于 2026 年）。这个决定被
`err/date-part-week-of-year-is-not-in-the-closed-set` 钉成可执行的 ——
哪天有人把它加进来而没处理这两件事，用例会红。

**账**：3 个错误码、6 条规范形式用例、1 条紧凑形式用例、1 条指纹用例、
6 条执行用例 × 2 个引擎、一张 9 行的新 fixture 表。
MaxCompute 那一份仍然只有字符串断言 —— 这是 §8 里那个已经接受的不对称。

### 字符串：匹配已有，变换属于模型

`TextOp`（like/startsWith/endsWith）加 `ignoreCase` 能力已经覆盖了查询期的
字符串需求。拼接、截取、大小写归一是「这个字段怎么算出来的」，已由 Phase 2 覆盖。
想不出一个必须由调用方在查询期指定的字符串变换。

### 要往闭集里加函数时，照这个来

1. 先拿三条入场券对一遍。过不了就写 `expr.bindings`，**这不是降级方案**
2. 加进 `Fn`（Java）与 `ast.py`（Python）—— 元数、返回类型、实参规则四样都要填
3. 三个方言的 `function()` 是不带 `default` 的穷尽 switch，会**同时编译失败**。
   翻译不了的写 `throw`，画像里声明 `unsupported`，别写近似实现
4. 三份 `engines/*.json` 各加一行（`EngineProfileTest` 逐项比对，漏了就红）
5. **两个引擎都配执行用例**，并且把方言临时改错一次，确认用例真的会红 ——
   一条不会失败的用例什么都没证明

---

## 10. 下一步的候选

<a id="next"></a>

### 先看这个：按「能不能直接开工」排序

| # | 事情 | 能直接开工吗 | 大小 |
|---|---|---|---|
| 1 | [编目反射器](docs/design/onboarding.md#phases) | ✅ 直接做。验收标准很硬：反射出的草稿必须过现有 lint | 中 |
| 2 | [控制面重载通知](#owed) | ✅ 直接做（多进程下 A 写完 B 不知道） | 小 |
| 3 | ~~`comparePeriod`~~ | ✅ **已做完**（§6 第二十五、二十六轮）—— 协议里最后一个未实现的查询特性 | — |
| 4 | [异步生命周期](#async) | ✅ **已拍板**：照抄 `ModelStore` —— 接口 + MySQL + Postgres 两个实现 | 中 |
| 5 | ~~关系体检~~ | ✅ **已做**（§6 第二十四轮） | — |
| 6 | [`timeFill`（补空洞）](#window) | ✅ 但**先量三个引擎**：日历序列各家机制不同，这条方言分歧最大 | 大 |
| 7 | 接生产引擎 / Arrow / SDK 生成 | ❌ 卡在你的环境、授权或拍板 | — |
| 8 | 前端补测试 | ⏸ **你说过先不做** | — |

**三件已拍板的**（下一棒不用再问）：

| | 决定 |
|---|---|
| `comparePeriod` 偏移出界 | 做成<b>策略</b>：严格 = 拒绝，宽松 = NULL |
| 异步任务存储 | 照抄 `ModelStore` 的形状：接口 + MySQL + Postgres 两个样板实现 |
| Arrow | <b>引</b>依赖 |
| 引擎画像加标识符限制 | 悬着 —— 见 §8，<b>要先量两件事</b>（响应列名从哪来、别名截断撞车时 `ORDER BY` 怎么办） |

**建议下一棒做 1 或 3。** 3 已经没有拍板障碍了。

**已做完的**：能力不变量盲区（§6 第二十三轮）、`scope=all`（第二十二轮）、
闭集执行覆盖（第二十轮）、语义层六个阶段。

### 语义层：六个阶段全部做完

设计与全部决策依据在 [语义层：粒度、关系与控制面](docs/design/semantic-layer.md)。
**那篇文档每一节都标了自己是「已实现」还是「设计」**，别把它当成现状描述 ——
它开头那段总述已经过时过一次。

| 阶段 | 状态 |
|---|---|
| ① [grain](docs/design/semantic-layer.md#grain) | ✅ 声明 + lint + **两个引擎上的真值验证** |
| ①b [`LintModel`](docs/design/semantic-layer.md#lint-model) | ✅ `SemanticControl` service + `POST /api/lint-model` |
| ② [relations](docs/design/semantic-layer.md#relations) | ✅ 推导基数 + JOIN 生成 + join 消除 |
| ③ [扇出三态](docs/design/semantic-layer.md#fanout) | ✅ 半连接改写 + `FANOUT_RISK` |
| ⑤ [控制面写入](docs/design/semantic-layer.md#control-plane) | ✅ 三方法 + `ModelStore` 三实现 + HTTP 面 |
| ⑥ [接上数据面](docs/design/semantic-layer.md#wired) | ✅ 快照隔离 + `modelVersion` + `StoreModelSource` |
| ④ [预聚合表](docs/design/semantic-layer.md#multi-binding) | ✅ 选表 + 上卷算子推导 + 两层测试 |

**回路是通的**，控制台上可以整条走一遍：

```bash
bash scripts/console.sh
# 模型来源: MySQL jdbc:mysql://127.0.0.1:13306/sqp...
# 查一次        -> modelVersion = 1
# PUT 改模型     -> v2（If-Match: 1）
# 不重启再查一次 -> queryHash 一样、modelVersion = 2
```

同一个 `queryHash`、不同的 `modelVersion` —— 那正是缓存键要的那一对。

### 欠着的（⑥ 明确没做的）

<a id="owed"></a>

1. **Python 侧只有 lint，没有 store。** 存储契约的分歧靠**两个引擎**暴露、
   不靠两种语言，而三个 Java 实现已经在跑同一套用例了。
   Python 的 `model_version` **刻意不设** —— 它的模型来自文件。
2. **重载策略只有「写完就刷」。** 轮询、TTL、订阅变更都没做；
   `StoreModelSource` 只提供 `reload()`，什么时候调由调用方定。
   多进程部署下，A 进程写完 B 进程不知道 —— 那需要一个通知机制，还没有。
3. **`sqp_model` 与一致性用例共用一张表。** `ModelStoreConformanceTest`
   会 `DROP TABLE`，跑测试时控制台正开着的话，它的模型会消失到下次重启。
   开发机上的小坑，不是设计问题。

### 窗口函数：`scope=all` 已做，另两条各自不同

<a id="window"></a>

**`scopeAll` ✅ 已实现** —— `SUM(SUM(x)) OVER ()`，三个方言重新声明 `native`
（这次是真的，`CapabilityHonestyTest` 盯着）。`sum`/`min`/`max`/`count` 支持，
`avg`/`countDistinct` 在校验期被拒（`SCOPE_ALL_AGG_NOT_COMPOSABLE`）。

**上一轮记的「三条同因」是错的**，纠正在 §6 第二十二轮：

| | 真正要的是 | 状态 |
|---|---|---|
| `scopeAll` | 窗口函数 | ✅ |
| `comparePeriod` | <b>自连接</b>（不是 `LAG`，见 §6 第二十六轮） | ✅ |
| `timeFill` | **造出不存在的行**（`generate_series` / 递归 CTE） | 未做，且**是另一套机制** |

`comparePeriod` 的范围：偏移量算术（`P1Y` / `P7D`）、两种输出（`ratio` / `delta`）、
以及时间窗对齐。比 `scopeAll` 大得多，而且**要先拍**：偏移之后落在数据范围外时
是给 NULL 还是拒绝。

`timeFill` 要先有一个日历序列。MySQL 8 有递归 CTE、Postgres 有 `generate_series`、
MaxCompute 两个都没有 —— 这条天然是**逐方言分歧最大的**，
做之前值得先量一遍三个引擎各自能给什么。

### 一条不变量的已知盲区 —— ✅ 已堵（§6 第二十三轮）

<a id="blind"></a>

`model.hotel_trade_none.json`（什么都不支持的画像）+ 每项能力一条
`cap/none/<wire>` 用例 + 两个语言各一条覆盖率守卫。九条已逐条证伪。

实测出来的真盲区是 `filteredMeasure` / `scopeAll` / `orPredicate` /
`notPredicate` / `cursorPagination` —— 和上一轮记的名单**差两处**，
差在哪、为什么差，记在 §6 第二十三轮。

### 产品设计的两份新稿

[用例目录](docs/design/use-case-catalog.md) —— 20 条业务用例，覆盖协议面 157 项
（闭集取值 + 各对象属性 + 控制面动词）。每条带机器可读的 `covers:` 标签，
`scripts/check-usecases.py` 从 `schema/*.json` **推导**协议面再对账：
**协议里加一个新取值而没有用例认领它，脚本就红**。已四条变异证伪。

### 接入产品化（新设计稿）

<a id="onboarding"></a>

[接入：任意数据源、任意模型](docs/design/onboarding.md) —— **全部未实现**，
是一份产品方案。核心主张与协议同源：

> **每一句声明，都要配一个能证伪它的机制；没被证伪过的声明，不许发布。**

今天接一个新模型是手写一份 JSON，而 lint 只能查**内部一致性** ——
查不了「模型说的跟仓库里的数据对不对得上」。三件事今天完全没人验：
引擎画像是手写的、字段类型是手写的、`relation.grain` 是手写的。
这三条错了都是**静默错数**。

方案里最该先做的两件（理由见该文 §10）：

1. **编目反射器** —— 从 `information_schema` 生成草稿模型。
   验收标准很硬：**反射出来的草稿必须直接过现有 lint**
2. **关系体检** —— 两条 SQL 就能证伪 `grain` 与 `kind`，
   挡的是唯一一类静默算错，收益最高

### 其余的（每一件都要先拍板）

1. **前端补测试** —— **你已经明确说过先不做**，记在这里免得下一棒又排到最前面
2. **引擎画像里加标识符限制** —— 见 §8。**要推翻我第十二轮的判断得有新证据**
3. **SDK 生成 / Arrow 编码** —— 要拍：Arrow 要不要引依赖
4. **异步生命周期**<a id="async"></a> —— `Get` / `Watch` / `Cancel` 现在走内存字典，
   无调度、无超时回收。要拍：任务存储用什么。`ModelStore` 已经给了一个
   「接口 + 多实现 + 同一套用例」的样板，照抄那个形状
5. **接生产引擎** —— 卡在你的环境与授权。MaxCompute 方言至今一行都没被执行过；
   `bytesScanned` 与 `Explain` 估算要变成真数字也得从这里来

## 11. 一句话总结

> 分析查询协议里，所有默认值都应当倾向「拒绝」和「报错」。
> 便利可以通过显式声明获得，正确性一旦默认丢失就找不回来 ——
> 因为宽松默认的失败是静默的，没有人会来报障。

审查任何一个默认值时问自己：**这里失败的话，会不会没人发现？**
