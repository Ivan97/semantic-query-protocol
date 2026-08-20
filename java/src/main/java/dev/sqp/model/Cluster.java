package dev.sqp.model;

/**
 * 字段是否为聚合结果，决定条件落 WHERE 还是 HAVING。
 * AUTO 覆盖绝大多数情况；TRUE/FALSE 是给窗口函数、派生列这类推断不了的
 * 边角留的逃生口 —— 注意它开在模型定义上，而不是开给调用方。
 */
public enum Cluster {
    AUTO("auto"), TRUE("true"), FALSE("false");

    private final String wire;
    Cluster(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static Cluster fromWire(String s) {
        for (Cluster v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
