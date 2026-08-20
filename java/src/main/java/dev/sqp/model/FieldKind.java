package dev.sqp.model;

public enum FieldKind {
    DIMENSION("dimension"), MEASURE("measure");

    private final String wire;
    FieldKind(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static FieldKind fromWire(String s) {
        for (FieldKind v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
