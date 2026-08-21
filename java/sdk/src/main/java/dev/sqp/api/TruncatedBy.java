package dev.sqp.api;

/** 结果被截断的原因。任何截断都必须显式说出来。 */
public enum TruncatedBy {
    REQUEST_LIMIT("requestLimit"), POLICY_LIMIT("policyLimit"), BYTE_BUDGET("byteBudget");

    private final String wire;
    TruncatedBy(String wire) { this.wire = wire; }
    public String wire() { return wire; }
}
