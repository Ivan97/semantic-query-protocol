package dev.sqp.model;

import java.util.List;
import java.util.Objects;

/**
 * 一次查询。自足的值对象。
 *
 * <p>三段职责严格分离：
 * <ul>
 *   <li>语义（model / select / where / orderBy / page）—— 决定结果是什么</li>
 *   <li>身份（context）—— 决定能看到什么、算在谁头上</li>
 *   <li>执行（options）—— 决定怎么算、等多久，永不改变结果</li>
 * </ul>
 *
 * <p>检验标准：应当能从这个对象反推出唯一确定的 SQL。做不到，
 * 说明协议是欠定的 —— 而欠定的部分最终都由服务端的隐式约定填补。
 */
public record Query(
        String model,
        List<Projection> select,
        Predicate where,
        List<OrderBy> orderBy,
        Page page,
        RequestContext context,
        QueryOptions options) {

    public Query {
        Objects.requireNonNull(model, "Query.model");
        select  = List.copyOf(Objects.requireNonNull(select, "Query.select"));
        orderBy = List.copyOf(orderBy == null ? List.of() : orderBy);
        if (page == null) page = Page.UNSET;
        if (options == null) options = QueryOptions.UNSET;
    }
}
