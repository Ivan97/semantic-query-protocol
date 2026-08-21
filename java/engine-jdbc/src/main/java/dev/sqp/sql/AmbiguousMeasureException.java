package dev.sqp.sql;

import java.util.List;

/**
 * 同一度量在 select 里以多种聚合出现，而某个谓词只写了字段名。
 *
 * <p>「均值 ≥ 1500」与「总和 ≥ 1500」是两个不同的问题。挑一个是在替调用方
 * 做决定，而挑错的代价是一份<b>看着完全正常的错结果</b> ——
 * 没有异常、没有告警，只是行数不对。
 *
 * <p>继承 {@link IllegalArgumentException} 是有意的：它表示<b>调用方的查询
 * 说不清楚</b>，不是实现的 bug。执行器据此映射成 {@code INVALID_REQUEST}
 * 而不是 {@code INTERNAL} —— 后者会让调用方以为是服务端坏了，去重试。
 */
public final class AmbiguousMeasureException extends IllegalArgumentException {

    private final String field;
    private final List<String> shapes;

    AmbiguousMeasureException(String field, List<String> shapes) {
        super("度量 " + field + " 在 select 里有 " + shapes.size()
              + " 种聚合形态 " + shapes + "，谓词只写字段名无法判定引用哪一列。"
              + "请改为引用具体的输出列，或让该度量只以一种聚合出现。");
        this.field = field;
        this.shapes = List.copyOf(shapes);
    }

    public String field() { return field; }
    public List<String> shapes() { return shapes; }
}
