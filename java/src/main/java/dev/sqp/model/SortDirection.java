package dev.sqp.model;

public enum SortDirection {
    ASC("asc"), DESC("desc");

    private final String wire;
    SortDirection(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static SortDirection fromWire(String s) {
        for (SortDirection v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
