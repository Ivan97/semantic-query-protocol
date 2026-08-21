package dev.sqp.model;

/** 核心比较运算符。规范性闭集，语义不可重载。 */
public enum CompareOp {
    EQ("eq"), NE("ne"), GT("gt"), GTE("gte"), LT("lt"), LTE("lte");

    private final String wire;
    CompareOp(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static CompareOp fromWire(String s) {
        for (CompareOp v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
