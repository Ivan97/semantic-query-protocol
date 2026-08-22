package dev.sqp.meta;

import dev.sqp.model.Predicate;
import java.util.*;

/**
 * 语义模型。
 *
 * <p>{@code grain} 声明<b>一行代表什么</b> —— 哪几个字段唯一确定一行。
 * 用<b>字段名</b>而不是物理列名表达：它是建模声明不是存储细节，
 * 物理表换绑之后这句话依然成立，调用方也看得到它
 * （{@code countDistinct} 里「一个」的定义就是它）。
 *
 * <p>粒度不是注释，是<b>可执行的断言</b>：
 * {@code JdbcExecutionTest} 会拿两个引擎真去验证它确实唯一。
 * 声明错的粒度比没有粒度更危险 —— 它会让扇出判定与预聚合选择一起错，
 * 而且错得静默。设计见 {@code docs/design/semantic-layer.md}。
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
        PhysicalBinding physical,
        List<String> grain,
        ComparePolicy comparePolicy) {

    public ModelSpec {
        Objects.requireNonNull(name, "ModelSpec.name");
        fields    = List.copyOf(Objects.requireNonNull(fields, "ModelSpec.fields"));
        operators = List.copyOf(operators == null ? List.of() : operators);
        grain     = List.copyOf(grain == null ? List.of() : grain);
        if (limits == null) limits = Limits.NONE;
        if (weekStart == null) weekStart = WeekStart.MONDAY;
        // 默认严格 —— 与协议里所有其它默认同向。见 ComparePolicy 的类注释
        if (comparePolicy == null) comparePolicy = ComparePolicy.STRICT;
    }

    /**
     * 粒度是否已声明。
     *
     * <p>没声明不是错误 —— 存量模型不受影响，与 {@link #hasEngine()} 同一条原则。
     * 但依赖粒度的能力（关系、预聚合选择）对它们不可用，装载期会发一条告警。
     */
    public boolean hasGrain() { return !grain.isEmpty(); }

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
