package dev.sqp.model;

/** 投影作用域。ALL 表示全量汇总，不受分页影响（列表底部的「合计」行）。 */
public enum Scope {
    PAGE("page"), ALL("all");

    private final String wire;
    Scope(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static Scope fromWire(String s) {
        for (Scope v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
