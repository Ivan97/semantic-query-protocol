# 方言适配

> 相关：[数据模型](data-model.md) · [取舍记录](tradeoffs.md) · [适用场景](use-cases.md)

## 「方言差异」是四类不同的东西

把它们混成一坨才显得难。分开之后，三类根本不该进协议，只有一类必须进。

| 类别 | 例子 | 归属 | 本仓库状态 |
|---|---|---|---|
| ① **纯语法差异** | `LIMIT/OFFSET` vs `OFFSET..FETCH` vs `ROWNUM`；`DATE_TRUNC` vs `TRUNC`；标识符引号 | 引擎层 Dialect，协议完全不感知 | ✅ 已实现（Java 侧） |
| ② **能力差异** | 不支持 `NULLS LAST`、无真正的 OFFSET、没有 `ILIKE` | **必须上升到协议** | ✅ 已实现 |
| ③ **执行提示** | `set odps.sql.mapper.split.size=256`、优先级、队列 | `options.hints`，白名单 + 中立命名 | ✅ 已实现 |
| ④ **物理绑定** | 分区列 `ds`、表名、存储格式、[**字段怎么算出来的**](#computed) | 模型定义里，客户端看不到 | ✅ 分区约束 + 计算字段已实现 |

混淆点通常在 ② 和 ③：能力差异被当成「引擎自己兜着」→ 静默降级；
执行提示被当成「透传就行」→ 变成自由 KV 后门。

**没有第五类。**「不同数据库的 JSON / 字符串 / 日期时间函数怎么支持」是最常被当成
第五类的问题，其实不是 —— 按「参数由谁决定」拆开之后，它们分别落进上面四类里：

| 参数由谁决定 | 例子 | 归属 |
|---|---|---|
| **模型决定** | `JSON_EXTRACT(profile,'$.city')` 的路径、拼接规则、脱敏规则、大小写归一 | ④ → [计算字段](#computed) |
| **调用方每次查询决定**，跨引擎有共同语义，且真有引擎缺它 | 按天还是按月汇总 | ② 能力差异 → 进协议 |
| 调用方决定，但人人都有 | `LIMIT` vs `FETCH` | ① Dialect 内部消化 |
| 只有某个引擎有，且是布尔谓词 | `x:geo:within` | `x:` 扩展运算符 |

**绝大多数函数是第一种**，因此一个都不进协议。

---

## Dialect 层（Java 侧）

`java/engine-jdbc/src/main/java/dev/sqp/sql/` —— `Dialect` 接口 + `SqlBuilder` +
MySQL / PostgreSQL / MaxCompute 三个参考实现（前两个能真的跑起来）。

**只在 Java 侧做**：Dialect 是 Executor 内部的一层，不是协议的一部分，
因此不需要跨语言一致。Python 侧继续只做校验器与网关。

### 画像是共享的，不是每个模型抄一份

```
engines/mysql.json
engines/maxcompute.json
```

模型按 family 名引用：

```json
{ "name": "hotel_trade", "engine": "maxcompute", "fields": [ ... ] }
```

**引用一个不存在的画像必须启动即失败** —— 静默置空会让能力检查悄悄关掉，
那正是这套设计要消灭的失败模式。两侧都会抛异常并列出可用画像。

画像文件由 Dialect 导出，有测试盯着它别漂移：一旦方言改了能力却忘了重新导出，
`EngineProfileTest` 就红。

### 引擎画像来自 Dialect，不是手写 JSON

```java
public interface Dialect {
    EngineSpec engineSpec();   // 能力声明从这里冒泡到协议层
    ...
}
```

这是刻意的：**声明的能力与实际能生成的 SQL 由同一份代码负责，不会漂移**。
手写一份 JSON 画像，迟早会和实现对不上。

有测试盯着这个闭环：两个方言都声明 `comparePeriod: unsupported`，
于是带 `compare` 的查询在校验期就被拒，`SqlBuilder` 永远见不到它 ——
因此也不必为它写生成逻辑。

### 同一个查询，两份 SQL

```sql
-- MySQL
/*+ MAX_EXECUTION_TIME(30000) */
SELECT `seller_nick` AS `seller`, DATE(`order_time`) AS `ds`,
       SUM(`gmv`) AS `gmv`, SUM(CASE WHEN `member_level` = ? THEN `gmv` END) AS `gmv_vip`
  FROM `hotel_trade`
 WHERE `seller_id` = ? AND `city` IN (?, ?) AND (`order_time` >= ? AND `order_time` < ?)
 GROUP BY `seller_nick`, DATE(`order_time`)
HAVING `gmv` >= ?
 ORDER BY ISNULL(`gmv`) ASC, `gmv` DESC
 LIMIT ?
-- params: [vip, 2986476987, 北京, 上海, 2026-08-01, 2026-08-21, 1000, 100]
```

```sql
-- MaxCompute
set odps.instance.priority=3;
set odps.sql.mapper.split.size=256;
SELECT `seller_nick` AS `seller`, DATETRUNC(`ds`, 'dd') AS `ds`,
       SUM(`gmv`) AS `gmv`, SUM(CASE WHEN `member_level` = ? THEN `gmv` END) AS `gmv_vip`
  FROM fliggy_dw.dwd_htl_trade_di
 WHERE `seller_id` = ? AND `city` IN (?, ?) AND (`ds` >= ? AND `ds` < ?)
 GROUP BY `seller_nick`, DATETRUNC(`ds`, 'dd')
HAVING `gmv` >= ?
 ORDER BY IF(`gmv` IS NULL, 1, 0) ASC, `gmv` DESC
 LIMIT ?
-- params: [vip, 2986476987, 北京, 上海, 20260801, 20260821, 1000, 100]
```

五处差异，恰好对应前面四类的每一条：

| 差异 | 属于 | 说明 |
|---|---|---|
| `DATE()` vs `DATETRUNC()` | ① 纯语法 | 协议完全不感知 |
| `ISNULL()` vs `IF(... IS NULL)` | ② 能力（emulated） | 两种模拟写法，语义等价，都发了 warning |
| `MAX_EXECUTION_TIME` vs `set odps.*` | ③ 执行提示 | 中立名在这里映射成原生名 |
| `order_time` vs `ds` | ④ 物理绑定 | 语义名 → 物理列名 |
| `2026-08-01` vs `20260801` | ④ 物理绑定 | 语义 date → 分区格式 |

### 注入免疫在这一层的落点

协议层保证「没有字段能承载 SQL 片段」，`SqlBuilder` 保证
「**请求来的值绝不进入 SQL 文本**」—— 每个字面量都变成 `?` 进参数列表。
测试断言占位符数量与参数数量严格相等，且请求里的值一个都不出现在 SQL 文本中。

注意断言要写严谨：别名 `gmv_vip` 里也含 `vip`，按子串查会误报；
`DATETRUNC(x,'dd')` 里的 `'dd'` 是方言生成的常量，与请求无关。

#### 输出别名是唯一的例外，它靠的不是绑定参数

<a id="alias-escaping"></a>

**「值不进 SQL 文本」这句话对别名不成立** —— 别名是<b>标识符</b>，
`SELECT ... AS ?` 不是合法 SQL，绑不了参数。而 `as` 是**请求来的**，
校验器只查空串与重复，字符集与长度都不限。

所以整个仓库的注入免疫，在这一处依赖的是更弱的一条：**引号翻倍转义正确**。

| 方言 | 定界符 | 转义 |
|---|---|---|
| MySQL / MaxCompute | `` ` `` | `` ` `` → ` `` ` |
| Postgres | `"` | `"` → `""` |

把翻倍拆掉会发生什么，是实测出来的，不是推理：

| 拆掉之后 | 引擎的原话 |
|---|---|
| MySQL | `Parameter index out of range (1 > number of parameters, which is 0)` —— 别名里的 `--` 把 WHERE 连同占位符一起注释掉了 |
| Postgres | `syntax error at or near "AS"` |

两个引擎的执行用例
（`alias/sql-shaped-alias-is-escaped-in-select-and-order-by`）钉住这一条，
别名同时带上两个引擎的引号字符、一个逗号、一段会多造一列的子查询和注释符。
MaxCompute 接不上集群，只有 `SqlGenerationTest` 的字符串断言 ——
而且**它的翻倍规则是从 MySQL 那份逐字复制来的，没有被验证过**（见 HANDOFF §8）。

##### 引擎对长别名的处置不一样

**两个引擎都会静默截断**，只是阈值和单位不同 —— 实测：

| 请求的别名长度 | MySQL 返回 | Postgres 返回 |
|---|---|---|
| 63 | 63 | 63 |
| 64 | 64 | **63**（截断，发 NOTICE） |
| 256 | 256 | 63 |
| 257 | **256**（截断，**一声不吭**） | 63 |

单位也不同：Postgres 数的是**字节**（22 个汉字 = 66 字节就超），
MySQL 数的是**字符**。而 MySQL 那次连 NOTICE 都没有 —— 从调用方视角，
它比 Postgres 更安静。

> 另外 MySQL 的两个限制不是一回事：**列别名 256 字符**，
> 而建表时的标识符是 64 字符。拿后者当限制会误拒。

这个差异**漏不进协议的契约**：执行器按下标读列（`rs.getString(c + 1)`），
列名报的是请求里写的那个。唯一会出事的是两个别名在前 63 字节相同 ——
协议的 `DUPLICATE_ALIAS` 比精确字符串所以放行，而 Postgres 把它们截成同名，
此时对其中一个 `ORDER BY` 会撞上 `is ambiguous`。

**那是一个响亮的失败，不是静默的错结果**，所以本仓库没有为此加别名长度限制：
加了就等于替 MySQL 用户发明一条引擎并不施加的限制。真要做，
它属于[能力差异](#capabilities)而不是协议层的硬编码。
边界由 `JdbcExecutionTest.longAliasCollisionOnPostgresFailsLoudlyRatherThanSilently` 钉住。

### 相对时间求值验证了语义细则

`RelativeTimeEvaluator` 按 [语义细则](semantics.md#13-相对时间的求值算法) 实现，
并有测试逐条验证文档里的规则：

| 规则 | 测试 |
|---|---|
| 月运算钳位 | `2026-03-31 − P1M = 2026-02-28`；闰年 `2024-03-31 − P1M = 2024-02-29` |
| `P1Y == P12M != P365D` | `2024-02-29 − P1Y = 2023-02-28`，而 `− P365D = 2023-03-01` |
| 混合 duration 先大后小 | `2026-01-31 + P1M15D = 2026-03-15`（不是 03-17） |
| 在本地日历上求值 | 相对时间按 `tz` 求出日期后再按分区格式落库 |

**文档里那套钳位规则因此不再是纸面约定，而是有可执行验证的。**

<a id="syntax"></a>

## ① 分页：游标已经把问题挡在协议外

`offset` 是一个必须被所有引擎实现的**具体语义**；`cursor` 是一个引擎自己定义的
**黑盒**，协议只承诺原样传回。

| 引擎 | cursor 里编码什么 |
|---|---|
| MySQL / PostgreSQL | keyset：上一页最后一行的排序键值 |
| Presto / Trino | `nextUri` |
| MaxCompute | `instanceId` + tunnel 下载偏移 |
| ClickHouse | keyset 或 `query_id` + 行偏移 |

协议一个字都不用改。

> [取舍记录](tradeoffs.md#分页offset-vs-游标)里把游标的理由写成「避免深分页性能悬崖」——
> **跨方言适配其实是它更大的价值**。如果当初选了 offset，MaxCompute 这一层就适配
> 不上去：它根本没有 offset 语义，只能在网关侧假装（拉全量再切片），那是灾难。

---

<a id="capabilities"></a>

## ② 能力差异：三态，没有第四种

这是唯一必须上升到协议的一类，也是本仓库已实现的部分。

```json
{
  "name": "hotel_trade_mc",
  "engine": {
    "family": "maxcompute",
    "capabilities": {
      "nullsOrdering":        "emulated",
      "orPredicate":          "native",
      "caseInsensitiveMatch": "unsupported"
    }
  }
}
```

| 状态 | 行为 |
|---|---|
| `native` | 直接下推 |
| `emulated` | 引擎模拟，但必须**语义等价**，且回 `warnings` 告知 |
| `unsupported` | 校验器**直接拒绝** `CAPABILITY_NOT_SUPPORTED` |

**没有第四种「静默降级」。**引擎自作主张地把不支持的语义换成一个近似实现，
是最难查的一类 bug：结果悄悄不对，没人会来报障。

### 能力清单

一项能力只有在同时满足两个条件时才存在：某个查询特性映射到它，
且现实中有引擎缺少它。清单膨胀的代价是每个引擎画像都要多填一行。

| 能力 | 触发它的查询特性 |
|---|---|
| `nullsOrdering` | `orderBy[i].nulls` |
| `caseInsensitiveMatch` | `TextMatch.ignoreCase` |
| `filteredMeasure` | `MeasureProjection.where` |
| `comparePeriod` | `MeasureProjection.compare` |
| `scopeAll` | `MeasureProjection.scope = all` |
| `timeFill` | `DimensionProjection.fill` |
| `orPredicate` | `Predicate.Or` |
| `notPredicate` | `Predicate.Not` |
| `cursorPagination` | `page.cursor` |

有一条测试专门盯着这张表与 `Capability` 枚举一一对应，防止文档和实现漂移。

### 声明必须是真的

<a id="honesty"></a>

`native` 的定义是「原生支持，**直接下推**」—— 它说的是**这个实现在这个引擎上
做得到**，不是「这个引擎理论上有这个功能」。

声明成 `native` 而生成器做不到，后果不是结果错，是**校验说行、执行说不行**：

```
Validate  → valid: true       （能力检查通过了）
Submit    → 翻译失败
```

而 `Validate` 存在的全部意义就是**提前预测 Submit** —— BI 前端按它点亮
「运行」，然后运行失败。

> **这在本仓库真的发生过。** 三个方言都把 `scopeAll` 声明成 `native`，
> 而参考实现的 SQL 生成器遇到它直接拒绝 —— 拒绝的理由与 `timeFill` /
> `comparePeriod` **一字不差**（都要窗口函数，而这个生成器不产出）。
> 三条同因的拒绝，两条老实声明 `unsupported`、一条声明 `native`。
> 现在三条一致，并且有 `CapabilityHonestyTest` 盯着：
> **凡是声明为 `native`/`emulated` 的，生成器必须真的产得出来。**

`scopeAll` 后来把窗口函数补上了（`SUM(SUM(x)) OVER ()`），
所以它的声明重新变回 `native` —— **这次是真的**，`CapabilityHonestyTest` 盯着。

`timeFill` / `comparePeriod` 仍是 `unsupported`。**它们和 `scopeAll` 并不同因**，
这一点之前记错过：`comparePeriod` 确实是窗口函数，而 `timeFill` 要的是
**造出不存在的行**（`generate_series` / 递归 CTE），是另一套机制。

协议这一层要的只是**声明与实现一致**，至于实现到哪一步，是实现的事。

### 两个默认值

**`engine` 块可选。**不声明 → 能力检查整体关闭，存量模型不受影响。
这让能力声明可以逐引擎渐进引入。

**一旦声明，未列出的能力 = `unsupported`。**默认拒绝。理由是成本不对称：
能力声明是「每个引擎写一次」的成本，而漏声明导致的运行时失败要
**每个调用方各痛一次**，且诊断信息差得多（用户看到的是
`ODPS-0130071: Semantic analysis exception`，而不是「这个引擎不支持 NULLS LAST」）。

正因为能力**属于引擎而非模型**，这个默认才划得来 —— 一份画像被所有跑在该
引擎上的模型共享。

### 前端也用同一份声明

`GetModel` 返回能力清单，前端据此提前灰掉不可用的选项 ——
和 `allowedOps` 驱动筛选器渲染是同一个套路：**一份声明，校验与 UI 两处受用**。

---

<a id="hints"></a>

## ③ 执行提示：白名单化，中立命名

允许外部传，但**绝不做自由 KV 透传**。设计如下：

```json
// 模型/部署侧声明
"engine": {
  "hints": [
    { "name": "splitSize", "type": "int", "min": 64, "max": 1024, "unit": "MB" },
    { "name": "priority",  "type": "int", "min": 1,  "max": 9 }
  ]
}
```
```json
// 请求侧
"options": { "hints": { "splitSize": 256 } }
```

四条规则：

1. **名字是协议中立的语义名**（`splitSize`），不是引擎原生名
   （`odps.sql.mapper.split.size`）。映射写在 Dialect 里
2. **未声明即拒绝** —— 又是默认拒绝
3. **有类型和取值范围**，超范围报 `HINT_OUT_OF_RANGE`
4. **规范性要求：hint 不得影响结果**

### 三个错误码

| code | 触发条件 |
|---|---|
| `HINT_NOT_DECLARED` | 名字不在引擎画像的声明里。**引擎原生名一律拒绝** |
| `HINT_TYPE_MISMATCH` | 值类型与声明不符 |
| `HINT_OUT_OF_RANGE` | int 超出 min/max，或 string 不在封闭取值内 |

**模型没有引擎画像时，任何 hint 都是未声明的。**这是刻意的：hint 的默认必须
永远是拒绝，否则自由透传就从后门溜回来了 —— 这一点比能力检查更严格
（能力检查在无画像时整体关闭，hint 不会）。

值本身也不用无类型容器：`HintValue` 是带类型标签的密封层次，
**无类型正是自由透传的形状**。

### 为什么不能自由透传

看起来只是少写几行代码，实际代价是三条：

- **调用方代码绑死引擎**。前端写了 `odps.sql.xxx`，哪天模型迁到别的引擎就全崩 ——
  而「换引擎不动调用方」正是语义层存在的理由
- **无法校验、无法审计**。谁传了什么、有没有越权，全是黑箱
- **是个注入面**。有些引擎的 session property 能改语义、能读文件、能改权限上下文

### 中立命名要保守

`splitSize` 固化的是一个**抽象**。抽象错了，将来所有引擎都得围着这个错误的
名字做适配。只给确实跨引擎有共同语义的东西中立命名（超时、优先级、并发度、
扫描预算）；引擎独有的不要伪装成中立的。

**宁可少抽象几个，不要抽象错一个。**

### 有一类看起来像 hint 但不是

`odps.sql.allow.fullscan=true` 是**治理决策**，不是执行提示。让调用方自己开
全表扫，等于取消了限制 —— 它必须是模型/租户策略，不能是请求参数。

还有一类更隐蔽：**在补协议表达力缺口的 hint**。最典型的是「是否走预聚合表」——
如果预聚合表和明细表的口径有细微差异（去重逻辑、迟到数据、窗口边界），
**它就是在改结果**。这类不能塞进 hints，正确处理是提升为查询语义
（比如显式的 `freshness` 选项），或者拆成两个模型。

---

<a id="physical"></a>

## ④ 物理绑定：关起来

```json
"physical": {
  "table": "fliggy_dw.dwd_htl_trade_di",
  "partitionKeys": [
    { "field": "order_time", "column": "ds", "format": "yyyyMMdd", "required": true }
  ]
}
```

`physical` 段和 `rowFilter` 一样，**不出现在 `GetModel` 的响应里** ——
客户端不该知道底下是哪张表、哪个分区列。

### 分区裁剪值得单说

MaxCompute 这类引擎上，分区没裁剪就是全表扫。应该在**协议层挡住**：

```
PARTITION_FILTER_REQUIRED @ /where
Model "hotel_trade_part" requires a pruning filter on partition field "order_time".
Accepted operators: [between, eq, gt, gte, in, lt, lte].
```

这跟 `maxBytesScanned` 是互补的：后者是事后闸门，前者是事前拒绝。

### 「覆盖」的判定

不是「谓词里提到了这个字段」就算数。规则是递归的：

| 节点 | 是否覆盖 |
|---|---|
| `AND` | **任一**子句覆盖即覆盖 |
| `OR` | **所有**子句都覆盖才覆盖 |
| `NOT` | 一律不覆盖 —— 取反不缩小范围 |
| 叶子 | 字段匹配 **且** 运算符能裁剪 |

能裁剪的运算符只有 `eq` `in` `between` `gt` `gte` `lt` `lte`。
`ne`、`notIn`、`isNull`、`isNotNull`、`like` 都不算 —— 它们不缩小扫描范围。

**OR 那条最容易写错**：`A OR B` 里只有 A 带分区谓词，引擎仍然要扫 B 覆盖的
全部分区。空 `and`（恒真）同理不覆盖。

判定逻辑作为公共工具导出（`QueryValidator.covers` / `validator.covers`），
实现分区裁剪的引擎可以直接复用。

### 语义层与物理层的类型可以不同

MaxCompute 的 `ds` 通常是 `yyyymmdd` 字符串，但语义层仍应声明
`order_time: date` —— 调用方永远传 `{"t":"date","v":"2026-08-20"}`，
格式转换在 Dialect 里做。**物理细节泄漏进语义层，等于把方言差异推给了每个调用方。**

<a id="computed"></a>

### 计算字段：一个字段的值可以是算出来的

一个字段不必对应一列。`expr` 说明它<b>怎么算出来</b>，而这属于物理绑定 ——
和表名、分区列一样**不出现在 `GetModel` 的响应里**。

```jsonc
{ "name": "traffic_source", "kind": "dimension", "type": "string",
  "allowedOps": ["eq", "in"],
  "expr": { "fn": "lower",
            "args": [ { "fn": "jsonExtract",
                        "args": [ { "field": "profile" },
                                  { "const": { "t": "string", "v": "$.source" } } ] } ] } }
```

调用方看到的仍是一个普通字段：`allowedOps`、类型标签、UI 契约一件不变，
**请求里一个函数字都没有**。JSON 路径留在模型里不是洁癖 —— 允许调用方在查询时
传路径，字段就不再可枚举，而 `FieldSpec` / `allowedOps` 整套机制的前提正是
「有限、已声明的字段集」。

#### 这不是要穷举各引擎的函数库

MySQL、Postgres、MaxCompute 各有几百个内建函数。协议里的**中性函数闭集只有 7 个**，
而且几乎不会长 —— 覆盖率不靠它，靠逃生口。

| 层 | 规模 | 谁能改 | 代价 |
|---|---|---|---|
| 列别名（`expr.column`） | — | 模型作者自己写 | 无。列名引擎中立 |
| 中性闭集（`Fn`） | 7 个 | 往 Dialect 提 PR | 每个引擎画像多一行 |
| 逐方言绑定（`expr.bindings`） | **无限** | 模型作者自己写 | 模型被显式标成引擎绑定，linter 拒绝把它装到别的引擎上 |
| 引擎不支持 | — | — | **加载期**报错，不是运行期 |

一个函数要挣到中性名字，三条必须**全部**满足：

1. 至少两个引擎有**语义等价**的原生实现 —— 是「等价」，不是「能凑出来」
2. 模型作者确实需要同一份模型跑在多个引擎上
3. 语义能被精确写死：返回类型、NULL 行为、边界行为（索引从几起、越界给什么）

拿不准就**不进**。代价不对称：进闭集是永久的协议兼容包袱（发布了撤不掉），
而逐方言绑定是局部的、可回收的。

#### 第 3 条不是形式主义

同名函数不同义，是这类翻译最容易踩的坑，而且**踩了不报错**：

| | MySQL | Postgres | 后果 |
|---|---|---|---|
| `CONCAT(a, NULL)` | `NULL` | **`'a'`**（`concat()` 忽略 NULL） | NULL 分组被并进别的分组，总额不变、分组数变了、没有任何报错 |
| JSON 抽取的返回形态 | JSON 值（字符串带引号） | text | 结果列每个值多两个引号 |

所以闭集把 `concat` 的语义钉死为「有 NULL 则结果 NULL」，Postgres 那侧用 `||`
而不是同名的 `concat()`；`jsonExtract` 钉死为「一律产出去引号的字符串」，
MySQL 那侧自己补 `JSON_UNQUOTE`。两条都有跨引擎执行用例盯着
（`computed/concat-propagates-null`、`computed/json-extract-then-lower`）。

#### 函数支持度也是三态，但 `emulated` 要举证

`splitPart` 是活体反例：Postgres 与 MaxCompute 原生有，MySQL 只能用
`SUBSTRING_INDEX` 凑 —— 而 `split_part('a,b,c', ',', 5)` 给空串、那套凑法给 `'c'`。
**不等价的近似实现应当声明 `unsupported`，不是 `emulated`。**

能力那侧「等价」有明确标准（`ISNULL` 前导键模拟 NULLS LAST，结果逐字节相同）；
用字符串操作近似一个 JSON 抽取<b>不是</b>等价，那正是「引擎自作主张换近似实现」
这种最难查的 bug。所以函数画像实际上大多是 `native` / `unsupported` 两态。

#### 最朴素的一种：给同一列换个语义身份

<a id="column-alias"></a>

`expr` 最简单的形态里没有函数：

```jsonc
{ "name": "order_amount", "kind": "dimension", "type": "decimal",
  "displayName": "单笔金额",
  "selectable": true, "filterable": true, "groupable": false,
  "allowedOps": ["gte", "lt", "between"],
  "expr": { "column": "gmv" } }
```

它补的是一个真实的表达力缺口。`gmv` 声明为**度量**，于是 `gmv >= 500`
永远意味着 `HAVING SUM(gmv) >= 500` —— **协议说不出「只统计单笔 ≥ 500 的订单」**。

补法**不是**给谓词加一个「按行还是按组」的查询期开关。两个理由：

1. **`allowedOps` 只能对着字段名说话。** 加开关就等于同一个字段有两种含义，
   而你没法「允许按组过滤、禁止按单笔过滤」—— 治理粒度当场丢一半
2. **UI 契约会变糟。** 一个字段配一个用户多半会看错的开关，
   远不如两个名字清楚的字段：「成交金额」和「单笔金额」

于是：同一列两个身份，`gmv` 是度量（可聚合），`order_amount` 是维度
（行级、可过滤、不可分组）。**「落 WHERE 还是 HAVING 由字段性质推导」
那条规矩一个字都不用改** —— 变的只是模型多声明了一个字段。

```sql
-- order_amount >= 500 —— 行级，进 WHERE
SELECT `city`, SUM(`gmv`) FROM `hotel_trade` WHERE `gmv` >= ? GROUP BY `city`
-- gmv >= 500 —— 组级，进 HAVING
SELECT `city`, SUM(`gmv`) FROM `hotel_trade` GROUP BY `city` HAVING SUM(`gmv`) >= ?
```

> 用逐方言绑定其实也做得到（`{"bindings":{"mysql":"gmv","postgres":"gmv"}}`），
> 但那要为每个引擎重复一遍，还会让模型被 linter 判成引擎绑定的。
> **列名是引擎中立的**，值得有个一等形态。

**加载期唯一能查的是它有没有绕过分区键。** 物理列的类型协议这边不知道，
所以 `type` 对不对验不了 —— 与逐方言绑定同样的固有代价。但有一条必须拦：
别名指向**分区列**会跳过 `PartitionKey.format` 的值格式化（语义层 date →
物理层 yyyyMMdd），后果是 SQL 完全合法、执行完全成功、**一行都查不到**
（`MODEL_EXPR_COLUMN_INVALID`）。这正是本仓库最在意的那种静默失败，
而且它以另一种形态出现过一次 —— 方言忘了转格式，见 §6。

#### 逃生口的代价是真的，而且看得见

`expr.bindings` 里是引擎原生 SQL。加载期能检查的**只有「当前引擎有没有这一份」**——
返回类型对不对、引用了哪些列、里面写了什么，一概验不了。这不是实现偷懒，
是这种形态的固有代价，也正是它应当罕见的理由。

它之所以还能接受，是因为原生 SQL 在**模型**里——被治理、被评审、被版本化——
而不在请求里。核心保证没破。

代价必须看得见：本仓库的 `hotel_trade` 因为一个 `tag_count` 字段（JSON 数组长度，
没有跨引擎的共同形式），现在**真的装不到 MaxCompute 上**。控制台启动时会说出来，
`/api/models` 的 `unloadableOn` 也会带上原因。

#### 加载期能挡住的

全部在**模型装载期**失败，不留到查询期 —— 留到查询期意味着「这个模型怎么查都报错」，
而报错指向调用方的请求，指错了地方。

| 检查 | 错误码 |
|---|---|
| 引擎未声明支持该函数 | `MODEL_FUNCTION_NOT_SUPPORTED` |
| 元数不对 | `MODEL_FUNCTION_ARITY_MISMATCH` |
| 实参形态不对（未知字段 / 该常量却给了字段 / JSON 路径超出中性子集 / `coalesce` 各分支类型不一） | `MODEL_FUNCTION_ARG_INVALID` |
| `expr` 产出类型与声明的 `type` 不符 | `MODEL_EXPR_TYPE_MISMATCH` |
| 逐方言绑定里没有当前引擎那一份 | `MODEL_EXPR_BINDING_MISSING` |
| 分区键指向计算字段 | `MODEL_PARTITION_FIELD_UNUSABLE` |

还有三条更早：**函数名拼错、`fn` 与 `bindings` 同时出现或都不出现、
常量用了 date/timestamp/relative** —— 这三样直接让模型**加载失败**而不是产生
一条 lint violation。理由是宽松处理会让 `expr` 变成 null，
于是这个字段静默退化成同名裸列，查出来是另一列的值，而且一路绿着。

计算字段**不能引用另一个计算字段**（会有环）。嵌套用嵌套的调用表达，
表达力没有损失，而环不可能存在。

#### 模型常量是唯一进入 SQL 文本的「值」

`SqlBuilder` 的不变量是「**请求来的**值绝不进入 SQL 文本」。模型常量不是请求来的值，
它和表名、列名同属被治理的服务端配置，而那两样本来就是内联的。

技术上也必须内联：Postgres 的 JSON 路径要在生成期拆成变长 key 列表
（`jsonb_extract_path_text(col, 'vip', 'level')`），而且同一个计算表达式会同时出现在
SELECT 与 GROUP BY 里 —— 那两处复用的是同一个字符串，里面若含占位符，
参数就得跟着复制一份，漏掉就是参数错位这种最难查的静默错误。

防线不止一道：字符常量在**加载期**先过一遍字符白名单（引号、反斜杠、控制字符
一律拒绝），生成期再按方言正确转义。

---

## 边界总结

```
协议层  ── 语义 + 能力声明 + 受控 hint + 分区约束
   │
Dialect ── 语法生成、能力模拟、hint 名映射、分区值格式化
   │
Executor ─ 提交、轮询、取消、游标编解码
```

**Dialect 是 Executor 内部的一层，不是协议的一部分** ——
但**能力声明**必须从 Dialect 冒泡到协议，因为它决定了「这个查询能不能被表达」，
而这是校验期的问题，不是运行期的。

一句话：**语法差异藏起来，能力差异说出来，执行提示管起来，物理细节关起来。**

函数支持是最后一句的推论：函数名与参数是「这个字段怎么算出来的」，关起来；
只有那七个真正可移植的才拿到中性名字，而拿不到的走逃生口——
**代价是模型显式绑死引擎，收益是它诚实**。

---

## MaxCompute 具体落点

| 特性 | 落在哪 | 状态 |
|---|---|---|
| 分区表必须裁剪 | 模型声明分区键 + 校验器强制 | 未实现 |
| `ds` 是 `yyyymmdd` 字符串 | 物理映射，语义层仍是 `date` | 未实现 |
| SELECT 默认最多 10000 行 | `limits.maxSize` | ✅ 已有 |
| 无 OFFSET | 游标天然适配 | ✅ 已有 |
| 异步 instance + 轮询 | `RUNNING` 状态 + `Watch` | ✅ 已有 |
| 无 `ILIKE` | `caseInsensitiveMatch: unsupported` | ✅ 已有 |
| 无原生 `NULLS LAST` | `nullsOrdering: emulated` | ✅ 已有 |
| `SETTINGS` 前缀 | 白名单 hint | ✅ 已有 |
| `MAPJOIN` hint | **不给调用方**。join 关系模型里已定义，是否 MAPJOIN 由引擎按统计信息决定 | 不做 |
