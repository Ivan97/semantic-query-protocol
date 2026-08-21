package dev.sqp.sql;

import dev.sqp.model.Page;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 基于行偏移的游标编解码。<b>有 OFFSET 的方言共用这一份</b>。
 *
 * <p>抽出来的理由与 {@link PartitionValues} 相同：这不是引擎差异，
 * 是同一个游标格式的两次实现。各写一份，迟早有一边漏掉边界检查。
 *
 * <p><b>这个实现有个已知的弱点</b>，用它的方言都继承了：偏移量分页要求两次
 * 查询的行序一致，而没有全序 ORDER BY 时任何引擎都不保证这一点
 * （并发写、优化器换计划）。套一层 base64 并不能改变这个事实 ——
 * 它只是让调用方不去解析它。要真正解决得改成 keyset 分页：
 * 把排序键值编进游标，并拒绝无全序排序的查询。见 HANDOFF §8。
 */
final class OffsetCursors {

    private OffsetCursors() {}

    /**
     * 解不出来就<b>报错</b>，不要当成 0。
     *
     * <p>返回 0 意味着「回到第一页」，而调用方以为自己在翻第 51 页 ——
     * 翻页循环要么无限重复第一页，要么静默漏掉中间所有行。
     * 换引擎、串了两个方言的游标、游标被截断，都会走到这里。
     *
     * @param family 方言名，只用于错误消息 —— 让「拿错了游标」这件事一眼可读
     */
    static long decode(String cursor, String family) {
        if (cursor == null || cursor.isBlank()) return 0;
        String s;
        try {
            s = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("游标无法解码，不是合法的 base64url: " + cursor, e);
        }
        if (!s.startsWith("o=")) {
            // 很可能是别的方言签发的游标 —— 游标对调用方不透明，
            // 但对签发它的方言必须是可识别的
            throw new IllegalArgumentException("游标不是 " + family + " 方言签发的: " + cursor);
        }
        long offset;
        try {
            offset = Long.parseLong(s.substring(2));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("游标里的偏移量不是整数: " + cursor, e);
        }
        if (offset < 0) {
            throw new IllegalArgumentException("游标里的偏移量为负: " + offset);
        }
        return offset;
    }

    static String encode(long offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("o=" + offset).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 满页才给下一页游标。
     *
     * <p>不足一页说明已经到底 —— 此时仍然发个游标出去，会让调用方多打一次
     * 必然为空的请求，而「空结果」和「到底了」在调用方看来是分不开的。
     */
    static String next(Page page, long returnedRows, String family) {
        if (page == null || page.limit() <= 0 || returnedRows < page.limit()) return null;
        return encode(decode(page.cursor(), family) + page.limit());
    }
}
