package dev.sqp;

import dev.sqp.validate.ErrorCode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 错误码表与实现的一致性。
 *
 * <p>{@code docs/api.md} 把「N 个错误码全表」当成卖点，那它就得是**全**表。
 * 这组测试让那句话名副其实。
 *
 * <p>存在的理由是一次真实的漂移：加计算字段那一轮新增了 5 个模型 lint 错误码，
 * 方言文档里写了、`ErrorCode` 里有了、两个语言都实现了，**唯独 api.md 的
 * 错误码表没跟上** —— 而它恰恰是调用方唯一会去查的那张表。
 * 少一个码，调用方就会在一个自己没见过的 code 上写不出分支。
 *
 * <p>错误码是「只增不改」的对外契约，所以这种漂移不会自己暴露：
 * 表里少一行，没有任何测试会红，直到有人按文档写代码然后收到一个未知的 code。
 */
class ErrorCodeDocTest {

    /** 表里的 code 写成 {@code | `SOME_CODE` | ...}。 */
    private static final Pattern ROW = Pattern.compile("^\\|\\s*`([A-Z][A-Z0-9_]*)`", Pattern.MULTILINE);

    private static Path root() {
        for (String c : new String[]{"..", ".", "../.."}) {
            if (Files.isDirectory(Path.of(c, "docs"))) return Path.of(c);
        }
        throw new IllegalStateException("docs/ not found");
    }

    private static Set<String> declared() throws Exception {
        Set<String> out = new TreeSet<>();
        for (Field f : ErrorCode.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == String.class) {
                out.add((String) f.get(null));
            }
        }
        return out;
    }

    private static Set<String> documented() throws Exception {
        String md = Files.readString(root().resolve("docs/api.md"));
        String table = md.substring(md.indexOf("## 错误码表"));
        Set<String> out = new LinkedHashSet<>();
        Matcher m = ROW.matcher(table);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    @Test
    void everyErrorCodeAppearsInTheDocumentedTable() throws Exception {
        Set<String> missing = new TreeSet<>(declared());
        missing.removeAll(documented());
        assertTrue(missing.isEmpty(),
                () -> "docs/api.md 的错误码表缺了这些码：" + missing
                        + "。它是调用方唯一会查的那张表，少一行就意味着"
                        + "有人会在一个自己没见过的 code 上写不出分支。");
    }

    @Test
    void theTableDoesNotInventCodesThatDoNotExist() throws Exception {
        // 反向：表里写了但 ErrorCode 里没有 —— 通常是改名后忘了同步文档，
        // 调用方照着写分支，那个分支永远不会命中
        Set<String> ghosts = new TreeSet<>(documented());
        ghosts.removeAll(declared());
        assertTrue(ghosts.isEmpty(),
                () -> "docs/api.md 写了不存在的错误码：" + ghosts);
    }

    @Test
    void theHeadlineCountMatchesReality() throws Exception {
        // README 上那句「N 个错误码全表」也会过时 —— 它曾经停在 33，而实际有 62
        String readme = Files.readString(root().resolve("README.md"));
        int n = declared().size();
        assertTrue(readme.contains(n + " 个错误码全表"),
                () -> "README 里的错误码数量与实现不符，实际是 " + n + " 个");
    }
}
