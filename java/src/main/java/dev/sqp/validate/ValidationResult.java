package dev.sqp.validate;

import dev.sqp.model.Query;
import java.util.List;
import java.util.Optional;

/**
 * 校验结果。
 *
 * @param query 仅在 valid 为 true 时存在 —— 一个校验通过的 Query 值对象，
 *              可以安全地交给下游做 SQL 生成。
 */
public record ValidationResult(boolean valid, List<Violation> violations,
                               List<ValidationWarning> warnings, Query query) {

    public ValidationResult {
        violations = List.copyOf(violations == null ? List.of() : violations);
        warnings   = List.copyOf(warnings   == null ? List.of() : warnings);
    }

    public static ValidationResult ok(Query q) {
        return new ValidationResult(true, List.of(), List.of(), q);
    }

    public static ValidationResult ok(Query q, List<ValidationWarning> ws) {
        return new ValidationResult(true, List.of(), ws, q);
    }

    public static ValidationResult failed(List<Violation> vs) {
        return new ValidationResult(false, vs, List.of(), null);
    }

    public static ValidationResult failed(List<Violation> vs, List<ValidationWarning> ws) {
        return new ValidationResult(false, vs, ws, null);
    }

    public Optional<Query> queryOpt() { return Optional.ofNullable(query); }
}
