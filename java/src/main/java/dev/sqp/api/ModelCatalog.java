package dev.sqp.api;

import dev.sqp.meta.ModelSpec;

import java.util.List;
import java.util.Optional;

/**
 * 语义模型发现接口。
 *
 * <p>与 {@link QueryService} 分开，因为它们是不同的关注点：一个是执行，
 * 一个是发现。合并成一个大接口，是「单接口 20 个方法」的起点。
 *
 * <p>元数据不是附属品，而是协议的一半。它让 BI 前端可以完全泛化地构建：
 * 筛选器控件的类型、可选的聚合方式、维度的候选值，全部从这里推导，
 * 不需要为每个业务域写死一份配置。
 */
public interface ModelCatalog {

    List<ModelSpec> listModels();

    /**
     * 取单个模型的字段能力清单。
     *
     * <p>返回的 {@code allowedOps} 同时是安全边界与 UI 契约：服务端据此
     * 拒绝越权请求，前端据此<b>只渲染该字段允许的运算符</b> —— 手机号字段的
     * 筛选器里根本不会出现「包含」选项，用户看不到，也就不会去试。
     *
     * <p>注意：返回值中不含行级安全谓词，那是纯服务端配置。
     */
    Optional<ModelSpec> getModel(String name);

    /**
     * 字段值检索，供筛选器做候选联想。
     *
     * @param prefix 前缀过滤，可为 null
     * @param limit  返回上限
     */
    List<String> fieldValues(String model, String field, String prefix, int limit);
}
