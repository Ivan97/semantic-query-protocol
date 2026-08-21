package dev.sqp.model;

public enum TextOp {
    LIKE("like"), STARTS_WITH("startsWith"), ENDS_WITH("endsWith");

    private final String wire;
    TextOp(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static TextOp fromWire(String s) {
        for (TextOp v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
