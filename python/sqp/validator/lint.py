"""模型定义 lint。

JSON Schema 管形状，lint 管**语义**：那些形状合法、但配出来根本没法用的模型。

最典型的是分区键指向了一个 ``filterable: false`` 的字段 —— schema 挑不出毛病，
但这个模型的**每一次查询都会被拒绝**：分区约束要求带过滤条件，字段能力却禁止
对它过滤。这类错误在加载期一秒就能发现，留到线上就是「这个模型怎么查都报错」。
"""

from __future__ import annotations

import re

from .ast import Agg, ArgRule, FieldKind, Fn, Ret, ValueType
from .errors import ErrorCode, ValidationWarning, Violation, Violations, WarningCode
from .spec import model_from_dict
from .spec import (
    Capability, CapabilitySupport, ExprCall, ExprColumn, ExprConst, ExprFieldRef,
    ExprNative, FieldSpec, ModelSpec,
)

#: 能裁剪分区的运算符。与 core.PRUNING_OPS 保持一致。
_PRUNING_OPS = frozenset({"eq", "in", "between", "gt", "gte", "lt", "lte"})

_TEMPORAL_TYPES = {ValueType.DATE, ValueType.TIMESTAMP}

#: 中性 JSON 路径的语法子集：``$`` 起头，一到多段 ``.标识符``。
#: 数组下标与通配符**不在闭集里**，因为三个引擎对它们的解释并不一致
#: （越界、多值展开各有各的答案）。默认拒绝，将来要支持就补进闭集并写清语义。
_JSON_PATH = re.compile(r"^\$(\.[A-Za-z_][A-Za-z0-9_]*)+$")

#: 模型名的合法形态 —— 也就是**「两个模型是不是同一个」由谁说了算**。
#:
#: 这条规则来自一次实测。同一份写入在两个引擎上结果不同::
#:
#:     写入 trade / Trade / tràde / "trade "
#:
#:     MySQL    (utf8mb4_0900_ai_ci)  Trade 与 tràde 被判为 trade 的重复
#:     Postgres (默认)                四个是四个不同的模型
#:
#: 也就是同一次 ``CreateModel``，一边是版本冲突、一边新建了个模型，
#: 而两边都毫无异常。**存储的排序规则不该决定协议的同一性。**
#:
#: 修法不是去钉排序规则（那只是把决定权换个地方藏），而是**让歧义压根不合法**：
#: 名字里根本没有大写和重音，折叠与否就无从谈起。
#: 与 ``JoinKind`` 不给默认值是同一条思路。
_MODEL_NAME = re.compile(r"^[a-z][a-z0-9_]{0,63}$")

#: 哪些聚合能从「已经聚合过一次的值」再算出来。
#:
#: **推导出来的，不是声明的** —— 「能不能上卷」是聚合本身的性质，不是某张表的。
#: 让模型作者逐表声明就等于给他一个写错就静默算错的地方。
#:
#: 实测（hotel_trade 10 行 → 按 (city, order_time) 预聚合 8 组）::
#:
#:     sum            SUM      7500          —
#:     max            MAX      1200          —
#:     count          【SUM】  10            再 COUNT 一次得到 8（数的是组数）
#:     avg            不能     北京 750      对平均再平均得到 666.67
#:     countDistinct  不能     3             把各组去重数加起来得到 9
#:
#: count 那一行值得单看：它**能**上卷，但**不是用它自己**。
_ROLLS_UP = {
    Agg.SUM: True, Agg.MIN: True, Agg.MAX: True, Agg.COUNT: True,
    Agg.AVG: False, Agg.COUNT_DISTINCT: False,
}

_MODEL_NAME_RULE = ("lowercase ASCII letters, digits and underscore, "
                    "starting with a letter, at most 64 characters")

#: 保留参数名，hint 不得与之冲突（紧凑绑定里它们是保留字）。
_RESERVED_NAMES = frozenset({
    "select", "orderBy", "limit", "cursor", "tenant", "actor", "purpose",
    "waitMs", "timeoutMs", "maxBytesScanned", "echo",
})


class ModelLintResult:
    __slots__ = ("violations", "warnings")

    def __init__(self, violations, warnings):
        self.violations = tuple(violations)
        self.warnings = tuple(warnings)

    @property
    def ok(self) -> bool:
        return not self.violations

    @property
    def keys(self) -> list[str]:
        return sorted(v.key() for v in self.violations)

    @property
    def warning_keys(self) -> list[str]:
        return sorted(w.key() for w in self.warnings)


def lint(model: ModelSpec) -> ModelLintResult:
    """检查模型定义本身。target 用模型内路径，不是查询的 JSON Pointer。"""
    v = Violations()
    warnings: list[ValidationWarning] = []

    _name(model, v)
    _grain(model, v)
    _relations(model, v, warnings)
    _rollups(model, v)
    _fields(model, v)
    _expressions(model, v)
    _operators(model, v)
    _partitions(model, v)
    _engine(model, v, warnings)

    return ModelLintResult(v.items, warnings)


def lint_document(doc: dict) -> ModelLintResult:
    """lint 一份模型**文档** —— 读不成就报 MODEL_UNPARSEABLE，**绝不抛**。

    这是 ``LintModel`` 这条控制面路径的入口，与 :func:`lint` 的区别在于
    **输入是什么**：

    * :func:`lint` 收已经解析好的 spec —— 它看不到「作者写错了函数名」
      这类问题，因为那种文档**根本解析不出来**。
    * 这里收原始文档，所以覆盖得到解析期的那十来条拒绝。

    **lint 必须看到作者写的那份文档**，而不是归一化之后的结果 —— 这也是
    ``LintModelRequest`` 传 JSON 而不是 proto ``ModelSpec`` 的理由：
    后者是 ``GetModel`` 的输出投影，那些畸形写法在里面根本表达不出来。
    """
    try:
        model = model_from_dict(doc)
    except Exception as e:  # noqa: BLE001 —— 接口的契约就是永不抛
        v = Violations()
        v.add(ErrorCode.MODEL_UNPARSEABLE, "/", str(e))
        return ModelLintResult(v.items, [])
    return lint(model)


def _name(model: ModelSpec, v: Violations) -> None:
    """模型名。

    放在 lint 而不是只放在写入路径上，是因为模型作者该在**写的时候**知道，
    而不是等提交被拒 —— ``LintModel`` 是他手上唯一的自检工具。

    规则本身与它的来历见 :data:`_MODEL_NAME`。
    """
    if model.name is not None and _MODEL_NAME.match(model.name):
        return
    v.add(
        ErrorCode.MODEL_NAME_INVALID, "name",
        f'Model name "{model.name}" is not usable as an identity. '
        f"A name must be {_MODEL_NAME_RULE}. Uppercase and accented letters are "
        "excluded because storage engines disagree about whether they are the same "
        'name: MySQL\'s default collation treats "Trade" and "tràde" as duplicates '
        'of "trade", PostgreSQL treats them as three distinct models — '
        "and neither reports anything.",
    )


def _rollups(model: ModelSpec, v: Violations) -> None:
    """预聚合表声明。

    这里查得了**结构**：表名在、grain 与 measures 非空、grain 是裸维度、
    measures 指向真实指标、``agg`` 显式且能上卷且在 ``allowed_aggs`` 里。

    查不了的是**那张表本身** —— 它不是一个模型，这里没有它的列清单。
    与 ``relation.foreign`` 验不了同源：**能验的都验，验不了的写清楚**。
    """
    if model.physical is None:
        return

    for i, r in enumerate(model.physical.rollups):
        base = f"physical/rollups/{i}"

        if not r.table or not r.table.strip() or not r.grain or not r.measures:
            v.add(ErrorCode.MODEL_ROLLUP_INCOMPLETE, base,
                  "A rollup needs a table, a non-empty grain and at least one measure. "
                  "Without all three it can never be selected — a declaration that "
                  "does nothing is worse than no declaration.")
            continue

        for g, name in enumerate(r.grain):
            ptr = f"{base}/grain/{g}"
            f = model.field(name)
            if f is None:
                v.add(ErrorCode.MODEL_ROLLUP_GRAIN_FIELD_UNKNOWN, ptr,
                      f'Rollup "{r.table}" is grouped by "{name}", which is not a field '
                      f'of model "{model.name}".')
                continue
            if f.kind is FieldKind.MEASURE:
                v.add(ErrorCode.MODEL_ROLLUP_GRAIN_NOT_A_DIMENSION, ptr,
                      f'Rollup "{r.table}" is grouped by measure "{name}". '
                      "A grouping key can only be a dimension.")
                continue
            if f.expr is not None:
                v.add(ErrorCode.MODEL_ROLLUP_GRAIN_COMPUTED, ptr,
                      f'Rollup "{r.table}" is grouped by computed field "{name}". '
                      "A computed field is derived from other columns, and the rollup "
                      "table does not have those columns — the generated SQL would "
                      "reference something that is not there. Rollup grains must be "
                      "plain fields whose name is the column name.")

        for m, rm in enumerate(r.measures):
            ptr = f"{base}/measures/{m}"
            f = model.field(rm.field)
            if f is None:
                v.add(ErrorCode.MODEL_ROLLUP_MEASURE_UNKNOWN, ptr,
                      f'Rollup "{r.table}" stores "{rm.field}", which is not a field '
                      f'of model "{model.name}".')
                continue
            if f.kind is not FieldKind.MEASURE:
                v.add(ErrorCode.MODEL_ROLLUP_MEASURE_NOT_A_MEASURE, ptr,
                      f'Rollup "{r.table}" stores "{rm.field}" as a measure column, '
                      "but that field is a dimension.")
                continue
            if rm.agg is None:
                v.add(ErrorCode.MODEL_ROLLUP_AGG_MISSING, f"{ptr}/agg",
                      f'Rollup column "{rm.column}" does not say which aggregate it '
                      "holds. There is no default: whether a column is a sum or a max "
                      "is something only the author knows, and guessing wrong is "
                      "silently wrong.")
                continue
            if not _ROLLS_UP.get(rm.agg):
                v.add(ErrorCode.MODEL_ROLLUP_AGG_NOT_ROLLABLE, f"{ptr}/agg",
                      f'Rollup "{r.table}" declares "{rm.agg.value}", which cannot be '
                      "rolled up: averaging averages is not the overall average, and "
                      "summing per-group distinct counts is not the overall distinct "
                      "count. Such a column could never be used, and leaving the "
                      "declaration in place suggests it would be.")
                continue
            if rm.agg not in f.allowed_aggs:
                v.add(ErrorCode.MODEL_ROLLUP_AGG_NOT_ALLOWED, f"{ptr}/agg",
                      f'Rollup "{r.table}" stores {rm.agg.value}({rm.field}), but the '
                      "model does not allow that aggregate on that field — no query can "
                      "ever ask for it, so the column is dead.")


def _grain(model: ModelSpec, v: Violations) -> None:
    """粒度声明。

    这里只能查**结构**：字段存在、是维度、不重复。「声明的粒度是不是真的唯一」
    只有拿数据才知道——那一层由执行用例在两个引擎上真跑一遍
    （``GROUP BY grain HAVING COUNT(*) > 1`` 必须为空）。

    **两层缺一不可**：只有结构检查的话，``grain: ["city"]`` 这种写法完全合法
    而且完全错——而它会让后面所有基于粒度的推导跟着错。
    """
    # 没声明不告警。与「模型没有 engine 就整体跳过能力检查」同一条原则——
    # 缺省是静默的，存量模型不受影响。一个**永远都响**的告警是噪音，
    # 而噪音会让真正该看的告警被忽略。
    if not model.has_grain:
        return

    seen: set[str] = set()
    for i, name in enumerate(model.grain):
        ptr = f"grain[{i}]"
        if name in seen:
            v.add(ErrorCode.MODEL_GRAIN_DUPLICATE_FIELD, ptr,
                  f'Field "{name}" appears twice in grain.')
            continue
        seen.add(name)
        f = model.field(name)
        if f is None:
            v.add(ErrorCode.MODEL_GRAIN_FIELD_UNKNOWN, ptr,
                  f'grain references "{name}", which is not a field of model '
                  f'"{model.name}".')
            continue
        if f.kind is FieldKind.MEASURE:
            v.add(ErrorCode.MODEL_GRAIN_NOT_A_DIMENSION, ptr,
                  f'grain references measure "{name}". A measure is an aggregated '
                  "quantity, not a row identity — only dimensions can answer "
                  '"what does one row represent".')


def _relations(model: ModelSpec, v: Violations,
               warnings: list[ValidationWarning]) -> None:
    """关系声明。

    这里查得了**结构**：名字不重、目标表在、连接列对在、kind 显式、
    on.local 指向真实字段、字段的 from 指向真实关系。

    查不了的是**目标表那一侧**——它不是一个模型，这里没有它的列清单。
    foreign 写错了只有执行期才知道。这是这一层的固有边界，
    与 expr.bindings 的内容验不了同源：能验的都验，验不了的写清楚。
    """
    if model.physical is None:
        return
    names: set[str] = set()

    for i, r in enumerate(model.physical.relations):
        ptr = f"/physical/relations/{i}"

        if not r.name or not r.table or not r.on:
            v.add(ErrorCode.MODEL_RELATION_INCOMPLETE, ptr,
                  "Relation needs a name, a table and at least one join column pair.")
            continue
        if r.name in names:
            v.add(ErrorCode.MODEL_RELATION_DUPLICATE_NAME, f"{ptr}/name",
                  f'Two relations are both named "{r.name}"; field.from points by '
                  "name, so it cannot resolve.")
        names.add(r.name)
        if r.kind is None:
            v.add(ErrorCode.MODEL_RELATION_KIND_MISSING, f"{ptr}/kind",
                  f'Relation "{r.name}" must declare kind explicitly (inner | left). '
                  "inner drops rows when the target table is incomplete — that "
                  "decision belongs to the model author, not to a default.")
        for j, c in enumerate(r.on):
            if model.field(c.local) is None:
                v.add(ErrorCode.MODEL_RELATION_LOCAL_UNKNOWN, f"{ptr}/on/{j}/local",
                      f'Relation "{r.name}" joins on "{c.local}", which is not a '
                      "field of this model.")
        if not r.grain:
            warnings.append(ValidationWarning(
                WarningCode.MODEL_RELATION_GRAIN_UNDECLARED, f"{ptr}/grain",
                f'Relation "{r.name}" declares no target grain, so it is treated as '
                "toMany — without knowing what one row of the target represents "
                "there is no basis to claim at most one match."))

    for i, f in enumerate(model.fields):
        if f.from_ is not None and f.from_ not in names:
            v.add(ErrorCode.MODEL_FIELD_FROM_UNKNOWN, f"/fields/{i}/from",
                  f'Field "{f.name}" comes from relation "{f.from_}", '
                  "which is not declared.")


def _fields(model: ModelSpec, v: Violations) -> None:
    seen: set[str] = set()
    declared_ops = {o.name for o in model.operators}

    for i, f in enumerate(model.fields):
        p = f"/fields/{i}"

        if f.name in seen:
            v.add(ErrorCode.MODEL_DUPLICATE_FIELD, f"{p}/name",
                  f'Duplicate field name "{f.name}".')
        seen.add(f.name)

        if f.kind is FieldKind.DIMENSION:
            if f.allowed_aggs:
                v.add(ErrorCode.MODEL_AGG_ON_DIMENSION, f"{p}/allowedAggs",
                      f'"{f.name}" is a dimension; aggregations do not apply.')
            if f.default_agg is not None:
                v.add(ErrorCode.MODEL_AGG_ON_DIMENSION, f"{p}/defaultAgg",
                      f'"{f.name}" is a dimension; defaultAgg does not apply.')
        else:
            if f.groupable:
                v.add(ErrorCode.MODEL_GROUPABLE_MEASURE, f"{p}/groupable",
                      f'"{f.name}" is a measure; it cannot be a grouping key.')
            if f.selectable and not f.allowed_aggs:
                v.add(ErrorCode.MODEL_MEASURE_NOT_AGGREGATABLE, f"{p}/allowedAggs",
                      f'Measure "{f.name}" is selectable but declares no allowed aggregation, '
                      "so it can never be projected.")
            if f.default_agg is not None and f.default_agg not in f.allowed_aggs:
                v.add(ErrorCode.MODEL_DEFAULT_AGG_NOT_ALLOWED, f"{p}/defaultAgg",
                      f'defaultAgg "{f.default_agg.value}" is not in allowedAggs '
                      f'{sorted(a.value for a in f.allowed_aggs)}.')

        if f.temporal and f.type not in _TEMPORAL_TYPES:
            v.add(ErrorCode.MODEL_TEMPORAL_TYPE_MISMATCH, f"{p}/temporal",
                  f'"{f.name}" is marked temporal but its type is {f.type.value}.')

        for op in sorted(f.allowed_ops):
            if op.startswith("x:") and op not in declared_ops:
                v.add(ErrorCode.MODEL_UNDECLARED_EXTENSION_OP, f"{p}/allowedOps",
                      f'Field "{f.name}" allows extension operator "{op}", '
                      "but the model does not declare it.")


# ------------------------------------------------------------------- 计算字段


def _expressions(model: ModelSpec, v: Violations) -> None:
    """计算字段表达式检查。

    **全部在加载期失败，不留到查询期。** 模型配错了就应当装载不上去 ——
    留到查询期意味着「这个模型怎么查都报错」，而报错指向的是调用方的请求，
    指错了地方。
    """
    by_name = {f.name: f for f in model.fields}

    for i, f in enumerate(model.fields):
        if not f.is_computed:
            continue
        p = f"/fields/{i}/expr"
        e = f.expr

        if isinstance(e, ExprColumn):
            _column(model, f, e, p, v)
        elif isinstance(e, ExprNative):
            _native(model, f, e, p, v)
        else:
            _call(model, by_name, e, p, v)
            got = _type_of(e, by_name)
            if got is not None and got is not f.type:
                v.add(ErrorCode.MODEL_EXPR_TYPE_MISMATCH, p,
                      f'"{f.name}" is declared {f.type.value} but its expression '
                      f"yields {got.value}.")


def _column(model: ModelSpec, f: FieldSpec, c: ExprColumn, p: str, v: Violations) -> None:
    """列别名：加载期唯一能查的是**它有没有绕过分区键**。

    物理列的类型协议这边不知道，所以 ``type`` 对不对验不了 —— 与 ``ExprNative``
    同样的固有代价。但有一条必须拦：**别名指向分区列**。分区列要按
    ``PartitionKey.format`` 做值格式化，别名过去就跳过了那一步 ——
    SQL 完全合法、执行完全成功、**一行都查不到**。
    """
    if not c.column.strip():
        v.add(ErrorCode.MODEL_EXPR_COLUMN_INVALID, f"{p}/column",
              f'"{f.name}" aliases a blank column name.')
        return
    if model.physical is None:
        return
    for pk in model.physical.partition_keys:
        physical = pk.column or pk.field
        if physical == c.column:
            v.add(ErrorCode.MODEL_EXPR_COLUMN_INVALID, f"{p}/column",
                  f'"{f.name}" aliases partition column "{c.column}" directly. Partition '
                  "columns need the value formatting declared on the partition key "
                  f"(semantic date -> physical {pk.format}); aliasing skips it, and the "
                  "query then returns no rows at all while looking completely healthy. "
                  f'Filter through "{pk.field}" instead.')
            return


def _native(model: ModelSpec, f: FieldSpec, n: ExprNative, p: str, v: Violations) -> None:
    """逐方言绑定：加载期能查的**只有「当前引擎有没有这一份」**。

    片段是不透明 SQL，返回类型、引用了哪些列、里面写了什么，一概验不了。
    这不是实现偷懒，是这种形态的固有代价 —— 也正是它应当罕见的理由。
    """
    for family, sql in n.bindings.items():
        if not sql or not str(sql).strip():
            v.add(ErrorCode.MODEL_EXPR_BINDING_MISSING, f"{p}/bindings/{family}",
                  f'Binding for engine "{family}" is empty.')
    if model.engine is None:
        return  # 没声明引擎就无从判断，与能力检查同一条规矩
    family = model.engine.family
    if family not in n.bindings:
        v.add(ErrorCode.MODEL_EXPR_BINDING_MISSING, f"{p}/bindings",
              f'"{f.name}" is bound to specific engines {sorted(n.bindings)} and has no '
              f'binding for "{family}"; this model cannot be loaded on that engine.')


def _call(model: ModelSpec, by_name: dict, c: ExprCall, p: str, v: Violations) -> None:
    fn = c.fn

    if model.engine is not None and model.engine.supports_fn(fn) is CapabilitySupport.UNSUPPORTED:
        v.add(ErrorCode.MODEL_FUNCTION_NOT_SUPPORTED, f"{p}/fn",
              f'Engine "{model.engine.family}" does not support "{fn.value}". '
              'Use an engine-specific "bindings" expression, or accept that this model '
              "does not load on that engine.")
    if not fn.arity_ok(len(c.args)):
        v.add(ErrorCode.MODEL_FUNCTION_ARITY_MISMATCH, f"{p}/args",
              f'"{fn.value}" takes {fn.arity_text()} argument(s), got {len(c.args)}.')
        return  # 元数不对，逐个实参查下去只会连锁报错

    for i, a in enumerate(c.args):
        ap = f"{p}/args/{i}"
        _arg(model, by_name, a, fn.rule_at(i), fn, ap, v)
        if isinstance(a, ExprCall):
            _call(model, by_name, a, ap, v)

    # coalesce 是闭集里唯一的多态函数：各分支类型不一致的话，
    # 结果列的类型就随数据而变 —— 那是没人会来报障的那种错
    if fn.ret is Ret.FIRST_ARG:
        first = _type_of(c.args[0], by_name)
        for i in range(1, len(c.args)):
            t = _type_of(c.args[i], by_name)
            if first is not None and t is not None and t is not first:
                v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, f"{p}/args/{i}",
                      f'"{fn.value}" arguments must all have the same type; argument 0 is '
                      f"{first.value} but argument {i} is {t.value}.")


def _arg(model: ModelSpec, by_name: dict, a, rule: ArgRule, fn: Fn,
         p: str, v: Violations) -> None:
    if isinstance(a, ExprFieldRef):
        target = by_name.get(a.field)
        if target is None:
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  f'References unknown field "{a.field}".')
        elif target.is_computed:
            # 计算字段引用计算字段就会有环。默认拒绝，于是环不可能存在；
            # 嵌套用嵌套的调用表达，表达力没有损失
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  f'References computed field "{a.field}"; a computed field may only be '
                  "built from physical fields. Nest the call instead.")
        if rule is not ArgRule.FIELD and rule is not ArgRule.ANY:
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  f'"{fn.value}" requires a constant here, not a field reference.')
        return

    if isinstance(a, ExprCall):
        if rule is not ArgRule.ANY:
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  f'"{fn.value}" does not accept a nested call here.')
        return

    lit = a.value
    if rule is ArgRule.FIELD:
        v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
              f'"{fn.value}" requires a field reference here, not a constant.')
        return

    if rule in (ArgRule.CONST_STRING, ArgRule.CONST_JSON_PATH):
        if lit.type is not ValueType.STRING:
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  f'"{fn.value}" requires a string constant here.')
        elif rule is ArgRule.CONST_JSON_PATH and not _JSON_PATH.match(lit.value):
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  f'JSON path "{lit.value}" is outside the neutral subset $.name(.name)* '
                  "— array indexes and wildcards are not portable.")
    elif rule in (ArgRule.CONST_POSITIVE_INT, ArgRule.CONST_NON_NEGATIVE_INT):
        if lit.type is not ValueType.INT:
            v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                  f'"{fn.value}" requires an int constant here.')
        else:
            floor = 1 if rule is ArgRule.CONST_POSITIVE_INT else 0
            if lit.value < floor:
                v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
                      f'"{fn.value}" argument must be >= {floor}, got {lit.value}.')

    # 模型常量会被内联进 SQL 文本（见 Java 侧 SqlBuilder 对这一点的说明），
    # 所以这里对字符常量再加一道字符白名单 —— 转义正确不该是唯一的防线
    if lit.type is ValueType.STRING and not _safe_constant(lit.value):
        v.add(ErrorCode.MODEL_FUNCTION_ARG_INVALID, p,
              "String constant contains a quote, a backslash or a control character; "
              "model constants are inlined into SQL text and must not carry them.")


def _safe_constant(s: str) -> bool:
    return not any(ch in "'\"\\" or ord(ch) < 0x20 or ord(ch) == 0x7F for ch in s)


def _type_of(a, by_name: dict) -> ValueType | None:
    """表达式的产出类型；推不出来（引用了未知字段）时返回 None，让别的规则去报。"""
    if isinstance(a, ExprFieldRef):
        f = by_name.get(a.field)
        return None if f is None else f.type
    if isinstance(a, ExprConst):
        return a.value.type
    if a.fn.ret is Ret.STRING:
        return ValueType.STRING
    return None if not a.args else _type_of(a.args[0], by_name)


def _operators(model: ModelSpec, v: Violations) -> None:
    for i, o in enumerate(model.operators):
        if o.value_types and len(o.value_types) != o.arity:
            v.add(ErrorCode.MODEL_OPERATOR_ARITY_MISMATCH, f"/operators/{i}/valueTypes",
                  f'Operator "{o.name}" declares arity {o.arity} '
                  f"but lists {len(o.value_types)} value type(s).")


def _partitions(model: ModelSpec, v: Violations) -> None:
    if model.physical is None:
        return
    by_name = {f.name: f for f in model.fields}
    for i, pk in enumerate(model.physical.partition_keys):
        p = f"/physical/partitionKeys/{i}"
        spec = by_name.get(pk.field)
        if spec is None:
            v.add(ErrorCode.MODEL_PARTITION_FIELD_UNKNOWN, f"{p}/field",
                  f'Partition key references unknown field "{pk.field}".')
            continue
        # 分区键指向的必须是**物理列**。计算字段没有一个可以裁剪的列可言，
        # 而分区裁剪恰恰是靠「打在分区列上的谓词」成立的
        if spec.is_computed:
            v.add(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, f"{p}/field",
                  f'Partition key "{pk.field}" points at a computed field; '
                  "partition pruning needs a physical column.")
            continue
        if not pk.required:
            continue
        # 关键检查：必需分区键必须真的能被过滤，否则这个模型查不了
        if not spec.filterable:
            v.add(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, f"{p}/field",
                  f'Partition key "{pk.field}" is required but the field is not filterable — '
                  "every query against this model would be rejected.")
        elif not (spec.allowed_ops & _PRUNING_OPS):
            v.add(ErrorCode.MODEL_PARTITION_FIELD_UNUSABLE, f"{p}/field",
                  f'Partition key "{pk.field}" is required but none of its allowedOps '
                  f"{sorted(spec.allowed_ops)} can prune a partition "
                  f"(need one of {sorted(_PRUNING_OPS)}).")


def _engine(model: ModelSpec, v: Violations, warnings: list) -> None:
    if model.engine is None:
        return

    missing = [c.value for c in Capability if c not in model.engine.capabilities]
    if missing:
        warnings.append(ValidationWarning(
            WarningCode.MODEL_CAPABILITY_INCOMPLETE, "/engine/capabilities",
            f'Engine "{model.engine.family}" does not declare {sorted(missing)}; '
            "they default to unsupported."))

    for i, h in enumerate(model.engine.hints):
        p = f"/engine/hints/{i}"
        if h.name in _RESERVED_NAMES:
            v.add(ErrorCode.MODEL_HINT_NAME_RESERVED, f"{p}/name",
                  f'Hint name "{h.name}" collides with a reserved parameter name.')
        if h.type != "int" and (h.min is not None or h.max is not None):
            v.add(ErrorCode.MODEL_HINT_RANGE_ON_NON_INT, f"{p}/type",
                  f'Hint "{h.name}" declares min/max but its type is {h.type}.')
        if h.type != "string" and h.values:
            v.add(ErrorCode.MODEL_HINT_VALUES_ON_NON_STRING, f"{p}/type",
                  f'Hint "{h.name}" declares values but its type is {h.type}.')
        if h.min is not None and h.max is not None and h.min > h.max:
            v.add(ErrorCode.MODEL_HINT_RANGE_INVERTED, f"{p}/min",
                  f'Hint "{h.name}" has min {h.min} greater than max {h.max}.')
