package dev.sqp.model;

public enum FillMode {
    ZERO("zero"), NULL("null"), PREVIOUS("previous");

    private final String wire;
    FillMode(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static FillMode fromWire(String s) {
        for (FillMode v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
