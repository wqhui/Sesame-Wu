package com.sesame.wu.entity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.sesame.wu.util.idMap.GoldenBeansMallItemMap;

public class AlipayGoldenBeansMallItem extends IdAndName {
    private static List<AlipayGoldenBeansMallItem> list;

    public AlipayGoldenBeansMallItem(String i, String n) {
        id = i;
        name = n;
    }

    public static List<AlipayGoldenBeansMallItem> getList() {
        if (list == null) {
            list = new ArrayList<>();
            for (Map.Entry<String, String> entry : GoldenBeansMallItemMap.getMap().entrySet()) {
                list.add(new AlipayGoldenBeansMallItem(entry.getKey(), entry.getValue()));
            }
        }
        return list;
    }

    /** 候选列表有新增时清掉缓存，下次取列表重新构建 */
    public static void clear() {
        list = null;
    }

}
