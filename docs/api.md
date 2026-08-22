# 接口定义

> 相关：[数据模型](data-model.md) · [设计架构](architecture.md) · [示例](examples.md)

## gRPC 服务

本文覆盖 gRPC 绑定与 Java 接口。紧凑绑定（query string）的语法与 HTTP 网关
见 [紧凑绑定](compact-binding.md)。

定义在 `proto/sqp/v1/service.proto`。九个方法，每个只有一种形状。

```protobuf
service QueryService {
  rpc Submit      (SubmitRequest)      returns (QueryResponse);
  rpc Get         (GetRequest)         returns (QueryResponse);
  rpc Watch       (GetRequest)         returns (stream QueryResponse);
  rpc Cancel      (CancelRequest)      returns (QueryResponse);
  rpc Validate    (ValidateRequest)    returns (ValidateResponse);
  rpc Explain     (ValidateRequest)    returns (ExplainResponse);
  rpc ListModels  (ListModelsRequest)  returns (ListModelsResponse);
  rpc GetModel    (GetModelRequest)    returns (ModelSpec);
  rpc FieldValues (FieldValuesRequest) returns (FieldValuesResponse);
}
```

| 方法 | 用途 | 关键性质 |
|---|---|---|
| `Submit` | 提交查询 | 同步/异步共用同一个信封；校验失败时 **`violations` 一次给全部** |
| `Get` | 取状态与结果 | 与 Submit 返回同一类型 |
| `Watch` | 进度流 | 与 Submit 返回同一类型 |
| `Cancel` | 取消执行中的查询 | 运维底线，不是可选项 |
| `Validate` | 只校验不执行 | **一次返回全部问题**，不是首个 |
| `Explain` | 计划与成本预估 | 让前端在按钮上标「预计扫描 4.2 TB」。**估不出来时字段不设**，不返回 0 也不编一个 |
| `ListModels` / `GetModel` | 模型发现 | 返回值不含行级安全谓词 |
| `FieldValues` | 字段值检索 | 供筛选器做候选联想 |

## 控制面：SemanticControl

<a id="control-plane"></a>

```protobuf
service SemanticControl {
  rpc LintModel(LintModelRequest) returns (LintModelResponse);

  rpc CreateModel(CreateModelRequest) returns (ModelWriteResponse);
  rpc UpdateModel(UpdateModelRequest) returns (ModelWriteResponse);
  rpc DeleteModel(DeleteModelRequest) returns (DeleteModelResponse);
  rpc GetModelDefinition(GetModelDefinitionRequest) returns (ModelDefinition);
  rpc ListModelDefinitions(ListModelDefinitionsRequest)
      returns (ListModelDefinitionsResponse);
}
```

**与 `QueryService` 分开，不是洁癖：**

| | 数据面 | 控制面 |
|---|---|---|
| 安全姿态 | tenant + actor + purpose、行级安全、只读 | 一次写入影响所有租户 |
| 变更频率 | 要稳定多年 | 建模概念还在演化 |
| 可用性耦合 | 控制面挂了，已加载模型照常服务查询；反过来不成立 | |
| API 克制 | 「每端点一方法，零重载」 | 控制面天然方法多，混在一起会侵蚀这条 |

两者共用同一份 `ModelSpec` 契约，但**不同 service、不同部署单元**。
参考实现把它们挂在同一个进程上只是图省事。

### LintModel

补的是一个**现存的不对称**：`Validate` 让调用方在提交查询前自检，
而**模型作者没有对应的东西** —— lint 今天只在服务端启动时跑，
模型写错要等部署才知道。

```protobuf
message LintModelRequest { string model_json = 1; }
```

**传 JSON 文档而不是 `ModelSpec` 消息**，两条理由：

1. **lint 必须看到作者写的那份文档**，不是归一化之后的结果。`ModelSpec` 是
   `GetModel` 的输出投影 —— 而最有价值的那几条拒绝（函数名拼错、
   `fn` 与 `bindings` 同时出现、常量用了 date）在它里面**根本表达不出来**：
   那种文档转不成 `ModelSpec`。
2. `google.protobuf.Struct` 也不行：它的数值一律是 double，
   而 `limits.maxBytesScanned` 这类 int64 过一遍就不精确了 ——
   与「decimal 用字符串承载」是同一条理由。

**契约：永不抛。** 文档读不成 `ModelSpec` 时返回一条 `MODEL_UNPARSEABLE`，
而不是 500 —— 对写模型的人来说，500 毫无帮助。连 JSON 都不是的输入走同一条路。

> `Error.target` 在这里是**模型内路径**（`/fields/3/name`、`grain[0]`），
> 不是查询的 JSON Pointer。同一个字段，两种坐标系 —— 因为被指的东西不同。

HTTP 侧对应 `POST /api/lint-model`，请求体**就是模型定义文档本身**，
不是一个包着它的信封：模型作者手上有的就是那个 JSON 文件，让他再包一层没有意义。

### 写入：CreateModel / UpdateModel / DeleteModel

<a id="model-write"></a>

一句话就是全部：

> **写入前必过 lint，而且 lint 不过就一个字节都不落盘。**

「校验了」和「校验挡住了写入」是两件事，而且前者**看起来**就像后者 ——
一个先写后校验的实现同样会返回一串 violation。所以参考实现里每一条拒绝之后
都要再问一句存储里有没有东西。

协议**只定义写入语义，不定义审批流与权限模型** —— 后者组织特定。判据来自
一条实践经验：先做上线审批、撞墙（「你根本 CR 不过来」）、最后靠机器可校验的
规则兜住。可移植的是那些规则，不是流程。

#### 为什么是两个方法而不是一个 `PutModel`

与本页开头那张表里的「每端点一方法，零重载」同一条。`Create` 与 `Update` 的
失败模式完全不同（名字被占用 vs 版本过期），挤进一个方法靠
「`expected_version` 空不空」分岔，调用方就得先猜自己进了哪条路。

#### 版本号

```protobuf
message ModelDefinition {
  string name       = 1;
  string model_json = 2;   // 作者写的那份，逐字节
  string version    = 3;
  string updated_at = 4;
}
```

**调用方应当把它当成不透明的**：原样收、原样回，不解析、不自增。
服务端算下一个版本 —— 调用方算的话就绕开了并发检查。

不用内容散列的理由是 **ABA**：改成 B 又改回 A 之后散列回到原值，
一个拿着旧散列的写入会被**放行**。单调计数器没有这个形状。

**没有「无条件写入」这个选项。** `expected_version` 在 `Update` 与 `Delete`
上都是必需的，空了报 `MODEL_VERSION_REQUIRED`。无条件写入会在
「别人刚改过、你没看见」时静默生效，而本协议的核心主张就是宽松的默认值会
**无声地**失败。真要强制覆盖，先读一次拿当前版本 —— 那一步是显式的。

**也没有「内容相同就当没写」这条特例。** 版本冲突就是版本冲突。因为
「内容相同」不是一个可移植的概念 —— 空白、键序、`1.50` 与 `1.5` 算不算同一份
文档，取决于谁来比。要么引入一个跨语言的归一化定义（那是另一整套契约），
要么承认比不了。这里选后者。

#### 模型名的合法形态

`^[a-z][a-z0-9_]{0,63}$`。小写 ASCII 字母、数字、下划线，字母开头，最长 64。

这条规则来自一次实测。同一份写入在两个引擎上结果不同：

| 写入 | MySQL（`utf8mb4_0900_ai_ci`） | PostgreSQL（默认） |
|---|---|---|
| `trade` | 建了 | 建了 |
| `Trade` | **判为 `trade` 的重复** | 另一个模型 |
| `tràde` | **判为 `trade` 的重复** | 另一个模型 |
| `trade ` | 另一个模型 | 另一个模型 |

也就是说 `CreateModel("Trade")` 在一个存储上是版本冲突、在另一个上是新建，
**而两边都毫无异常**。「两个模型是不是同一个」不能由存储的排序规则决定。

修法不是去钉排序规则（那只是把决定权换个地方藏），而是**让歧义压根不合法** ——
名字里根本没有大写和重音，折叠与否就无从谈起。与 `kind` 不给默认值是同一条思路。

（参考实现**仍然**把 MySQL 那一列的排序规则钉成 `utf8mb4_0900_as_cs`。
规则保护新写入，排序规则保护存储自己的同一性概念：万一将来规则放宽，
存储的语义不该跟着**静默**改变。）

#### 存储契约

写入意味着要有地方存，所以有一个 `ModelStore` 接口和**两个实现**（MySQL 与
PostgreSQL）。理由和[两个执行引擎](../HANDOFF.md)是同一条：

> 一个实现绿只证明「和自己一致」。

动手前先在两个引擎上量了一遍，量出**六处分歧，其中四处两边都不报错**。
契约是照着这六处挑出来的：

| 探针 | MySQL | Postgres | 契约怎么堵 |
|---|---|---|---|
| JSON 列往返 | `1.50`→`1.5`、键重排 | `jsonb` 重排但保留 `1.50` | 文档存 `TEXT` |
| 名字同一性 | `Trade` 判为重复 | 是另一个模型 | 上面那条名字规则 |
| `ORDER BY name` | `ab_c` 在 `ab0c` 前 | 正好相反 | 列表在应用层排序 |
| `TIMESTAMP` | 默认到**秒** | 微秒 | DDL 写 `TIMESTAMP(6)` |
| `affectedRows` | `useAffectedRows=true` 时内容没变返回 0 | 恒为匹配行数 | 版本号每次必变 |
| `RETURNING` | 不支持 | 支持 | 新版本由应用层算 |

**可移植的子集大，是因为不可移植的部分被逐条挑出去了。** 顺着每个引擎最顺手的
写法写，两个实现会几乎没有共同点 —— 那样的话，接口就只是两段各写各的代码上面
糊的一层名字。

同一份用例清单打在三个实现上（两个引擎 + 一个内存实现）。内存实现**不能替代**
前两个：它没有真正的并发写入，而乐观并发恰恰是这个契约里最容易各写各的那部分。

HTTP 侧走 **`/api/model-definitions`**，与数据面的 `/api/models` **刻意分开** ——
那边返回的是投影（物理绑定、行过滤都摘掉了），这边是作者写的原文。
同一个 URL 上放两个资源，迟早有人把 `GET` 到的东西 `PUT` 回来，
而那会安静地丢掉整段 `physical`。

| | |
|---|---|
| `GET /api/model-definitions` | 列表，不带文档 |
| `GET /api/model-definitions/{name}` | 原文 + 版本 |
| `POST /api/model-definitions` | 新建，请求体**就是模型文档本身** |
| `PUT /api/model-definitions/{name}` | 覆盖，版本走 `If-Match` |
| `DELETE /api/model-definitions/{name}` | 删除，版本走 `If-Match` |

版本号走 **`If-Match`**：HTTP 里这件事本来就有标准写法，自己在 body 里再发明一个字段没有理由。缺了这个头就是 `MODEL_VERSION_REQUIRED`。

---

### Validate 与 Explain 不是可选品

BI 前端需要在用户点「运行」**之前**就能说出这个查询会扫多少数据。
没有这两个方法，前端要么盲目提交，要么自己重新实现一遍成本估算——
后者必然算错，因为它看不到引擎的统计信息。

## 统一信封

`Submit`、`Get`、`Watch`、`Cancel` 全部返回 `QueryResponse`：

```protobuf
message QueryResponse {
  string           query_id   = 1;
  string           query_hash = 2;   // 规范形式的确定性指纹
  QueryStatus      status     = 3;   // RUNNING | SUCCEEDED | FAILED | CANCELED
  QueryResult      result     = 4;   // status = SUCCEEDED 时存在
  QueryStats       stats      = 5;
  repeated Warning warnings   = 6;
  Error            error      = 7;   // 头条错误，status = FAILED 时存在
  repeated Error   violations = 8;   // 校验失败时的【全部】问题
  optional string  model_version = 9;// 按哪一版模型算的，见下
}
```

### error 与 violations

**「一次报全部问题」是本协议的不变量之一，而这个信封曾经装不下第二条。**

`ValidateResponse.violations` 早就是 `repeated`，`QueryResponse` 却只有单数的
`error`。两个参考实现其实都已经把全部问题算出来了 —— 是信封装不下，
各自取了 `[0]`。于是直接 `Submit` 的调用方只能修一个、重提、再撞下一个，
正是本协议在别处反复批评的那种挤牙膏。

现在是两个字段并存，各有各的用途：

| 字段 | 什么时候有 | 用途 |
|---|---|---|
| `error` | 任何 `FAILED` | 头条。引擎故障（超时、SQL 被拒、连不上）天然只有一条 |
| `violations` | 仅校验失败 | 全部问题，逐条带 JSON Pointer，前端可同时高亮多个控件 |

**不变量：`violations` 非空时，`error` 必须等于 `violations[0]`。**
Java 侧由 `QueryResponse` 的构造器强制，写不一致直接抛 —— 非法状态不可表示。

> 为什么加字段而不是把 `error` 改成 `repeated`：老客户端只读 `error`，
> 加字段不破坏它们；而且「查询写错了 5 处」与「集群挂了」不该被压成同一种形状，
> 前者要逐条改，后者只能重试。

gRPC 的 trailing metadata 仍然是**单数**的（见下面「gRPC 的取舍」）——
它是给网关按类别路由用的，不是给人读的。

### stats.bytesScanned：不知道就说不知道

```protobuf
message QueryStats {
  int64          row_count     = 1;
  bool           truncated     = 2;
  TruncatedBy    truncated_by  = 3;
  string         next_cursor   = 4;
  optional int64 bytes_scanned = 5;   // 不设 = 不知道，不是 0
  int64          elapsed_ms    = 6;   // 实测，所以不可空
}
```

`optional` 不是装饰：没有它，proto3 标量的默认值不上线，
「扫了 0 字节」与「不知道扫了多少」在 wire 上就是同一个东西。

**这个字段此前恒为 0**，没有任何执行器真的量过。后果不是「少一个指标」，
是一整条治理链默默失效：

| 环节 | 状态 |
|---|---|
| `options.maxBytesScanned` / `limits.maxBytesScanned` | 只在**校验期**互相比较（请求预算不得超过模型天花板）|
| 事后闸门「扫超了就停」 | 需要读 `bytes_scanned`，而它恒为 0 → **一律放行** |
| `TRUNCATED_BY_BYTE_BUDGET` | 于是**一处都产生不出来** —— 说不出扫了多少，就没法说「因为扫超了才停」 |

现在最后一条是**连贯地**不可达而不是悄悄不可达：
`truncated_by = BYTE_BUDGET` 而 `bytes_scanned` 未设，Java 侧直接拒绝构造。

> 协议在别处的态度一贯是三态而不是二态 —— 能力的
> native / emulated / unsupported、decimal 标度的「说不清」是 `null` 而不是 `0`。
> 这里也该是。**说不知道，好过报一个会被当真的 0。**

调用方用 `options.wait_ms` 声明愿意同步等多久：

- 在此期间查完 → `SUCCEEDED`，`result` 内联，一次往返结束
- 没查完 → `RUNNING`，转 `Get` 轮询或 `Watch` 订阅

**两条路径的响应结构完全一致**，客户端只有一套解析逻辑，快查询只是永远走不到
轮询分支而已。

对比反面做法：设一个布尔开关切换引擎，然后返回值的含义整个变掉——原本装数据的
字段变成空的，转而去看另外两个字段。同一个方法签名下藏着两种语义，
调用方无从防御。

### query_hash

规范形式经确定性序列化后的哈希，**只覆盖语义段**（`context` 与 `options`
不参与，因为它们不改变结果）。三个用途：

- 结果缓存键
- 并发重复查询合并（同一 hash 的并发请求复用同一次执行）
- 审计时快速判定「这两次查询是不是同一个」

有测试验证：改 `purpose` 和 `wait_ms` 后 hash 不变。

**「确定性序列化」指的是规范形式 writer 的输出**，不是某个实现的内部表示。
契约钉在 `conformance/hash-cases.json` 里，两个语言各自跑，且三个字段
（`canonical` / `semanticCanonical` / `queryHash`）都能用 `sha256sum` 手工复核：

```
$ printf '%s' '{"model":"hotel_trade","select":[{"kind":"dimension","field":"city","as":"city"}]}' \
    | shasum -a 256 | cut -c1-16
eb13780f269471dd
```

> **这一条曾经是假的。** Java 侧算的是 Java record 的 `toString()` 拼接，
> Python 侧算的是 protobuf 字节 —— 字段名、`sha256:` 前缀都一样，值永远对不上。
> 而它是拿来做结果缓存与幂等键的：跨实现不一致意味着缓存永远不命中；
> 更糟的是给某个 record 改个字段名，全世界的指纹就都变了，
> 幂等键跟着变意味着一次重构会让重试重新执行。

## Java 接口

### QueryService —— 六方法零重载

`java/src/main/java/dev/sqp/api/QueryService.java`

```java
public interface QueryService {
    QueryResponse submit(SubmitRequest request);
    QueryResponse get(String queryId);
    void          watch(String queryId, Consumer<QueryResponse> onUpdate);
    QueryResponse cancel(String queryId);
    ValidationResult validate(Query query);
    ExplainResult    explain(Query query);
}
```

零重载是刻意的。反面教材有两类，都出现在真实的生产接口里：

- **语义不明的重载** —— 两个方法签名完全相同、Javadoc 全空，调用方只能自己
  造一个 `int methodType` 参数去分发
- **组合爆炸的重载** —— 每多一个正交维度（是否 debug、是否分组、指定哪个库）
  就重载一轮，单个接口膨胀到 9 个乃至 20 个方法

本接口把那些正交维度全部收进 `Query` 的字段里。**加能力靠加字段，签名保持
稳定**——这正是参数对象化的全部意义。

### ModelCatalog —— 单独的接口

```java
public interface ModelCatalog {
    List<ModelSpec>   listModels();
    Optional<ModelSpec> getModel(String name);
    List<String>      fieldValues(String model, String field, String prefix, int limit);
}
```

与 `QueryService` 分开，因为它们是不同的关注点：一个是执行，一个是发现。
合并成一个大接口，是「单接口 20 个方法」的起点。

### QueryExecutor —— 协议与引擎的唯一接缝

```java
public interface QueryExecutor {
    QueryResponse execute(Query query, ModelSpec model, String queryId);
}
```

实现者拿到的 `Query` 已经是**校验通过且已注入行级安全谓词**的，不需要再做
任何安全检查。

### ValidatingQueryService —— 把顺序钉死

参考实现，把四步串成一条不可绕过的直线：

```
校验  →  行级安全注入  →  成本闸门  →  执行
```

配套的 `RowFilterProvider` 按 actor 解析出该主体可见的行范围：

```java
public interface RowFilterProvider {
    Predicate forActor(ModelSpec model, String actor);
}
```

## 错误模型

```protobuf
message Error {
  string        code      = 1;   // 稳定枚举，只增不改
  ErrorCategory category  = 2;
  string        message   = 3;   // 面向人，可能变化
  string        target    = 4;   // JSON Pointer，例如 "/select/2/measure"
  bool          retryable = 5;
  string        trace_id  = 6;
}
```

四个字段各司其职，缺一个调用方就得靠猜：

| 字段 | 回答的问题 |
|---|---|
| `category` | 路由：参数错？无权限？超限？还是集群故障 |
| `code` | 分支：稳定枚举，可以写 `if` |
| `target` | 定位：前端可直接高亮出错的那个筛选条件 |
| `retryable` | 决策：该不该重试 |

只有一个 `isSuccess()` 布尔的接口，会让所有调用方退化成同一种写法：出错就
返回 null，把「参数写错了」和「集群挂了」压成一种情况——前者重试一万次也没用，
后者重试一次就好。

### target 值得单独说

用 JSON Pointer 精确指向出错的请求节点，实现成本极低，却几乎没人做。它把
「报错」从一段文字变成了可交互的东西——前端拿到 `/select/2/measure` 就能把
第三个指标选择器标红，而不是弹一个用户看不懂的字符串。

有专门用例验证深层嵌套下的指针准确性：

```
/where/operands/1/operands/1/type
```

### 类别映射

| category | HTTP | gRPC | 默认 retryable |
|---|---|---|---|
| `INVALID_REQUEST` | 400 | `INVALID_ARGUMENT` | 否 |
| `PERMISSION_DENIED` | 403 | `PERMISSION_DENIED` | 否 |
| `RESOURCE_EXHAUSTED` | 429 | `RESOURCE_EXHAUSTED` | 是 |
| `CONFLICT` | 409 | `ABORTED` | 是 |
| `TIMEOUT` | 504 | `DEADLINE_EXCEEDED` | 是 |
| `UNAVAILABLE` | 503 | `UNAVAILABLE` | 是 |
| `INTERNAL` | 500 | `INTERNAL` | 否 |

### gRPC 的一处取舍

**gRPC 在 status 非 OK 时会丢弃响应体**，而错误信封（含 JSON Pointer 的
`target`）恰恰在响应体里。HTTP 允许 4xx 带 body，gRPC 不允许。

取法：**信封承载业务结果，gRPC status 只留给传输层故障**。同时把关键信息
写进 trailing metadata，让网关和监控无需解析 body 也能按类别路由与告警：

```
sqp-error-code       OP_NOT_ALLOWED_ON_FIELD
sqp-error-category   INVALID_REQUEST
sqp-error-target     /where/type
sqp-error-retryable  0
sqp-grpc-equivalent  INVALID_ARGUMENT
```

客户端读 `response.error`；基础设施读 metadata。两边都不用猜。

### 缓存键是 `(queryHash, modelVersion)`，不是 `queryHash`

<a id="cache-key"></a>

`queryHash` 覆盖的是**请求**。模型改了关系声明、换了物理绑定、加了行过滤，
同一个请求还是同一个请求 —— 指纹不变，而**结果会变**。
于是只按 `queryHash` 分键的缓存，在模型改完之后照样命中旧结果。

**指纹不跟着模型走是刻意的。** 让它跟着走，等于每次改模型都把全部审计记录里的
指纹作废，而那些指纹的用途正是「这两次查询是不是同一个」。所以另给一个字段。

```jsonc
{ "queryHash": "sha256:04c1a017...", "modelVersion": "2" }
```

**`modelVersion` 可空，而且空是有意义的**：模型从文件加载的部署给不出版本，
那时它**不存在**（proto 里是 `optional`，不是空串），意思是
「这个部署说不出模型是哪一版」—— 于是**不能**按模型版本分键。

编一个（`""`、`"1"`、文件 mtime）会让缓存以为自己是安全的。
与 `bytesScanned` 恒为 0、`estimatedBytesScanned` 恒为 4.2 GB 是同一类谎：
**一个看着像答案的非答案，比一个明说「不知道」危险得多。**

`ExplainResponse` 也带这一对 —— 否则「先 explain 看看贵不贵、再决定跑不跑」
这条路上，前半段查不了缓存，而那正是 explain 存在的场景。

### 一次请求只看见一个版本的模型

<a id="snapshot"></a>

模型会变（控制面随时可能改），而一条查询要**校验一次、取模型执行一次、
报告一次**。中间任何一次拿到不同的快照，这条查询就是
**按 A 校验、按 B 执行**的 —— 校验说「这个字段可过滤」，
执行时那个字段已经换了物理列。SQL 合法、执行成功、结果不对，没有任何东西报错。

**这条约束谁**：任何模型能在运行期改变的实现 —— 也就是接了控制面存储、
或者做热加载的那些。模型在启动时加载一次、之后不变的实现<b>天然满足它</b>
（Python 参考实现就是这一类，所以那边的注册表至今是可变的，
并在代码里写清了什么时候必须改）。

做法是两层，缺一不可：

1. **模型注册表不可变** —— 拿到手的那一份不会在脚下变
2. **一次请求只取一次快照**，然后一路传下去

只做第一层不够：每次都现取一份不可变快照，两次取到的仍然可以是不同的两份。

> 这条<b>接口本身强制不了</b>，只能由用例守着。参考实现里那个
> 「每次调用返回不同快照」的测试替身就是干这个的：谁多取一次，谁就红。

---

## warnings

与 error 并存，承载「能用但需要知道」的一类状态：

| code | 场景 |
|---|---|
| `CAPABILITY_EMULATED` | 引擎不原生支持该能力，但能等价模拟 |
| `ROW_FILTER_APPLIED` | 行级安全过滤已生效 |
| `RESULT_TRUNCATED` | 结果被截断 |
| `MEASURE_DEPRECATED` | 指标已废弃 |
| `ENGINE_FALLBACK` | 回退到了慢引擎 |
| `FANOUT_RISK` | 多事实表关联可能导致重复计数 |

这个通道的价值在于，它让「能用但有问题」这一大类状态有地方可说——
否则它们要么被静默吞掉，要么被迫升级成错误。

## 错误码表

56 个稳定错误码（含 14 个模型 lint 码），55 个被一致性套件覆盖。

### 请求级

| code | target 示例 | 触发条件 |
|---|---|---|
| `MODEL_NOT_FOUND` | `/model` | 模型名未注册 |
| `CONTEXT_REQUIRED` | `/context/actor` | tenant / actor / purpose 任一缺失 |
| `SELECT_EMPTY` | `/select` | select 为空或缺失 |
| `ALIAS_EMPTY` | `/select/0/as` | 显式写了 `"as": ""`。省略 `as` 会继承字段名，所以空别名只能是手写的。MySQL 给出一个无名列，**Postgres 直接报错** —— 不拦就等于放行一条「一个引擎跑得通、另一个跑不通」的查询 |
| `DUPLICATE_ALIAS` | `/select/1/as` | 输出列别名重复 |
| `ORDER_BY_REF_UNKNOWN` | `/orderBy/0/ref` | ref 不匹配任何 select 别名 |
| `LIMIT_EXCEEDS_MAX` | `/page/limit` | 超过 `model.limits.maxSize` |
| `OPTIONS_EXCEED_CEILING` | `/options/timeoutMs` | options 试图放宽而非收窄上限 |
| `UNKNOWN_FIELD` | `/limitt` | 严格模式：出现未知键 |
| `OFFSET_EXCEEDS_MAX` | — | **保留给执行引擎**，校验器不产生（见下） |

### 投影

| code | target 示例 | 触发条件 |
|---|---|---|
| `FIELD_NOT_FOUND` | `/select/0/field` | 字段不在模型中 |
| `FIELD_NOT_SELECTABLE` | `/select/0/field` | `selectable = false` |
| `KIND_MISMATCH` | `/select/0/field` | 用维度投影引用了指标，或反之 |
| `FIELD_NOT_GROUPABLE` | `/select/0/field` | 维度 `groupable = false`。**投影一个维度就是按它分组**，协议里没有不聚合的模式 |
| `AGG_NOT_ALLOWED` | `/select/0/agg` | 聚合不在 `allowedAggs` 白名单 |
| `GRANULARITY_ON_NON_TEMPORAL` | `/select/0/granularity` | 对非时间字段指定粒度 |
| `DATE_PART_ON_NON_TEMPORAL` | `/select/0/datePart` | 对非时间字段抽取时间分量 |
| `DATE_PART_WITH_GRANULARITY` | `/select/0/datePart` | 同一投影上既截断又抽取。二者互斥，**不替调用方挑一个** —— 返回的类型都不一样 |
| `DATE_PART_REQUIRES_TIMESTAMP` | `/select/0/datePart` | `hourOfDay` 打在 `date` 字段上。放行的话每一行都落进 0 点那个桶，图画得出来，全部堆在第一根柱子上 |
| `PROJECTION_KIND_MISSING` | `/select/0/kind` | kind 既非 dimension 也非 measure |

### 谓词

| code | target 示例 | 触发条件 |
|---|---|---|
| `PREDICATE_TYPE_MISSING` | `/where/type` | 谓词节点没有 type |
| `PREDICATE_TYPE_UNKNOWN` | `/where/type` | type 不在核心集且不以 `x:` 开头 |
| `FIELD_NOT_FILTERABLE` | `/where/field` | `filterable = false` |
| `OP_NOT_ALLOWED_ON_FIELD` | `/where/type` | **默认拒绝**：运算符不在 `allowedOps` |
| `VALUE_TYPE_MISMATCH` | `/where/value` | 字面量类型与字段类型不相容 |
| `IN_LIST_EMPTY` | `/where/values` | in / notIn 没有任何值 |
| `BETWEEN_BOUND_MISSING` | `/where/upper` | 边界键缺失（用 null 声明无界） |
| `BETWEEN_BOTH_UNBOUNDED` | `/where` | 两侧都无界，那不是一个条件 |
| `NOT_MISSING_OPERAND` | `/where/operand` | not 没有操作数 |
| `LIKE_ESCAPE_REQUIRED` | `/where/escape` | like 未显式提供转义字符 |
| `DIMENSION_NOT_IN_GROUP_BY` | `/where/operands/0/field` | 聚合之后求值的条件引用了非分组键的维度。典型是 OR 跨层：`city = '北京' OR SUM(gmv) >= 500` —— OR 拆不开两层，整个条件只能在聚合后求值，而那时 `city` 已经不存在了 |
| `RELATIVE_TZ_REQUIRED` | `/where/value/tz` | 相对时间字面量缺时区 |
| `LITERAL_MALFORMED` | `/where/value/t` | 字面量缺类型标签或缺值 |

### 值域与时间语义

| code | target 示例 | 触发条件 |
|---|---|---|
| `ENUM_VALUE_UNKNOWN` | `/select/0/granularity` | 枚举字段出现未定义取值。**绝不静默丢弃** |
| `DURATION_MALFORMED` | `/where/value/v` | 不是合法的 ISO-8601 duration |
| `ANCHOR_UNKNOWN` | `/where/value/anchor` | 相对时间锚点不在封闭集合内 |
| `TIMEZONE_UNKNOWN` | `/where/value/tz` | 不是有效的 IANA 时区名 |

求值算法、钳位规则、除零约定见 [语义细则](semantics.md)。

### 控制面写入

这一组由 `CreateModel` / `UpdateModel` / `DeleteModel` 产生，
不是查询错误也不是 lint 错误 —— 它们描述的是**写入这一步**的结果。
语义见 [写入](#model-write)。

| code | category | 触发条件 |
|---|---|---|
| `MODEL_ALREADY_EXISTS` | `INVALID_REQUEST` | `CreateModel` 的名字已被占用。改已有的模型走 `UpdateModel` |
| `MODEL_NOT_FOUND` | `INVALID_REQUEST` | 改/删一个不存在的模型 |
| `MODEL_NAME_MISMATCH` | `INVALID_REQUEST` | `UpdateModel` 指定的名字与文档里的 `name` 不一致。不拦的话，一份被改了名的文档会去**覆盖另一个模型** —— 只要那个模型的版本号碰巧对得上 |
| `MODEL_VERSION_REQUIRED` | `INVALID_REQUEST` | 改/删没带版本号。**没有「无条件写入」这个选项**是刻意的 |
| `MODEL_VERSION_CONFLICT` | `CONFLICT` | 存储里的版本不是你带来的那个。**可重试** —— 但正确的重试是「重读、合并、再写」，不是原样重发 |

### 执行提示

| code | target 示例 | 触发条件 |
|---|---|---|
| `HINT_NOT_DECLARED` | `/options/hints/odps.sql.mapper.split.size` | 未在引擎画像中声明。**默认拒绝** |
| `HINT_TYPE_MISMATCH` | `/options/hints/splitSize` | 值类型与声明不符 |
| `HINT_OUT_OF_RANGE` | `/options/hints/priority` | 超出 min/max 或不在封闭取值内 |

详见 [方言适配 · 执行提示](dialect.md#hints)。

### 物理绑定

| code | target 示例 | 触发条件 |
|---|---|---|
| `PARTITION_FILTER_REQUIRED` | `/where` | 模型声明了必需分区键，但查询没有能裁剪它的谓词。判定规则见 [方言适配](dialect.md#覆盖的判定) |

### 引擎能力

| code | target 示例 | 触发条件 |
|---|---|---|
| `CAPABILITY_NOT_SUPPORTED` | `/select/0/fill` | 引擎不支持该查询特性（含未声明 = 默认拒绝） |

配套的告警码见下方 [warnings](#warnings)。详见 [方言适配](dialect.md)。

### 紧凑绑定

仅在 query string 绑定下产生。target 是**紧凑参数名**而非 JSON Pointer，
详见 [紧凑绑定](compact-binding.md#报错指向用户实际写的东西)。

| code | target 示例 | 触发条件 |
|---|---|---|
| `COMPACT_SYNTAX_ERROR` | `seller_id` | 词法或格式错误 |
| `COMPACT_UNSUPPORTED` | `geo_point.op` | 语法正确，但该能力只能用规范形式表达 |
| `COMPACT_UNKNOWN_MODIFIER` | `city.xyz` | 严格模式：未知修饰符 |

### 扩展运算符

| code | target 示例 | 触发条件 |
|---|---|---|
| `EXTENSION_OP_UNDECLARED` | `/where/type` | `x:` 运算符未在模型中声明 |
| `EXTENSION_ARITY_MISMATCH` | `/where/args` | 参数个数与声明的 arity 不符 |
| `RESERVED_OP_NAME` | `/where/type` | 中和性运算符名，扩展命名空间也禁止 |

### 模型定义 lint

这一组**不是查询错误** —— 它们在模型加载期产生，target 是模型内路径而非
查询的 JSON Pointer。详见 [数据模型](data-model.md) 与 `conformance/lint-cases.json`。

| code | 触发条件 |
|---|---|
| `MODEL_PARTITION_FIELD_UNUSABLE` | **必需分区键指向不可过滤、或无可裁剪运算符的字段** —— 该模型每次查询都会被拒 |
| `MODEL_PARTITION_FIELD_UNKNOWN` | 分区键引用了不存在的字段 |
| `MODEL_RELATION_INCOMPLETE` | 关系缺了名字、目标表或连接列对 |
| `MODEL_RELATION_KIND_MISSING` | 关系没声明 `kind`。**没有默认值是刻意的** —— `inner` 与 `left` 的差别是会不会静默丢行 |
| `MODEL_RELATION_DUPLICATE_NAME` | 两条关系重名，`field.from` 靠名字指过去就指不准 |
| `MODEL_RELATION_LOCAL_UNKNOWN` | 连接键指向一个模型里不存在的字段 |
| `MODEL_FIELD_FROM_UNKNOWN` | 字段声明来自一条不存在的关系 |
| `MODEL_UNPARSEABLE` | 模型文档根本读不成一个 `ModelSpec`（函数名拼错、`fn` 与 `bindings` 同时出现、常量用了 date）。读取器对这些是**直接抛**的 —— 那适合启动期，但 `LintModel` 面对的是模型作者，**接口必须永不抛** |
| `MODEL_GRAIN_FIELD_UNKNOWN` | `grain` 指向一个模型里不存在的字段。粒度是关系推导、预聚合选择、`countDistinct` 语义的共同地基，指错等于地基是空的 |
| `MODEL_GRAIN_NOT_A_DIMENSION` | `grain` 里放了指标。指标是被聚合的量，不是行的标识 |
| `MODEL_GRAIN_DUPLICATE_FIELD` | 同一字段在 `grain` 里出现两次 |
| `MODEL_DUPLICATE_FIELD` | 字段名重复 |
| `MODEL_AGG_ON_DIMENSION` | 维度声明了 allowedAggs / defaultAgg |
| `MODEL_GROUPABLE_MEASURE` | 指标被标为 groupable |
| `MODEL_MEASURE_NOT_AGGREGATABLE` | 指标可选但没声明任何聚合，永远投影不出来 |
| `MODEL_DEFAULT_AGG_NOT_ALLOWED` | defaultAgg 不在 allowedAggs 内 |
| `MODEL_TEMPORAL_TYPE_MISMATCH` | 非日期类型被标为 temporal |
| `MODEL_UNDECLARED_EXTENSION_OP` | 字段允许 `x:` 运算符，但模型没声明它 |
| `MODEL_OPERATOR_ARITY_MISMATCH` | 扩展运算符的 arity 与 valueTypes 数量不符 |
| `MODEL_HINT_NAME_RESERVED` | hint 名与保留参数名冲突 |
| `MODEL_HINT_RANGE_ON_NON_INT` | 非 int 类型的 hint 声明了 min/max |
| `MODEL_HINT_VALUES_ON_NON_STRING` | 非 string 类型的 hint 声明了 values |
| `MODEL_FUNCTION_NOT_SUPPORTED` | 计算字段用了本引擎未声明支持的中性函数 —— 这个模型装不到该引擎上 |
| `MODEL_FUNCTION_ARITY_MISMATCH` | 中性函数的实参个数不对 |
| `MODEL_FUNCTION_ARG_INVALID` | 实参形态不对：未知字段、引用了另一个计算字段、该给常量却给了字段、JSON 路径超出中性子集、`coalesce` 各分支类型不一、字符常量含引号或反斜杠 |
| `MODEL_EXPR_TYPE_MISMATCH` | `expr` 算出来的类型与字段声明的 `type` 不符 |
| `MODEL_EXPR_BINDING_MISSING` | 逐方言原生绑定里没有当前引擎那一份 —— 这个模型装不到该引擎上 |
| `COMPARE_REQUIRES_TIME_BOUND` | `compare` 没有可平移的时间边界。同环比的做法是把查询的时间过滤按 offset 平移一份再扫一遍 —— 没有时间边界时**平移的是空气**，两期扫的是同一批行，`ratio` 恒等于 1、`delta` 恒等于 0。那不是「算不出来」，是**算出了一个看着完全正常的错答案**，所以校验期就拒 |
| `COMPARE_TIME_AXIS_AMBIGUOUS` | 模型里多个时间字段都被过滤限定，说不清该平移哪一个。「下单时间」和「入住时间」都被限定时，平移哪一个是**两个不同的问题** —— 挑一个是在替调用方做决定。与 `AmbiguousMeasureException` 同一条裁决：说不清就报错，别猜 |
| `SCOPE_ALL_AGG_NOT_COMPOSABLE` | `scope=all` 配了 `avg` / `countDistinct`。全量合计是「分组算一遍，再把各组的结果合一次」，而这两个**合不起来**（各组平均的平均不是总体平均，750 vs 666.67）。**刻意不复用 `CAPABILITY_NOT_SUPPORTED`** —— 那个码会让调用方去换个引擎试，而换哪个引擎都一样 |
| `MODEL_ROLLUP_INCOMPLETE` | 预聚合表缺了表名 / grain / measures。三者缺一它就永远选不中，而**一个不生效的声明比没有声明更糟** —— 作者会以为它在起作用 |
| `MODEL_ROLLUP_GRAIN_FIELD_UNKNOWN` | 预聚合表按一个不存在的字段分组 |
| `MODEL_ROLLUP_GRAIN_NOT_A_DIMENSION` | 预聚合表按一个指标分组 |
| `MODEL_ROLLUP_GRAIN_COMPUTED` | 预聚合表按**计算字段**分组。它的原料列在那张表里不存在 —— 生成的 SQL 会引用一个不在那儿的列。**更糟的是 `expr.column` 那种改名映射**：列名碰巧存在，值却是另一回事 |
| `MODEL_ROLLUP_MEASURE_UNKNOWN` | 预聚合表声明的度量在模型里不存在 |
| `MODEL_ROLLUP_MEASURE_NOT_A_MEASURE` | 预聚合表把一个维度声明成了度量列 |
| `MODEL_ROLLUP_AGG_MISSING` | 某一列没说自己存的是哪种聚合。**没有默认值是刻意的**：一列 `gmv_x` 到底是和还是最大值只有作者知道，猜错了是静默算错 |
| `MODEL_ROLLUP_AGG_NOT_ROLLABLE` | 声明了 `avg` / `countDistinct` —— 它们**上卷不了**（实测 750 vs 666.67、3 vs 9），存下来也永远用不上。直接拒绝而不是静默忽略 |
| `MODEL_ROLLUP_AGG_NOT_ALLOWED` | 声明的聚合不在该度量的 `allowedAggs` 里 —— 没有查询能问它，这一列是死的 |
| `MODEL_NAME_INVALID` | 模型名不是 `^[a-z][a-z0-9_]{0,63}$`。大写与重音被排除，因为**存储引擎对它们算不算同一个名字意见不一**：MySQL 默认排序规则把 `Trade`/`tràde` 判为 `trade` 的重复，PostgreSQL 认为是三个模型，而两边都不报错 |
| `MODEL_EXPR_COLUMN_INVALID` | `expr.column` 指向的物理列有问题。最要紧的一条是**不许指向分区列** —— 那会跳过分区值格式化，SQL 合法、执行成功、**一行都查不到** |
| `MODEL_HINT_RANGE_INVERTED` | hint 的 min 大于 max |

配套告警 `MODEL_CAPABILITY_INCOMPLETE`：引擎画像未覆盖全部能力，未声明的默认视为不支持。

### 关于 OFFSET_EXCEEDS_MAX

它是唯一一个**定义了但校验器永远不会产生**的码。原因是协议用游标分页，
请求里根本没有 offset 字段，`model.limits.maxOffset` 只能在引擎解码游标、
还原出实际偏移量时才有条件执行。

保留这个码而不是删掉，是为了让引擎侧报错时有一个稳定的、和其余错误同族的
标识可用。文档里如实标注它的归属，比让读者以为校验器会兜住它要诚实。

### 类型相容规则

`VALUE_TYPE_MISMATCH` 的判定：

```python
def compatible(field_type, literal_type):
    if literal_type is NULL:     return True
    if literal_type is RELATIVE: return field_type in (DATE, TIMESTAMP)
    if field_type is literal_type: return True
    return field_type is DECIMAL and literal_type is INT   # 仅此一处放宽
```

只允许 `int → decimal` 的安全放宽，**绝不反向**。`string` 字面量落到 `int`
字段上一律报错——这正是「`"0001"` 被当成数字 1」那类事故的拦截点。

## 检查顺序

叶子节点上的检查是有顺序的，命中即返回，避免同一处报出多条重叠的错：

```
字段存在？        → FIELD_NOT_FOUND        （返回）
字段可过滤？      → FIELD_NOT_FILTERABLE   （返回）
是扩展运算符？
  ├ 保留名？      → RESERVED_OP_NAME       （返回）
  ├ 已声明？      → EXTENSION_OP_UNDECLARED（返回）
  ├ 在白名单？    → OP_NOT_ALLOWED_ON_FIELD（返回）
  └ 元数匹配？    → EXTENSION_ARITY_MISMATCH（返回）
在白名单？        → OP_NOT_ALLOWED_ON_FIELD（继续）
按节点类型校验值  → VALUE_TYPE_MISMATCH / IN_LIST_EMPTY / ...
```

注意最后两步：非扩展运算符的白名单检查**不返回**，继续校验值类型。
一次报全比让调用方修一个错再撞一个要好。扩展运算符则短路，因为它的
四类错误互相蕴含，一起报只会制造噪音。
