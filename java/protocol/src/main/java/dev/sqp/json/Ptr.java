package dev.sqp.json;

/** RFC 6901 JSON Pointer 构造。 */
public final class Ptr {
    private Ptr() {}

    public static final String ROOT = "";

    public static String key(String base, String segment) {
        return base + "/" + escape(segment);
    }

    public static String idx(String base, int i) {
        return base + "/" + i;
    }

    private static String escape(String s) {
        return s.replace("~", "~0").replace("/", "~1");
    }
}
