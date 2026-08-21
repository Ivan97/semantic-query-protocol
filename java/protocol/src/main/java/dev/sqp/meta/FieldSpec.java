package dev.sqp.meta;

import dev.sqp.model.*;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 字段能力声明。这一份声明同时是三样东西：
 * <ol>
 *   <li>安全边界 —— 服务端据此拒绝越权请求</li>
 *   <li>UI 契约 —— BI 前端据此只渲染该字段允许的运算符</li>
 *   <li>治理载体 —— 能力随模型版本演进，不散落在各处代码里</li>
 * </ol>
 *
 * <p><b>默认拒绝：</b>{@code allowedOps} 为空即表示该字段不可用于任何过滤条件。
 *
 * <p>对照：某些实现的字段级白名单默认为空数组、含义却是「全部允许」，
 * 于是新加一个字段自动获得全部查询能力，包括模糊匹配。机制是对的，
 * 默认值反了。此处取其机制，反其默认。
 *
 * <p>{@code expr} 非空即<b>计算字段</b>：值不来自同名列，而是由
 * {@link FieldExpr} 算出来。这对调用方是<b>完全透明的</b> ——
 * 它看到的还是一个普通字段，上面三样东西一件都不变。
 */
public record FieldSpec(
        String name,
        FieldKind kind,
        ValueType type,
        String displayName,
        String unit,
        boolean selectable,
        boolean filterable,
        boolean groupable,
        boolean temporal,
        Set<String> allowedOps,
        Set<Agg> allowedAggs,
        Agg defaultAgg,
        Cluster cluster,
        FieldExpr expr) {

    public FieldSpec {
        Objects.requireNonNull(name, "FieldSpec.name");
        Objects.requireNonNull(kind, "FieldSpec.kind");
        Objects.requireNonNull(type, "FieldSpec.type");
        allowedOps  = Set.copyOf(allowedOps  == null ? Set.of() : allowedOps);
        allowedAggs = Set.copyOf(allowedAggs == null ? Set.of() : allowedAggs);
        if (cluster == null) cluster = Cluster.AUTO;
    }

    /** 计算字段：值由 {@link #expr()} 算出，而不是取同名物理列。 */
    public boolean isComputed() { return expr != null; }

    /** 默认拒绝：未在白名单中出现的运算符一律不允许。 */
    public boolean allowsOp(String opName) {
        return allowedOps.contains(opName);
    }

    public boolean allowsAgg(Agg agg) {
        return allowedAggs.contains(agg);
    }

    /**
     * 该字段上的条件应落 WHERE 还是 HAVING。
     * 由字段性质推导，不由调用方标记 —— 让调用方标记就必然出现
     * 「标记与实际不符」的冲突，而冲突时以谁为准是讲不清楚的。
     */
    public boolean isClustered(List<String> groupByFields) {
        return switch (cluster) {
            case TRUE  -> true;
            case FALSE -> false;
            case AUTO  -> kind == FieldKind.MEASURE || !groupByFields.contains(name);
        };
    }
}
