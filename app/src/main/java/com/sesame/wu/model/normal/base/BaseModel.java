package com.sesame.wu.model.normal.base;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;

import com.sesame.wu.data.modelFieldExt.SelectAndCountModelField;
import com.sesame.wu.data.modelFieldExt.StringModelField;
import com.sesame.wu.data.modelFieldExt.SelectModelField;
import com.sesame.wu.entity.AlipayAntMemberAdTaskList;
import com.sesame.wu.entity.AlipayAntMemberTaskList;
import com.sesame.wu.entity.AlipayrpcRequest;
import com.sesame.wu.hook.ApplicationHook;
import com.sesame.wu.model.task.antForest.AntForestRpcCall;
import lombok.Getter;

import com.sesame.wu.data.Model;
import com.sesame.wu.data.ModelFields;
import com.sesame.wu.data.ModelGroup;
import com.sesame.wu.data.modelFieldExt.BooleanModelField;
import com.sesame.wu.data.modelFieldExt.ChoiceModelField;
import com.sesame.wu.data.modelFieldExt.IntegerModelField;
import com.sesame.wu.data.modelFieldExt.ListModelField;
import com.sesame.wu.model.task.protectEcology.ProtectEcology;
import com.sesame.wu.util.*;
import com.sesame.wu.util.idMap.*;

/**
 * 基础配置模块
 */
public class BaseModel extends Model {
     @Getter
    private static final BooleanModelField stayAwake = new BooleanModelField("stayAwake", "保持唤醒", true);
    @Getter
    private static final IntegerModelField.MultiplyIntegerModelField checkInterval = new IntegerModelField.MultiplyIntegerModelField("checkInterval", "执行间隔(分钟)", 50, 1, 12 * 60, 60_000);
    @Getter
    private static final ListModelField.ListJoinCommaToStringModelField execAtTimeList = new ListModelField.ListJoinCommaToStringModelField("execAtTimeList", "定时执行(关闭:-1)", ListUtil.newArrayList("065530", "2359", "24"));
    @Getter
    private static final ListModelField.ListJoinCommaToStringModelField wakenAtTimeList = new ListModelField.ListJoinCommaToStringModelField("wakenAtTimeList", "定时唤醒(关闭:-1)", ListUtil.newArrayList("0650", "2350"));
    @Getter
    private static final ListModelField.ListJoinCommaToStringModelField energyTime = new ListModelField.ListJoinCommaToStringModelField("energyTime", "只收能量时间(范围)", ListUtil.newArrayList("0700-0731"));
    @Getter
    private static final ChoiceModelField timedTaskModel = new ChoiceModelField("timedTaskModel", "定时任务模式", TimedTaskModel.SYSTEM, TimedTaskModel.nickNames);
    @Getter
    private static final BooleanModelField timeoutRestart = new BooleanModelField("timeoutRestart", "超时重启", true);
    @Getter
    private static final IntegerModelField.MultiplyIntegerModelField waitWhenException = new IntegerModelField.MultiplyIntegerModelField("waitWhenException", "异常等待时间(分钟)", 60, 0, 24 * 60, 60_000);
    @Getter
    private static final IntegerModelField exceptionPauseThreshold = new IntegerModelField("exceptionPauseThreshold", "连续失败挂起阈值(次)", 3, 0, 10);
    @Getter
    public static final IntegerModelField backupConfigDays = new IntegerModelField("backupConfigDays", "按天和修改备份配置保存数(滚动覆盖)", 5);
    @Getter
    private static final BooleanModelField newRpc = new BooleanModelField("newRpc", "使用新接口(最低支持v10.3.96.8100)", true);
    @Getter
    private static final BooleanModelField debugMode = new BooleanModelField("debugMode", "开启抓包(基于新接口)", false);
    @Getter
    private static final BooleanModelField captureLog = new BooleanModelField("captureLog", "抓包功能(5分钟内生效,长时间开启可能会增加内存使用)", false);
    @Getter
    private static final SelectAndCountModelField rpcRequestList = new SelectAndCountModelField("rpcRequestList", "RPC请求列表及每日执行数(慎用)", new LinkedHashMap<>(), AlipayrpcRequest::getList, "请填写每日执行次数");
    @Getter
    private static final SelectModelField rpcRequestTaskList= new SelectModelField("rpcRequestTaskList", "RPC可选任务列表(长按列表中的项仅移除用，内容需打开rpcResquest.json文件配置)", new LinkedHashSet<>(), AlipayrpcRequest::getList,"长按删除RPC列表项用");
    @Getter
    private static final BooleanModelField batteryPerm = new BooleanModelField("batteryPerm", "为支付宝申请后台运行权限", true);
    private static final BooleanModelField recordLog = new BooleanModelField("recordLog", "记录日志", true);

    // getRecordLog() 手写在下方，故本字段不加 @Getter（否则 Lombok 报同名方法已存在）
    /**
     * 全局请求间隔下限（毫秒）。配置改了立即生效：限流器每次取值都读这里。
     */
    public static Integer getGlobalRpcIntervalMin() {
        return parseIntervalRange()[0];
    }

    /**
     * 全局请求间隔上限（毫秒）。
     */
    public static Integer getGlobalRpcIntervalMax() {
        return parseIntervalRange()[1];
    }

    /**
     * 解析「最小-最大」形式的毫秒范围。
     * 格式不对就退回默认 100~300，避免用户写错导致完全不等待或等到超时。
     */
    private static int[] parseIntervalRange() {
        String text = globalRpcInterval.getValue();
        if (text != null) {
            String[] parts = text.trim().split("-");
            if (parts.length == 2) {
                try {
                    int min = Math.max(0, Integer.parseInt(parts[0].trim()));
                    int max = Math.max(0, Integer.parseInt(parts[1].trim()));
                    if (max < min) {
                        int t = min;
                        min = max;
                        max = t;
                    }
                    return new int[]{min, max};
                } catch (NumberFormatException ignored) {
                    // 落到下面的默认值
                }
            }
        }
        return new int[]{100, 300};
    }

    public static BooleanModelField getRecordLog() {
        return recordLog;
    }

    @Getter
    private static final BooleanModelField showToast = new BooleanModelField("showToast", "气泡提示", true);
    /** 自动过滑块/拼图验证：检测到 1009 验证弹窗时自动驱动滑块提交 */
    @Getter
    private static final BooleanModelField autoSlideCaptcha = new BooleanModelField("autoSlideCaptcha", "自动过滑块/拼图验证", true);
    //public static final BooleanModelField closeCaptchaDialogVPN = new BooleanModelField("closeCaptchaDialogVPN", "关闭请检查是否使用了代理软件或VPN", false);
    /** 全局请求间隔范围（毫秒）：两个未单独注册限流的 RPC 之间在这个区间内随机等待。 */
    private static final StringModelField globalRpcInterval =
            new StringModelField("globalRpcInterval", "全局请求间隔(范围)", "100-300");

    @Getter
    private static final IntegerModelField toastOffsetY = new IntegerModelField("toastOffsetY", "气泡纵向偏移", 0);

    /** 链接/小游戏任务单个每日最大执行次数，0 表示只收集不执行 */
    private static final IntegerModelField maxGameTaskSubmitPerDay =
            new IntegerModelField("maxGameTaskSubmitPerDay", "链接任务 | 单个每日最大执行次数(0只收集不执行)", 1, 0, 10);

    /** 链接/小游戏任务不允许执行列表 */
    private static final SelectModelField miniGameTaskDisallowList =
            new SelectModelField("miniGameTaskDisallowList", "链接任务 | 不允许执行列表(游戏、第三方)",
                    new LinkedHashSet<>(), com.sesame.wu.util.idMap.MiniGameTaskListMap::getOptions);
    @Getter
    private static final BooleanModelField enableOnGoing = new BooleanModelField("enableOnGoing", "开启状态栏禁删", false);
    
    @Override
    public String getName() {
        return "基础";
    }
    
    @Override
    public ModelGroup getGroup() {
        return ModelGroup.BASE;
    }
    
    @Override
    public String getEnableFieldName() {
        return "启用模块";
    }
    
    public void boot(ClassLoader classLoader) {
        /*// 配置已加载，更新验证码Hook状态
        try {
            CaptchaHook.updateHooks(closeCaptchaDialogVPN.getValue());
            Log.record("✅ 验证码Hook配置已同步");
        } catch (Throwable t) {
            Log.printStackTrace("❌ 验证码Hook配置同步失败", t);
        }*/
    }
    @Override
    public ModelFields getFields() {
        ModelFields modelFields = new ModelFields();
        modelFields.addField(stayAwake);
        modelFields.addField(checkInterval);
        modelFields.addField(execAtTimeList);
        modelFields.addField(wakenAtTimeList);
        modelFields.addField(energyTime);
        modelFields.addField(timedTaskModel);
        modelFields.addField(timeoutRestart);
        modelFields.addField(waitWhenException);
        modelFields.addField(exceptionPauseThreshold);
        modelFields.addField(backupConfigDays);
        modelFields.addField(newRpc);
        modelFields.addField(debugMode);
        modelFields.addField(captureLog);
        modelFields.addField(rpcRequestList);
        modelFields.addField(rpcRequestTaskList);
        modelFields.addField(batteryPerm);
        modelFields.addField(recordLog);
        modelFields.addField(showToast);
        modelFields.addField(autoSlideCaptcha);
        //modelFields.addField(closeCaptchaDialogVPN);
        modelFields.addField(enableOnGoing);
        modelFields.addField(toastOffsetY);
        modelFields.addField(maxGameTaskSubmitPerDay);
        modelFields.addField(miniGameTaskDisallowList);
        modelFields.addField(globalRpcInterval);

        return modelFields;
    }
    
    public static void initData() {
        new Thread(() -> {
            try {
                TimeUtil.sleep(5000);
                ProtectEcology.initForest();
                ProtectEcology.initOcean();
            }
            catch (Exception e) {
                Log.printStackTrace(e);
            }
        }).start();
    }
    
    //public static boolean getcloseCaptchaDialogVPN() {
    //    return closeCaptchaDialogVPN.getValue();
    //}
    
    public static void destroyData() {
        try {
            TreeIdMap.clear();
            ReserveIdMap.clear();
            AnimalIdMap.clear();
            MarathonIdMap.clear();
            NewAncientTreeIdMap.clear();
            BeachIdMap.clear();
            PlantSceneIdMap.clear();
            ForestHuntIdMap.clear();
            MemberCreditSesameTaskListMap.clear();
            AntForestVitalityTaskListMap.clear();
            AntForestHuntTaskListMap.clear();
            AntFarmDoFarmTaskListMap.clear();
            AntFarmDrawMachineTaskListMap.clear();
            AntDodoTaskListMap.clear();
            AntOceanAntiepTaskListMap.clear();
            AntOceanFishBlackListMap.clear();
            AntOrchardTaskListMap.clear();
            OrchardChouChouLeTaskListMap.clear();
            AlchemyAutoBlacklistMap.clear();
            AntStallTaskListMap.clear();
            AntSportsTaskListMap.clear();
            AntMemberTaskListMap.clear();
            // 会员广告任务是另一份候选映射 + 候选实体缓存，切号时一并清，
            // 否则广告下拉框会残留上一个账号的任务名
            AlipayAntMemberTaskList.clear();
            AntMemberAdTaskListMap.clear();
            AlipayAntMemberAdTaskList.clear();
            // 这两个列表原先漏了 clear，切换账号后候选项会残留上一个账号的任务
            GoldenBeansTaskListMap.clear();
            PathThemeMapListMap.clear();
        }
        catch (Exception e) {
            Log.printStackTrace(e);
        }
    }
    
    public interface TimedTaskModel {
        
        int SYSTEM = 0;
        
        int PROGRAM = 1;
        
        String[] nickNames = {"系统计时", "程序计时"};
        
    }
    
    public static void initRpcRequest() {
        rpcRequestMap.load();
        rpcRequestMap.add("{\"methodName\":\"alipay.antforest.forest.h5.queryMiscInfo\",\"requestData\":[{\"queryBizType\":\"usingProp\",\"source\":\"SELF_HOME\",\"version\":\"20240201\"}]}", "查询森林使用道具(示例)");
        rpcRequestMap.add("{\"methodName\":\"alipay.antforest.forest.h5.updateUserConfig\",\"requestData\":[{\"configMap\":{\"inTeam\":\"Y\"},\"source\":\"chInfo_ch_appcenter__chsub_9patch\"}]}", "切换到组队浇水(示例)");
        rpcRequestMap.add("{\"methodName\":\"alipay.antforest.forest.h5.updateUserConfig\",\"requestData\":[{\"configMap\":{\"inTeam\":\"N\"},\"source\":\"chInfo_ch_appcenter__chsub_9patch\"}]}", "切换到个人主页(示例)");
        
        rpcRequestMap.save();
        
    }
    public static void taskRpcRequest() {
        
        // 1. 获取Map集合，增加空判断避免NPE
        Map<String, Integer> taskRpcList = rpcRequestList.getValue();
        if (taskRpcList == null || taskRpcList.isEmpty()) {
            // 集合为空时直接返回，避免无效遍历
            return;
        }
        // 2. 遍历Map的键值对
        rpcRequestMap.load();
        for (Map.Entry<String, Integer> taskRpc : taskRpcList.entrySet()) {
            // 获取键（待解析的JSON字符串）和值（计数）
            String taskRpcRequestMethodAndData = taskRpc.getKey();
            Integer taskRpcCount = taskRpc.getValue();
            String taskRpcName = rpcRequestMap.get(taskRpcRequestMethodAndData);
            int taskRpcNameTodayCount = Status.getrpcRequestListToday(taskRpcName);
            if (taskRpcNameTodayCount >= taskRpcCount) {
                continue;
            }
            // 3. 解析JSON字符串，处理异常避免崩溃
            JSONObject taskRpcJo = null;
            try {
                //保守执行，不管是否异常均认为执行
                Status.rpcRequestListToday(taskRpcName, taskRpcNameTodayCount+1);
                // 先判空，再解析JSON
                if (taskRpcRequestMethodAndData == null || taskRpcRequestMethodAndData.isEmpty()) {
                    continue; // 跳过空字符串，继续下一次遍历
                }
                taskRpcJo = new JSONObject(taskRpcRequestMethodAndData);
                // 【可选】这里添加解析后的业务逻辑，比如获取JSON中的字段
                String methodName = taskRpcJo.getString("methodName"); // 假设JSON中有method字段
                String requestData = taskRpcJo.getString("requestData");     // 假设JSON中有data字段
                Log.debug("自主调用🈸RPC["+taskRpcName+"]第" + (taskRpcNameTodayCount+1)+"["+taskRpcCount+"]次\n方法：" + methodName + "\n参数：" + requestData);
                //调用接口执行请求
                String taskRpcResult = ApplicationHook.requestString(methodName, requestData);
                Log.debug("自主调用🈸RPC["+taskRpcName+"]返回\n数据：" + taskRpcResult);
            }
            catch (JSONException e) {
                // 捕获JSON解析异常，打印日志而不是崩溃
                e.printStackTrace();
                // 可选：记录错误日志，或跳过当前无效的JSON字符串
                Log.debug("JSON解析失败，字符串内容：" + taskRpcRequestMethodAndData);
            }
        }
    }
    /** 当前配置下，单个链接/小游戏任务每天最多执行几次 */
    public static int getMaxGameTaskSubmitPerDay() {
        Integer v = maxGameTaskSubmitPerDay.getValue();
        return v == null ? 1 : v;
    }

    public static boolean isMiniGameTaskDisallowed(String taskTitle, String listTitle) {
        return isMiniGameTaskDisallowed(taskTitle, "", listTitle);
    }

    /** 带描述的判定：新键为「任务名[描述] + 任务列表名」，同时兼容历史只存任务名的旧键 */
    public static boolean isMiniGameTaskDisallowed(String taskTitle, String desc, String listTitle) {
        java.util.Set<String> value = miniGameTaskDisallowList.getValue();
        if (value == null) {
            return false;
        }
        if (value.contains(taskTitle + "[" + desc + "] | " + MessageUtil.getTaskListName(listTitle))) {
            return true;
        }
        for (String item : value) {
            if (item != null && item.startsWith(taskTitle + " | ")) {
                return true;
            }
        }
        return false;
    }

}