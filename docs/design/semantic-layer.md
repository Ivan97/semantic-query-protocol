# 语义层：粒度、关系与控制面（设计稿）

> **状态：分阶段落地中。每一节自己标状态 —— 见 [§10](#phases)。**
>
> | | | |
> |---|---|---|
> | [① grain](#grain) | ✅ **已实现** | 声明 + lint + 两个引擎上的真值验证 |
> | [①b LintModel](#lint-model) | ✅ **已实现** | 控制面第一个方法，`SemanticControl` service |
> | [② relations](#relations) | ✅ **已实现** | 声明 + 推导基数 + JOIN 生成 + join 消除 |
> | [③ 扇出三态](#fanout) | ✅ **已实现** | 半连接改写 / `FANOUT_RISK` / join 消除 |
> | [④ 多物理绑定](#multi-binding) | 设计 | 预聚合选择 |
> | [⑤ 控制面写入](#control-plane) | 设计 | `PutModel` / `ModelStore` |
>
> 本仓库其余文档描述的都是**已实现**的东西 —— 这是刻意的，
> [§6 的十五轮](../../HANDOFF.md)里有一半的洞都源自「文档说有、代码里没有」。
> 这篇是唯一带着未实现内容的文档，所以单独放在 `docs/design/` 下，
> **并且每一节都要标清自己是哪一档**。
>
> 未实现的现状：`PhysicalBinding(String table, List<PartitionKey>)` 仍是单表，
> `SqlBuilder` 一句 `JOIN` 都不生成，`FANOUT_RISK` 告警码一处都产生不出来。

---

## 0. 这份设计要解决什么

调用方今天问不出这类问题：

- 「各商家等级的成交额」—— 等级在维表里，模型只能绑一张表
- 「带 business 标签的订单成交额」—— 标签是一对多，关联就重复计数

而更根本的缺口是：**模型说不出「一行代表什么」**。没有这个，
join 的正确性、预聚合的可用性、去重计数的语义全都无从判定。

---

## 1. 地基：grain（粒度）—— ✅ 已实现

<a id="grain"></a>

模型声明它的**粒度** —— 哪几个字段唯一确定一行：

```jsonc
{
  "name": "hotel_trade",
  "grain": ["mobile"]
}
```

**放在模型层而不是 `physical` 里**，用**字段名**而不是物理列名。写这一节时
本来画的是后者，实现时改了 —— 因为它是**建模声明不是存储细节**：
物理表换绑之后「一行代表一笔订单」这句话依然成立。

由此还得到一个和 `physical` / `rowFilter` 相反的结论：**grain 出现在
`GetModel` 的响应里**。它不泄漏任何物理信息（用的是字段名），
而调用方需要它才说得清 `countDistinct` 里「一个」是什么。

> [§4 多物理绑定](#multi-binding)会让每个绑定各带一个 grain（明细 vs 预聚合）。
> 那时模型层的 grain 是「最细的那个」，绑定层的是「这张表提供到哪一档」。

粒度不是注释，是**可执行的断言**。有了它，三件今天说不出的事有了答案：

| 问题 | 靠 grain 回答 |
|---|---|
| 这个 join 会不会重复计数 | join 键是否覆盖目标表的 grain（见 [§3.2](#cardinality)） |
| 这张预聚合表能不能用 | 请求的分组键是否是该表 grain 的子集（见 [§5](#multi-binding)） |
| `countDistinct` 到底在数什么 | grain 就是「一个」的定义 |

### grain 必须被验证，不能只被声明

这个仓库为「声明了没人执行」付过太多次代价（[§6 第五到第十五轮](../../HANDOFF.md)）。
grain 是新增的**声明**，所以它必须同时新增**验证**：

```sql
SELECT <grain>, COUNT(*) FROM <table> GROUP BY <grain> HAVING COUNT(*) > 1
-- 必须返回空集
```

写成 `GROUP BY ... HAVING` 而不是 `COUNT(*) = COUNT(DISTINCT ...)`：后者的
多列写法是方言差异（MySQL `COUNT(DISTINCT a,b)`、Postgres 要行构造器），
前者两个引擎逐字相同，**而且失败时能指出是哪几行撞了**。

放进执行用例，两个引擎都跑。**声明错的 grain 比没有 grain 更危险** ——
它会让扇出判定、预聚合选择一起错，而且错得静默。

> 参考的那套语义层里 CTE 有个 `aggrList` 手工声明粒度，文档里写
> 「如果 aggrList 写错（比如漏了分区字段），生成的 SQL 会慢甚至错」。
> **既然知道会错，就该测出来**，而不是写进注意事项。

---

## 2. 关系：relations —— ✅ 已实现

<a id="relations"></a>

```jsonc
"physical": {
  "table": "hotel_trade", "alias": "t",
  "grain": ["mobile"],
  "relations": [{
    "name": "seller",
    "table": "dim_seller", "alias": "s",
    "grain": ["seller_id"],
    "on": { "local": ["seller_id"], "foreign": ["seller_id"] },
    "kind": "left"
  }]
}
```

字段声明自己属于哪个关系：

```jsonc
{ "name": "seller_tier", "kind": "dimension", "type": "string", "from": "seller" }
```

**落地时多出两件当初没想到的：**

1. **列限定的判据是「模型有没有声明关系」，不是「这次查询用没用到」。**
   `dim_seller` 里也有 `seller_id`，未限定的引用<b>是有歧义的</b> ——
   而歧义与否取决于目标表的列清单，那是生成器看不到的东西。
   代价是那个模型的 SQL 形状整体变了，所以关系放在<b>单独的 fixture</b>
   （`hotel_trade_rel`）上，`hotel_trade` 一个字节不动。
2. **`kind` 允许读成 null**，交给 lint 报 `MODEL_RELATION_KIND_MISSING`。
   一开始在构造器里 `requireNonNull`，结果整份文档读不出来、退化成一条
   `MODEL_UNPARSEABLE` —— 模型作者看不出问题在哪。
   而 `SqlBuilder` 那一侧遇到 null <b>拒绝生成</b>，不替他挑一个。
   （这处 Java/Python 分歧是跨语言 lint 用例抓到的。）

**join 消除也在这一阶段落地了**：模型声明三条关系、查询一条都没碰时，
生成的 SQL 里一个 `JOIN` 都没有。对 toOne 这是性能，对 toMany 这是<b>正确性</b>。

### 2.1 为什么 `on` 是字段名对，不是 SQL 片段

<a id="on-shape"></a>

最初的设计是 `"on": { "bindings": { "mysql": "t.seller_id = s.seller_id", ... } }` ——
和 [`expr.bindings`](../dialect.md#computed) 同构的逐方言不透明片段。**放弃了**，理由三条：

| | 不透明 SQL 片段 | 字段名对 |
|---|---|---|
| 可验证 | 验不了。引用的字段存不存在、类型对不对，全靠运行期报错 | lint 期就能查字段存在、类型匹配 |
| 可移植 | 每个方言写一遍，漏一个就装不上 | 一份声明，三个方言都能生成 |
| 可推导 | 推不出 cardinality —— 那就只能手工声明 | 见下一节 |

`expr.bindings` 存在的理由是「有些计算没有跨引擎形式」。**join 条件不属于那一类** ——
「A 表这几个字段等于 B 表这几个字段」在三个引擎里是同一件事。
真需要函数转换（`CAST`、`COALESCE`）时，用计算字段先把两边整形，
而不是把整个 `ON` 变成一段黑盒。

### 2.2 cardinality 不声明，从 grain 推导

<a id="cardinality"></a>

**这是这份设计里最重要的一条。**

| 关系 | 目标 grain | join 键 | 推导 |
|---|---|---|---|
| `dim_seller` | `{seller_id}` | `{seller_id}` | 键 ⊇ grain → **toOne** |
| `trade_tag` | `{mobile, tag}` | `{mobile}` | 键 ⊊ grain → **toMany** |

手工声明的 `cardinality` **写错了没人知道** —— 它会是下一个「声明了没人执行」。
从 grain 推导则是：

- **可验证的**：grain 本身有执行用例守着（[§1](#grain)）
- **不可能不一致的**：没有第二处声明可以漂移

### 2.3 `kind` 必须显式

`inner` 会**丢行**。维表不全（迟到维度、参照完整性缺口）时，
`inner join` 让事实静默消失 —— 这正是本协议最在意的那类错误。
所以 `kind` 没有默认值，模型作者必须显式选一个，
而 fixture 里要有**故意不全的维表**把这个差别测出来。

---

## 3. 扇出：三态，不是二选一 —— ✅ 已实现

<a id="fanout"></a>

实测（两个引擎逐值相同）：

| | 不 join | toOne join | toMany join |
|---|---|---|---|
| `SUM(gmv)` | 7500.00 | 7500.00 ✓ | **11200.00** |
| 行数 | 10 | 10 | 14 |

按 toMany 侧维度分组之后：

```
tag        gmv       n
business   7500.00   10     ← 这一行是对的
late       3700.00    4     ← 这一行也是对的
```

**每一行单看都完全正确，错的只有「把它们加起来」** —— 而那正是前端最自然的动作
（图表总计、小计行）。所以结果不是*错的*，是**不可加的**（non-additive）。

这个区分决定了规则的形状：

| toMany 侧字段出现在 | 处理 | 依据 |
|---|---|---|
| **只在谓词里** | 改写成 `EXISTS` 半连接 | 实测：`SUM` 回到 7500。这是**翻译责任**，不该让调用方背 |
| **在投影里**（当分组键） | 正常 `JOIN` + `FANOUT_RISK` 告警 | 每行都对，但跨行求和无意义 |
| **都不出现** | **join 消除** | 对 toMany 这是正确性问题，不只是性能 |

**三态把「一定错」的情形全部通过改写消掉了**，剩下的只是「不可加」→ 告警足够。
`FANOUT_RISK` 这个空转很久的告警码，终于有了它唯一正确的用法。

**落地时补齐的一条**：还有第四种情形 —— 一对多关系只在谓词里，但被塞进了
`OR`（`city = '北京' OR tag = 'business'`）。那种条件<b>拆不出来</b>，
改写不成半连接，只能真的 join，于是会放大 → 也发告警。
「只处理顶层 AND」这条限制与 `SqlBuilder` 拆 WHERE / HAVING 的走法是同一条，
不是新增的约束。

**判定只有一处实现**（`meta/Fanout.java` + `validator/fanout.py`），
校验器与 SQL 生成器都读它 —— 与 `Clustering` 同一个理由。
这一点在 falsification 时立刻显出价值：把改写关掉，<b>一致性用例先于执行用例
变红</b>（`FANOUT_RISK @ /where` 冒了出来），因为两层是同一个判断。

实测的第四组数字：一对多关系只在谓词里且条件匹配多行时
（`tag IN ('business','late')`，订单 001 两个标签都有）——

| | 北京 | 合计 |
|---|---|---|
| `JOIN` | **3200.00** | **4900.00** |
| `EXISTS` 半连接 | 2000.00 | 3700.00 |

**3200 看着完全合理**，没有任何东西提示它错了。

---

## 4. 多物理绑定：预聚合选择

<a id="multi-binding"></a>

一个模型绑多张表 —— 明细一张，预聚合若干，各自声明 grain：

```jsonc
"bindings": [
  { "table": "hotel_trade",        "grain": ["mobile"] },
  { "table": "hotel_trade_city_1d", "grain": ["city", "order_time"] }
]
```

选表规则：**请求的分组键 ⊆ 某张表的 grain，就能用那张表**，取满足条件里最粗的。

这一层是**纯性能**，可以后置。但它必须建在 grain 上 —— 没有粒度声明就只能靠表名
猜哪张是预聚合表，那又是一个「按名字找洞」的形状。

---

## 5. LintModel：把已有的校验暴露成 API —— ✅ 已实现

<a id="lint-model"></a>

```protobuf
rpc LintModel (LintModelRequest) returns (LintModelResponse);
```

补的是一个**现存的不对称**：`Validate` 让调用方在提交查询前自检，
**模型作者却没有对应的东西** —— 今天 lint 只在服务端启动时跑，
模型写错要等部署才知道。

零新概念：`ModelLinter` 和 lint 一致性用例都已经在了，只是没有入口。
而做 [§2 关系](#relations) 时它立刻有用 —— 模型作者开始写复杂关系声明，
正需要一个「我写对了吗」。

**落地时多出一件当初没想到的**：请求传的是**原始 JSON 文档**而不是
`ModelSpec` 消息。因为 lint 必须看到作者写的那份文档 ——
`ModelSpecReader` 对十来种畸形写法是**直接抛异常**的（函数名拼错、
`fn` 与 `bindings` 同时出现），而那种文档**转不成 `ModelSpec`**，
在 proto 消息里根本表达不出来。

于是也就有了新的契约：**这个接口永不抛**。那些异常被转成
`MODEL_UNPARSEABLE` —— 异常适合启动期（进程起不来，运维立刻知道），
但这条路径的用户是模型作者，一个 500 对他毫无帮助。

完整说明见 [接口定义 · 控制面](../api.md#control-plane)。

---

## 6. annotations：挂载点，不是治理语义

<a id="annotations"></a>

```jsonc
{ "name": "city", "annotations": { "owner": "trade-team", "entity": "geo" } }
```

协议**不解释**它，只承诺三件事：原样携带、原样返回、**不进指纹**
（[`queryHash`](../api.md) 只覆盖语义段，治理元数据变了不该让缓存失效）。

> 参考的那套语义层把本体元数据编码进 `description` 的 `@key=value` 标签，
> 理由是「不改 schema、不加接口，纯加法」。这是个聪明的妥协，
> 但既然我们能改 schema，就该给一个**明确的挂载点**，
> 而不是让结构化数据寄生在一个自由文本字段里。

---

## 7. 控制面的边界

<a id="control-plane"></a>

参考文章里最有用的一条经验：

> 一开始我们做了语义层的上线管控，但是最后发现，**你根本 CR 不过来**，
> 最后不得不用工程端强制拦截校验 + 标准化清晰错误提示的方案去优化和兜底。

**先做审批流，撞墙，最后靠机器可校验的规则兜住。** 这条直接划出边界：
控制面里可移植、协议形状的是**校验契约**，不是**工作流**。

| 层 | 内容 | 判断 |
|---|---|---|
| 校验契约 | `LintModel`、`ModelSpec` schema | **进协议**。已经有了，只差入口 |
| 写入语义 | `PutModel`：幂等、乐观并发（version/etag）、写入前必过 lint、失败一次返回全部 violation | **可以进**，但只定义语义，不定义审批流与权限模型 |
| 治理平台 | 词根字典、本体审批、血缘、扫描任务、RAG 投影 | **不进**。组织特定 —— 换个公司词根分类和审批组全不一样 |

### 模型存储：一个接口，两个实现

写入意味着要有地方存。形状照 [`Dialect`](../dialect.md) 抄：**一个接口，多个实现**。

```java
interface ModelStore {
    Optional<StoredModel> get(String name);          // 带 version
    List<ModelSummary>    list();
    StoredModel           put(ModelSpec m, String expectedVersion);  // 乐观并发
    void                  delete(String name, String expectedVersion);
}
```

**两个实现：MySQL 与 PostgreSQL。** 不是为了「多支持一种数据库」——
理由和[两个执行引擎](../../HANDOFF.md)是同一条：

> 一个实现绿只证明「和自己一致」。

存储契约里有一堆容易各写各的地方：乐观并发用什么比较、JSON 列怎么存怎么读回来、
唯一约束冲突报什么、事务边界在哪。**两个实现跑同一套用例，才验得出契约本身是不是清楚的。**
本仓库已经有这两个引擎在 Docker 里，成本几乎为零。

> 模型是 spec 不是行，所以 GitOps（文件 + PR + CI 跑 lint）本来就成立，
> 而且是很多组织会选的路。`ModelStore` 不排斥它 —— 文件实现是第三个实现，
> 但它**不能替代**前两个：文件系统没有乐观并发，验不出契约里最容易出错的那部分。

### 控制面与数据面不该是同一个 service

| | 数据面 | 控制面 |
|---|---|---|
| 安全姿态 | tenant + actor + purpose、行级安全、只读 | 一次写入影响所有租户 |
| 变更频率 | 要稳定多年 | 建模概念还在演化 —— 这份设计本身就是证据 |
| 可用性耦合 | 控制面挂了，已加载模型照常服务查询；反过来不成立 | |
| API 克制 | [「每端点一方法，零重载」](../api.md) | 控制面天然方法多，混在一起会侵蚀这条 |

结论：`service SemanticControl` 独立于 `service QueryService`，
**共用同一份 `ModelSpec` 契约**，不同 proto service、不同部署单元。

### 顺序

**控制面的价值取决于模型契约有多厚。** 契约还说不出粒度和关系时，
控制面管的是一个表达力不足的模型，而且会跟着契约一起改好几轮。

所以：契约先厚（[§1](#grain)→[§2](#relations)→[§3](#fanout)→[§4](#multi-binding)），
控制面后接。唯一插队的是 [`LintModel`](#lint-model)。

---

## 8. 明确不做的

| 不做 | 理由 |
|---|---|
| 请求里带 join / 表名 / ON 条件 | 与[「JSON 路径只能在模型里」](../dialect.md#computed)同一条：字段一旦不可枚举，默认拒绝那层就没有挂靠点 |
| `${field}` 字符串模板 | 现有的 `expr`（`Fn` 闭集 + `bindings`）比字符串模板可验证得多 |
| 词根字典 / 本体分类 / 审批流 | 组织特定，见 [§7](#control-plane) |
| 派生 / 组合指标 | 值得做，但那是另一件事，不该和 join 混在一起 |
| 任意深度的关系链 | 先支持一跳。雪花（维表再关维表）等有真实需求再说 |

---

## 9. 未决问题

1. **关系链深度**：一跳够不够？多跳的 grain 推导要不要传递？
2. **`FANOUT_RISK` 是告警还是可配置为拒绝**？实测说告警够，但严格租户可能想拒。
3. **关系是否参与指纹**：模型改了关系声明，同一个请求的 `queryHash` 该不该变？
   （倾向不变 —— 指纹覆盖的是**请求**，不是模型版本。但那样缓存就得带模型版本。）
4. **`PutModel` 的并发模型**：etag 够不够，还是需要显式版本号 + 分支。

---

## 10. 分阶段

<a id="phases"></a>

| 阶段 | 内容 | 状态 |
|---|---|---|
| ① | [grain](#grain) 声明 + lint + **执行用例验证它真的是主键** | ✅ 已实现 |
| ①b | [`LintModel`](#lint-model) | ✅ 已实现 |
| ② | [relations](#relations) + 推导 cardinality + `FieldSpec.from` + JOIN 生成 | ✅ 已实现 |
| ③ | [扇出三态](#fanout) | ✅ 已实现 |
| ④ | [多物理绑定](#multi-binding) | 纯性能，可后置 |
| ⑤ | 控制面写入语义 | 依赖契约稳定 |

①②③ 合起来才叫「支持联表查询」。
