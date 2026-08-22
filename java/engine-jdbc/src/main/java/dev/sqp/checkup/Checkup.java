package dev.sqp.checkup;

import java.util.List;
import java.util.Objects;

/**
 * 一次体检的报告。
 *
 * @param model    被体检的模型名
 * @param family   在哪个引擎上量的 —— 同一份模型在两个库上的数据可能不同，
 *                 报告不写清在哪量的就没法复查
 * @param findings 发现，按<b>发现顺序</b>排（模型粒度在前，关系按声明顺序）
 */
public record Checkup(String model, String family, List<Finding> findings) {

    public Checkup {
        Objects.requireNonNull(model, "Checkup.model");
        Objects.requireNonNull(family, "Checkup.family");
        findings = List.copyOf(Objects.requireNonNull(findings, "Checkup.findings"));
    }

    public List<Finding> of(Severity s) {
        return findings.stream().filter(f -> f.severity() == s).toList();
    }

    /**
     * 能不能发布。
     *
     * <p><b>只有 {@link Severity#VIOLATION} 拦发布。</b>
     * WARNING 不拦是有代价的 —— 「inner 会丢 2 行」这种事作者可能真的想要，
     * 拦下来只会让人学会点「忽略」。而 VIOLATION 那一档拦的全是
     * <b>没人会来报障的错</b>，所以它必须硬。
     */
    public boolean publishable() {
        return findings.stream().noneMatch(f -> f.severity() == Severity.VIOLATION);
    }
}
