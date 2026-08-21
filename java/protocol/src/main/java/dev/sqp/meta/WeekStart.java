package dev.sqp.meta;

/**
 * 周起始日。影响 {@code granularity = week} 的截断。
 *
 * <p>模型级声明，不是请求级 —— 同一张报表的「周」定义不能随请求变，否则同一个
 * 看板里两个组件会给出不同的周聚合，而且没人会发现。与 {@link Cluster} 的
 * 逃生口是同一条原则：弹性开在模型定义上，不开给调用方。
 */
public enum WeekStart {
    MONDAY("monday"),   // ISO-8601 默认
    SUNDAY("sunday");

    private final String wire;
    WeekStart(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static WeekStart fromWire(String s) {
        for (WeekStart w : values()) if (w.wire.equals(s)) return w;
        return null;
    }
}
