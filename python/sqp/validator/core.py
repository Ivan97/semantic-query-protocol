"""查询校验器（语义趟）。

两趟结构与 Java 实现完全一致：

1. **结构**（:mod:`sqp.validator.reader`）—— 能不能构造出合法的 AST。不需要模型元数据。
2. **语义**（本模块）—— 字段是否存在、运算符是否被允许、类型是否匹配、
   是否越过资源上限。需要模型元数据。

结构趟一旦报错就不再跑语义趟：此时 AST 可能是残缺的，由遍历路径推导出的
JSON Pointer 会与原始请求对不上，报出来的位置反而误导人。
宁可少报，不可报错位置。

JSON Pointer 由遍历路径推导，而不是让 AST 携带源位置 —— AST 树的形状与
JSON 完全同构，路径可重建，领域模型因此保持干净。
"""

from __future__ import annotations

from dataclasses import dataclass

from .ast import (
    And, Between, BoundValue, Comparison, DimensionProjection, Extension,
    FieldKind, InList, Literal, MeasureProjection, Not, NullCheck, Or, Query,
    Scope, TextMatch, Unbounded, ValueType,
)
from .errors import (ROOT, ErrorCode, ValidationWarning, Violation, Violations,
                     WarningCode, ptr, ptr_idx)
from .fanout import plan as fanout_plan
from .reader import QueryReader
from .spec import (Capability, CapabilitySupport, EngineSpec, FieldSpec,
                   ModelRegistry, ModelSpec)

#: 中和性运算符名。即便落在扩展命名空间下也一律拒绝。
#: 恒真运算符是一个过滤器绕过原语 —— 一旦它能从请求参数触达，
#: 任意字段的过滤条件都能被外部置为无效。
RESERVED_OP_SUFFIXES = frozenset({"alwaystrue", "alwaysfalse", "true", "false", "noop", "any"})


@dataclass(frozen=True, slots=True)
class ValidationResult:
    valid: bool
    violations: tuple[Violation, ...]
    warnings: tuple[ValidationWarning, ...] = ()
    query: Query | None = None

    @property
    def keys(self) -> list[str]:
        """用于跨实现比对的 (code @ target) 有序集合。"""
        return sorted(v.key() for v in self.violations)

    @property
    def warning_keys(self) -> list[str]:
        return sorted(w.key() for w in self.warnings)


class QueryValidator:
    __slots__ = ("registry",)

    def __init__(self, registry: ModelRegistry) -> None:
        self.registry = registry

    # -------------------------------------------------------- entrypoint

    def validate_json(self, canonical: object) -> ValidationResult:
        """从规范形式 JSON（dict）校验。"""
        v = Violations()
        q = QueryReader(v).read(canonical)
        if v or q is None:
            return ValidationResult(False, tuple(v.items), ())
        return self.validate(q)

    def validate(self, q: Query) -> ValidationResult:
        """从已构造的 AST 校验（gRPC 绑定走这条路）。"""
        v = Violations()
        warnings: list[ValidationWarning] = []

        model = self.registry.get(q.model)
        if model is None:
            v.add(ErrorCode.MODEL_NOT_FOUND, ptr(ROOT, "model"), f'Unknown model "{q.model}".')
            return ValidationResult(False, tuple(v.items), ())

        self._context(q, v)
        aliases = self._select(q, model, v)
        if q.where is not None:
            self._predicate(q.where, model, ptr(ROOT, "where"), v)
            self._aggregation_levels(q, model, v)
        self._order_by(q, aliases, v)
        self._limits(q, model, v)

        # 引擎能力检查。模型未声明 engine 时整体跳过 —— 存量模型不受影响。
        if model.engine is not None:
            self._capabilities(q, model.engine, v, warnings)

        self._fanout(q, model, warnings)
        self._partitions(q, model, v)
        self._compare(q, model, v)
        self._hints(q, model, v)

        return ValidationResult(not v, tuple(v.items), tuple(warnings),
                                q if not v else None)

    # ------------------------------------------------------------ 执行提示

    def _hints(self, q: Query, model: ModelSpec, v: Violations) -> None:
        """hint 白名单校验。**未声明即拒绝** —— 与能力检查同一条默认。

        模型没有引擎画像时，任何 hint 都是未声明的，一律拒绝。这是刻意的：
        hint 的默认必须永远是拒绝，否则自由透传就从后门溜回来了。
        """
        if not q.options.hints:
            return
        base = ptr(ptr(ROOT, "options"), "hints")
        for name, val in q.options.hints:
            p = ptr(base, name)
            spec = model.engine.hint(name) if model.engine is not None else None
            if spec is None:
                v.add(ErrorCode.HINT_NOT_DECLARED, p,
                      f'Hint "{name}" is not declared by the engine profile. '
                      "Engine-native names are never accepted; use a declared neutral name.")
                continue
            if not spec.type_matches(val):
                v.add(ErrorCode.HINT_TYPE_MISMATCH, p,
                      f'Hint "{name}" expects {spec.type}, got {val.type}.')
                continue
            if val.type == "int":
                if spec.min is not None and val.value < spec.min:
                    v.add(ErrorCode.HINT_OUT_OF_RANGE, p,
                          f'Hint "{name}" must be >= {spec.min}, got {val.value}.')
                elif spec.max is not None and val.value > spec.max:
                    v.add(ErrorCode.HINT_OUT_OF_RANGE, p,
                          f'Hint "{name}" must be <= {spec.max}, got {val.value}.')
            elif val.type == "string" and spec.values and val.value not in spec.values:
                v.add(ErrorCode.HINT_OUT_OF_RANGE, p,
                      f'Hint "{name}" must be one of {list(spec.values)}, got "{val.value}".')

    # ------------------------------------------------------------ 分区裁剪

    def _fanout(self, q: Query, model: ModelSpec,
                warnings: list[ValidationWarning]) -> None:
        """一对多关系会放大聚合 —— 结果不是**错的**，是**不可加的**。

        实测：按标签分组得到 business 3000 / late 1900 / coupon 1600，
        每一行单看都完全正确，但它们的和是 6500，而打过标签的订单去重后
        只有 4300。错的只有「把它们加起来」—— 而那正是前端最自然的动作。

        所以是**告警而不是拒绝**：调用方要的那些行本身没问题。
        「一定错」的那些情形已经被 fanout.plan 通过半连接改写和 join 消除
        消掉了，剩下的只有这一种。

        没有度量就不发：全是维度时每一行是一个独立分组，没有数字被放大。

        判定走 fanout.plan —— 与 SQL 生成器**同一份判定**。
        """
        if not any(isinstance(p, MeasureProjection) for p in q.select):
            return
        for name in sorted(fanout_plan(q, model).fanning_out):
            warnings.append(ValidationWarning(
                WarningCode.FANOUT_RISK, self._fanout_target(q, model, name),
                f'Relation "{name}" is to-many, so joining it repeats fact rows: '
                "each returned row is correct, but the measures are no longer "
                "additive across rows — a total or subtotal computed from them "
                "will be inflated."))

    @staticmethod
    def _fanout_target(q: Query, model: ModelSpec, relation: str) -> str:
        """指到第一个来自该关系的投影；只在谓词里用到时指 where。"""
        for i, p in enumerate(q.select):
            if isinstance(p, DimensionProjection):
                f = model.field(p.field)
                if f is not None and f.from_ == relation:
                    return ptr(ptr_idx(ptr(ROOT, "select"), i), "field")
        return ptr(ROOT, "where")

    def _partitions(self, q: Query, model: ModelSpec, v: Violations) -> None:
        """必需分区键必须被谓词覆盖，否则拒绝。

        在协议层挡住，而不是让它跑起来扫几个 PB。这跟 ``maxBytesScanned``
        互补：后者是事后闸门，前者是事前拒绝。
        """
        if model.physical is None:
            return
        target = ptr(ROOT, "where")
        for pk in model.physical.required_keys():
            if not covers(q.where, pk.field):
                v.add(ErrorCode.PARTITION_FILTER_REQUIRED, target,
                      f'Model "{model.name}" requires a pruning filter on partition field '
                      f'"{pk.field}". Accepted operators: {sorted(PRUNING_OPS)}.')

    # -------------------------------------------------------------- 同环比

    def _compare(self, q: Query, model: ModelSpec, v: Violations) -> None:
        """同环比必须有一个**可平移的时间边界**，而且只能有一个。

        同环比的做法是把查询的时间过滤按 offset 平移一份再扫一遍。
        查询里没有任何时间边界时，平移的是空气 —— 两期扫的**是同一批行**，
        ``ratio`` 恒等于 1、``delta`` 恒等于 0。那不是「算不出来」，
        是**算出了一个看着完全正常的错答案**，所以在校验期拒。

        多个时间字段都被限定时同样拒：「下单时间」和「入住时间」都被限定，
        平移哪一个是两个不同的问题。说不清就报错，别猜。

        「谓词树有没有限定这个字段」复用 :func:`covers` —— 分区约束已经回答过
        一次这个问题，在这里重写一遍等于埋一个两处规则漂移的洞。
        """
        sel_base = ptr(ROOT, "select")
        bounded = [f.name for f in model.fields
                   if f.temporal and covers(q.where, f.name)]

        for i, proj in enumerate(q.select):
            # Python 侧把 compare 拍平成两个字段（Java 侧是一个 Compare 记录），
            # 判据用 compare_offset —— 它是 required，output 有默认值
            if not isinstance(proj, MeasureProjection) or proj.compare_offset is None:
                continue
            target = ptr(ptr_idx(sel_base, i), "compare")
            if not bounded:
                v.add(ErrorCode.COMPARE_REQUIRES_TIME_BOUND, target,
                      "compare needs a time bound to shift: no temporal field of model "
                      f'"{model.name}" is constrained by the filter. '
                      "Without one, both periods scan the same rows and the comparison "
                      "is meaningless (ratio would always be 1).")
            elif len(bounded) > 1:
                v.add(ErrorCode.COMPARE_TIME_AXIS_AMBIGUOUS, target,
                      f"compare cannot tell which time axis to shift: {bounded} "
                      "are all constrained by the filter. Constrain exactly one.")

    # ------------------------------------------------------------ 引擎能力

    def _capabilities(self, q: Query, engine: EngineSpec,
                      v: Violations, warnings: list[ValidationWarning]) -> None:
        """三态能力检查。

        native 放行；emulated 放行并发 warning；unsupported 拒绝。
        **没有第四种「静默降级」** —— 引擎自作主张地换一个近似实现，
        是最难查的一类 bug：结果悄悄不对，没人会来报障。
        """
        sel_base = ptr(ROOT, "select")
        for i, proj in enumerate(q.select):
            pp = ptr_idx(sel_base, i)
            match proj:
                case DimensionProjection(fill_mode=fm) if fm is not None:
                    self._require(engine, Capability.TIME_FILL, ptr(pp, "fill"), v, warnings)
                case MeasureProjection():
                    if proj.where is not None:
                        self._require(engine, Capability.FILTERED_MEASURE,
                                      ptr(pp, "where"), v, warnings)
                        self._cap_predicate(proj.where, engine, ptr(pp, "where"), v, warnings)
                    if proj.compare_offset is not None:
                        self._require(engine, Capability.COMPARE_PERIOD,
                                      ptr(pp, "compare"), v, warnings)
                    if proj.scope is Scope.ALL:
                        self._require(engine, Capability.SCOPE_ALL, ptr(pp, "scope"), v, warnings)

        ob_base = ptr(ROOT, "orderBy")
        for i, o in enumerate(q.order_by):
            if o.nulls is not None:
                self._require(engine, Capability.NULLS_ORDERING,
                              ptr(ptr_idx(ob_base, i), "nulls"), v, warnings)

        if q.page.cursor:
            self._require(engine, Capability.CURSOR_PAGINATION,
                          ptr(ptr(ROOT, "page"), "cursor"), v, warnings)

        if q.where is not None:
            self._cap_predicate(q.where, engine, ptr(ROOT, "where"), v, warnings)

    def _cap_predicate(self, node, engine: EngineSpec, p: str,
                       v: Violations, warnings: list[ValidationWarning]) -> None:
        match node:
            case And(operands=ops):
                base = ptr(p, "operands")
                for i, child in enumerate(ops):
                    self._cap_predicate(child, engine, ptr_idx(base, i), v, warnings)
            case Or(operands=ops):
                self._require(engine, Capability.OR_PREDICATE, ptr(p, "type"), v, warnings)
                base = ptr(p, "operands")
                for i, child in enumerate(ops):
                    self._cap_predicate(child, engine, ptr_idx(base, i), v, warnings)
            case Not(operand=inner):
                self._require(engine, Capability.NOT_PREDICATE, ptr(p, "type"), v, warnings)
                self._cap_predicate(inner, engine, ptr(p, "operand"), v, warnings)
            case TextMatch(ignore_case=True):
                self._require(engine, Capability.CASE_INSENSITIVE_MATCH,
                              ptr(p, "ignoreCase"), v, warnings)

    def _require(self, engine: EngineSpec, cap: Capability, target: str,
                 v: Violations, warnings: list[ValidationWarning]) -> None:
        support = engine.support(cap)
        if support is CapabilitySupport.NATIVE:
            return
        if support is CapabilitySupport.EMULATED:
            warnings.append(ValidationWarning(
                WarningCode.CAPABILITY_EMULATED, target,
                f'Engine "{engine.family}" does not support "{cap.value}" natively; '
                "an equivalent emulation will be used."))
            return
        v.add(ErrorCode.CAPABILITY_NOT_SUPPORTED, target,
              f'Engine "{engine.family}" does not support "{cap.value}". '
              "Declare it in the engine profile if the engine can do it.")

    # ----------------------------------------------------------- context

    def _context(self, q: Query, v: Violations) -> None:
        base = ptr(ROOT, "context")
        c = q.context
        if c is None:
            v.add(ErrorCode.CONTEXT_REQUIRED, base, "context is required.")
            return
        for name, value in (("tenant", c.tenant), ("actor", c.actor), ("purpose", c.purpose)):
            if not value or not str(value).strip():
                v.add(ErrorCode.CONTEXT_REQUIRED, ptr(base, name), f"context.{name} is required.")

    # ------------------------------------------------------------ select

    def _select(self, q: Query, model: ModelSpec, v: Violations) -> set[str]:
        base = ptr(ROOT, "select")
        aliases: set[str] = set()

        if not q.select:
            v.add(ErrorCode.SELECT_EMPTY, base, "select must contain at least one projection.")
            return aliases

        for i, p in enumerate(q.select):
            pp = ptr_idx(base, i)
            alias = p.alias
            # 不 return：空别名与重复别名是各自独立的问题，一次报全
            if alias == "":
                v.add(ErrorCode.ALIAS_EMPTY, ptr(pp, "as"),
                      'Output alias is empty. Omit "as" to inherit the field name; '
                      "an explicit empty alias is not a name — MySQL yields an unnamed "
                      "column while Postgres rejects it outright.")
            if alias in aliases:
                v.add(ErrorCode.DUPLICATE_ALIAS, ptr(pp, "as"), f'Duplicate output alias "{alias}".')
            aliases.add(alias)

            match p:
                case DimensionProjection():
                    self._dimension(p, model, pp, v)
                case MeasureProjection():
                    self._measure(p, model, pp, v)
        return aliases

    def _dimension(self, d: DimensionProjection, model: ModelSpec, p: str, v: Violations) -> None:
        f = model.field(d.field)
        if f is None:
            v.add(ErrorCode.FIELD_NOT_FOUND, ptr(p, "field"),
                  f'Field "{d.field}" is not defined in model "{model.name}".')
            return
        if not f.selectable:
            v.add(ErrorCode.FIELD_NOT_SELECTABLE, ptr(p, "field"), f'Field "{f.name}" is not selectable.')
            return
        if f.kind is not FieldKind.DIMENSION:
            v.add(ErrorCode.KIND_MISMATCH, ptr(p, "field"),
                  f'"{f.name}" is a measure; use a measure projection.')
            return
        # 投影一个维度**就是**按它分组 —— 协议里没有不聚合的模式。
        # 这条检查此前不存在，于是 groupable 声明了却没有任何人执行：
        # 模型把手机号标成不可分组来防枚举，一次普通投影就绕过去了。
        # 不 return：粒度那条是另一个独立问题，一次报全部问题更省事。
        if not f.groupable:
            v.add(ErrorCode.FIELD_NOT_GROUPABLE, ptr(p, "field"),
                  f'Dimension "{f.name}" is not groupable. Projecting a dimension makes it '
                  "a grouping key — this protocol has no non-aggregating mode — so a "
                  "non-groupable dimension cannot appear in select. "
                  "It may still be usable in filters.")
        if d.granularity is not None and not f.temporal:
            v.add(ErrorCode.GRANULARITY_ON_NON_TEMPORAL, ptr(p, "granularity"),
                  f'Granularity is only applicable to temporal fields; "{f.name}" is not temporal.')
        if d.date_part is not None and not f.temporal:
            v.add(ErrorCode.DATE_PART_ON_NON_TEMPORAL, ptr(p, "datePart"),
                  f'datePart is only applicable to temporal fields; "{f.name}" is not temporal.')
        if d.date_part == "hourOfDay" and f.temporal and f.type is not ValueType.TIMESTAMP:
            v.add(ErrorCode.DATE_PART_REQUIRES_TIMESTAMP, ptr(p, "datePart"),
                  f'datePart "hourOfDay" needs a timestamp; field "{f.name}" is declared as '
                  f"{f.type.value}, which carries no time of day. Every row would land in "
                  "hour 0 — a result that looks like real data.")
        # 互斥。不 return —— 上面几条是各自独立的问题，一次报全比逐条挤牙膏有用
        if d.date_part is not None and d.granularity is not None:
            v.add(ErrorCode.DATE_PART_WITH_GRANULARITY, ptr(p, "datePart"),
                  f'granularity and datePart are mutually exclusive on dimension "{f.name}". '
                  "granularity truncates (month -> 2026-01-01, keeps the year); datePart "
                  "extracts (monthOfYear -> 1, drops the year). Pick the one you meant.")

    def _measure(self, m: MeasureProjection, model: ModelSpec, p: str, v: Violations) -> None:
        f = model.field(m.measure)
        if f is None:
            v.add(ErrorCode.FIELD_NOT_FOUND, ptr(p, "measure"),
                  f'Measure "{m.measure}" is not defined in model "{model.name}".')
            return
        if not f.selectable:
            v.add(ErrorCode.FIELD_NOT_SELECTABLE, ptr(p, "measure"), f'Measure "{f.name}" is not selectable.')
            return
        if f.kind is not FieldKind.MEASURE:
            v.add(ErrorCode.KIND_MISMATCH, ptr(p, "measure"),
                  f'"{f.name}" is a dimension; use a dimension projection.')
            return
        if m.agg is not None and not f.allows_agg(m.agg):
            allowed = sorted(a.value for a in f.allowed_aggs)
            v.add(ErrorCode.AGG_NOT_ALLOWED, ptr(p, "agg"),
                  f'Aggregation "{m.agg.value}" is not allowed on measure "{f.name}". Allowed: {allowed}.')
        # 全量合计要把【各组已经聚合过的结果】再合一次，而 avg / countDistinct 合不了。
        #
        # 这【不是】引擎能力问题（引擎的窗口函数好好的），所以不复用
        # CAPABILITY_NOT_SUPPORTED —— 那个码会让调用方去换个引擎试，
        # 而换哪个引擎都一样。判据与预聚合的上卷共用同一张表。
        if m.scope is Scope.ALL:
            eff = m.agg or f.default_agg or Agg.SUM
            if not eff.rolls_up():
                v.add(ErrorCode.SCOPE_ALL_AGG_NOT_COMPOSABLE, ptr(p, "scope"),
                      "scope=all computes a grand total by combining the per-group results, "
                      f'and "{eff.value}" cannot be combined that way: the average of '
                      "per-group averages is not the overall average, and summing per-group "
                      "distinct counts is not the overall distinct count. "
                      "sum, min, max and count can.")

        # filtered measure 的内层条件同样受字段能力约束
        if m.where is not None:
            self._predicate(m.where, model, ptr(p, "where"), v)

    # --------------------------------------------------------- predicate

    # -------------------------------------------------------------- 求值层级

    def _aggregation_levels(self, q: Query, model: ModelSpec, v: Violations) -> None:
        """落在聚合之后的条件，只能引用度量和分组键。

        这条规则此前不存在：校验期放行，执行期由引擎抛
        ``Unknown column 'city' in 'having clause'``。而这个仓库的立场是
        「让引擎在运行时抛，远不如在校验期告诉调用方」。

        这类查询的**语义本身就是病的**：「gmv 总和，条件是（这一行的 city 是北京
        或 总和 >= 500）」—— OR 的两侧在不同的聚合层级上，没法一致求值。
        """
        self._conjuncts(q.where, model, _grouping_keys(q), ptr(ROOT, "where"), v)

    def _conjuncts(self, node, model: ModelSpec, keys: set, p: str, v: Violations) -> None:
        """顶层 AND 会被拆开，两半各落各的层；其余结构整体落一边。

        与 Java 侧 SqlBuilder 拆 WHERE / HAVING 的走法必须一致 —— 走法不一致，
        校验器放行的查询就会生成一段引擎不认的 SQL，或者反过来。
        """
        if isinstance(node, And):
            base = ptr(p, "operands")
            for i, child in enumerate(node.operands):
                self._conjuncts(child, model, keys, ptr_idx(base, i), v)
            return
        # 落 WHERE 的部分作用在原始行上，维度想引用谁都行
        if not _lands_in_having(node, model):
            return
        self._group_level_dimensions(node, model, keys, p, v)

    def _group_level_dimensions(self, node, model: ModelSpec, keys: set,
                                p: str, v: Violations) -> None:
        """这棵子树整体在聚合之后求值 —— 里面每个维度叶子都必须是分组键。"""
        if isinstance(node, (And, Or)):
            base = ptr(p, "operands")
            for i, child in enumerate(node.operands):
                self._group_level_dimensions(child, model, keys, ptr_idx(base, i), v)
            return
        if isinstance(node, Not):
            self._group_level_dimensions(node.operand, model, keys, ptr(p, "operand"), v)
            return

        f = model.field(node.field)
        # 字段不存在 / 是度量：前者已由 _predicate 报过，后者本就合法
        if f is None or f.kind is not FieldKind.DIMENSION:
            return
        if node.field in keys:
            return
        v.add(ErrorCode.DIMENSION_NOT_IN_GROUP_BY, ptr(p, "field"),
              f'Dimension "{node.field}" is used in a condition that is evaluated after '
              "aggregation (the same condition also constrains a measure, and OR/NOT cannot "
              "be split across the two levels), but it is not a grouping key. A "
              "post-aggregation condition may only reference measures and grouping keys. "
              f'Either project "{node.field}" without a granularity so it becomes a grouping '
              "key, or restructure the condition so the dimension part is a separate AND "
              "branch.")

    def _predicate(self, node, model: ModelSpec, p: str, v: Violations) -> None:
        match node:
            case And(operands=ops) | Or(operands=ops):
                base = ptr(p, "operands")
                for i, child in enumerate(ops):
                    self._predicate(child, model, ptr_idx(base, i), v)
            case Not(operand=inner):
                self._predicate(inner, model, ptr(p, "operand"), v)
            case _:
                self._leaf(node, model, p, v)

    def _leaf(self, leaf, model: ModelSpec, p: str, v: Violations) -> None:
        f = model.field(leaf.field)
        if f is None:
            v.add(ErrorCode.FIELD_NOT_FOUND, ptr(p, "field"),
                  f'Field "{leaf.field}" is not defined in model "{model.name}".')
            return
        if not f.filterable:
            v.add(ErrorCode.FIELD_NOT_FILTERABLE, ptr(p, "field"), f'Field "{f.name}" is not filterable.')
            return

        # 扩展运算符先走自己的检查链，命中即返回，避免同一处报出多条重叠的错。
        if isinstance(leaf, Extension):
            self._extension(leaf, f, model, p, v)
            return

        # 默认拒绝：未在 allowed_ops 白名单中出现的运算符一律不允许。
        if not f.allows_op(leaf.op_name()):
            v.add(ErrorCode.OP_NOT_ALLOWED_ON_FIELD, ptr(p, "type"), _op_denied(leaf.op_name(), f))

        match leaf:
            case Comparison(value=lit):
                self._relative_tz(lit, ptr(p, "value"), v)
                if not compatible(f.type, lit.type):
                    v.add(ErrorCode.VALUE_TYPE_MISMATCH, ptr(p, "value"),
                          f'Field "{f.name}" is {f.type.value}, but the literal is {lit.type.value}.')
            case InList(values=vals):
                if not vals:
                    v.add(ErrorCode.IN_LIST_EMPTY, ptr(p, "values"),
                          f'"{leaf.op_name()}" requires at least one value.')
                base = ptr(p, "values")
                for i, lit in enumerate(vals):
                    lp = ptr_idx(base, i)
                    self._relative_tz(lit, lp, v)
                    if not compatible(f.type, lit.type):
                        v.add(ErrorCode.VALUE_TYPE_MISMATCH, lp,
                              f'Field "{f.name}" is {f.type.value}, but the literal is {lit.type.value}.')
            case Between(lower=lo, upper=up):
                if isinstance(lo, Unbounded) and isinstance(up, Unbounded):
                    v.add(ErrorCode.BETWEEN_BOTH_UNBOUNDED, p,
                          "Both bounds are unbounded; that is not a condition — omit the predicate instead.")
                self._bound(lo, f, ptr(p, "lower"), v)
                self._bound(up, f, ptr(p, "upper"), v)
            case TextMatch(op=text_op, escape=escape):
                if text_op == "like" and not (escape or "").strip():
                    v.add(ErrorCode.LIKE_ESCAPE_REQUIRED, ptr(p, "escape"),
                          '"like" requires an explicit escape character.')
                if f.type is not ValueType.STRING:
                    v.add(ErrorCode.VALUE_TYPE_MISMATCH, ptr(p, "pattern"),
                          f'Text matching requires a string field; "{f.name}" is {f.type.value}.')
            case NullCheck():
                pass  # 无值可校验

    def _extension(self, ext: Extension, f: FieldSpec, model: ModelSpec, p: str, v: Violations) -> None:
        if _is_reserved(ext.op):
            v.add(ErrorCode.RESERVED_OP_NAME, ptr(p, "type"),
                  f'Operator "{ext.op}" is reserved: neutralizing operators are not part of this protocol.')
            return
        spec = model.operator(ext.op)
        if spec is None:
            v.add(ErrorCode.EXTENSION_OP_UNDECLARED, ptr(p, "type"),
                  f'Extension operator "{ext.op}" is not declared by model "{model.name}".')
            return
        if not f.allows_op(ext.op):
            v.add(ErrorCode.OP_NOT_ALLOWED_ON_FIELD, ptr(p, "type"), _op_denied(ext.op, f))
            return
        if spec.arity != len(ext.args):
            v.add(ErrorCode.EXTENSION_ARITY_MISMATCH, ptr(p, "args"),
                  f'Operator "{ext.op}" expects {spec.arity} argument(s), got {len(ext.args)}.')
            return
        base = ptr(p, "args")
        for i, arg in enumerate(ext.args):
            ap = ptr_idx(base, i)
            self._relative_tz(arg, ap, v)
            want = spec.value_types[i] if i < len(spec.value_types) else None
            if want is not None and not compatible(want, arg.type):
                v.add(ErrorCode.VALUE_TYPE_MISMATCH, ap,
                      f'Argument {i} of "{ext.op}" expects {want.value}, got {arg.type.value}.')

    def _bound(self, b, f: FieldSpec, p: str, v: Violations) -> None:
        if isinstance(b, BoundValue):
            self._relative_tz(b.literal, p, v)
            if not compatible(f.type, b.literal.type):
                v.add(ErrorCode.VALUE_TYPE_MISMATCH, p,
                      f'Field "{f.name}" is {f.type.value}, '
                      f'but the bound literal is {b.literal.type.value}.')

    def _relative_tz(self, lit: Literal, p: str, v: Violations) -> None:
        """相对时间必须带时区 —— 跨时区的「昨天」是不同的一天。"""
        if lit.type is ValueType.RELATIVE and not (lit.tz or "").strip():
            v.add(ErrorCode.RELATIVE_TZ_REQUIRED, ptr(p, "tz"),
                  "Relative time literals must declare an IANA timezone.")

    # ----------------------------------------------------------- orderBy

    def _order_by(self, q: Query, aliases: set[str], v: Violations) -> None:
        base = ptr(ROOT, "orderBy")
        for i, o in enumerate(q.order_by):
            if o.ref not in aliases:
                v.add(ErrorCode.ORDER_BY_REF_UNKNOWN, ptr(ptr_idx(base, i), "ref"),
                      f'orderBy.ref "{o.ref}" does not match any select alias. '
                      "Project the column first if you want to sort by it.")

    # ------------------------------------------------------------ limits

    def _limits(self, q: Query, model: ModelSpec, v: Violations) -> None:
        """有效值 = min(request, model.limits)。请求只能收窄，不能放宽。"""
        lim = model.limits

        if lim.max_size > 0 and q.page.limit > lim.max_size:
            v.add(ErrorCode.LIMIT_EXCEEDS_MAX, ptr(ptr(ROOT, "page"), "limit"),
                  f"page.limit {q.page.limit} exceeds the model maximum of {lim.max_size}.")

        ob = ptr(ROOT, "options")
        if lim.timeout_ms > 0 and q.options.timeout_ms > lim.timeout_ms:
            v.add(ErrorCode.OPTIONS_EXCEED_CEILING, ptr(ob, "timeoutMs"),
                  f"options.timeoutMs {q.options.timeout_ms} exceeds the ceiling of {lim.timeout_ms}. "
                  "Options may only narrow limits, never widen them.")
        if lim.max_bytes_scanned > 0 and q.options.max_bytes_scanned > lim.max_bytes_scanned:
            v.add(ErrorCode.OPTIONS_EXCEED_CEILING, ptr(ob, "maxBytesScanned"),
                  f"options.maxBytesScanned exceeds the ceiling of {lim.max_bytes_scanned}.")


# ------------------------------------------------------------------- helper


#: 能裁剪分区的运算符。ne / notIn / isNull / like 都不算 —— 它们不缩小扫描范围。
PRUNING_OPS = frozenset({"eq", "in", "between", "gt", "gte", "lt", "lte"})


def covers(node, field: str) -> bool:
    """谓词树是否「覆盖」某个字段，即能否据此裁剪分区。

    * ``AND`` —— 任一子句覆盖即覆盖
    * ``OR``  —— **所有**子句都覆盖才覆盖（有一支不限定就得全扫）
    * ``NOT`` —— 一律不覆盖，取反不缩小范围

    OR 那条最容易写错：``A OR B`` 里只有 A 带分区谓词，
    引擎仍然要扫 B 覆盖的全部分区。
    """
    if node is None:
        return False
    match node:
        case And(operands=ops):
            return any(covers(c, field) for c in ops)
        case Or(operands=ops):
            return bool(ops) and all(covers(c, field) for c in ops)
        case Not():
            return False
        case _:
            return getattr(node, "field", None) == field and node.op_name() in PRUNING_OPS


def compatible(field_type: ValueType, literal_type: ValueType) -> bool:
    """字面量类型与字段类型是否相容。

    仅允许 int -> decimal 的安全放宽，绝不反向。
    """
    if literal_type is ValueType.NULL:
        return True
    if literal_type is ValueType.RELATIVE:
        return field_type in (ValueType.DATE, ValueType.TIMESTAMP)
    if field_type is literal_type:
        return True
    return field_type is ValueType.DECIMAL and literal_type is ValueType.INT


def _is_reserved(op: str) -> bool:
    tail = op.rsplit(":", 1)[-1].lower()
    return tail in RESERVED_OP_SUFFIXES


def _op_denied(op: str, f: FieldSpec) -> str:
    allowed = sorted(f.allowed_ops) if f.allowed_ops else "(none)"
    return f'Operator "{op}" is not allowed on field "{f.name}". Allowed: {allowed}.'


# ------------------------------------------------------------------ 求值层级


def _lands_in_having(node, model: ModelSpec) -> bool:
    """这个谓词整体落 HAVING 吗。

    任一子句触及度量，整棵子树就得在聚合之后求值 —— 因为 OR / NOT 没法把两层拆开。
    顶层 AND 是唯一能拆的结构。

    与 Java 侧 ``dev.sqp.meta.Clustering.landsInHaving`` 逐条对应。
    """
    if isinstance(node, (And, Or)):
        return any(_lands_in_having(c, model) for c in node.operands)
    if isinstance(node, Not):
        return _lands_in_having(node.operand, model)
    f = model.field(node.field)
    return f is not None and f.kind is FieldKind.MEASURE


def _grouping_keys(q: Query) -> set:
    """查询实际的分组键集合。

    **分过桶的维度投影不算**：``order_time:month`` 分组的是
    ``DATE_FORMAT(order_time, '%Y-%m-01')`` 这个表达式，不是 ``order_time`` 这一列。
    在 HAVING 里引用裸列名，两个引擎都会报「不在 GROUP BY 里」。

    时间抽取（``order_time:monthOfYear``）同理，而且更甚 —— 分组的是
    ``MONTH(order_time)``，连类型都不是原来那个。所以判据是「有没有分桶」
    而不是「有没有粒度」。
    """
    return {p.field for p in q.select
            if isinstance(p, DimensionProjection) and not p.is_bucketed}
