package com.sesame.wu.data;

import java.util.LinkedHashMap;

//@Data
public final class ModelFields extends LinkedHashMap<String, ModelField<?>> {

    //private BooleanModelField enable = new BooleanModelField("enable", "开启", true);

    public void addField(ModelField<?> modelField) {
        put(modelField.getCode(), modelField);
    }

    /**
     * 把若干子项挂到某个父项下面。
     *
     * <p>只记父子关系，显隐由设置页按父开关状态决定；子项 code 不存在时静默跳过，
     * 免得顺序调整后一个拼写错误把整个配置页拖崩。
     */
    public void bindParent(String parentCode, String... childCodes) {
        for (String childCode : childCodes) {
            ModelField<?> modelField = get(childCode);
            if (modelField != null) {
                modelField.setParentCode(parentCode);
            }
        }
    }

}