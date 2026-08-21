package dev.sqp.meta;

import java.util.*;

/** 模型注册表。 */
public final class ModelRegistry {

    private final Map<String, ModelSpec> models = new LinkedHashMap<>();

    public ModelRegistry register(ModelSpec spec) {
        models.put(spec.name(), spec);
        return this;
    }

    public Optional<ModelSpec> get(String name) {
        return Optional.ofNullable(models.get(name));
    }

    public List<ModelSpec> all() {
        return List.copyOf(models.values());
    }
}
