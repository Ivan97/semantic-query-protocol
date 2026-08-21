package dev.sqp.model;

public enum Granularity {
    HOUR("hour"), DAY("day"), WEEK("week"),
    MONTH("month"), QUARTER("quarter"), YEAR("year");

    private final String wire;
    Granularity(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static Granularity fromWire(String s) {
        for (Granularity v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
