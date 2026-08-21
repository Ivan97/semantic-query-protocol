package dev.sqp.meta;

import dev.sqp.model.HintValue;

import java.util.List;
import java.util.Objects;

/**
 * 执行提示的声明。
 *
 * <p><b>绝不做自由 KV 透传。</b>自由透传看起来只是少写几行代码，实际代价是三条：
 * 调用方代码绑死引擎（而「换引擎不动调用方」正是语义层存在的理由）；
 * 无法校验、无法审计；以及它是个注入面 —— 有些引擎的 session property
 * 能改语义、能读文件、能改权限上下文。
 *
 * <p>名字必须是<b>协议中立的语义名</b>（{@code splitSize}），不是引擎原生名
 * （{@code odps.sql.mapper.split.size}）。映射写在 Dialect 里。
 *
 * <p>中立命名要保守：只给确实跨引擎有共同语义的东西命名。抽象错了，
 * 将来所有引擎都得围着这个错误的名字做适配 —— 宁可少抽象几个，不要抽象错一个。
 */
public record HintSpec(String name, String type, Long min, Long max,
                       List<String> values, String unit, String description) {

    public HintSpec {
        Objects.requireNonNull(name, "HintSpec.name");
        Objects.requireNonNull(type, "HintSpec.type");
        values = List.copyOf(values == null ? List.of() : values);
    }

    /** 值的类型是否与声明相符。 */
    public boolean typeMatches(HintValue v) {
        return type.equals(v.typeName());
    }
}
