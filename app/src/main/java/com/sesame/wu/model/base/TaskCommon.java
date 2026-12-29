package com.sesame.wu.model.base;

import com.sesame.wu.model.normal.base.BaseModel;
import com.sesame.wu.util.Log;
import com.sesame.wu.util.TimeUtil;

public class TaskCommon {

    public static volatile Boolean IS_ENERGY_TIME = false;

    public static volatile Boolean IS_AFTER_6AM = false;

    public static volatile Boolean IS_AFTER_8AM = false;

    /** 纯查询：当前是否只收能量时间 */
    public static boolean isEnergyTime() {
        return Boolean.TRUE.equals(IS_ENERGY_TIME);
    }

    /**
     * 本轮该不该整体跳过这个模块。
     *
     * <p>先看是不是只收能量时间，再看模块自己的生效时间段；命中就记一条日志并返回 true，
     * 调用方据此直接 return。两类原因的日志措辞不同，便于区分是哪个限制挡住的。
     *
     * @param module     模块名（用于日志）
     * @param timeWindow 模块生效时间段；传 null 表示该模块不限制时间
     */
    /**
     * 本轮该不该跳过这个模块；返回暂停原因，null 表示放行。
     *
     * <p>仅收能量时间与模块自己的生效时间段都在这里判，措辞也在这里定，
     * 调用方只负责决定这条日志写到哪个出口——check() 用模块自己的日志，
     * run() 入口用运行日志。
     */
    public static String pauseReason(String module, String timeWindow) {
        if (isEnergyTime()) {
            return "任务暂停⏸️" + module + ":当前为仅收能量时间";
        }
        if (timeWindow != null && !TimeUtil.isInTimeWindow(timeWindow)) {
            return "任务暂停⏸️" + module + ":不在生效时间[" + timeWindow + "]"
                    + "，当前 " + TimeUtil.getHourMinute() + "，本轮跳过";
        }
        return null;
    }

    /** 同 {@link #pauseReason}，命中就写一条运行日志 */
    public static boolean skipModuleThisRound(String module, String timeWindow) {
        String reason = pauseReason(module, timeWindow);
        if (reason == null) {
            return false;
        }
        Log.record(reason);
        return true;
    }

    /**
     * 长循环中途：只收能量时间到了就静默中断（不输出日志）。
     *
     * <p>必须实时重算：{@link #IS_ENERGY_TIME} 是任务开始时算的，任务内部不会自己变，
     * 只读旧值等于没判断。
     */
    public static boolean abortLoop() {
        update();
        return isEnergyTime();
    }

    public static void update() {
        long currentTimeMillis = System.currentTimeMillis();
        IS_ENERGY_TIME = TimeUtil.checkInTimeRange(currentTimeMillis, BaseModel.getEnergyTime().getValue());
        IS_AFTER_6AM = TimeUtil.isAfterOrCompareTimeStr(currentTimeMillis, "0600");
        IS_AFTER_8AM = TimeUtil.isAfterOrCompareTimeStr(currentTimeMillis, "0800");
    }

}
