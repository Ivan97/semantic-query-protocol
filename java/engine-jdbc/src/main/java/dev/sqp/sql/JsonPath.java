package dev.sqp.sql;

import java.util.ArrayList;
import java.util.List;

/**
 * 中性 JSON 路径的解析。所有方言共用一份。
 *
 * <p>子集是 {@code $.name(.name)*} —— 数组下标与通配符<b>不在闭集里</b>，
 * 因为三个引擎对它们的解释并不一致（越界返回什么、多值怎么展开，各有各的答案）。
 * 默认拒绝：将来要支持就补进闭集并把语义写死，而不是让每个方言自己解释。
 *
 * <p>路径已经在<b>模型装载期</b>被 lint 校验过（见 {@code ModelLinter} 的
 * {@code JSON_PATH}）。这里再校验一次不是重复：共用代码不该假设调用方
 * 一定走过那条路，而且失败在这里比拼出一段错 SQL 强。
 */
public final class JsonPath {

    private JsonPath() {}

    /** {@code $.vip.level} → {@code ["vip", "level"]}。 */
    public static List<String> segments(String path) {
        if (path == null || !path.startsWith("$.")) {
            throw new IllegalArgumentException(
                    "JSON path must look like $.name(.name)*, got: " + path);
        }
        List<String> out = new ArrayList<>();
        for (String seg : path.substring(2).split("\\.", -1)) {
            if (!isIdentifier(seg)) {
                throw new IllegalArgumentException(
                        "JSON path segment \"" + seg + "\" is outside the neutral subset "
                        + "(identifiers only; array indexes and wildcards are not portable).");
            }
            out.add(seg);
        }
        return out;
    }

    /** 只认 ASCII —— 与 {@code ModelLinter.JSON_PATH} 的 {@code [A-Za-z_][A-Za-z0-9_]*} 逐字一致。 */
    private static boolean isIdentifier(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = c == '_'
                    || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (i > 0 && c >= '0' && c <= '9');
            if (!ok) return false;
        }
        return true;
    }
}
