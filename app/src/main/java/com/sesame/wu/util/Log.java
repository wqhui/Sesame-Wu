package com.sesame.wu.util;

import com.elvishew.xlog.LogLevel;
import com.elvishew.xlog.Logger;
import com.elvishew.xlog.XLog;
import com.elvishew.xlog.flattener.PatternFlattener;
import com.elvishew.xlog.printer.file.FilePrinter;
import com.elvishew.xlog.printer.file.backup.NeverBackupStrategy;
import com.elvishew.xlog.printer.file.clean.NeverCleanStrategy;
import com.elvishew.xlog.printer.file.naming.FileNameGenerator;

import com.sesame.wu.util.idMap.UserIdMap;
import com.sesame.wu.model.normal.base.BaseModel;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class Log {

    static {
        XLog.init(LogLevel.ALL);
    }

    public static final ThreadLocal<SimpleDateFormat> DATE_FORMAT_THREAD_LOCAL = new ThreadLocal<SimpleDateFormat>() {

        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        }

    };

    public static final ThreadLocal<SimpleDateFormat> DATE_TIME_FORMAT_THREAD_LOCAL = new ThreadLocal<SimpleDateFormat>() {

        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
        }

    };

    public static final ThreadLocal<SimpleDateFormat> OTHER_DATE_TIME_FORMAT_THREAD_LOCAL = new ThreadLocal<SimpleDateFormat>() {

        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("yyyy.MM.dd HH:mm:ss", Locale.getDefault());
        }

    };

    private static final Logger runtimeLogger = XLog.tag("RUNTIME").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("runtime"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger recordLogger = XLog.tag("RECORD").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("record"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger systemLogger = XLog.tag("SYSTEM").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("system"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger debugLogger = XLog.tag("DEBUG").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("debug"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger forestLogger = XLog.tag("FOREST").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("forest"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger goldenBeansLogger = XLog.tag("GOLDENBEANS").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("goldenbeans"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger farmLogger = XLog.tag("FARM").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("farm"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger memberLogger = XLog.tag("MEMBER").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("member"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger otherLogger = XLog.tag("OTHER").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("other"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    private static final Logger errorLogger = XLog.tag("ERROR").printers(
            new FilePrinter.Builder(FileUtil.LOG_DIRECTORY_FILE.getPath())
                    .fileNameGenerator(new CustomDateFileNameGenerator("error"))
                    .backupStrategy(new NeverBackupStrategy())
                    .cleanStrategy(new NeverCleanStrategy())
                    .flattener(new PatternFlattener("{d HH:mm:ss.SSS} {t}: {m}"))
                    .build()).build();

    public static void i(String s) {
        if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableViewRuntimeLog()) {
            return;
        }
        runtimeLogger.i(withAccount(s));
    }

    public static void i(String tag, String s) {
        i(tag + ", " + s);
    }

    /** 明显是失败/异常的关键词：命中时同时写进错误日志，省得排查时只翻运行日志 */
    private static final String[] ERROR_HINTS = {"失败", "出错", "异常", "error", "Error", "ERROR"};

    public static void record(String str) {
        if (str == null) {
            return;
        }
        // 带失败字样的记录再写一份到错误日志：这类才是排查时真正要找的
        if (looksLikeError(str)
                && com.sesame.wu.data.AppConfig.INSTANCE.getEnableViewErrorLog()) {
            errorLogger.i(withAccount("❌ " + str));
        }
        // 记录日志(record)已停用,只按「查看运行日志」开关写入运行日志
        if (com.sesame.wu.data.AppConfig.INSTANCE.getEnableViewRuntimeLog()) {
            runtimeLogger.i(withAccount(str));
        }
    }

    private static boolean looksLikeError(String str) {
        for (String hint : ERROR_HINTS) {
            if (str.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    public static void system(String tag, String s) {
        // system 记录(配置加载/保存/重置等)同样受「查看运行日志」开关控制,
        // 避免关闭运行日志后仍持续写入 system 日志
        if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableViewRuntimeLog()) {
            return;
        }
        systemLogger.i(withAccount(tag + ", " + s));
    }

    public static void forest(String s) {
        if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableForestLog()) {
            return;
        }
        record(s);
        forestLogger.i(withAccount(s));
    }

    public static void goldenBeans(String s) {
        if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableGoldenBeansLog()) {
            return;
        }
        record(s);
        goldenBeansLogger.i(withAccount(s));
    }

    /**
     * 庄园系日志：蚂蚁庄园 + 芭芭农场 + 蚂蚁新村 共用一条通道（界面显示为「庄园/农场/新村」）。
     * <p>
     * 三者有真实上下游关系（芭芭农场的肥料即庄园小鸡的饲料），合并不再细分；
     * 各类内容靠消息前缀区分（如「芭芭农场🌳」「农场抽抽乐⚗」「庄园通知📣」）。
     * 注意配置页仍把 庄园/农场/新村 列为三个平级分组，日志维度上它们是同一个类目。
     */
    public static void farm(String s) {
        if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableFarmLog()) {
            return;
        }
        record(s);
        farmLogger.i(withAccount(s));
    }

    /**
     * 会员体系日志（会员任务 / 芝麻信用 / 芝麻炼金 / 攒芝麻分 / 商家服务 / 我的快递 / 蚂蚁保障）。
     * <p>
     * 原先这些内容统一走 {@link #other(String)}，导致「其他记录」里近一半是会员内容，
     * 且与配置页已有的「会员」分组维度对不上，故拆出独立通道。
     */
    public static void member(String s) {
        if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableMemberLog()) {
            return;
        }
        record(s);
        memberLogger.i(withAccount(s));
    }

    public static void other(String s) {
        if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableOtherLog()) {
            return;
        }
        record(s);
        otherLogger.i(withAccount(s));
    }

    public static void debug(String s) {
        if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableDebugLog()) {
            return;
        }
        debugLogger.d(withAccount(s));
    }

    /** 带 tag 的错误日志：新代码习惯带上 source，老代码只有单参版 */
    public static void error(String tag, String s) {
        error(tag + ", " + s);
    }

    public static void error(String s) {
        final String msg = "❌ " + s;
        if (com.sesame.wu.data.AppConfig.INSTANCE.getEnableViewErrorLog()) {
            errorLogger.i(withAccount(msg));
        }
        i(msg);
    }

    /**
     * 错误 + 堆栈（新代码统一入口）。
     *
     * @param tag 标签（通常传 TAG）
     * @param msg 说明，如 "answerQuestion err:"
     * @param t   异常
     */
    public static void err(String tag, String msg, Throwable t) {
        error(tag + ", " + msg + "\n" + android.util.Log.getStackTraceString(t));
    }

    public static void printStackTrace(Throwable t) {
        String str = android.util.Log.getStackTraceString(t);
        if (com.sesame.wu.data.AppConfig.INSTANCE.getEnableViewErrorLog()) {
            errorLogger.i(withAccount(str));
        }
        i(str);
    }

    public static void printStackTrace(String tag, Throwable t) {
        String str = tag + ", " + android.util.Log.getStackTraceString(t);
        if (com.sesame.wu.data.AppConfig.INSTANCE.getEnableViewErrorLog()) {
            errorLogger.i(withAccount(str));
        }
        i(str);
    }

    /**
     * 行尾追加账号标识（uid 后 4 位），便于区分多个账号的日志。
     *
     * <p>为什么放行尾而不是行首：日志查看器用
     * {@code ^(\d{2}:\d{2}:\d{2}\.\d{3})\s+(\w+):\s*(.*)$} 解析每一行，
     * 行首加前缀会让正则整行匹配失败。
     *
     * <p>为什么用 uid 后 4 位而不是昵称：昵称会随改名/改备注变化，历史日志就对不上了。
     */
    private static String withAccount(String s) {
        if (s == null) {
            return null;
        }
        String uid = UserIdMap.getCurrentUid();
        if (uid == null || uid.isEmpty()) {
            return s;
        }
        String tail = uid.length() <= 4 ? uid : uid.substring(uid.length() - 4);
        // 昵称便于辨认，后四位用于昵称重名/改名后仍能对上账号
        String showName = UserIdMap.getShowName(uid);
        String prefix = (showName == null || showName.isEmpty() || showName.equals(uid)) ? "" : showName;
        return "[" + prefix + tail + "] " + s;
    }

    public static String getLogFileName(String logName) {
        SimpleDateFormat sdf = DATE_FORMAT_THREAD_LOCAL.get();
        if (sdf == null) {
            sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        }
        return logName + "." + sdf.format(new Date()) + ".log";
    }

    public static String getFormatDateTime() {
        SimpleDateFormat simpleDateFormat = DATE_TIME_FORMAT_THREAD_LOCAL.get();
        if (simpleDateFormat == null) {
            simpleDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
        }
        return simpleDateFormat.format(new Date());
    }

    public static String getFormatDate() {
        return getFormatDateTime().split(" ")[0];
    }

    public static String getFormatTime() {
        return getFormatDateTime().split(" ")[1];
    }

    /* //日期转换为时间戳 */
    public static long timeToStamp(String timers) {
        Date d = new Date();
        long timeStamp;
        try {
            SimpleDateFormat simpleDateFormat = OTHER_DATE_TIME_FORMAT_THREAD_LOCAL.get();
            if (simpleDateFormat == null) {
                simpleDateFormat = new SimpleDateFormat("yyyy.MM.dd HH:mm:ss", Locale.getDefault());
            }
            Date newD = simpleDateFormat.parse(timers);
            if (newD != null) {
                d = newD;
            }
        } catch (ParseException ignored) {
        }
        timeStamp = d.getTime();
        return timeStamp;
    }

    public static class CustomDateFileNameGenerator implements FileNameGenerator {

        ThreadLocal<SimpleDateFormat> mLocalDateFormat = new ThreadLocal<SimpleDateFormat>() {

            @Override
            protected SimpleDateFormat initialValue() {
                return new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
            }

        };

        private final String name;

        public CustomDateFileNameGenerator(String name) {
            this.name = name;
        }

        @Override
        public boolean isFileNameChangeable() {
            return true;
        }

        /**
         * Generate a file name which represent a specific date.
         */
        @Override
        public String generateFileName(int logLevel, long timestamp) {
            SimpleDateFormat sdf = mLocalDateFormat.get();
            if (sdf == null) {
                sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
            }
            return name + "." + sdf.format(new Date(timestamp)) + ".log";
        }
    }

}
