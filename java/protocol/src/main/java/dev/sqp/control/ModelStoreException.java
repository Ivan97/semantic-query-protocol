package dev.sqp.control;

/**
 * {@link ModelStore} 的失败。
 *
 * <p>做成<b>闭集</b>（sealed）而不是「抛个 RuntimeException 带条消息」，
 * 是因为上层要把它们逐一映射成错误码。开集意味着映射里必然有一个
 * 「其余的都算 INTERNAL」分支，而那个分支会悄悄吞掉本该有专属错误码的情形。
 *
 * <p>存储层<b>不</b>负责把引擎的错误翻译成人话之外的事：
 * 实测 MySQL 的唯一冲突是 {@code SQLState=23000 / errorCode=1062}，
 * Postgres 是 {@code SQLState=23505}。注意 MySQL 的 23000 是<b>笼统的完整性冲突</b>
 * （外键违反也是它），所以判重必须连 {@code errorCode} 一起看 ——
 * 只看 SQLState 会把别的约束错误也当成「模型已存在」。
 */
public sealed class ModelStoreException extends RuntimeException {

    private final String name;

    ModelStoreException(String name, String message) {
        super(message);
        this.name = name;
    }

    /** 出问题的模型名。 */
    public String modelName() { return name; }

    /** 新建时名字已被占用。 */
    public static final class AlreadyExists extends ModelStoreException {
        public AlreadyExists(String name) {
            super(name, "Model \"" + name + "\" already exists.");
        }
    }

    /** 改/删一个不存在的模型。 */
    public static final class NotFound extends ModelStoreException {
        public NotFound(String name) {
            super(name, "Model \"" + name + "\" does not exist.");
        }
    }

    /**
     * 版本对不上 —— 你读到的那一版已经被别人改过了。
     *
     * <p>消息里带上<b>两个</b>版本号。只说「冲突了」的话，调用方连
     * 「我落后了几版」都不知道；带上实际版本，人和程序都能直接下一步。
     */
    public static final class VersionConflict extends ModelStoreException {
        private final String expected;
        private final String actual;

        public VersionConflict(String name, String expected, String actual) {
            super(name, "Model \"" + name + "\" is at version " + actual
                    + ", not " + expected + " — someone changed it since you read it.");
            this.expected = expected;
            this.actual = actual;
        }

        public String expectedVersion() { return expected; }
        /** 存储里当前的版本；模型在检查与读取之间被删掉时为 null。 */
        public String actualVersion() { return actual; }
    }
}
