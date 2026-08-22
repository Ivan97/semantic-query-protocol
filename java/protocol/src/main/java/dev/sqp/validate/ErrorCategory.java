package dev.sqp.validate;

/**
 * 错误类别。同时映射到 HTTP 状态码与 gRPC status code，
 * 让哑客户端和中间代理也能正确处理，而不必理解业务错误码。
 */
public enum ErrorCategory {
    INVALID_REQUEST   ("INVALID_REQUEST",    400, "INVALID_ARGUMENT",   false),
    PERMISSION_DENIED ("PERMISSION_DENIED",  403, "PERMISSION_DENIED",  false),
    RESOURCE_EXHAUSTED("RESOURCE_EXHAUSTED", 429, "RESOURCE_EXHAUSTED", true),
    /**
     * 乐观并发失败 —— 你读到的那一版已经被别人改过了。
     *
     * <p><b>可重试，而且是这一整个枚举里唯一「重试的正确做法不是原样重发」的那个</b>：
     * 重读、把自己的改动叠上去、再写一次。原样重发只会再冲突一次。
     *
     * <p>gRPC 的 {@code ABORTED} 正是为这件事定义的（文档里的例子就是
     * 「事务中止、序列器检查失败」），HTTP 的 409 同理。
     * 没有它的话，版本冲突只能挤进 {@code INVALID_REQUEST}/400 ——
     * 而 400 的含义是「你的请求本身有毛病」，会让调用方去检查参数，
     * 那是完全错误的方向。
     */
    CONFLICT          ("CONFLICT",           409, "ABORTED",            true),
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
