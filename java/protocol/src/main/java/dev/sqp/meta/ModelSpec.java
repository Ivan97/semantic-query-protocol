package dev.sqp.meta;

import dev.sqp.model.Predicate;
import java.util.*;

/**
 * 语义模型。
 *
 * <p>{@code rowFilter} 是行级安全谓词，服务端始终把它与用户谓词树做 AND。
 * 声明式而非命令式钩子：「忘了加」的是模型而不是调用点，
 * 而模型的数量比调用点少两个数量级，审计成本天差地别。
 * 该字段仅存在于服务端配置，不出现在对外的模型元数据响应中。
 */
public record ModelSpec(
        String name,
        String displayName,
        List<FieldSpec> fields,
        List<OperatorSpec> operators,
        Limits limits,
        Predicate rowFilter,
        EngineSpec engine,
        WeekStart weekStart,
        PhysicalBinding physical) {

    public ModelSpec {
        Objects.requireNonNull(name, "ModelSpec.name");
        fields    = List.copyOf(Objects.requireNonNull(fields, "ModelSpec.fields"));
        operators = List.copyOf(operators == null ? List.of() : operators);
        if (limits == null) limits = Limits.NONE;
        if (weekStart == null) weekStart = WeekStart.MONDAY;
    }

    /** 是否开启能力检查。缺省 engine 时整体关闭，存量模型不受影响。 */
    public boolean hasEngine() { return engine != null; }

    public Optional<FieldSpec> field(String name) {
        for (FieldSpec f : fields) if (f.name().equals(name)) return Optional.of(f);
        return Optional.empty();
    }

    public Optional<OperatorSpec> operator(String name) {
        for (OperatorSpec o : operators) if (o.name().equals(name)) return Optional.of(o);
        return Optional.empty();
    }
}
