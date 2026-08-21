package dev.sqp.sql;

import java.util.List;
import java.util.Objects;

/**
 * 生成的 SQL。
 *
 * <p><b>{@code parameters} 的存在本身就是注入免疫的证据</b>：查询里的每一个
 * 字面量都变成了 {@code ?} 并进入这个列表，绝不拼进 {@code sql} 文本。
 * 协议层「没有字段能承载 SQL 片段」的保证，到这一层落成了「没有值能进入 SQL 文本」。
 *
 * @param preamble 前置语句（如 MaxCompute 的 {@code SETTINGS}），无则为空串
 */
public record SqlStatement(String preamble, String sql, List<Object> parameters) {

    public SqlStatement {
        Objects.requireNonNull(sql, "SqlStatement.sql");
        preamble = preamble == null ? "" : preamble;
        parameters = List.copyOf(parameters == null ? List.of() : parameters);
    }

    /** 便于人读的完整形态。参数仍以 ? 呈现 —— 这份文本永远不该被直接执行。 */
    public String display() {
        return preamble.isEmpty() ? sql : preamble + "\n" + sql;
    }
}
