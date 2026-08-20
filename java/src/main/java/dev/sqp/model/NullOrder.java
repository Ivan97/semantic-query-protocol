package dev.sqp.model;

/** NULL 排序位置。协议里显式提供它，下游就不必手写 (-col) DESC 之类的 hack。 */
public enum NullOrder {
    FIRST("first"), LAST("last");

    private final String wire;
    NullOrder(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static NullOrder fromWire(String s) {
        for (NullOrder v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
