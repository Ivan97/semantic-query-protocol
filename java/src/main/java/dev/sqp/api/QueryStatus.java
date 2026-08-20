package dev.sqp.api;

/** 查询生命周期状态。同步与异步共用同一组取值。 */
public enum QueryStatus {
    RUNNING("running"), SUCCEEDED("succeeded"), FAILED("failed"), CANCELED("canceled");

    private final String wire;
    QueryStatus(String wire) { this.wire = wire; }
    public String wire() { return wire; }

    public boolean terminal() { return this != RUNNING; }
}
