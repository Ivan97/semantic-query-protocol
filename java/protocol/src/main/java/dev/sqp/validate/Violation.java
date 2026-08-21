package dev.sqp.validate;

import java.util.Objects;

/**
 * 一条校验失败。
 *
 * @param target 指向请求体中出错位置的 JSON Pointer，例如 {@code /select/2/measure}。
 *               这是把「报错」从一段文字变成可交互对象的关键：BI 前端拿到它
 *               就能直接高亮那一个筛选条件，而不是弹一个用户看不懂的字符串。
 *               成本极低，却几乎没人做。
 */
public record Violation(String code, ErrorCategory category, String message,
                        String target, boolean retryable) {

    public Violation {
        Objects.requireNonNull(code, "Violation.code");
        Objects.requireNonNull(category, "Violation.category");
        Objects.requireNonNull(target, "Violation.target");
    }

    public static Violation of(String code, String target, String message) {
        return new Violation(code, ErrorCategory.INVALID_REQUEST, message, target, false);
    }

    @Override public String toString() { return code + " @ " + target; }
}
