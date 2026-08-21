package dev.sqp.model;

import java.util.Objects;

/**
 * 同环比修饰符。挂在投影上，而不是另开一个接口或另立一个参数类。
 *
 * @param offset  ISO-8601 duration，例如 "P1Y"
 * @param forward false 表示向前回溯（默认）
 */
public record Compare(String offset, boolean forward, CompareOutput output) {
    public Compare {
        Objects.requireNonNull(offset, "Compare.offset");
        if (output == null) output = CompareOutput.VALUE;
    }
}
