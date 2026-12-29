package com.sesame.wu.util;

import android.annotation.SuppressLint;

import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * @author Constanline
 * @since 2023/07/17
 */
public class TimeUtil {

    public static Boolean checkNowInTimeRange(String timeRange) {
        return checkInTimeRange(System.currentTimeMillis(), timeRange);
    }

    public static Boolean checkInTimeRange(Long timeMillis, List<String> timeRangeList) {
        for (String timeRange : timeRangeList) {
            if (checkInTimeRange(timeMillis, timeRange)) {
                return true;
            }
        }
        return false;
    }

    /** 当前时刻 HH:mm，用于日志里说明「现在几点」 */
    public static String getHourMinute() {
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(new java.util.Date(System.currentTimeMillis()));
    }

    /**
     * 是否在「生效时间段」内。
     *
     * <p>格式 {@code HHmm-HHmm}，结束时间写 {@code 2400} 表示当天结束。
     * 配置为空表示不限；格式不合法或起止写反（不支持跨零点）也按不限处理，
     * 避免用户配错之后任务彻底不动、还找不到原因。
     */
    public static boolean isInTimeWindow(String cfg) {
        if (cfg == null) {
            return true;
        }
        String text = cfg.trim();
        if (text.isEmpty()) {
            return true;
        }
        String[] parts = text.split("-");
        if (parts.length != 2) {
            return true;
        }
        int start = parseHhmm(parts[0], false);
        int end = parseHhmm(parts[1], true);
        if (start < 0 || end < 0 || start >= end) {
            return true;
        }
        Calendar calendar = Calendar.getInstance();
        int nowMinutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE);
        return nowMinutes >= start && nowMinutes < end;
    }

    /** 4 位 {@code HHmm} → 当日分钟；后者允许 {@code 2400} 表示 1440 */
    private static int parseHhmm(String text, boolean allow2400) {
        if (text == null) {
            return -1;
        }
        String value = text.trim();
        if (value.length() != 4) {
            return -1;
        }
        int hh;
        int mm;
        try {
            hh = Integer.parseInt(value.substring(0, 2));
            mm = Integer.parseInt(value.substring(2, 4));
        } catch (NumberFormatException e) {
            return -1;
        }
        if (allow2400 && hh == 24 && mm == 0) {
            return 24 * 60;
        }
        if (hh < 0 || hh > 23 || mm < 0 || mm > 59) {
            return -1;
        }
        return hh * 60 + mm;
    }

    public static Boolean checkInTimeRange(Long timeMillis, String timeRange) {
        try {
            String[] timeRangeArray = timeRange.split("-");
            if (timeRangeArray.length == 2) {
                String min = timeRangeArray[0];
                String max = timeRangeArray[1];
                return isAfterOrCompareTimeStr(timeMillis, min) && isBeforeOrCompareTimeStr(timeMillis, max);
            }
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
        return false;
    }

    public static Boolean isNowBeforeTimeStr(String beforeTimeStr) {
        return isBeforeTimeStr(System.currentTimeMillis(), beforeTimeStr);
    }

    public static Boolean isNowAfterTimeStr(String afterTimeStr) {
        return isAfterTimeStr(System.currentTimeMillis(), afterTimeStr);
    }

    public static Boolean isNowBeforeOrCompareTimeStr(String beforeTimeStr) {
        return isBeforeOrCompareTimeStr(System.currentTimeMillis(), beforeTimeStr);
    }

    public static Boolean isNowAfterOrCompareTimeStr(String afterTimeStr) {
        return isAfterOrCompareTimeStr(System.currentTimeMillis(), afterTimeStr);
    }

    public static Boolean isBeforeTimeStr(Long timeMillis, String beforeTimeStr) {
        Integer compared = isCompareTimeStr(timeMillis, beforeTimeStr);
        if (compared != null) {
            return compared < 0;
        }
        return false;
    }

    public static Boolean isAfterTimeStr(Long timeMillis, String afterTimeStr) {
        Integer compared = isCompareTimeStr(timeMillis, afterTimeStr);
        if (compared != null) {
            return compared > 0;
        }
        return false;
    }

    public static Boolean isBeforeOrCompareTimeStr(Long timeMillis, String beforeTimeStr) {
        Integer compared = isCompareTimeStr(timeMillis, beforeTimeStr);
        if (compared != null) {
            return compared <= 0;
        }
        return false;
    }

    public static Boolean isAfterOrCompareTimeStr(Long timeMillis, String afterTimeStr) {
        Integer compared = isCompareTimeStr(timeMillis, afterTimeStr);
        if (compared != null) {
            return compared >= 0;
        }
        return false;
    }

    public static Integer isCompareTimeStr(Long timeMillis, String compareTimeStr) {
        try {
            Calendar timeCalendar = Calendar.getInstance();
            timeCalendar.setTimeInMillis(timeMillis);
            Calendar compareCalendar = getTodayCalendarByTimeStr(compareTimeStr);
            if (compareCalendar != null) {
                return timeCalendar.compareTo(compareCalendar);
            }
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
        return null;
    }

    public static Calendar getTodayCalendarByTimeStr(String timeStr) {
        return getCalendarByTimeStr((Long) null, timeStr);
    }

    public static Calendar getCalendarByTimeStr(Long timeMillis, String timeStr) {
        try {
            Calendar timeCalendar = getCalendarByTimeMillis(timeMillis);
            return getCalendarByTimeStr(timeCalendar, timeStr);
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
        return null;
    }

    public static Calendar getCalendarByTimeStr(Calendar timeCalendar, String timeStr) {
        try {
            int length = timeStr.length();
            switch (length) {
                case 6:
                    timeCalendar.set(Calendar.SECOND, Integer.parseInt(timeStr.substring(4)));
                    timeCalendar.set(Calendar.MINUTE, Integer.parseInt(timeStr.substring(2, 4)));
                    timeCalendar.set(Calendar.HOUR_OF_DAY, Integer.parseInt(timeStr.substring(0, 2)));
                    break;
                case 4:
                    timeCalendar.set(Calendar.SECOND, 0);
                    timeCalendar.set(Calendar.MINUTE, Integer.parseInt(timeStr.substring(2, 4)));
                    timeCalendar.set(Calendar.HOUR_OF_DAY, Integer.parseInt(timeStr.substring(0, 2)));
                    break;
                case 2:
                    timeCalendar.set(Calendar.SECOND, 0);
                    timeCalendar.set(Calendar.MINUTE, 0);
                    timeCalendar.set(Calendar.HOUR_OF_DAY, Integer.parseInt(timeStr.substring(0, 2)));
                    break;
                default:
                    return null;
            }
            timeCalendar.set(Calendar.MILLISECOND, 0);
            return timeCalendar;
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
        return null;
    }

    public static Calendar getCalendarByTimeMillis(Long timeMillis) {
        Calendar timeCalendar = Calendar.getInstance();
        if (timeMillis != null) {
            timeCalendar.setTimeInMillis(timeMillis);
        }
        return timeCalendar;
    }

    public static String getTimeStr(long ts) {
        return DateFormat.getTimeInstance().format(new java.util.Date(ts));
    }

    public static String getDateStr() {
        return getDateStr(0);
    }

    public static String getDateStr(int plusDay) {
        Calendar c = Calendar.getInstance();
        if (plusDay != 0) {
            c.add(Calendar.DATE, plusDay);
        }
        return DateFormat.getDateInstance().format(c.getTime());
    }

    public static Calendar getToday() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c;
    }

    public static Calendar getNow() {
        return Calendar.getInstance();
    }

    public static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    /** 默认随机等待下限（毫秒）：没单独配置间隔的地方统一用它 */
    public static final long DEFAULT_RANDOM_SLEEP_MIN = 1000L;

    /** 默认随机等待上限（毫秒）：实际等待在 [下限, 上限) 内随机 */
    public static final long DEFAULT_RANDOM_SLEEP_MAX = 4000L;

    /**
     * 默认随机等待：1000 + random(3000) 毫秒。
     *
     * <p>各处没有专门配置的随机等待统一走这里，口径一致，改一处全生效。
     */
    public static void sleepRandom() {
        sleep(DEFAULT_RANDOM_SLEEP_MIN
                + (long) (Math.random() * (DEFAULT_RANDOM_SLEEP_MAX - DEFAULT_RANDOM_SLEEP_MIN)));
    }

    /**
     * 获取指定时间的周数
     * @param dateTime 时间
     * @return 当前年的第几周
     */
    public static int getWeekNumber(Date dateTime) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(dateTime);
        // 设置周的第一天为周一
        calendar.setFirstDayOfWeek(Calendar.MONDAY);
        return calendar.get(Calendar.WEEK_OF_YEAR);
    }

    /**
     * 比较第一个日历的天数小于第二个日历的天数
     * @param firstCalendar 第一个日历
     * @param secondCalendar 第二个日历
     * @return Boolean 如果小于，则为true，否则为false
     */
    public static Boolean isLessThanSecondOfDays(Calendar firstCalendar, Calendar secondCalendar) {
        return (firstCalendar.get(Calendar.YEAR) < secondCalendar.get(Calendar.YEAR))
                || (firstCalendar.get(Calendar.YEAR) == secondCalendar.get(Calendar.YEAR)
                && firstCalendar.get(Calendar.DAY_OF_YEAR) < secondCalendar.get(Calendar.DAY_OF_YEAR));
    }

    /**
     * 比较第一个时间戳的天数是否小于第二个时间戳的天数
     * @param firstTimestamp 第一个时间戳
     * @param secondTimestamp 第二个时间戳
     * @return Boolean 如果小于，则为true，否则为false
     */
    public static Boolean isLessThanSecondOfDays(Long firstTimestamp, Long secondTimestamp) {
        Calendar firstCalendar = getCalendarByTimeMillis(firstTimestamp);
        Calendar secondCalendar = getCalendarByTimeMillis(secondTimestamp);
        return isLessThanSecondOfDays(firstCalendar, secondCalendar);
    }

    /**
     * 通过时间戳比较传入的时间戳的天数是否小于当前时间戳的天数
     * @param timestamp 时间戳
     * @return Boolean 如果小于当前时间戳所计算的天数，则为true，否则为false
     */
    public static Boolean isLessThanNowOfDays(Long timestamp) {
        return isLessThanSecondOfDays(getCalendarByTimeMillis(timestamp), getNow());
    }

    /**
     * 判断两个日历对象是否为同一天
     * @param firstCalendar 第一个日历对象
     * @param secondCalendar 第二个日历对象
     * @return 两个日历对象是否为同一天
     */
    public static Boolean isSameDay(Calendar firstCalendar, Calendar secondCalendar) {
        return firstCalendar.get(Calendar.YEAR) == secondCalendar.get(Calendar.YEAR)
                && firstCalendar.get(Calendar.DAY_OF_YEAR) == secondCalendar.get(Calendar.DAY_OF_YEAR);
    }

    /**
     * 判断两个时间戳是否为同一天
     * @param firstTimestamp 第一个时间戳
     * @param secondTimestamp 第二个时间戳
     * @return 两个时间戳是否为同一天
     */
    public static Boolean isSameDay(Long firstTimestamp, Long secondTimestamp) {
        Calendar firstCalendar = getCalendarByTimeMillis(firstTimestamp);
        Calendar secondCalendar = getCalendarByTimeMillis(secondTimestamp);
        return isSameDay(firstCalendar, secondCalendar);
    }

    /**
     * 判断日历对象是否为今天
     * @param calendar 日历对象
     * @return 日历对象是否为今天
     */
    public static Boolean isToday(Calendar calendar) {
        return isSameDay(getToday(), calendar);
    }

    /**
     * 判断时间戳是否为今天
     * @param timestamp 时间戳
     * @return 时间戳是否为今天
     */
    public static Boolean isToday(Long timestamp) {
        return isToday(getCalendarByTimeMillis(timestamp));
    }

    @SuppressLint("SimpleDateFormat")
    public static DateFormat getCommonDateFormat() {
        return new SimpleDateFormat("dd日HH:mm:ss");
    }
    @SuppressLint("SimpleDateFormat")
    public static DateFormat getCommonDateFormatS() {
        return new SimpleDateFormat("dd日HHmmss");
    }

    @SuppressLint("SimpleDateFormat")
    public static String getCommonDate(Long timestamp) {
        return getCommonDateFormat().format(timestamp);
    }

    @SuppressLint("SimpleDateFormat")
    public static String getCommonDateS(Long timestamp) {
        return getCommonDateFormatS().format(timestamp);
    }

}
