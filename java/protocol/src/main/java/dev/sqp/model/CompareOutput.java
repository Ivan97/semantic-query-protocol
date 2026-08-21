package dev.sqp.model;

public enum CompareOutput {
    VALUE("value"), DELTA("delta"), RATIO("ratio");

    private final String wire;
    CompareOutput(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static CompareOutput fromWire(String s) {
        for (CompareOutput v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
