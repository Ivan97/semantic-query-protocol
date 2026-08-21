package dev.sqp.sql;

import java.util.List;
import java.util.Objects;

/**
 * 生成的 SQL。
 *
 * <p><b>{@code parameters} 的存在本身就是注入免疫的证据</b>：查询里的每一个
 * 字面量都变成了 {@code ?} 并进入这个列表，绝不拼进 {@code sql} 文本。
 * 协议层「没有字段能承载 SQL 片段」的保证，到这一层落成了
 * 「<b>请求来的值</b>绝不进入 SQL 文本」。
 *
 * <p><b>这句话对输出别名不成立</b> —— 别名是标识符，{@code AS ?} 不是合法 SQL，
 * 绑不了参数。它是请求里唯一会进入 {@code sql} 文本的内容，靠引号翻倍阻断。
 * 见 {@code docs/dialect.md} 的「输出别名是唯一的例外」。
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
