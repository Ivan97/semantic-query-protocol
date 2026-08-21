package dev.sqp.model;

public enum Agg {
    SUM("sum"), AVG("avg"), MIN("min"), MAX("max"),
    COUNT("count"), COUNT_DISTINCT("countDistinct");

    private final String wire;
    Agg(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static Agg fromWire(String s) {
        for (Agg v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
