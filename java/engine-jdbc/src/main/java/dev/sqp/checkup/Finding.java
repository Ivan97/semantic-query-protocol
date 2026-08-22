package dev.sqp.checkup;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 一条体检发现。
 *
 * @param code     分类码，分档由它自带
 * @param target   JSON Pointer，指向模型里那句声明 —— 与校验违规同一种定位方式，
 *                 这样前端可以用同一套代码把它标在同一个位置上
 * @param message  给人看的一句话
 * @param measured <b>量出来的数字</b>。有它才能把「声明是假的」变成
 *                 「声明说最多 1 行，实测最多 2 行」—— 前者是断言，后者是证据
 */
public record Finding(CheckupCode code, String target, String message,
                      Map<String, Long> measured) {

    public Finding {
        Objects.requireNonNull(code, "Finding.code");
        Objects.requireNonNull(target, "Finding.target");
        Objects.requireNonNull(message, "Finding.message");
        // 保序：数字的呈现顺序是有意义的（rows 在 combos 前面才读得懂）
        measured = Collections.unmodifiableMap(
                new LinkedHashMap<>(measured == null ? Map.of() : measured));
    }

    public Severity severity() { return code.severity(); }

    @Override
    public String toString() {
        return severity() + " " + code + " @ " + target + " " + measured;
    }
}
