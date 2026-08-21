package dev.sqp.compact;

import com.fasterxml.jackson.databind.JsonNode;
import dev.sqp.validate.Violation;

import java.util.List;
import java.util.Optional;

/**
 * 紧凑绑定的解析 + 校验结果。
 *
 * @param canonical 脱糖后的规范形式，即 {@code ?echo=canonical} 要返回的内容。
 *                  调用方可以把它复制走，从紧凑形式平滑升级到规范形式。
 */
public record CompactResult(boolean valid, JsonNode canonical, List<Violation> violations) {

    public CompactResult {
        violations = List.copyOf(violations == null ? List.of() : violations);
    }

    public Optional<JsonNode> canonicalOpt() { return Optional.ofNullable(canonical); }
}
