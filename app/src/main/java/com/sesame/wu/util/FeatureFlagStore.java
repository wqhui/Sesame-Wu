package com.sesame.wu.util;

import com.sesame.wu.model.normal.base.BaseModel;

/**
 * 验证相关功能开关：读取「基础」设置里的开关。
 */
public final class FeatureFlagStore {

    private FeatureFlagStore() {
    }

    /** 自动过滑块/拼图验证（默认开） */
    public static boolean isSlideCaptchaEnabled() {
        try {
            return BaseModel.getAutoSlideCaptcha() != null
                    && Boolean.TRUE.equals(BaseModel.getAutoSlideCaptcha().getValue());
        } catch (Throwable t) {
            return false;
        }
    }
}
