"""Semantic Query Protocol —— Python 校验器。

用法::

    from sqp.validator import ModelRegistry, QueryValidator, load_model

    registry = ModelRegistry().register(load_model("model.hotel_trade.json"))
    result = QueryValidator(registry).validate_json(request_body)
    if not result.valid:
        for v in result.violations:
            print(v.code, v.target, v.message)
"""

from .ast import (
    Agg, And, ArgRule, Between, BoundValue, Comparison, DimensionProjection,
    Extension, FieldKind, Fn, InList, Literal, MeasureProjection, Not, NullCheck,
    HintValue, Or, OrderBy, Page, Query, QueryOptions, RequestContext, Ret, Scope,
    TextMatch, Unbounded, ValueType,
)
from .compact import CompactParser, CompactResult
from .core import QueryValidator, ValidationResult, compatible, covers
from .lint import ModelLintResult, lint, lint_document
from .errors import (ErrorCategory, ErrorCode, ValidationWarning, Violation,
                     Violations, WarningCode)
from .reader import QueryReader
from .writer import canonical_string, query_hash, write
from .spec import (
    Capability, CapabilitySupport, EngineSpec, ExprCall, ExprColumn, ExprConst,
    ExprFieldRef, ExprNative, FieldSpec, Limits, ModelRegistry,
    HintSpec, ModelSpec, OperatorSpec, PartitionKey, PhysicalBinding, WeekStart,
    load_engines, load_model, model_from_dict,
)

__all__ = [
    "QueryValidator", "ValidationResult", "QueryReader", "compatible", "covers",
    "write", "canonical_string", "query_hash",
    "lint", "lint_document", "ModelLintResult",
    "CompactParser", "CompactResult",
    "ErrorCode", "ErrorCategory", "Violation", "Violations",
    "ValidationWarning", "WarningCode",
    "Capability", "CapabilitySupport", "EngineSpec", "WeekStart",
    "PartitionKey", "PhysicalBinding", "HintSpec", "HintValue",
    "ModelRegistry", "ModelSpec", "FieldSpec", "OperatorSpec", "Limits",
    "load_model", "load_engines", "model_from_dict",
    "Query", "Page", "OrderBy", "RequestContext", "QueryOptions",
    "DimensionProjection", "MeasureProjection",
    "And", "Or", "Not", "Comparison", "InList", "Between", "NullCheck",
    "TextMatch", "Extension", "Literal", "BoundValue", "Unbounded",
    "ValueType", "FieldKind", "Agg", "Scope",
    "Fn", "Ret", "ArgRule",
    "ExprCall", "ExprColumn", "ExprConst", "ExprFieldRef", "ExprNative",
]
