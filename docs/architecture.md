# 设计架构

> 相关：[数据模型](data-model.md) · [接口定义](api.md) · [取舍记录](tradeoffs.md)

## 一句话

**协议只有一个语义模型，但有多种线上表示。**所有校验、治理、审计都发生在
语义模型这一层；线上表示（JSON / protobuf / query string）各自用最自然的方式
编码同一棵树，进门第一件事就是转成语义模型。

## 分层

```mermaid
flowchart TB
    subgraph W["线上表示（binding）"]
        J["Canonical JSON<br/>{&quot;t&quot;,&quot;v&quot;} 显式标签"]
        P["protobuf<br/>oneof case 作判别式"]
        C["Query String<br/>schema 定型 + 溯源表"]
    end

    subgraph S["语义模型（AST）"]
        A["Query / Predicate / Projection / Literal<br/>Java: sealed interface + record<br/>Python: dataclass"]
    end

    subgraph V["校验（两趟）"]
        V1["① 结构趟<br/>能不能构造出合法 AST<br/>不需要模型元数据"]
        V2["② 语义趟<br/>字段/运算符/类型/上限<br/>需要模型元数据"]
    end

    subgraph G["治理"]
        G1["行级安全谓词<br/>始终 AND，不可跳过"]
        G2["资源上限<br/>min(request, model, tenant)"]
    end

    E["执行引擎 SPI"]

    J --> A
    P --> A
    C --> A
    A --> V1 --> V2 --> G1 --> G2 --> E
```

关键性质：**箭头是单向的。**语义模型不知道自己从哪种绑定来，校验器不知道
执行引擎是谁。加一种绑定不动校验器，换一个引擎不动协议。

## 两趟校验，以及为什么必须分开

| | 结构趟 | 语义趟 |
|---|---|---|
| 输入 | 线上表示 | 语义模型 AST |
| 依赖模型元数据 | 否 | 是 |
| 典型错误 | `PREDICATE_TYPE_MISSING`、`UNKNOWN_FIELD`、`BETWEEN_BOUND_MISSING` | `FIELD_NOT_FOUND`、`OP_NOT_ALLOWED_ON_FIELD`、`VALUE_TYPE_MISMATCH` |
| 实现 | `QueryReader` / `reader.py` | `QueryValidator` / `core.py` |

**结构趟一旦报错就不跑语义趟。**理由不是性能，是正确性：

结构趟失败意味着 AST 树可能是残缺的（某个子节点没能构造出来）。而 JSON Pointer
是由**遍历路径推导**的——树一残缺，路径就与原始请求对不上，报出来的位置反而
误导人。宁可少报，不可报错位置。

这条规则对用例设计有约束：一条用例不能同时期望结构错误和语义错误。
`conformance/cases.json` 里所有结构类用例都只有一条违规。

## JSON Pointer 为什么由路径推导

有三种做法：

1. 一遍扫描时就地报错 —— 读取器和校验器混在一起，无法分离关注点
2. 让 AST 节点携带自己的源位置 —— 领域模型被污染，`Predicate` 里多出一个
   和查询语义毫无关系的 `sourcePointer` 字段
3. **遍历时重建路径** ← 本实现的选择

第 3 种成立的前提是：**AST 树的形状与线上表示同构**。`select[2]` 在 AST 里
就是 `select` 列表的第 2 个元素，`and.operands[1].operands[0]` 也一样。
这个同构不是巧合，是设计出来的——协议刻意不做任何「JSON 里是一个样子、
内存里是另一个样子」的变形。

代价是每个递归函数多一个 `ptr` 参数。收益是领域模型干净，两个语言的实现
可以逐行对照。

## 跨语言一致性怎么保证

不靠「两边都按文档写」，靠一份可执行的共享断言：

```
conformance/
  model.hotel_trade.json      21 个字段（含 7 个计算字段）/ 1 个扩展运算符 / 4 项资源上限
  model.hotel_trade_mc.json   13 个字段 + MaxCompute 引擎画像（内联）
  model.hotel_trade_part.json 13 个字段 + 分区键声明
  model.hotel_visit.json       3 个字段 —— 日期抽取专用，见 docker/README
  model.hotel_trade_rel.json   8 个字段 + 3 条关系 —— 联表与扇出专用
  cases.json                  规范形式        80 条
  compact-cases.json          紧凑形式        29 条
  capability-cases.json       引擎能力三态     22 条
  partition-cases.json        分区裁剪约束     12 条
  hint-cases.json             执行提示白名单    12 条
  lint-cases.json             模型定义 lint    67 条
  hash-cases.json             规范形式与指纹    9 条
                                       合计  231 条
  execution-cases.json        执行           78 条 × 2 个引擎（仅 Java）
```

另有两处**不进用例但同样承重**的契约：

```
schema/     JSON Schema。两侧各自的校验器对全部 126 条查询的结构裁决，
            必须与各自读取器完全一致 —— 一边接受另一边拒绝就是漂移
engines/    引擎画像。由 Java 侧 Dialect 导出，有测试盯着别漂移
```

Java 与 Python 各自的测试都读这些文件，断言 `(code, target)` 集合完全相同；
紧凑绑定还额外断言**脱糖产出的规范形式逐字段相同**。
`scripts/test.sh` 依次跑两边。

验证时不满足于「两边各自跑绿」——把两个实现的逐条输出 dump 出来直接 diff，
确认逐字节一致。新增一条规则的流程是：先加用例（两边跑红），再各自修绿。

> 剩下的 1 个错误码 `OFFSET_EXCEEDS_MAX` 是**保留给执行引擎**的，校验器永远
> 不会产生它——协议用游标分页，请求里根本没有 offset 字段，深度限制只能在
> 引擎解码游标时执行。见 [接口定义 · 错误码表](api.md#错误码表)。

## 包与职责

### Java（`java/src/main/java/dev/sqp/`）

| 包 | 文件数 | 职责 | 依赖 |
|---|---|---|---|
| `model` | 23 | 语义模型：`Query`、`Predicate`、`Literal`、`Projection` 及枚举 | 无 |
| `meta` | 5 | 模型元数据：`ModelSpec`、`FieldSpec`、`Limits` | `model` |
| `json` | 3 | 规范形式读取、模型读取、JSON Pointer | `model`、`meta` |
| `validate` | 6 | 校验器、违规、错误码、错误类别 | `model`、`meta`、`json` |
| `compact` | 2 | 紧凑绑定解析：脱糖 + 溯源表 | `meta`、`validate` |
| `sql` | 5 | Dialect + SqlBuilder + MySQL/MaxCompute 参考实现 | `meta`、`model` |
| `api` | 15 | 服务接口、结果类型、参考实现 | 全部 |

`model` 不依赖任何其他包，也不依赖 Jackson——领域模型对序列化框架无感知。

### Python（`python/sqp/`）

| 模块 | 职责 |
|---|---|
| `validator/ast.py` | 语义模型，与 Java `model` 包结构同构 |
| `validator/spec.py` | 模型元数据，对应 Java `meta` |
| `validator/reader.py` | 规范形式 JSON 读取，对应 Java `json` |
| `validator/core.py` | 校验器，对应 Java `validate` |
| `validator/proto_adapter.py` | protobuf → AST，Java 侧无对应物（Java 走 JSON 绑定） |
| `validator/compact.py` | query string → 规范形式 + 溯源表，对应 Java `compact` |
| `server.py` | gRPC 参考服务端 |
| `validator/lint.py` | 模型定义 lint，对应 Java `meta/ModelLinter` |
| `gateway.py` | 紧凑绑定 HTTP 网关，仅标准库 |

Python 侧**没有** `sql` 的对应物：Dialect 是 Executor 内部的一层，不是协议的
一部分，因此不需要跨语言一致。

两个实现刻意保持结构同构：函数名、检查顺序、错误消息措辞都对齐。
这样任何一方的规则变更都能被逐行对照，而不是靠「应该差不多」来维系一致性。

## 不可绕过的管道

`ValidatingQueryService`（Java）与 `server.py` 的 `Submit`（Python）都把
四步钉死成一条直线：

```
校验  →  行级安全注入  →  成本闸门  →  执行
```

这个类存在的唯一意义是**把顺序钉死**。四步中的任何一步，如果留给每个调用点
自己去挂，就一定会有地方漏挂——而漏挂行级安全的后果是无声的越权：
查询正常返回，只是多了些不该看到的行。

行级安全是**声明式**的（`ModelSpec.rowFilter`），不是命令式钩子。区别在于：
漏配的是模型而不是调用点，而模型的数量比调用点少两个数量级，审计成本天差地别。

## 执行引擎在协议之外

`QueryExecutor` 是协议层与引擎层的唯一接缝。实现者拿到的 `Query` 已经是
**校验通过且已加固**的——不需要再做任何安全检查。

本仓库提供的 `EchoExecutor` 按 select 形状造出结构正确的列式结果，不连真实
数据库。它存在的意义是让端到端链路可测：结果的 schema 顺序、列数、与请求
select 的对应关系都是真的。
