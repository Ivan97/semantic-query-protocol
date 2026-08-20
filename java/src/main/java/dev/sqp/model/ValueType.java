package dev.sqp.model;

/** 字面量类型。wire 名即 JSON 绑定中 {"t": ...} 的取值。 */
public enum ValueType {
    STRING("string"), INT("int"), DECIMAL("decimal"), BOOL("bool"),
    DATE("date"), TIMESTAMP("timestamp"), NULL("null"), RELATIVE("relative");

    private final String wire;
    ValueType(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public static ValueType fromWire(String s) {
        for (ValueType v : values()) if (v.wire.equals(s)) return v;
        return null;
    }
}
