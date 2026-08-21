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
Java   318 项测试   Python 264 项测试   全绿
158 条一致性用例（129 条跨语言 + 29 条执行，执行侧跑两个引擎）
56 个错误码 / 6 个告警码，55 个被用例覆盖
Java 拆成四个 Maven 模块，依赖单向
```

| 模块 | 状态 |
|---|---|
| 协议定义（proto + JSON Schema） | ✅ |
| 规范形式绑定（Canonical JSON） | ✅ 双语言，**只有读没有写**（见 §8） |
| 紧凑形式绑定（query string） | ✅ 双语言 + HTTP 网关 |
| protobuf 绑定 | ✅ Python（gRPC 服务端） |
| 校验器 | ✅ 双语言，结构 + 语义两趟 |
| 引擎能力三态 | ✅ |
| 执行提示白名单 | ✅ |
| 分区裁剪约束 | ✅ |
| 模型定义 lint | ✅ 双语言 |
| SQL 方言层 | ✅ **仅 Java**（MySQL / Postgres / MaxCompute） |
| **JDBC 执行器** | ✅ 接 MySQL 与 Postgres 两个引擎，29 条用例各跑两遍 |
| **控制台服务端** | ✅ 开发用，非生产组件（无鉴权、无限流、只绑回环） |
| **React 前端** | ⚠️ 构建通过、契约对齐、端点逐个验证过；**渲染层没被人眼看过**（见下） |
| 生产级执行引擎 | ❌ 见 §8 |
| **函数支持（JSON / 字符串 / 日期时间）** | 🚧 计划已定、Phase 1 完成，见 [§9](#functions) |

### 前端的验证边界

`npm run build` 过（tsc strict + vite build），每个端点也都经 Vite 代理
对真实后端验过响应形状。但**没有人真的打开过那个界面** ——
组件是否渲染正确、交互是否符合预期，目前只有类型检查和构建的保证。

所以第一件事应该是：

```bash
docker compose -f docker/compose.yaml up -d --wait
scripts/console.sh                     # :8090
cd web && npm run dev                   # :5173，然后打开看
```

看的时候优先确认这几处 —— 它们是最容易「类型对但行为错」的：
**校验错误有没有定位到具体控件**（靠 `violations[].target` 这个 JSON Pointer）、
**AST 视图里 WHERE / HAVING 是不是两种颜色**、
**结果表格的 NULL 单元格有没有和空字符串区分开**。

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

## 4. 仓库地图

```
schema/          JSON Schema —— 可执行契约，不是文档摆设
engines/         引擎画像，由 Java Dialect 导出
proto/sqp/v1/    protobuf 定义 + gRPC 服务
conformance/     129 条跨语言用例 + 29 条执行用例 + 3 个模型 fixture   ← 核心资产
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

---

## 7. 已知的坑（我踩过的）

| 坑 | 说明 |
|---|---|
| **默认拒绝会抓住你的 fixture** | 踩过 4 次：写用例时用了一个不允许该运算符的字段（或漏了 `like` 的 `escape`），报错是对的，错的是 fixture |
| **MySQL 容器的中文是双重编码的，而且看起来是对的** | 镜像自带客户端默认 `character_set_client=latin1`，init 脚本的 UTF-8 被按 latin1 读入再转 utf8mb4；因为 `character_set_results` 也是 latin1，用同一个客户端 SELECT 出来又对称解回去，**显示完全正确**。第一次核对 fixture 就是这么被骗过去的。验证中文要看 `HEX()` 与 `LENGTH()`，不要看显示的字。详见 [docker/README](docker/README.md#charset) |
| MySQL 8.4 移除了 `--skip-character-set-client-handshake` | 连变量形态也没了，服务端堵不住，只能在 init 脚本里 `SET NAMES utf8mb4` |
| `mvn exec:java` 用的是本地仓库的 jar | 改完 engine-jdbc 后不 `install` 就起 console，跑的还是旧代码。现象是「代码明明改了但行为没变」。`scripts/console.sh` 里已经带上 install |
| 字符串断言证明不了 SQL 是对的 | 三个此前全绿的缺陷都是执行用例抓出来的，见 §6 末尾 |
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
| 生产级执行引擎 | **MySQL 已接通**（`JdbcExecutor` + Docker）。MaxCompute 这类仍需集群与授权，因此它的方言只能继续靠字符串断言 + 人工审 —— 这个不对称是要接受的 |
| 规范形式 writer | Java 只有 `QueryReader`（JSON → Query），没有反向的。因此 `Query` 回写不成 JSON，控制台的 explain 只能返回 AST 树而不是加固后的规范形式。补上它不难，且能顺带做 round-trip 用例 |
| Python 侧执行 | `EchoExecutor` 仍按 select 形状造假数据。Python 没有方言层（这是刻意的），要执行就得先决定方言层是否跨语言 |
| **MySQL 游标是 offset，且不要求 ORDER BY** | 游标里编的就是行偏移，把 offset 的全部不稳定性继承了（并发写、优化器换计划都会让两次 LIMIT/OFFSET 的行序不同），只是套了层 base64。改成 keyset 分页要求游标编排序键值、且拒绝无全序 ORDER BY 的查询 —— 是设计变更，不该顺手做 |
| **`bytesScanned` 恒为 0** | 「扫了 0 字节」与「不知道扫了多少」在结构上分不开，任何基于它的成本闸门都会一律放行。协议在别处的态度是三态而不是二态，这里也该是 null。但 `QueryStats` 用的是 `long` 不是 `Long`，改成可空是 SDK 的形状变更 |
| **`submit()` 只报第一条 violation** | README 把「一次报全部问题」列为设计要点，SDK 这条路径却退回成首个即报。根因是形状：信封里 warnings 是列表、error 是单数。控制台因为自己单独跑了一遍校验器所以不受影响，直接用 SDK 的人拿不到全部 |
| **输出别名会进入 SQL 文本** | 仓库的安全论点写成「没有值能进入 SQL 文本」，实际依赖的是更弱的**「标识符转义正确」**：`as` 来自请求，校验器只查重复，字符集与长度都不限。已实测反引号翻倍转义是对的（注入打不进去），但两件事要补：文档措辞与现实对齐；一致性套件里加别名转义用例 —— 现在**一条都没有**。另外 `MaxComputeDialect.quote` 是 MySQL 那份的逐字复制，而 MaxCompute 永远跑不到执行用例 |
| 异步任务生命周期 | `Get`/`Watch` 走内存字典，无调度、无超时回收 |
| `Explain` 成本预估 | 返回固定值 |
| Arrow 结果编码 | 协议已定义，是纯工程量 |
| SDK 代码生成 | schema 已就位，接生成器即可 |
| 除零与 decimal 舍入的实际计算 | 语义已在 [语义细则](docs/semantics.md) 规范，等引擎 |
| `OFFSET_EXCEEDS_MAX` | 唯一未覆盖的错误码。协议用游标分页，请求里没有 offset，该限制只能由引擎解码游标时执行。**保留码而非删除**，是为了让引擎侧报错有同族标识 |

### 一个协议层的空缺（新发现，未修，需要你拍板）

OR 里混合**行级谓词**与**组级谓词**，且那个维度不在 GROUP BY 里时，
校验期放行，执行期由引擎报错：

```json
"select": [ { "kind": "measure", "measure": "gmv", "as": "total" } ],
"where":  { "type": "or", "operands": [
             { "type": "eq",  "field": "city", "value": { "t": "string", "v": "北京" } },
             { "type": "gte", "field": "gmv",  "value": { "t": "decimal", "v": "500" } } ] }
```

生成 `HAVING (\`city\` = ? OR SUM(\`gmv\`) >= ?)`，没有 GROUP BY，
MySQL 报 `Unknown column 'city' in 'having clause'`。

这个查询**语义本身就是病的**：「gmv 总和，条件是（这一行的 city 是北京 或 总和 >= 500）」——
OR 的两侧在不同的聚合层级上，没法一致求值。

按仓库自己的原则，这应当在**校验期**拒绝而不是让引擎抛：
「让引擎在运行时抛一个 `ODPS-0130071` 远不如在校验期告诉调用方」（[方言适配](docs/dialect.md)）。

**没有直接修**，因为这是协议变更而不是实现修补：要加新错误码、
要在双语言校验器里实现、要配一致性用例。规则怎么定也有取舍 ——
是「OR 两侧的聚合层级必须一致」，还是更宽的「组级谓词引用的维度必须在 GROUP BY 里」。
两者拒绝的集合不一样。这个决定该你来做。

现状不算危险：**它是响亮地失败，不是静默地给错结果**。

其余边界组合已验证正常：`NOT` 套度量生成 `HAVING NOT (SUM(...) >= ?)`；
同一度量在 select 里用两种聚合时，HAVING 取列序上第一个（确定且与结果列一致）。

---

**时区库差异**是已知的跨实现边界：Java 21 有 604 个时区、Python 3.12 有 598 个。
常用时区一致，冷门时区可能一边认一边不认。要彻底消除需内置白名单，
本仓库选择不做，把边界写在 [语义细则 §5](docs/semantics.md)。

---

## 9. 进行中：函数支持（JSON / 字符串 / 日期时间）

<a id="functions"></a>

起因是一个问题：**不同数据库的 JSON、字符串、日期时间函数怎么支持？**

### 结论：函数不是第五类方言差异

[方言四分法](docs/dialect.md)（① 纯语法 ② 能力 ③ 提示 ④ 物理绑定）已经够用。
函数按**参数由谁决定**拆开之后，分别落进这四类里：

| 参数由谁决定 | 例子 | 归属 |
|---|---|---|
| **模型决定** | `JSON_EXTRACT(profile,'$.city')` 里的路径、拼接规则、大小写归一 | ④ 物理绑定 → **计算字段** |
| **调用方每次查询决定**，且跨引擎有共同语义，且真有引擎缺它 | 按天还是按月汇总 | ② 能力差异 / 进协议 |
| 调用方决定，但人人都有 | `LIMIT` vs `FETCH` | ① Dialect 内部消化 |
| 只有某个引擎有，且是布尔谓词 | `x:geo:within` | `x:` 扩展运算符 |

**绝大多数函数是第一种。** 判定树见本节末尾那段推理。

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

### Phase 2：计算字段 —— 待做

**这一块解决你问的 JSON 与字符串函数的绝大部分。** 目前仓库完全没有这一层：
`FieldSpec` 只有 `name/kind/type/allowedOps/...`，`PhysicalBinding` 只有
`table` 与 `partitionKeys`，一个字段的值只能来自一个同名的列。

目标形状：

```jsonc
{
  "name": "user_city", "kind": "dimension", "type": "string",
  "allowedOps": ["eq", "in"],
  "expr": { "fn": "jsonExtract",
            "args": [ { "field": "profile" }, { "const": "$.city" } ] }
}
```

调用方看到的仍是一个普通字段，`allowedOps`、`{t,v}` 类型标签照常生效，
函数文本一个字都没进请求。

**两层，都要：**

- **中性函数闭集**（`Fn` 枚举 + `Dialect.render(Fn, args)`）。入场券与
  `Capability` 一样严 —— 抄它的注释：「某个查询特性映射到它，且现实中有引擎
  缺少它。不满足就不该进这个枚举 —— 清单膨胀的代价是每个引擎画像都要多填一行。」
  起步只放 `jsonExtract` / `concat` / `substring` / `lower` / `upper` / `coalesce`。
- **逐方言原生绑定**作为显式逃生口：`"expr": { "bindings": { "mysql": "..." } }`。
  有些东西确实没有跨引擎形式，硬造中性名是「抽象错了，将来所有引擎都得围着
  这个错误的名字适配」。用它把模型**明确标成引擎绑定的**，linter 据此拒绝把
  该模型装载到别的引擎上 —— 比假装可移植诚实。注意原生 SQL 在**模型**里
  （被治理、被评审、被版本化），不在请求里，核心保证没破。

**这是双语言改动，别以为协议免费：**

| 层 | 文件 | 语言 |
|---|---|---|
| 模型 schema | `schema/model.schema.json` | 共享，有 86 条 schema 对账测试盯着 |
| 模型读取 | `json/ModelSpecReader.java` + Python 侧模型加载 | **双语言**（Python 严格模式会直接拒绝未知字段） |
| lint | `meta/ModelLinter.java` + `python/sqp/validator/lint.py` | **双语言** |
| 翻译 | `sql/Dialect.java` + 三个方言 + `SqlBuilder` | 仅 Java |

**新增 lint 规则**（都要在加载期失败，不是查询期 —— 沿用「模型配错要在加载期发现」）：
引擎声明不支持该函数、逐方言绑定用在了别的引擎上、`expr` 产出类型与字段声明的
`type` 不符。

**`emulated` 要收紧。** 对能力，等价有明确标准（`ISNULL` 模拟 NULLS LAST）；
对函数，用字符串操作模拟 JSON 抽取**不是**等价，那正是「引擎自作主张换近似实现」。
函数画像实际上大多是 `native` / `unsupported` 两态，用 `emulated` 要有人举证。

**必须配执行用例，两个引擎都跑。** 见 §6 —— 函数翻译比谓词翻译更容易
「SQL 文本看着对、跑出来错」（`DATE_FORMAT` 返回字符串、`date_trunc` 返回
timestamp，类型都可能不同）。

### Phase 3：`DatePart` 抽取 —— 待做

日期时间大部分已经被 `Granularity` 解决了（它就是「查询期日期函数、中性枚举、
按方言翻译」的模板）。真正缺的是**截断之外的抽取**：

`Granularity.MONTH` 给的是 `2026-01-01`（保留年份），而「哪个月最旺」需要
`EXTRACT(MONTH FROM x)` = 1..12，跨年聚合。这是两件事，现在表达不了。

它符合进协议的条件：调用方决定、跨引擎有共同语义、且是查询期需求。
所以是**协议变更**：`schema/query.schema.json` + 双语言校验器 +
`conformance/cases.json`（两边逐字节一致）+ 三个方言的翻译 + 执行用例。

排在 Phase 2 之后，因为它只解决一个窄需求，而 Phase 2 解决一大片。

### 字符串：匹配已有，变换属于模型

`TextOp`（like/startsWith/endsWith）加 `ignoreCase` 能力已经覆盖了查询期的
字符串需求。拼接、截取、大小写归一是「这个字段怎么算出来的」，属于 Phase 2。
想不出一个必须由调用方在查询期指定的字符串变换。

---

## 10. 下一步的候选

按「决策成本」排，不是按工作量：

1. **规范形式 writer** —— 纯工程，且能顺带做 JSON → Query → JSON 的 round-trip 用例，
   补上协议绑定目前只有单向的缺口。控制台的 explain 也就能返回真正的加固后查询
2. **SDK 生成** —— schema 已就位，纯工程
3. **Arrow 编码** —— 纯工程。现在有真数据了，这件事才有意义
4. **异步生命周期** —— 需要决定用什么做任务存储。同样，有了真引擎才谈得上「长任务」
5. **接生产引擎** —— 仍然卡在你的环境与授权上。但本地 MySQL 已经把
   「生成的 SQL 到底对不对」这个最大的未验证假设消掉了大半

如果目标是**在现有系统上落地**而不是继续完善这个参考实现，
[适用场景 · 引入路径](docs/use-cases.md) 里那四步更值得看：
前三步在旧接口上就能做，收益已拿到大半，第 4 步（换协议）最贵也最可推迟。

**单独抄一样东西的话，抄 `FieldSpec` + 默认拒绝那一层。**

---

## 11. 一句话总结

> 分析查询协议里，所有默认值都应当倾向「拒绝」和「报错」。
> 便利可以通过显式声明获得，正确性一旦默认丢失就找不回来 ——
> 因为宽松默认的失败是静默的，没有人会来报障。

审查任何一个默认值时问自己：**这里失败的话，会不会没人发现？**
