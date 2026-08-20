package dev.sqp.meta;

import dev.sqp.model.ValueType;
import java.util.List;
import java.util.Objects;

/**
 * 扩展运算符声明。
 *
 * <p>不声明元数与值类型，校验器和前端就无法处理它 —— 所以声明是强制的。
 * 有了这份声明，通用校验器只需读一次模型元数据就能判定任意请求是否合法，
 * 于是我们在不冻结运算符列表的前提下，拿到了闭集真正有价值的那部分。
 */
public record OperatorSpec(String name, int arity, List<ValueType> valueTypes, String description) {
    public OperatorSpec {
        Objects.requireNonNull(name, "OperatorSpec.name");
        valueTypes = List.copyOf(valueTypes == null ? List.of() : valueTypes);
    }
}
