package com.sesame.wu.util;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.sesame.wu.data.ConfigV2;
import com.sesame.wu.data.ModelFields;
import com.sesame.wu.data.modelFieldExt.SelectModelField;
import com.sesame.wu.model.task.antMember.AntMember;
import com.sesame.wu.util.idMap.AutoBlackListMap;
import com.sesame.wu.util.idMap.UserIdMap;

public class MessageUtil {
    private static final String TAG = MessageUtil.class.getSimpleName();
    private static final String UNKNOWN_TAG = "Unknown TAG";

    /** 自动拉黑：模糊错误需连续命中的确认次数 */
    private static final int BLACKLIST_CONFIRM_HITS = 3;
    /** 自动拉黑：命中计数的有效期（天），超过该窗口未再命中则重新计数 */
    private static final int BLACKLIST_CONFIRM_WINDOW_DAYS = 3;
    /** 自动拉黑：满该天数后自动解禁并重试一次 */
    private static final int BLACKLIST_RETRY_DAYS = 3;
    /** 自动拉黑：解禁重试的最大次数，超过后永久拉黑、不再自动解禁 */
    private static final int BLACKLIST_MAX_RETRY = 3;

    /**
     * 失败日志里响应体的最大长度。
     *
     * <p>为什么要截断：失败响应有时会把整段请求参数回显回来，一份就能刷掉几十行日志，
     * 真正的原因反而被淹没；500 字足够看到错误码与原因，又不至于撑爆错误日志。
     */
    public static final int BRIEF_JSON_LIMIT = 500;

    /**
     * 失败日志用的响应体摘要：{@code jo.toString()} 截断到 {@link #BRIEF_JSON_LIMIT} 字。
     *
     * <p>只给「失败」路径用。失败时日志里没有原始响应就只能猜是限流、风控还是接口变了，
     * 因此所有写进错误日志的失败都要带上它。
     */
    public static String briefJson(JSONObject jo) {
        if (jo == null) {
            return "null";
        }
        try {
            return briefResponse(jo.toString());
        } catch (Throwable t) {
            // 序列化失败也要让失败日志留在原地，不能因为拼日志把原始错误吞掉
            return "<响应序列化失败:" + t + ">";
        }
    }

    /**
     * 字符串版摘要：HTTP 文本响应、已序列化的 JSON 都走这里，规则与 {@link #briefJson} 一致。
     */
    public static String briefResponse(String raw) {
        if (raw == null) {
            return "null";
        }
        // 响应里可能带换行（HTTP 文本 / 格式化 JSON）：错误日志是按行解析的，
        // 换行会把一条错误拆成好几行，反而更难定位
        String oneLine = raw.replace('\n', ' ').replace('\r', ' ');
        if (oneLine.length() <= BRIEF_JSON_LIMIT) {
            return oneLine;
        }
        return oneLine.substring(0, BRIEF_JSON_LIMIT) + "…(共" + raw.length() + "字)";
    }

    public static JSONObject newJSONObject(String str) {
        try {
            return new JSONObject(str);
        } catch (Throwable t) {
            Log.i(TAG, "newJSONObject err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

    /** 滑块 / 验证码类文案：可恢复，用户手动处理即可继续 */
    public static boolean isCaptchaMessage(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase();
        for (String keyword : new String[]{"滑块", "滑塊", "验证码", "驗證碼", "captcha"}) {
            if (lower.contains(keyword.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 给失败日志加分类标记，便于在运行日志里搜索定位。
     *
     * <p>可恢复的一律用 ⚠️：限流、服务端繁忙、风控、滑块验证；
     * 只有「稳定不可完成」才用 ❌，否则真问题会被大量临时失败淹掉。
     */
    private static String failureLabel(String tag, JSONObject jo, String errorText) {
        if (isCaptchaMessage(errorText)) {
            return "⚠️滑块验证[" + tag + "]#";
        }
        // mtop error 46/48「当前网络不可用，请稍后重试」属网络/网关抖动：只算警告，不按失败告警
        if (isNetworkError(jo)) {
            return "⚠️网络波动[" + tag + "]#";
        }
        switch (TaskBlacklist.classify(jo)) {
            case RETRYABLE:
                return "⚠️限流[" + tag + "]#";
            case BUSY:
                return "⚠️繁忙[" + tag + "]#";
            case HARD_BLOCK:
                return "⚠️风控[" + tag + "]#";
            case PERMANENT:
                return "❌[" + tag + "]#";
            default:
                return "⚠️未知[" + tag + "]#";
        }
    }

    public static void printErrorMessage(String tag, JSONObject jo, String errorMessageField) {
        try {
            // 已领取/已完结这类幂等应答不是故障：不打印，避免每轮补做都刷一条「未知」告警
            if (isAlreadyDone(jo)) {
                return;
            }
            if (isUnsupportedRpc(jo)) {
                // 400000040「不支持rpc调用」不代表任务做不了（调用方会转另一种实现方案）：
                // 只写运行日志、不记模块错误，避免把预期失败当成错误刷屏
                Log.record("⚠️不支持RPC[" + tag + "]#" + jo.optString(errorMessageField, ""));
                Log.i(tag, jo.toString());
                return;
            }
            if (isServerBusy(jo)) {
                // 102 高频错误：只打一行 JSON，避免 memo + JSON 刷两条
                Log.record("⚠️繁忙[" + tag + "]#" + jo.optString(errorMessageField, ""));
                Log.i(tag, jo.toString());
                return;
            }
            String errorText = jo.getString(errorMessageField);
            // 按 TaskBlacklist 已有的分类打标记：只有「稳定不可完成」才算真错误，
            // 限流 / 繁忙 / 风控 / 滑块都是可恢复的，打成错误会把真问题淹掉。
            // 失败行必须带上原始响应（截断）：只回一句 resultDesc 时，
            // 分不清是限流、风控还是接口字段变了，只能靠这段响应判断。
            Log.record(failureLabel(tag, jo, errorText) + errorText + " | 响应=" + briefJson(jo));
            Log.i(errorText, jo.toString());
        } catch (Throwable t) {
            Log.i(TAG, "printErrorMessage err:");
            Log.printStackTrace(TAG, t);
        }
    }

    public static Boolean checkMemo(JSONObject jo) {
        return checkMemo(UNKNOWN_TAG, jo);
    }

    public static Boolean checkMemo(String tag, JSONObject jo) {
        try {
            if (!"SUCCESS".equals(jo.optString("memo"))) {
                if (jo.has("memo")) {
                    printErrorMessage(tag, jo, "memo");
                } else {
                    Log.i(tag, jo.toString());
                }
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "checkMemo err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    public static Boolean checkResultCode(JSONObject jo) {
        return checkResultCode(UNKNOWN_TAG, jo);
    }

    public static Boolean checkResultCode(String tag, JSONObject jo) {
        try {
            /// 添加空值检查
            if (jo == null) {
                Log.i(tag, "JSON对象为空");
                return false;
            }

            if (jo.optBoolean("success") && jo.optString("desc").equals("处理成功")) {
                return true;
            }

            Object resultCode = jo.opt("resultCode");
            if (resultCode == null) {
                Log.i(tag, jo.toString());
                return false;
            }
            if (resultCode instanceof Integer) {
                return checkResultCodeInteger(tag, jo);
            } else if (resultCode instanceof String) {
                return checkResultCodeString(tag, jo);
            }
            Log.i(tag, jo.toString());
            return false;
        } catch (Throwable t) {
            Log.i(TAG, "checkResultCode err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    public static Boolean checkResultCodeString(String tag, JSONObject jo) {
        try {
            String resultCode = jo.optString("resultCode");
            if (!resultCode.equalsIgnoreCase("SUCCESS") && !resultCode.equals("100")) {
                if (jo.has("resultDesc")) {
                    printErrorMessage(tag, jo, "resultDesc");
                } else if (jo.has("resultView")) {
                    printErrorMessage(tag, jo, "resultView");
                } else {
                    // 服务端繁忙（102）已有 printErrorMessage 统一降噪，这里跳过避免重复刷行
                    if (!isServerBusy(jo)) {
                        Log.i(tag, jo.toString());
                    }
                }
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "checkResultCodeString err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    public static Boolean checkResultCodeInteger(String tag, JSONObject jo) {
        try {
            int resultCode = jo.optInt("resultCode");
            if (resultCode != 200) {
                if (jo.has("resultMsg")) {
                    printErrorMessage(tag, jo, "resultMsg");
                } else {
                    Log.i(tag, jo.toString());
                }
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "checkResultCodeInteger err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    public static Boolean checkSuccess(JSONObject jo) {
        return checkSuccess(UNKNOWN_TAG, jo);
    }

    public static Boolean checkSuccess(String tag, JSONObject jo) {
        try {
            if (!jo.optBoolean("success") && !jo.optBoolean("isSuccess")) {
                if (jo.has("errorMsg")) {
                    printErrorMessage(tag, jo, "errorMsg");
                } else if (jo.has("errorMessage")) {
                    printErrorMessage(tag, jo, "errorMessage");
                } else if (jo.has("desc")) {
                    printErrorMessage(tag, jo, "desc");
                } else if (jo.has("resultDesc")) {
                    printErrorMessage(tag, jo, "resultDesc");
                } else if (jo.has("resultView")) {
                    printErrorMessage(tag, jo, "resultView");
                } else {
                    Log.i(tag, jo.toString());
                }
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "checkSuccess err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /** 任务列表代号 → 中文名，用于日志与提示 */
    public static String getTaskListName(String listTitle) {
        if (listTitle == null || listTitle.isEmpty()) {
            return "";
        }
        switch (listTitle) {
            case "AntForestVitalityTaskList":
                return "活力值";
            case "AntForestHuntTaskList":
                return "森林抽抽乐";
            case "MonopolyTaskList":
                return "保护地";
            case "AntFarmDoFarmTaskList":
                return "饲料";
            case "AntOrchardTaskList":
                return "果园";
            case "GoldenBeansTaskList":
                return "金豆";
            default:
                return listTitle;
        }
    }

    /** 按任务列表所属模块选择日志出口，避免森林/庄园的记录混在一起 */
    public static void logByTaskList(String listTitle, String message) {
        switch (listTitle == null ? "" : listTitle) {
            case "AntForestVitalityTaskList":
            case "AntForestHuntTaskList":
            case "MonopolyTaskList":
            case "AntDodoTaskList":
            case "AntOceanAntiepTaskList":
            case "AntOceanFishBlackList":
                Log.forest(message);
                break;
            case "AntFarmDoFarmTaskList":
            case "AntFarmDrawMachineTaskList":
            case "AntFarmChickenChefTaskList":
            case "AntOrchardTaskList":
            case "AntOrchardDrawTaskList":
            case "GoldenBeansTaskList":
                Log.farm(message);
                break;
            default:
                Log.other(message);
        }
    }

    public static void checkResultCodeAndMarkTaskBlackList(String listTitle, String taskTitle, JSONObject jo) {
        try {
            if (jo == null) {
                Log.i(listTitle, "JSON对象为空");
                return;
            }
            // 400000040「不支持rpc调用」是预期失败：调用方会走备用接口/伪申报完成，绝不在此拉黑
            if (isUnsupportedRpc(jo)) {
                return;
            }
            // 统一分类守卫：只有「稳定不可完成」才允许拉黑。
            // 可重试（限流 / 远端异常 / 网络抖动）、服务端繁忙、风控硬阻塞一律不拉黑——
            // 否则一次偶发就会把任务永久停掉。这里是纯守卫，不放宽任何原有判据。
            TaskBlacklist.Kind kind = TaskBlacklist.classify(jo);
            if (kind == TaskBlacklist.Kind.HARD_BLOCK) {
                Log.record("命中风控(1009/访问受限)，不拉黑任务，交由离线模式处理");
                return;
            }
            if (kind == TaskBlacklist.Kind.RETRYABLE || kind == TaskBlacklist.Kind.BUSY) {
                return;
            }
            //标记是否加黑
            boolean canAddBlackList = false;

            //共性返回失败关键字
            if (jo.has("desc")) {
                String desc = jo.optString("desc");
                if (desc.contains("不支持rpc调用") || desc.contains("不支持RPC调用")) {
                    canAddBlackList = true;
                }
            }

            //这里根据对应任务返回异常的值精准设置拉黑条件
            switch (listTitle) {
                //蚂蚁森林活力值任务AntForestV2
                case "AntForestVitalityTaskList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntForestV2", listTitle, "蚂蚁森林活力值任务", taskTitle);
                    }
                    break;

                //蚂蚁森林抽抽乐任务AntForestV2
                case "AntForestHuntTaskList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntForestV2", listTitle, "蚂蚁森林抽抽乐任务", taskTitle);
                    }
                    break;

                //庄园饲料任务AntFarm
                case "AntFarmDoFarmTaskList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntFarm", listTitle, "庄园饲料任务", taskTitle);
                    }
                    break;

                //庄园装扮抽抽乐任务AntFarm
                case "AntFarmDrawMachineTaskList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntFarm", listTitle, "庄园装扮抽抽乐任务", taskTitle);
                    }
                    break;

                //神奇物种任务AntDodo
                case "AntDodoTaskList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntDodo", listTitle, "神奇物种任务", taskTitle);
                    }
                    break;

                //神奇海洋普通任务AntOcean
                case "AntOceanAntiepTaskList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntOcean", listTitle, "神奇海洋普通任务", taskTitle);
                    }
                    break;

                //神奇海洋去摸鱼任务AntOcean
                case "AntOceanFishBlackList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntOcean", listTitle, "神奇海洋去摸鱼任务", taskTitle);
                    }
                    break;

                //农场肥料任务AntOrchard
                case "AntOrchardTaskList":
                    if (jo.has("desc")) {
                        String desc = jo.optString("desc");
                        if (desc.contains("任务全局配置不存在")) {
                            canAddBlackList = true;
                        }
                    }
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntOrchard", listTitle, "农场肥料任务", taskTitle);
                    }
                    break;

                //农场抽抽乐任务AntOrchard
                case "OrchardChouChouLeTaskList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntOrchard", listTitle, "农场抽抽乐任务", taskTitle);
                    }
                    break;

                //金豆夺宝任务goldenbeans
                case "GoldenBeansTaskList": {
                    // 错误码依次取 code / resultCode / errorCode（不同接口字段不统一）
                    String code = jo.optString("code", "").trim();
                    if (code.isEmpty()) {
                        code = jo.optString("resultCode", "").trim();
                    }
                    if (code.isEmpty()) {
                        code = jo.optString("errorCode", "").trim();
                    }
                    // 错误文案依次取 desc / resultDesc / memo
                    String message = jo.optString("desc", "");
                    if (message.isEmpty()) {
                        message = jo.optString("resultDesc", "");
                    }
                    if (message.isEmpty()) {
                        message = jo.optString("memo", "");
                    }
                    // 可重试错误（限流、远端异常、网络抖动）不拉黑，避免临时故障把任务永久跳过
                    boolean retryable = jo.optBoolean("retryable", false)
                            || jo.optBoolean("retriable", false)
                            || "3000".equals(code)
                            || "REMOTE_INVOKE_EXCEPTION".equals(code);
                    // 仅在“重试也不会有不同结果”时才拉黑：
                    // 1) 任务Id非法、入参非法等不可恢复错误码；
                    // 2) 服务端明确不支持 rpc 调用或任务全局配置不存在。
                    boolean unsupported = code.contains("400000040");
                    boolean invalid = code.contains("20020012")
                            || code.contains("TASK_ID_INVALID")
                            || code.contains("ILLEGAL_ARGUMENT");
                    if (!retryable && (unsupported || invalid
                            || message.contains("不支持rpc调用") || message.contains("不支持RPC调用")
                            || message.contains("任务全局配置不存在"))) {
                        canAddBlackList = true;
                    }
                    if (canAddBlackList) {
                        MarkTaskBlackList("goldenbeans", listTitle, "金豆夺宝任务", taskTitle);
                    }
                    break;
                }

                //新村任务AntStall
                case "AntStallTaskList":
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntStall", listTitle, "新村任务", taskTitle);
                    }
                    break;

                //运动任务AntSports
                case "AntSportsTaskList":
                    if (jo.has("errorCode")) {
                        String errorCode = jo.optString("errorCode");
                        // {"ariverRpcTraceId":"21a4804717677001946607240e1734","errorCode":"TASK_ID_INVALID","errorMsg":"海豚任务id非法","retryable":false,"success":false}
                        if (errorCode.contains("TASK_ID_INVALID")) {
                            canAddBlackList = true;
                        }

                    }
                    if (jo.has("errorMsg")) {
                        String errorMsg = jo.optString("errorMsg");
                        if (errorMsg.contains("海豚活动触发不可重试错误")) {
                            canAddBlackList = true;
                        }
                    }
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntSports", listTitle, "运动任务", taskTitle);
                    }
                    break;

                //会员任务AntMember
                case "AntMemberTaskList":
                    if (jo.has("resultView")) {
                        String resultView = jo.optString("resultView");
                        if (resultView.contains("不是有效的入参")
                                || resultView.contains("存在进行中的生活记录")
                                || resultView.contains("生活记录模板不存在")) {
                            canAddBlackList = true;
                        }
                    }
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntMember", listTitle, "会员任务", taskTitle);

                    }
                    break;

                //会员芝麻信用任务芝麻粒AntMember
                case "MemberCreditSesameTaskList":
                    if (jo.has("resultView")) {
                        String resultView = jo.optString("resultView");
                        if (resultView.contains("不是有效的入参") || resultView.contains("存在进行中的生活记录")|| resultView.contains("生活记录模板不存在")) {
                            canAddBlackList = true;
                        }
                    }
                    if (canAddBlackList) {
                        MarkTaskBlackList("AntMember", listTitle, "会员芝麻信用任务芝麻粒", taskTitle);
                    }
                    break;

            }
        } catch (Throwable t) {
            Log.i(TAG, "checkSuccess err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 各任务列表的白名单：键为 listTitle（字段名，与 {@link #MarkTaskBlackList} 的 listTitle 一致），
     * 值为不应被「自动拉黑」机制添加的任务标题集合。
     * <p>只用于拦截自动拉黑入口（{@link #MarkTaskBlackList}），
     * <b>绝不删除用户手动加入黑名单的条目</b>——原先各模块的初始化代码会遍历白名单
     * 从列表里 remove，把用户手动加的黑名单条目一起删掉。
     * <p>由各模块初始化时通过 {@link #registerTaskWhiteList} 登记。
     */
    private static final Map<String, Set<String>> TASK_WHITE_LIST = new HashMap<>();

    /** 取该列表的预置黑名单（可变副本）：与 {@link TaskBlacklist#presetBlackList} 同一份单一真相 */
    public static Set<String> presetBlackList(String module, String listTitle) {
        return TaskBlacklist.presetBlackList(module, listTitle);
    }

    /**
     * 按模块初始化的黑白名单批量写回配置字段（只增不删；白名单优先于预置黑名单；不删除用户手动项）。
     */
    public static void syncTaskBlackList(String displayName, String listTitle, Set<String> blackList,
                                         Set<String> whiteList, SelectModelField field) {
        if (field == null) {
            return;
        }
        if (listTitle != null && whiteList != null && !whiteList.isEmpty()) {
            TASK_WHITE_LIST.put(listTitle, new HashSet<>(whiteList));
        }
        Set<String> currentValues = field.getValue();
        boolean added = false;
        if (currentValues != null) {
            for (String task : blackList) {
                if (whiteList != null && whiteList.contains(task)) {
                    continue;
                }
                if (!currentValues.contains(task)) {
                    field.add(task, 0);
                    added = true;
                }
            }
        }
        if (!added) {
            return;
        }
        if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
            Log.record("黑白名单🈲" + displayName + "自动设置: " + field.getValue());
        } else {
            Log.record(displayName + "黑白名单设置失败");
        }
    }

    /**
     * 登记某任务列表的白名单（仅阻止自动拉黑添加，不删除任何已有条目）。
     */
    public static void registerTaskWhiteList(String listTitle, Set<String> whiteList) {
        if (listTitle == null || whiteList == null || whiteList.isEmpty()) {
            return;
        }
        TASK_WHITE_LIST.put(listTitle, new HashSet<>(whiteList));
    }

    /** listField → {模块名, 列表中文名}：游戏任务自动拉黑时反查目标 */
    private static final Map<String, String[]> AUTO_BLACKLIST_TARGETS = new HashMap<>();

    static {
        AUTO_BLACKLIST_TARGETS.put("AntForestVitalityTaskList", new String[]{"AntForestV2", "蚂蚁森林活力值任务"});
        AUTO_BLACKLIST_TARGETS.put("AntForestHuntTaskList", new String[]{"AntForestV2", "蚂蚁森林抽抽乐任务"});
        AUTO_BLACKLIST_TARGETS.put("AntFarmDoFarmTaskList", new String[]{"AntFarm", "庄园饲料任务"});
        AUTO_BLACKLIST_TARGETS.put("AntFarmDrawMachineTaskList", new String[]{"AntFarm", "庄园装扮抽抽乐任务"});
        AUTO_BLACKLIST_TARGETS.put("AntDodoTaskList", new String[]{"AntDodo", "神奇物种任务"});
        AUTO_BLACKLIST_TARGETS.put("AntOceanAntiepTaskList", new String[]{"AntOcean", "神奇海洋普通任务"});
        AUTO_BLACKLIST_TARGETS.put("AntOceanFishBlackList", new String[]{"AntOcean", "神奇海洋去摸鱼任务"});
        AUTO_BLACKLIST_TARGETS.put("AntOrchardTaskList", new String[]{"AntOrchard", "农场肥料任务"});
        AUTO_BLACKLIST_TARGETS.put("OrchardChouChouLeTaskList", new String[]{"AntOrchard", "农场抽抽乐任务"});
        AUTO_BLACKLIST_TARGETS.put("GoldenBeansTaskList", new String[]{"goldenbeans", "金豆夺宝任务"});
        AUTO_BLACKLIST_TARGETS.put("AntStallTaskList", new String[]{"AntStall", "新村任务"});
        AUTO_BLACKLIST_TARGETS.put("AntSportsTaskList", new String[]{"AntSports", "运动任务"});
        AUTO_BLACKLIST_TARGETS.put("AntMemberTaskList", new String[]{"AntMember", "会员任务"});
        AUTO_BLACKLIST_TARGETS.put("MemberCreditSesameTaskList", new String[]{"AntMember", "会员芝麻信用任务芝麻粒"});
    }

    /**
     * 无客户端代报通道、由游戏服务端按真实游玩计数的任务专用自动拉黑入口。
     * <p>按「模块 + 列表」映射写入黑名单列表；同一列表条目已存在且台账中无对应记录时不再重复写
     * （否则会把已解禁待重试的任务立刻又拉黑）。
     */
    public static boolean autoBlackListGameTask(String listField, String blackKey) {
        if (listField == null || listField.isEmpty() || blackKey == null || blackKey.isEmpty()) {
            return false;
        }
        String[] target = AUTO_BLACKLIST_TARGETS.get(listField);
        if (target == null) {
            Log.i(TAG, "自动拉黑列表未登记:" + listField);
            return false;
        }
        try {
            AutoBlackListMap.ensureLoaded();
            String key = autoBlackKey(target[0], listField, blackKey);
            SelectModelField field = findTaskListField(target[0], listField);
            if (field != null && field.getValue() != null && field.getValue().contains(blackKey)
                    && !AutoBlackListMap.getMap().containsKey(key)) {
                return false;
            }
        } catch (Throwable t) {
            Log.err(TAG, "autoBlackListGameTask err:", t);
            return false;
        }
        MarkTaskBlackList(target[0], listField, target[1], blackKey);
        return true;
    }

    /**
     * 自动拉黑（需连续命中确认）：用于错误文案模糊、可能只是临时状态的任务。
     * <p>连续命中 {@link #BLACKLIST_CONFIRM_HITS} 次才真正拉黑；未达标时只记录命中并打日志，
     * 避免一次性的临时故障（活动当天未配置等）被永久跳过。
     */
    public static void MarkTaskBlackListConfirm(String ModelFieldsType, String listTitle,
                                               String TaskListName, String taskTitle) {
        try {
            String key = autoBlackKey(ModelFieldsType, listTitle, taskTitle);
            // 必须先确保已从磁盘载入：AutoBlackListMap 是懒加载的，新进程里不调 ensureLoaded
            // 会读不到历史记录，命中次数永远从 0 起算（表现为始终"第1/3次命中"，永远拉不上）
            AutoBlackListMap.ensureLoaded();
            AutoBlackRecord record = AutoBlackRecord.parse(AutoBlackListMap.get(key));
            long today = todayIndex();
            if (record == null || today - record.lastDay > BLACKLIST_CONFIRM_WINDOW_DAYS) {
                record = new AutoBlackRecord();
            }
            if (record.hits + 1 < BLACKLIST_CONFIRM_HITS) {
                record.hits = record.hits + 1;
                record.lastDay = today;
                record.blackDay = 0L;
                AutoBlackListMap.put(key, record.format());
                AutoBlackListMap.save();
                Log.record("自动拉黑🕵️[" + TaskListName + "][" + taskTitle + "]可疑错误第"
                        + record.hits + "/" + BLACKLIST_CONFIRM_HITS + "次命中，暂不拉黑");
                return;
            }
            MarkTaskBlackList(ModelFieldsType, listTitle, TaskListName, taskTitle);
        } catch (Throwable t) {
            Log.err(TAG, "MarkTaskBlackListConfirm err:", t);
        }
    }

    public static void MarkTaskBlackList(String ModelFieldsType, String listTitle, String TaskListName, String taskTitle) {
        // 延迟拉黑：处于捕获模式时先入缓冲，由调用方在列表核对后决定落盘/丢弃
        if (deferBlackList(() -> doMarkTaskBlackList(ModelFieldsType, listTitle, TaskListName, taskTitle, false))) {
            return;
        }
        doMarkTaskBlackList(ModelFieldsType, listTitle, TaskListName, taskTitle, false);
    }

    /**
     * 【底线】交易/支付类任务：拉黑时打「永久」标记。
     *
     * <p>不能写 {@code blackDay=今天}——那会进入「满 {@link #BLACKLIST_RETRY_DAYS} 天自动解禁重试」的
     * 生命周期（要循环 {@link #BLACKLIST_MAX_RETRY} 次、约 9 天才变永久），期间任务会反复回到待办；
     * 这里直接写 {@link #AutoBlackRecord#PERMANENT}，{@link #sweepExpiredBlackList} 永不解禁。
     *
     * <p><b>不走延迟拉黑缓冲</b>：缓冲的用途是「等任务列表核对后再决定是否拉黑」，
     * 而交易/支付类没有可核对的成功路径（绝不允许被伪申报做成）。
     */
    public static void MarkTaskBlackListPermanent(String ModelFieldsType, String listTitle,
                                                  String TaskListName, String taskTitle) {
        doMarkTaskBlackList(ModelFieldsType, listTitle, TaskListName, taskTitle, true);
    }

    private static void doMarkTaskBlackList(String ModelFieldsType, String listTitle,
                                            String TaskListName, String taskTitle, boolean permanent) {
        // 白名单拦截：白名单任务只由「用户手动」决定是否拉黑，自动拉黑机制不插手
        Set<String> white = TASK_WHITE_LIST.get(listTitle);
        if (white != null && white.contains(taskTitle)) {
            Log.record("[" + TaskListName + "]任务[" + taskTitle + "]在白名单中，跳过自动拉黑");
            return;
        }
        ConfigV2 config = ConfigV2.INSTANCE;
        ModelFields TaskModelFields = config.getModelFieldsMap().get(ModelFieldsType);
        if (TaskModelFields == null) {
            // BLACKLIST_LIST_TARGETS 的第一项必须是模型类名，写错时这里要能看到原因而不是 NPE
            Log.record("添加" + TaskListName + "黑名单失败：" + taskTitle + "#未找到模块[" + ModelFieldsType + "]");
            return;
        }
        SelectModelField TaskSelectModelField = (SelectModelField) TaskModelFields.get(listTitle);
        if (TaskSelectModelField == null) {
            Log.record("添加" + TaskListName + "黑名单失败：" + taskTitle);
            return;
        }
        if (!TaskSelectModelField.contains(taskTitle)) {
            TaskSelectModelField.add(taskTitle, 0); // 数组类型忽略count，传0
        }
        if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
            Log.record((permanent ? "自动拉黑🔒永久" : "自动拉黑🏴") + "在[" + TaskListName + "]中添加["
                    + taskTitle + "]黑名单:" + TaskSelectModelField.getValue()
                    + (permanent ? "#交易/支付类，永不自动解禁" : ""));
            // 记录拉黑日期，供「超期自动解禁重试」使用（只记自动项，用户手动加的不会被解禁）
            if (permanent) {
                recordAutoBlackPermanent(ModelFieldsType, listTitle, taskTitle);
            } else {
                recordAutoBlack(ModelFieldsType, listTitle, taskTitle);
            }
        } else {
            Log.record("添加" + TaskListName + "黑名单失败：" + taskTitle);
        }
    }

    /**
     * 解禁超期的「自动拉黑」任务：自动拉黑满 {@link #BLACKLIST_RETRY_DAYS} 天后移出黑名单、重新尝试一次；
     * 若再次失败会重新拉黑并重新计时。
     * <p>只处理模块自动加入的项，用户手动加入的黑名单不受影响。
     */
    public static void sweepExpiredBlackList() {
        try {
            AutoBlackListMap.load();
            if (AutoBlackListMap.getMap().isEmpty()) {
                return;
            }
            long today = todayIndex();
            boolean changed = false;
            for (String key : new ArrayList<>(AutoBlackListMap.keys())) {
                AutoBlackRecord record = AutoBlackRecord.parse(AutoBlackListMap.get(key));
                if (record == null) {
                    AutoBlackListMap.remove(key);
                    changed = true;
                    continue;
                }
                if (record.blackDay == AutoBlackRecord.PERMANENT) {
                    // 已永久拉黑（解禁重试次数用尽），不再自动解禁
                    continue;
                }
                if (record.blackDay == 0L) {
                    // 未拉黑：仅「观察期」记录会在窗口过期后丢弃（解禁后的记录保留重试次数）
                    if (record.retry == 0 && today - record.lastDay > BLACKLIST_CONFIRM_WINDOW_DAYS) {
                        AutoBlackListMap.remove(key);
                        changed = true;
                    }
                    continue;
                }
                if (today - record.blackDay < BLACKLIST_RETRY_DAYS) {
                    continue;
                }
                String[] parts = key.split("\\|", 3);
                if (parts.length < 3) {
                    AutoBlackListMap.remove(key);
                    changed = true;
                    continue;
                }
                String taskTitle = parts[2];
                SelectModelField field = findTaskListField(parts[0], parts[1]);
                if (field != null) {
                    field.remove(taskTitle);
                    record.hits = 0;
                    record.lastDay = today;
                    record.blackDay = 0L;
                    record.retry = record.retry + 1;
                    // 保留重试次数，供「再失败满 BLACKLIST_MAX_RETRY 次则永久拉黑」判断
                    AutoBlackListMap.put(key, record.format());
                    Log.record("自动解禁🕊️[" + taskTitle + "]自动拉黑已满" + BLACKLIST_RETRY_DAYS + "天，移出黑名单重试(第"
                            + record.retry + "/" + BLACKLIST_MAX_RETRY + "次)");
                } else {
                    AutoBlackListMap.remove(key);
                }
                changed = true;
            }
            AutoBlackListMap.save();
            if (changed) {
                ConfigV2.save(UserIdMap.getCurrentUid(), false);
            }
        } catch (Throwable t) {
            Log.err(TAG, "sweepExpiredBlackList err:", t);
        }
    }

    private static SelectModelField findTaskListField(String module, String listTitle) {
        try {
            ModelFields modelFields = ConfigV2.INSTANCE.getModelFieldsMap().get(module);
            return modelFields == null ? null : (SelectModelField) modelFields.get(listTitle);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String autoBlackKey(String module, String listTitle, String taskTitle) {
        return module + "|" + listTitle + "|" + taskTitle;
    }

    /** 当前天序号，用于按天比较 */
    private static long todayIndex() {
        return System.currentTimeMillis() / 86400000L;
    }

    private static void recordAutoBlack(String module, String listTitle, String taskTitle) {
        try {
            String key = autoBlackKey(module, listTitle, taskTitle);
            // 同上：先确保载入，否则读不到旧的 retry，会把「解禁重试次数」反复重置为 0
            AutoBlackListMap.ensureLoaded();
            AutoBlackRecord old = AutoBlackRecord.parse(AutoBlackListMap.get(key));
            AutoBlackRecord record = new AutoBlackRecord();
            record.hits = 0;
            record.lastDay = todayIndex();
            record.retry = old == null ? 0 : old.retry;
            if (record.retry >= BLACKLIST_MAX_RETRY) {
                // 解禁重试满 BLACKLIST_MAX_RETRY 次仍失败：永久拉黑，不再自动解禁
                record.blackDay = AutoBlackRecord.PERMANENT;
                Log.record("自动拉黑🔒[" + taskTitle + "]解禁重试" + record.retry + "次仍失败，永久拉黑");
            } else {
                record.blackDay = todayIndex();
            }
            AutoBlackListMap.put(key, record.format());
            AutoBlackListMap.save();
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 交易/支付类专用：直接记 {@link AutoBlackRecord#PERMANENT}，永不自动解禁。
     * <p>{@code retry} 一并置为 {@link #BLACKLIST_MAX_RETRY}，即使日后被别的路径按常规拉黑也不会被解禁。
     */
    private static void recordAutoBlackPermanent(String module, String listTitle, String taskTitle) {
        try {
            String key = autoBlackKey(module, listTitle, taskTitle);
            AutoBlackListMap.ensureLoaded();
            AutoBlackRecord record = new AutoBlackRecord();
            record.hits = 0;
            record.lastDay = todayIndex();
            record.retry = BLACKLIST_MAX_RETRY;
            record.blackDay = AutoBlackRecord.PERMANENT;
            AutoBlackListMap.put(key, record.format());
            AutoBlackListMap.save();
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 自动拉黑记录：命中次数 / 最后命中天 / 拉黑天 / 解禁重试次数。
     * <p>{@code blackDay}：{@code >0} 已拉黑；{@code 0} 未拉黑（观察中或已解禁待重试）；{@link #PERMANENT} 永久拉黑。
     */
    private static final class AutoBlackRecord {
        private static final long PERMANENT = -1L;
        private int hits;
        private long lastDay;
        private long blackDay;
        private int retry;

        private static AutoBlackRecord parse(String str) {
            if (str == null || str.isEmpty()) {
                return null;
            }
            String[] parts = str.split(";");
            if (parts.length < 3) {
                return null;
            }
            try {
                AutoBlackRecord record = new AutoBlackRecord();
                record.hits = Integer.parseInt(parts[0].trim());
                record.lastDay = Long.parseLong(parts[1].trim());
                record.blackDay = Long.parseLong(parts[2].trim());
                record.retry = parts.length > 3 ? Integer.parseInt(parts[3].trim()) : 0;
                return record;
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private String format() {
            return hits + ";" + lastDay + ";" + blackDay + ";" + retry;
        }
    }

    // ==================== 自动拉黑：目标反查与延迟提交 ====================

    /**
     * 按列表字段名反查拉黑目标 {@code {模块名, 列表中文名}}；未登记的列表返回 null。
     *
     * <p>供模块外的通用逻辑（如 {@code TaskAttemptPolicy}）在判定「该任务做不了」时按规则记账。
     */
    private static final Map<String, String[]> BLACKLIST_LIST_TARGETS = new LinkedHashMap<>();

    static {
        BLACKLIST_LIST_TARGETS.put("AntForestVitalityTaskList", new String[]{"AntForestV2", "蚂蚁森林活力值任务"});
        BLACKLIST_LIST_TARGETS.put("AntForestHuntTaskList", new String[]{"AntForestV2", "蚂蚁森林抽抽乐任务"});
        BLACKLIST_LIST_TARGETS.put("AntFarmDoFarmTaskList", new String[]{"AntFarm", "庄园饲料任务"});
        BLACKLIST_LIST_TARGETS.put("AntFarmDrawMachineTaskList", new String[]{"AntFarm", "庄园装扮抽抽乐任务"});
        BLACKLIST_LIST_TARGETS.put("AntDodoTaskList", new String[]{"AntDodo", "神奇物种任务"});
        BLACKLIST_LIST_TARGETS.put("AntOceanAntiepTaskList", new String[]{"AntOcean", "神奇海洋普通任务"});
        BLACKLIST_LIST_TARGETS.put("AntOceanFishBlackList", new String[]{"AntOcean", "神奇海洋去摸鱼任务"});
        BLACKLIST_LIST_TARGETS.put("AntOrchardTaskList", new String[]{"AntOrchard", "农场肥料任务"});
        BLACKLIST_LIST_TARGETS.put("OrchardChouChouLeTaskList", new String[]{"AntOrchard", "农场抽抽乐任务"});
        BLACKLIST_LIST_TARGETS.put("GoldenBeansTaskList", new String[]{"goldenbeans", "金豆夺宝任务"});
        BLACKLIST_LIST_TARGETS.put("AntStallTaskList", new String[]{"AntStall", "新村任务"});
        BLACKLIST_LIST_TARGETS.put("AntSportsTaskList", new String[]{"AntSports", "运动任务"});
        BLACKLIST_LIST_TARGETS.put("AntMemberTaskList", new String[]{"AntMember", "会员任务"});
        BLACKLIST_LIST_TARGETS.put("MemberCreditSesameTaskList", new String[]{"AntMember", "会员芝麻信用任务芝麻粒"});
    }

    /** 按列表字段名反查拉黑目标；未登记返回 null。 */
    public static String[] autoBlackListTarget(String listField) {
        return BLACKLIST_LIST_TARGETS.get(listField);
    }

    /** 延迟拉黑缓冲：处于捕获模式时，拉黑动作先入缓冲，由调用方在列表核对后决定落盘/丢弃。 */
    private static final ThreadLocal<List<Runnable>> DEFER_BLACKLIST = new ThreadLocal<>();

    /** 进入延迟拉黑捕获模式。 */
    public static void beginDeferBlackList() {
        if (DEFER_BLACKLIST.get() == null) {
            DEFER_BLACKLIST.set(new ArrayList<>());
        }
    }

    /**
     * 退出捕获模式。{@code commit=true} 时把缓冲的拉黑动作全部执行，否则丢弃。
     */
    public static void endDeferBlackList(boolean commit) {
        List<Runnable> pending = DEFER_BLACKLIST.get();
        DEFER_BLACKLIST.remove();
        if (pending == null || !commit) {
            return;
        }
        for (Runnable action : pending) {
            try {
                action.run();
            } catch (Throwable t) {
                Log.error("endDeferBlackList err:");
                Log.printStackTrace(TAG, t);
            }
        }
    }

    /** 处于捕获模式时把动作入缓冲并返回 true；否则返回 false（调用方直接执行）。 */
    private static boolean deferBlackList(Runnable action) {
        List<Runnable> pending = DEFER_BLACKLIST.get();
        if (pending == null) {
            return false;
        }
        pending.add(action);
        return true;
    }

    /**
     * 是否为网络类临时错误（mtop error 46/48「当前网络不可用，请稍后重试」等）。
     * <p>这类错误来自网关/链路抖动，不是业务拒绝，也不是动作节奏问题：按警告处理、可重试、不拉黑。
     */
    public static boolean isNetworkError(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        String code = jo.optString("error", "").trim();
        if (code.isEmpty()) {
            code = jo.optString("errorCode", "").trim();
        }
        if (code.isEmpty()) {
            code = jo.optString("code", "").trim();
        }
        if (code.isEmpty()) {
            code = jo.optString("resultCode", "").trim();
        }
        if ("46".equals(code) || "48".equals(code)) {
            return true;
        }
        for (String field : FAIL_TEXT_FIELDS) {
            String text = jo.optString(field, "");
            if (text.contains("当前网络不可用") || text.contains("网络不可用")
                    || text.contains("网络连接失败") || text.contains("当前网络异常")) {
                return true;
            }
        }
        return false;
    }

    /** 原始响应文本层面判断是否网络类临时错误（供 RPC 桥日志分级用） */
    public static boolean isNetworkErrorText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        return raw.contains("当前网络不可用") || raw.contains("网络不可用")
                || raw.contains("当前网络异常")
                || raw.contains("\"error\":46") || raw.contains("\"error\":48")
                || raw.contains("\"error\": 46") || raw.contains("\"error\": 48");
    }

    /** 失败文案可能所在的字段（各接口字段不统一，不能只扫 desc） */
    private static final String[] FAIL_TEXT_FIELDS = {
            "desc", "resultDesc", "resultView", "memo", "errorMsg", "errorMessage", "resultMsg"
    };

    /**
     * 幂等类「此前已生效」应答：服务端明确表示该动作已经做过（已领取 / 已完结 / 无法重复领取）。
     * <p>这类应答是重复调用撞上既有结果的正常态，不是故障：不写失败日志、不拉黑。
     */
    public static boolean isAlreadyDone(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        for (String field : FAIL_TEXT_FIELDS) {
            String text = jo.optString(field, "");
            if (text.isEmpty()) {
                continue;
            }
            if (text.contains("已领取") || text.contains("已完结")
                    || text.contains("无法重复领取") || text.contains("重复领取")
                    || text.contains("已经领取") || text.contains("已领完")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断响应是否为「可重试的临时故障」，用于决定是否留到下一轮再试（而非当场拉黑）。
     * <p>注意：不含 102（服务端繁忙），调用方若两者都要判，需写成
     * {@code isRetryable(jo) || isServerBusy(jo)}。
     */
    public static boolean isRetryable(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        String code = jo.optString("code", "").trim();
        if (code.isEmpty()) {
            code = jo.optString("resultCode", "").trim();
        }
        if (code.isEmpty()) {
            code = jo.optString("errorCode", "").trim();
        }
        return jo.optBoolean("retryable", false)
                || jo.optBoolean("retriable", false)
                || "3000".equals(code)
                || "REMOTE_INVOKE_EXCEPTION".equals(code)
                || isNetworkError(jo);
    }

    /**
     * 判断响应是否为「服务端繁忙」（102），用于日志降噪。
     */
    public static boolean isServerBusy(JSONObject jo) {
        if (jo == null) return false;
        String code = jo.optString("resultCode", jo.optString("code", ""));
        return code.contains("102");
    }

    /**
     * 判断响应是否为「不支持rpc调用」（400000040），用于决定是否走备用接口。
     */
    public static boolean isUnsupportedRpc(JSONObject jo) {
        if (jo == null) return false;
        String code = jo.optString("resultCode", jo.optString("code", ""));
        return code.contains("400000040");
    }

    /**
     * 判断响应是否为**硬阻塞**（风控拦截 / 访问被拒），用于让调用方停止对后续对象继续发请求。
     *
     * <p>判据已统一收敛到 {@link TaskBlacklist#isHardBlocked}，这里只做转发，避免两处逻辑漂移。
     * 注意：硬阻塞<b>不等于</b>要拉黑——1009 是「整个账号被限流」而非「这个任务做不了」，
     * 正确做法是全局停机（见 {@link TaskBlacklist.Kind#HARD_BLOCK}）。
     */
    public static boolean isHardBlocked(JSONObject jo) {
        return TaskBlacklist.isHardBlocked(jo);
    }

}
