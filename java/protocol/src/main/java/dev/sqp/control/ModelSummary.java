package dev.sqp.control;

import java.time.Instant;
import java.util.Objects;

/**
 * {@code ListModels} 的一行 —— 只有身份与版本，<b>不带文档</b>。
 *
 * <p>列表不返回文档是刻意的：一个装着几百个模型的控制面，
 * 列表接口一次拖回几 MB JSON 只为了显示名字，是个默认就错的形状。
 * 要文档就点开一个，走 {@code get(name)}。
 */
public record ModelSummary(String name, String version, Instant updatedAt) {
    public ModelSummary {
        Objects.requireNonNull(name, "ModelSummary.name");
        Objects.requireNonNull(version, "ModelSummary.version");
        Objects.requireNonNull(updatedAt, "ModelSummary.updatedAt");
    }
}
