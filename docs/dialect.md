# 方言适配

> 相关：[数据模型](data-model.md) · [取舍记录](tradeoffs.md) · [适用场景](use-cases.md)

## 「方言差异」是四类不同的东西

把它们混成一坨才显得难。分开之后，三类根本不该进协议，只有一类必须进。

| 类别 | 例子 | 归属 | 本仓库状态 |
|---|---|---|---|
| ① **纯语法差异** | `LIMIT/OFFSET` vs `OFFSET..FETCH` vs `ROWNUM`；`DATE_TRUNC` vs `TRUNC`；标识符引号 | 引擎层 Dialect，协议完全不感知 | ✅ 已实现（Java 侧） |
| ② **能力差异** | 不支持 `NULLS LAST`、无真正的 OFFSET、没有 `ILIKE` | **必须上升到协议** | ✅ 已实现 |
| ③ **执行提示** | `set odps.sql.mapper.split.size=256`、优先级、队列 | `options.hints`，白名单 + 中立命名 | ✅ 已实现 |
| ④ **物理绑定** | 分区列 `ds`、表名、存储格式 | 模型定义里，客户端看不到 | ✅ 分区约束已实现 |

混淆点通常在 ② 和 ③：能力差异被当成「引擎自己兜着」→ 静默降级；
执行提示被当成「透传就行」→ 变成自由 KV 后门。

---

## Dialect 层（Java 侧）

`java/dev/sqp/sql/` —— `Dialect` 接口 + `SqlBuilder` + MySQL / MaxCompute 两个参考实现。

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

协议层保证「没有字段能承载 SQL 片段」，`SqlBuilder` 保证「**没有值能进入 SQL 文本**」——
每个字面量都变成 `?` 进参数列表。测试断言占位符数量与参数数量严格相等，
且请求里的值一个都不出现在 SQL 文本中。

注意断言要写严谨：别名 `gmv_vip` 里也含 `vip`，按子串查会误报；
`DATETRUNC(x,'dd')` 里的 `'dd'` 是方言生成的常量，与请求无关。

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
