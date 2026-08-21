package dev.sqp.validate;

import java.util.ArrayList;
import java.util.List;

/**
 * 违规收集器。
 *
 * <p>刻意收集全部问题而非首个即抛：调用方修一个错、重试、再撞下一个错，
 * 是很糟糕的开发体验，对 BI 前端尤其如此 —— 它需要一次性把所有出错的
 * 筛选条件都标出来。
 */
public final class Violations {

    private final List<Violation> list = new ArrayList<>();

    public void add(String code, String target, String message) {
        list.add(Violation.of(code, target, message));
    }

    public void add(Violation v) { list.add(v); }

    public boolean isEmpty()      { return list.isEmpty(); }
    public int size()             { return list.size(); }
    public List<Violation> list() { return List.copyOf(list); }
}
