package dev.sqp.validate;

/**
 * 错误类别。同时映射到 HTTP 状态码与 gRPC status code，
 * 让哑客户端和中间代理也能正确处理，而不必理解业务错误码。
 */
public enum ErrorCategory {
    INVALID_REQUEST   ("INVALID_REQUEST",    400, "INVALID_ARGUMENT",   false),
    PERMISSION_DENIED ("PERMISSION_DENIED",  403, "PERMISSION_DENIED",  false),
    RESOURCE_EXHAUSTED("RESOURCE_EXHAUSTED", 429, "RESOURCE_EXHAUSTED", true),
    TIMEOUT           ("TIMEOUT",            504, "DEADLINE_EXCEEDED",  true),
    UNAVAILABLE       ("UNAVAILABLE",        503, "UNAVAILABLE",        true),
    INTERNAL          ("INTERNAL",           500, "INTERNAL",           false);

    private final String wire;
    private final int httpStatus;
    private final String grpcCode;
    private final boolean retryable;

    ErrorCategory(String wire, int httpStatus, String grpcCode, boolean retryable) {
        this.wire = wire; this.httpStatus = httpStatus;
        this.grpcCode = grpcCode; this.retryable = retryable;
    }

    public String wire()      { return wire; }
    public int httpStatus()   { return httpStatus; }
    public String grpcCode()  { return grpcCode; }
    /** 默认可重试性。调用方不必靠猜：参数写错重试一万次没用，集群抖动重试一次就好。 */
    public boolean retryable() { return retryable; }
}
