package dev.sqp.api;

import dev.sqp.validate.ErrorCategory;
import dev.sqp.validate.Violation;

import java.util.Objects;

/**
 * 面向调用方的错误。
 *
 * <p>四个字段各司其职，缺一个调用方就得靠猜：
 * <ul>
 *   <li>{@code category} —— 路由：是参数错、无权限、超限、还是集群故障</li>
 *   <li>{@code code} —— 分支：稳定枚举，可以写 if</li>
 *   <li>{@code target} —— 定位：JSON Pointer，前端可直接高亮</li>
 *   <li>{@code retryable} —— 决策：该不该重试</li>
 * </ul>
 *
 * <p>只有一个 {@code isSuccess()} 布尔的接口，会让所有调用方退化成同一种写法：
 * 出错就返回 null，把「参数写错了」和「集群挂了」压成一种情况。
 */
public record SqpError(String code, ErrorCategory category, String message,
                       String target, boolean retryable, String traceId) {

    public SqpError {
        Objects.requireNonNull(code, "SqpError.code");
        Objects.requireNonNull(category, "SqpError.category");
    }

    public static SqpError from(Violation v, String traceId) {
        return new SqpError(v.code(), v.category(), v.message(), v.target(), v.retryable(), traceId);
    }

    public int httpStatus()  { return category.httpStatus(); }
    public String grpcCode() { return category.grpcCode(); }
}
