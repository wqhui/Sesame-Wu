package com.sesame.wu.model.task.antOrchard;

import com.sesame.wu.data.ConfigV2;
import com.sesame.wu.entity.AlipayAntOrchardTaskList;
import com.sesame.wu.entity.AlipayOrchardChouChouLeTaskList;
import com.sesame.wu.entity.AlipayMemberCreditSesameTaskList;
import com.sesame.wu.entity.AlipayPlantScene;
import com.sesame.wu.entity.AlipayUser;
import com.sesame.wu.data.ModelFields;
import com.sesame.wu.data.ModelGroup;
import com.sesame.wu.data.task.ModelTask;
import com.sesame.wu.data.task.TaskAttemptPolicy;
import com.sesame.wu.data.task.TaskAttemptPolicy.Outcome;
import com.sesame.wu.data.task.TaskAward;
import com.sesame.wu.hook.ApplicationHook;
import com.sesame.wu.hook.Toast;
import com.sesame.wu.model.base.TaskAlternative;
import com.sesame.wu.model.base.TaskCommon;
import com.sesame.wu.data.modelFieldExt.BooleanModelField;
import com.sesame.wu.data.modelFieldExt.ChoiceModelField;
import com.sesame.wu.data.modelFieldExt.IntegerModelField;
import com.sesame.wu.data.modelFieldExt.StringModelField;
import com.sesame.wu.data.modelFieldExt.SelectAndCountModelField;
import com.sesame.wu.data.modelFieldExt.SelectModelField;
import com.sesame.wu.model.task.antFarm.AntFarmRpcCall;
import com.sesame.wu.model.task.antGame.GameCenterPlayRpcCall;
import com.sesame.wu.model.task.antGame.GameTask;
import com.sesame.wu.model.task.antMember.AntMemberRpcCall;
import com.sesame.wu.util.Log;
import com.sesame.wu.util.MessageUtil;
import com.sesame.wu.util.Status;
import com.sesame.wu.util.TimeUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import com.sesame.wu.util.*;
import com.sesame.wu.util.idMap.AntFarmDoFarmTaskListMap;
import com.sesame.wu.util.idMap.AntOrchardTaskListMap;
import com.sesame.wu.util.idMap.OrchardChouChouLeTaskListMap;
import com.sesame.wu.util.idMap.MemberCreditSesameTaskListMap;
import com.sesame.wu.util.idMap.PlantSceneIdMap;
import com.sesame.wu.util.idMap.UserIdMap;

import java.util.*;

import android.content.Context;
import android.content.Intent;

public class AntOrchard extends ModelTask {

    /** 日志里的模块名：check() 与 run() 入口共用，避免两处叫法不一致 */
    private static final String MODULE_NAME = "芭芭农场";
    private static final String TAG = "AntOrchard";

    /**
     * 单轮内农场肥料任务最多推进的档位数。
     *
     * <p>正常多阶段任务只有个位数档位；上限存在的意义是防服务端把
     * {@code rightsTimesLimit} 编码成肥料数额时，按差值循环把模块卡死。
     */
    private static final int MAX_FERTILIZER_TIMES_PER_RUN = 100;
    /** 抽抽乐批量抽奖轮数上限：服务端恒回同一余额时原实现会无限抽下去 */
    private static final int MAX_DRAW_BATCH_ROUNDS = 50;

    /** 施肥轮数上限：doSpreadManure 恒回 true 但服务端不消耗肥料时原实现会无限循环 */
    private static final int MAX_SPREAD_MANURE_ROUNDS = 50;
    /** 字符串数字安全解析：字段缺失/非法时返回默认值，避免 Integer.parseInt("") 抛异常打断整轮 */
    private static int parseIntQuietly(String s, int def) {
        if (s == null || s.trim().isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /** 字符串字段转 JSON：空串/非法 JSON 返回 null，调用方据此跳过当前条目 */
    private static JSONObject parseJsonQuietly(String s) {
        if (s == null || s.trim().isEmpty()) {
            return null;
        }
        try {
            return new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 农场首页入口来源：浮球任务的权益查询与完成请求都用它（与下发来源一致）。 */
    private static final String HOME_GAME_ENTRY_SOURCE = "ch_appcenter__chsub_9patch";

    /** 浮球游戏时长上报的来源标识（游戏中心 P2E 统计口径）。 */
    private static final String HOME_GAME_PLAY_SOURCE = "lianyun_nc_sydb";

    /**
     * 单个浮球任务允许等待的游玩时长上限（秒）。
     *
     * <p>正常浮球任务只有几十秒；上限存在的意义是防服务端把 floatBallDuration 下发成
     * 超大值（如 3600）时，把整个农场模块卡在等待里。
     */
    private static final int MAX_HOME_GAME_DURATION_SECONDS = 180;
    private static final String NAME = "农场";
    private static final ModelGroup GROUP = ModelGroup.ORCHARD;
    private String[] wuaList;
    private String userId;

    // 任务黑名单：某些广告/外跳类任务后端不支持 finishTask 或需要前端行为配合
    //groupId或者title
    private static final Set<String> ORCHARD_TASK_BLACKLIST = new HashSet<>();

    static {
        ORCHARD_TASK_BLACKLIST.add("ORCHARD_NORMAL_KUAISHOU_MAX");  // 逛一逛快手
        ORCHARD_TASK_BLACKLIST.add("ORCHARD_NORMAL_DIAOYU1");       // 钓鱼1次
        ORCHARD_TASK_BLACKLIST.add("ZHUFANG3IN1");                  // 添加农场小组件并访问
        ORCHARD_TASK_BLACKLIST.add("逛助农好货得肥料");                        // 逛助农好货得肥料
        ORCHARD_TASK_BLACKLIST.add("12173");                        // 买好货
        ORCHARD_TASK_BLACKLIST.add("70000");                        // 逛好物最高得1500肥料（XLIGHT）
        ORCHARD_TASK_BLACKLIST.add("TOUTIAO");                      // 逛一逛今日头条
        ORCHARD_TASK_BLACKLIST.add("ORCHARD_NORMAL_ZADAN10_3000");  // 农场对对碰
        ORCHARD_TASK_BLACKLIST.add("TAOBAO2");                      // 逛一逛闲鱼
        ORCHARD_TASK_BLACKLIST.add("ORCHARD_NORMAL_JIUYIHUISHOU_VISIT");  // 旧衣服回收
        ORCHARD_TASK_BLACKLIST.add("ORCHARD_NORMAL_SHOUJISHUMAHUISHOU");  // 数码回收
        ORCHARD_TASK_BLACKLIST.add("ORCHARD_NORMAL_AQ_XIAZAI");           // 下载AQ
        ORCHARD_TASK_BLACKLIST.add("ORCHARD_NORMAL_WAIMAIMIANDAN");      // 逛一逛闪购外卖
        ORCHARD_TASK_BLACKLIST.add("逛一逛签到领现金");      // 逛一逛签到领现金
    }

    // 模型字段定义
    /** 农场里每个任务之间的等待范围（毫秒） */
    private StringModelField executeInterval;
    private BooleanModelField orchardListTask;
    /** 组件入口的回访奖励 */
    private BooleanModelField orchardVisitAward;
    /** 兔子自产肥料（只吃 extraInfoGet 那一次快照） */
    private BooleanModelField orchardRabbitGain;
    /** 小队亲密度礼包 */
    private BooleanModelField orchardTeamIntimacy;
    /** 常规施肥方式：设置值 / 常规200 / 超额204 / 超额219 */
    private ChoiceModelField spreadMode;
    /** 自动换种：进度到 30% 后换成 20 元档种子 */
    private BooleanModelField orchardChangeSeed;
    /** 施肥增量低于该档位就当天停手 */
    private ChoiceModelField manureStopThreshold;

    /** 本轮 extraInfoGet 拿到的兔子存量快照；-1 表示快照缺失 */
    private static double rabbitAmount = -1;
    private static int rabbitMaxAmount = -1;

    // ===== 换种快照：每次同步果树状态时刷新，换种判断只看这份缓存，不再重复请求 =====
    private int curSeedLevel;
    private int curSeedTotalValue;
    private double curSeedPercent;
    private String curSeedPriceValue = "";
    private double curSeedPrice = -1;
    private String curSeedName = "";
    private String curSeedCode = "";
    private Boolean curSeedCanChange;
    private boolean curIsCaptain;

    // ===== 施肥主线状态 =====
    /** 主场景今日剩余浇水次数，canSpreadManure 里刷新 */
    private int lastMainLeftTimes = 200;
    /** 主场景肥料余额与单次消耗，用判断「一键5次」够不够 */
    private int lastMainHappyPoint = -1;
    private int lastMainWateringCost = 0;
    /** 219 突破一轮只试一次，避免每轮重复扣道具 */
    private boolean breakthrough219TriedThisRun;
    /** 本轮停止施肥的原因，仅用于日志 */
    private String spreadStopReason;

    /** 余额宝场景最近一次施肥回包的肥料余额/单次消耗，用于判断能否一键施肥5次 */
    private int lastYebLeftHappyPoint = -1;
    private int lastYebSpreadCost = 0;
    /** 余额宝场景最近一次回包的等级与等级内进度，用于计算进度增量 */
    private int lastYebLevel = -1;
    private double lastYebLevelProgress = -1;

    private static final String FLAG_BREAKTHROUGH_219_DONE = "orchard219::done";
    private static final String FLAG_219_FAILED_TODAY = "orchard219::failed";
    /** 道具「快速施肥20次」一次落账次数 */
    private static final int BREAKTHROUGH_219_ITEM_TIMES = 20;

    /** 常规施肥方式（仅控制常规/主场景，余额宝场景按设置值施肥） */
    private static final int SPREAD_MODE_SETTING = 0;
    private static final int SPREAD_MODE_200 = 1;
    private static final int SPREAD_MODE_204 = 2;
    private static final int SPREAD_MODE_219 = 3;
    /** 主场景每日标准施肥上限与施满硬上限 */
    private static final int MAIN_DAILY_WATER_LIMIT = 200;
    private static final int MAIN_SPREAD_TARGET_MAX = 219;

    private BooleanModelField AutoAntOrchardTaskList;
    private SelectModelField AntOrchardTaskList;
    private BooleanModelField orchardSpreadManure;
    private BooleanModelField useBatchSpread;
    private SelectAndCountModelField orchardSpreadManureSceneList;

    private BooleanModelField orchardPlantNew;
    private BooleanModelField drawGameCenterAward;
    private BooleanModelField orchardHomeGame;
    private BooleanModelField orchardChouChouLe;
    private BooleanModelField AutoOrchardChouChouLeTaskList;
    private SelectModelField OrchardChouChouLeTaskList;
    private ChoiceModelField driveAnimalType;
    private SelectModelField driveAnimalList;
    private BooleanModelField batchHireAnimal;
    private SelectModelField doNotHireList;
    private SelectModelField doNotWeedingList;
    private BooleanModelField assistFriend;
    private SelectModelField assistFriendList;
    private static int fertilizerProgress = 0;

    /** 施肥 219 突破要读它：本赛季已施肥的克数 */
    public static int getFertilizerProgress() {
        return fertilizerProgress;
    }

    public static void setFertilizerProgress(int value) {
        fertilizerProgress = value;
    }
    private static final ArrayList<String> enableSceneList = new ArrayList<>();

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public ModelGroup getGroup() {
        return GROUP;
    }

    @Override
    public ModelFields getFields() {
        ModelFields modelFields = new ModelFields();
        modelFields.addField(executeInterval = new StringModelField("executeInterval", "执行间隔(范围)", "500-1500"));
        modelFields.addField(orchardVisitAward = new BooleanModelField("orchardVisitAward", "农场回访奖励", false));
        modelFields.addField(orchardRabbitGain = new BooleanModelField("orchardRabbitGain", "农场兔子肥料", false));
        modelFields.addField(orchardTeamIntimacy = new BooleanModelField("orchardTeamIntimacy", "农场小队亲密度", false));
        modelFields.addField(spreadMode = new ChoiceModelField("spreadMode", "常规施肥方式", SPREAD_MODE_SETTING, new String[]{"设置值", "常规200", "超额204", "超额219"}));
        modelFields.addField(orchardChangeSeed = new BooleanModelField("orchardChangeSeed", "自动换种(30换种20)", false));
        modelFields.addField(manureStopThreshold = new ChoiceModelField("manureStopThreshold", "农场施肥 | 停止阈值", 1, new String[]{"0%", "0.01%", "0.02%", "0.03%"}));
        modelFields.addField(orchardListTask = new BooleanModelField("orchardListTask", "农场任务", false));
        modelFields.addField(AutoAntOrchardTaskList = new BooleanModelField("AutoAntOrchardTaskList", "农场任务 | 自动黑白名单", true));
        modelFields.addField(AntOrchardTaskList = new SelectModelField("AntOrchardTaskList", "农场任务 | 黑名单列表", new LinkedHashSet<>(), AlipayAntOrchardTaskList::getList));
        // 浮球任务来自首页 feeds / 投放位，不在 orchardListTask 的 taskList 里，故独立开关；
        // 默认关闭：每次 run 会多 2 个查询 + 最多 1 分钟的时长上报等待，
        // 与森林集市/绿植浏览/森林寻宝等新功能开关的默认值保持一致。
        modelFields.addField(orchardHomeGame = new BooleanModelField("orchardHomeGame", "农场任务 | 首页浮球游戏", false));
        modelFields.addField(orchardSpreadManure = new BooleanModelField("orchardSpreadManure", "农场施肥 | 开启", false));
        modelFields.addField(useBatchSpread = new BooleanModelField("useBatchSpread", "一键施肥5次", false));
        modelFields.addField(orchardSpreadManureSceneList = new SelectAndCountModelField("orchardSpreadManureSceneList", "农场施肥 | 场景列表", new LinkedHashMap<>(), AlipayPlantScene::getList, "请填写每日施肥次数"));
        modelFields.addField(drawGameCenterAward = new BooleanModelField("drawGameCenterAward", "农场乐园 | 游戏宝箱", true));
        modelFields.addField(orchardChouChouLe = new BooleanModelField("orchardChouChouLe", "抽抽乐 | 自动完成与抽奖", false));
        // 注：Sesame-Wu 的 ModelField 没有 M 的 setDependsOn（条件显示）机制，
        // 故这两个字段不挂依赖、始终显示；勾选与否由各自开关自行判断
        modelFields.addField(AutoOrchardChouChouLeTaskList = new BooleanModelField("AutoOrchardChouChouLeTaskList", "抽抽乐任务 | 自动黑名单", true));
        modelFields.addField(OrchardChouChouLeTaskList = new SelectModelField("OrchardChouChouLeTaskList", "抽抽乐任务 | 黑名单列表", new LinkedHashSet<>(), AlipayOrchardChouChouLeTaskList::getList));
        //modelFields.addField(driveAnimalType = new ChoiceModelField("driveAnimalType", "驱赶小鸡 | 动作", DriveAnimalType.NONE, DriveAnimalType.nickNames));
        //modelFields.addField(driveAnimalList = new SelectModelField("driveAnimalList", "驱赶小鸡 | 好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        //modelFields.addField(batchHireAnimal = new BooleanModelField("batchHireAnimal", "捉鸡除草 | 开启", false));
        //modelFields.addField(doNotHireList = new SelectModelField("doNotHireList", "捉鸡除草 | 不捉鸡列表", new LinkedHashSet<>(), AlipayUser::getList));
        //modelFields.addField(doNotWeedingList = new SelectModelField("doNotWeedingList", "捉鸡除草 | 不除草列表", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(assistFriend = new BooleanModelField("assistFriend", "分享助力 | 开启", false));
        modelFields.addField(assistFriendList = new SelectModelField("assistFriendList", "分享助力 | 好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        return modelFields;
    }

    @Override
    public Boolean check() {
        String pause = TaskCommon.pauseReason(MODULE_NAME, null);
        if (pause != null) {
            Log.farm(pause);
            return false;
        }
        return true;
    }

    @Override
    public void run() {
        // 保底：check() 只挡 startTask，本轮若在窗口开始前已启动，这里再挡一次
        if (TaskCommon.skipModuleThisRound(MODULE_NAME, null)) {
            return;
        }
        try {
            super.startTask();
            userId = UserIdMap.getCurrentUid();
            if (!checkOrchardOpen()) {
                return;
            }

            //初始任务列表
            if (!Status.hasFlagToday("BlackList::initAntOrchard")) {
                initAntOrchardTaskListMap(AutoAntOrchardTaskList.getValue(), orchardListTask.getValue());
                Status.flagToday("BlackList::initAntOrchard");
            }
            // 额外信息获取（每日肥料包）
            extraInfoGet();

            // 组件入口的回访奖励，每天一次
            if (orchardVisitAward.getValue()) {
                OrchardVisitAward.claim(userId);
            }

            // 兔子自产肥料：只吃上面那份快照，满了才收、没满零请求
            if (orchardRabbitGain.getValue()) {
                try {
                    OrchardRabbitGain.collect(rabbitAmount, rabbitMaxAmount);
                } catch (Throwable t) {
                    Log.i(TAG, "兔子肥料 err:");
                    Log.printStackTrace(TAG, t);
                }
            }

            // 小队亲密度礼包：独立开关，内部有 6 点门禁
            if (orchardTeamIntimacy.getValue()) {
                try {
                    OrchardTeamIntimacy.claim(userId);
                } catch (Throwable t) {
                    Log.i(TAG, "小队亲密度 err:");
                    Log.printStackTrace(TAG, t);
                }
            }

            // 执行农场任务
            if (orchardListTask.getValue()) {
                orchardListTask();
            }

            // 执行首页浮球游戏任务（feeds/投放位里的 FLOAT_BALL_TASK，完成发肥料）
            if (Boolean.TRUE.equals(orchardHomeGame.getValue())) {
                orchardHomeGameTasks();
            }


            // 执行施肥逻辑
            if (orchardSpreadManure.getValue()) {
                orchardSpreadManure();
            }

            // 好友助力
            if (assistFriend.getValue()) {
                orchardAssistFriend();
            }

            // 农场抽抽乐
            if (orchardChouChouLe.getValue()) {
                doOrchardChouChouLe();
            }

        } catch (Throwable t) {
            Log.i(TAG, "start.run err:");
            Log.printStackTrace(TAG, t);
        }
    }

    // 固定延迟基础上叠加 0~60ms 随机抖动，避免触发时间过于规整
    private static void sleepWithJitter(int baseMillis) {
        TimeUtil.sleep(baseMillis + RandomUtil.nextInt(0, 61));
    }

    /**
     * 按「最小-最大」形式的配置随机等待。
     *
     * <p>格式不合法或没填就退回默认 500~1500，避免写错之后完全不等待。
     */
    private static void randomSleepByConfig(String cfg) {
        int min = 500;
        int max = 1500;
        if (cfg != null) {
            String[] parts = cfg.trim().split("-");
            if (parts.length == 2) {
                try {
                    int a = Math.max(0, Integer.parseInt(parts[0].trim()));
                    int b = Math.max(0, Integer.parseInt(parts[1].trim()));
                    min = Math.min(a, b);
                    max = Math.max(a, b);
                } catch (NumberFormatException ignored) {
                    // 落到默认值
                }
            }
        }
        TimeUtil.sleep(max <= min ? min : RandomUtil.nextInt(min, max));
    }

    // 随机毫秒延迟：模拟人工、降低风控。区间 [min, max)
    private static void randomSleep(int minMillis, int maxMillis) {
        TimeUtil.sleep(RandomUtil.nextInt(minMillis, maxMillis));
    }

    /**
     * 农场抽抽乐：自动完成任务 + 批量抽奖
     */
    private void doOrchardChouChouLe() {
        try {
            if (userId == null || userId.isEmpty()) {
                return;
            }
            JSONObject entry = new JSONObject(AntOrchardRpcCall.enterDrawActivity(""));
            if (!MessageUtil.checkResultCode(TAG, entry)) {
                // Sesame-AG 风格：识别活动已过期/不存在的错误码
                if (entry.optBoolean("activityExpire")
                        || ("2600000010".equals(entry.optString("code")) && !entry.optBoolean("retriable", true))) {
                    Log.record("农场抽抽乐⚗活动已关闭#code=" + entry.optString("code")
                            + " desc=" + entry.optString("desc") + "，停止后续请求");
                } else {
                    Log.error("农场抽抽乐⚗活动查询失败#响应=" + MessageUtil.briefJson(entry));
                }
                return;
            }
            String activityId = entry.optJSONObject("drawActivity") != null
                    ? entry.optJSONObject("drawActivity").optString("activityId") : "";
            if (activityId.isEmpty()) {
                Log.error("农场抽抽乐⚗缺少 activityId#响应=" + MessageUtil.briefJson(entry));
                return;
            }

            // 做任务：列表 → 完成/领奖
            doOrchardDrawTasks();

            // 同步余额
            JSONObject synced = new JSONObject(AntOrchardRpcCall.syncDrawBalance(activityId));
            if (!MessageUtil.checkResultCode(TAG, synced)) {
                Log.error("农场抽抽乐⚗余额同步失败#响应=" + MessageUtil.briefJson(synced));
                return;
            }
            int balance = synced.optJSONObject("drawAsset") != null
                    ? synced.optJSONObject("drawAsset").optInt("blance", 0) : 0;
            // 轮数上限 + 「余额没变化就停」：服务端若回同样的 blance，原实现会一直抽
            int drawRound = 0;
            while (balance > 0 && drawRound++ < MAX_DRAW_BATCH_ROUNDS) {
                // 每批随机抽 1~5 次，批间随机停顿 1~3 秒，模拟真人节奏
                int batch = Math.min(balance, RandomUtil.nextInt(1, 6));
                randomSleep(1000, 3000);
                JSONObject response = new JSONObject(AntOrchardRpcCall.batchDraw(activityId, batch, userId));
                if (!MessageUtil.checkResultCode(TAG, response)) {
                    Log.error("农场抽抽乐⚗抽奖失败#响应=" + MessageUtil.briefJson(response));
                    return;
                }
                JSONArray prizes = response.optJSONArray("drawResultList");
                if (prizes != null) {
                    for (int i = 0; i < prizes.length(); i++) {
                        JSONObject prizeVO = prizes.optJSONObject(i) != null
                                ? prizes.optJSONObject(i).optJSONObject("prizeVO") : null;
                        if (prizeVO != null) {
                            Log.farm("农场抽抽乐⚗[" + prizeVO.optString("prizeName") + "] × " + prizeVO.optInt("prizeNum", 1));
                        }
                    }
                }
                int nextBalance = response.optJSONObject("drawAsset") != null
                        ? response.optJSONObject("drawAsset").optInt("blance", 0) : 0;
                if (nextBalance >= balance) {
                    Log.record("农场抽抽乐⚗余额没有变化(" + nextBalance + ")，本轮停止");
                    return;
                }
                balance = nextBalance;
                Log.farm("农场抽抽乐⚗剩余次数: " + balance);
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 农场抽抽乐任务：FINISHED 领奖，TODO 完成
     */
    private void doOrchardDrawTasks() {
        try {
            JSONObject jo = new JSONObject(AntOrchardRpcCall.listDrawTasks());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                Log.error("农场抽抽乐⚗任务查询失败#响应=" + MessageUtil.briefJson(jo));
                return;
            }
            JSONArray taskInfoList = jo.optJSONArray("taskInfoList");
            if (taskInfoList == null) {
                return;
            }
            for (int i = 0; i < taskInfoList.length(); i++) {
                JSONObject task = taskInfoList.optJSONObject(i);
                if (task == null) {
                    continue;
                }
                JSONObject base = task.optJSONObject("taskBaseInfo");
                if (base == null) {
                    continue;
                }
                String taskType = base.optString("taskType");
                String sceneCode = base.optString("sceneCode");
                String taskStatus = base.optString("taskStatus");
                String actionType = base.optString("taskProdPlayType");
                if (taskType.isEmpty() || sceneCode.isEmpty()) {
                    continue;
                }
                JSONObject bizInfo = base.optJSONObject("bizInfo");
                String title = bizInfo != null ? bizInfo.optString("title", taskType) : taskType;

                // 候选入库：供「抽抽乐任务 | 黑名单列表」下拉勾选（含服务端返回的全部任务）
                OrchardChouChouLeTaskListMap.add(title, title);

                // 已完成的任务先领奖，再判断黑名单：
                // 黑名单只表示「不再尝试完成」，不该阻止领取已经完成的奖励，
                // 否则被拉黑但已被用户在真机上做完的任务会永远领不到奖。
                if ("FINISHED".equals(taskStatus)) {
                    randomSleepByConfig(executeInterval.getValue());
                    JSONObject recv = new JSONObject(AntOrchardRpcCall.receiveDrawTaskAward(sceneCode, taskType));
                    if (MessageUtil.checkResultCode(TAG, recv)) {
                        Log.farm("农场抽抽乐⚗领取奖励[" + title + "] +" + recv.optInt("incAwardCount") + "次机会");
                    }
                }

                // 黑名单任务跳过（用户手动加入的、以及自动拉黑机制加入的）
                if (Boolean.TRUE.equals(AutoOrchardChouChouLeTaskList.getValue())
                        && OrchardChouChouLeTaskList.getValue().contains(title)) {
                    // 黑名单里的任务原本直接跳过。这类多为游戏或跳转第三方，
                    // 正常流程做不了，先交给链接/小游戏执行器试一次（每日有次数上限）。
                    if ("TODO".equals(taskStatus)) {
                        try {
                            com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                                    new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask(
                                            "OrchardChouChouLeTaskList", title,
                                            base.optString("desc", ""),
                                            base.optString("targetUrl", ""),
                                            taskStatus)
                                            .bizKey(actionType));
                        } catch (Throwable t) {
                            Log.printStackTrace("抽抽乐黑名单任务交执行器失败", t);
                        }
                    }
                    Log.record("农场抽抽乐⏭️[" + title + "]在黑名单中，跳过");
                    continue;
                }
                else if ("TODO".equals(taskStatus)) {
                    // 周期/存量型任务由真实积累自然达成，不伪申报；达标后走 FINISHED 领奖
                    if (TaskAttemptPolicy.isCyclicTask(base)) {
                        continue;
                    }
                    // 浮球/时长类任务极速结项（不真等 timeCount 秒）：提交后回读抽抽乐任务列表确认
                    if ("VISIT_FLOAT_BALL".equals(actionType) || GameTask.isFloatBallDurationTask(base)) {
                        boolean done = GameTask.finishDurationTaskFast(
                                "orchardDraw::" + sceneCode + "/" + taskType
                                        + "#" + base.optInt("rightsTimes", 0),
                                () -> TaskAttemptPolicy.isDone(probeOrchardDrawTaskStatus(sceneCode, taskType)),
                                () -> {
                                    // 首选 finishDrawTask，失败再走备用接口（与原先两腿互备一致，不因走极速结项丢掉兜底）
                                    String r1 = AntOrchardRpcCall.finishDrawTask(sceneCode, taskType);
                                    try {
                                        if (MessageUtil.checkResultCode(TAG, new JSONObject(r1))) {
                                            return r1;
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    return AntOrchardRpcCall.finishDrawTaskV2(sceneCode, taskType, userId);
                                })
                                == GameTask.GameReportOutcome.COMPLETED;
                        if (done) {
                            Log.farm("农场抽抽乐⚗任务完成[" + title + "]");
                        }
                        continue;
                    }
                    // 其余游戏类任务走统一游戏上报入口（厂商动作码 + 游戏行为兜底），
                    // 浏览类由入口内的标题判据排除后仍走下方原流程
                    GameTask.GameReportOutcome gameOutcome = GameTask.handleTargetUrlTask(
                            bizInfo == null ? "" : bizInfo.optString("targetUrl", ""), "nongchangleyuan",
                            taskType + "#" + base.optInt("rightsTimes", 0), title,
                            () -> TaskAttemptPolicy.isDone(probeOrchardDrawTaskStatus(sceneCode, taskType)),
                            new GameTask.BlacklistTarget("OrchardChouChouLeTaskList", title));
                    if (gameOutcome != GameTask.GameReportOutcome.NOT_GAME) {
                        if (gameOutcome == GameTask.GameReportOutcome.COMPLETED) {
                            Log.farm("农场抽抽乐✅[" + title + "]已上报");
                        }
                        continue;
                    }
                    randomSleepByConfig(executeInterval.getValue());
                    JSONObject fin = new JSONObject(AntOrchardRpcCall.finishDrawTask(sceneCode, taskType));
                    if (MessageUtil.checkResultCode(TAG, fin)) {
                        Log.farm("农场抽抽乐⚗任务完成[" + title + "]");
                    } else {
                        // 互备腿：首选接口对本场景常回 400000040，换另一种调用格式再试
                        JSONObject alt = new JSONObject(AntOrchardRpcCall.finishDrawTaskV2(sceneCode, taskType, userId));
                        if (MessageUtil.checkResultCode(TAG, alt)) {
                            Log.farm("农场抽抽乐⚗任务完成[" + title + "]#备用接口");
                        } else if (TaskAlternative.hit(alt, sceneCode)) {
                            // 400000040 不支持 rpc 调用：走 doFarmTask 伪申报（本家场景 ORCHARD / ANTFARM_ORCHARD），
                            // 提交后回读抽抽乐任务列表核对；不确认则下轮再试，不当作失败告警
                            try {
                                TaskAlternative.doFarmTask(taskType, sceneCode,
                                        TaskAlternative.DEFAULT_VERSION, "ORCHARD", "ANTFARM_ORCHARD");
                                TimeUtil.sleep(1500);
                                if (TaskAttemptPolicy.isDone(probeOrchardDrawTaskStatus(sceneCode, taskType))) {
                                    Log.farm("农场抽抽乐🧾完成[" + title + "]#doFarmTask");
                                } else {
                                    Log.record("农场抽抽乐🕓已触发[" + title + "]#doFarmTask，结果以任务列表为准");
                                }
                            } catch (Throwable t) {
                                Log.i(TAG, "农场抽抽乐伪申报 err:");
                                Log.printStackTrace(TAG, t);
                            }
                        } else {
                            Log.record("农场抽抽乐⚗任务完成失败[" + title + "]#" + alt);
                            // 两条腿都失败：按既有自动拉黑规则记账（白名单任务会被拦下）
                            MessageUtil.checkResultCodeAndMarkTaskBlackList("OrchardChouChouLeTaskList", title, alt);
                        }
                    }
                }
            }
            // 候选清单落盘，供配置页下拉读取
            OrchardChouChouLeTaskListMap.save();
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 检查农场是否已开启
     */
    private boolean checkOrchardOpen() {
        try {
            JSONObject jo = new JSONObject(AntOrchardRpcCall.orchardIndex());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return false;
            }

            if (!jo.optBoolean("userOpenOrchard")) {
                getEnableField().setValue(false);
                Log.record("请先开启芭芭农场！");
                return false;
            }

            // 处理七日礼包：has() 只证明 key 存在，值可能是 null
            JSONObject lotteryPlusInfo = jo.optJSONObject("lotteryPlusInfo");
            if (lotteryPlusInfo != null) {
                drawLotteryPlus(lotteryPlusInfo);
            }

            //获取场景列表
            initPlantScene(jo);

            // 处理可用场景列表
            handleEnableScenes(jo);

            // 处理淘宝数据（果树状态）
            handleTaobaoData(jo.optString("taobaoData", ""));

            // 队伍角色：teamMembers 里 self=true 且 captain=true 即队长，换种与让路都靠它判定
            curIsCaptain = false;
            JSONArray teamMembers = jo.optJSONArray("teamMembers");
            if (teamMembers != null) {
                for (int i = 0; i < teamMembers.length(); i++) {
                    JSONObject member = teamMembers.optJSONObject(i);
                    if (member != null && member.optBoolean("self", false) && member.optBoolean("captain", false)) {
                        curIsCaptain = true;
                        break;
                    }
                }
            }

            // 处理金蛋
            if (drawGameCenterAward.getValue()) {
                JSONObject goldenEggInfo = jo.optJSONObject("goldenEggInfo");
                if (goldenEggInfo != null) {
                    int unsmashedGoldenEggs = goldenEggInfo.optInt("unsmashedGoldenEggs");
                    int limit = goldenEggInfo.optInt("goldenEggLimit");
                    int smashed = goldenEggInfo.optInt("smashedGoldenEggs");

                    if (unsmashedGoldenEggs > 0) {
                        // 现成的蛋先砸了
                        smashedGoldenEgg(unsmashedGoldenEggs);
                    } else {
                        int remain = limit - smashed;
                        if (remain > 0) {
                            // 进度日志走庄园系通道：农场与庄园共用「庄园记录」（见 Log.farm 注释）
                            GameTask.Orchard_ncscc.report("农场", remain);
                        }
                    }
                }
                queryOptionalPlay();
            }
            // 处理返访奖励
            //if (!Status.hasFlagToday("orchardWidgetDailyAward")) {
            //    receiveOrchardVisitAward();
            //}

            return true;
        } catch (Throwable t) {
            Log.i(TAG, "orchardIndex err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    //乐园限定活动
    /**
     * 乐园限定任务：已达成先领奖；待完成 / 多阶段未满则上报完成。
     * <p>每个任务的每个阶段（taskType#rightsTimes）每轮最多动作一次；倒计时游戏任务极速结项，
     * 其余游戏任务走统一游戏上报入口；做不了的交策略伪申报。
     */
    private void queryOptionalPlay() {
        try {
            Set<String> attempted = new HashSet<>();
            int round = 0;
            while (round++ < MAX_OPTIONAL_PLAY_ROUNDS) {
                JSONObject jo = new JSONObject(AntOrchardRpcCall.queryOptionalPlay());
                if (!MessageUtil.checkSuccess(TAG, jo)) {
                    return;
                }
                if (!jo.has("taskTriggerPlayInfo")) {
                    return;
                }
                JSONObject taskTriggerPlayInfo = jo.optJSONObject("taskTriggerPlayInfo");
                if (taskTriggerPlayInfo == null || !taskTriggerPlayInfo.has("taskList")) {
                    return;
                }
                JSONArray taskList = taskTriggerPlayInfo.optJSONArray("taskList");
                if (taskList == null) {
                    return;
                }
                boolean progressed = false;
                for (int j = 0; j < taskList.length(); j++) {
                    JSONObject task = taskList.optJSONObject(j);
                    if (task == null) {
                        continue;
                    }
                    String taskType = task.optString("taskType");
                    String taskStatus = task.optString("taskStatus");
                    String sceneCode = task.optString("sceneCode");
                    String groupId = task.optString("groupId");
                    int alreadyReceiveAwardCount = task.optInt("alreadyReceiveAwardCount");
                    int awardCount = task.optInt("awardCount");
                    int awardCountForReceive = awardCount - alreadyReceiveAwardCount;
                    int rightsTimesLimit = task.optInt("rightsTimesLimit");
                    int rightsTimes = task.optInt("rightsTimes");
                    JSONObject bizInfo = task.optJSONObject("bizInfo");
                    if (bizInfo == null) {
                        continue;
                    }
                    String title = bizInfo.optString("title");
                    String attemptKey = taskType + "#" + rightsTimes + "@" + round;

                    // 已完成待领：领奖。已领满（awardCountForReceive<=0）不再重复请求。
                    // 领奖必须放在黑名单检查之前：黑名单只表示"不再尝试完成"，不应阻止领取已完成任务的奖励。
                    if (TaskStatus.FINISHED.name().equals(taskStatus)) {
                        if (awardCountForReceive > 0 && attempted.add(attemptKey + "-award")) {
                            progressed = true;
                            JSONObject joReceived = new JSONObject(AntOrchardRpcCall.receiveTaskAwardantorchard(
                                    awardCountForReceive, sceneCode, taskType));
                            if (MessageUtil.checkSuccess(TAG, joReceived)) {
                                int incAwardCount = joReceived.optInt("incAwardCount");
                                JSONObject taskConfigResultVO = joReceived.optJSONObject("taskConfigResultVO");
                                String awardType = taskConfigResultVO == null
                                        ? "能量" : taskConfigResultVO.optString("awardType", "能量");
                                Log.farm("农场乐园🎖️领取[" + title + "]奖励[" + awardType + "*" + incAwardCount + "]");
                            } else {
                                // 领奖收口：先按任务列表复核"已领到"，未确认才交自动拉黑
                                TaskAward.confirmReceivedOrBlackList("农场乐园🎖️",
                                        k -> probeOrchardOptionalPlayStatus(sceneCode, taskType), taskType, title,
                                        () -> MessageUtil.checkResultCodeAndMarkTaskBlackList(
                                                "AntOrchardTaskList", title, joReceived),
                                        msg -> Log.farm(msg));
                            }
                        }
                        continue;
                    }

                    // 黑名单任务跳过（只拦截待完成任务的申报；领奖已在上面处理，不受黑名单影响）
                    if (AntOrchardTaskList.getValue().contains(title)) {
                        continue;
                    }
                    // 底线：交易/支付/充值类一律不申报、一次即永久拉黑，绝不伪造
                    if (TaskAlternative.isTransactionTask(taskType)
                            || TaskAlternative.isTransactionTask(groupId)
                            || TaskAlternative.isTransactionTask(sceneCode)) {
                        MessageUtil.MarkTaskBlackListPermanent("AntOrchard", "AntOrchardTaskList",
                                "农场乐园限定任务", title);
                        Log.farm("农场乐园⏭️交易/履约类[" + title + "]#不申报，已永久拉黑");
                        continue;
                    }

                    // 待完成 / 多阶段未满：上报完成
                    if (TaskStatus.TODO.name().equals(taskStatus) || rightsTimes < rightsTimesLimit) {
                        if (!attempted.add(attemptKey)) {
                            continue;
                        }
                        String label = rightsTimesLimit > 1
                                ? title + "(" + (rightsTimes + 1) + "/" + rightsTimesLimit + ")" : title;
                        // 倒计时游戏任务（COUNT_DOWN，时长任意秒数）极速结项；其余游戏任务走统一游戏上报入口
                        java.util.function.BooleanSupplier verifyDone =
                                () -> TaskAttemptPolicy.isDone(probeOrchardOptionalPlayStatus(sceneCode, taskType));
                        GameTask.GameReportOutcome gameOutcome = GameTask.isCountDownGameTask(bizInfo)
                                ? GameTask.finishDurationTaskFast(
                                        "orchardOpt::" + sceneCode + "/" + taskType + "#" + rightsTimes,
                                        verifyDone,
                                        () -> AntOrchardRpcCall.finishDrawTask(sceneCode, taskType))
                                : GameTask.handleTargetUrlTask(
                                        bizInfo.optString("targetUrl", ""), "nongchangleyuan",
                                        taskType + "#" + rightsTimes, label, verifyDone,
                                        new GameTask.BlacklistTarget("AntOrchardTaskList", title));
                        if (gameOutcome != GameTask.GameReportOutcome.NOT_GAME) {
                            if (gameOutcome == GameTask.GameReportOutcome.COMPLETED) {
                                Log.farm("农场乐园✅[" + label + "]已上报");
                                progressed = true;
                            }
                            continue;
                        }
                        // key 必须带档位：多次任务每推进一档都是新的尝试，不带档位会让第一档落下的
                        // 当日标记把后续档位全挡下、任务停在第一档。单次任务保持原 key，语义不变。
                        String policyKey = "orchard::optionalplay::" + sceneCode + "/" + taskType
                                + (rightsTimesLimit > 1 ? "#" + rightsTimes : "");
                        TaskAttemptPolicy.Site playSite = new TaskAttemptPolicy.Site(
                                "AntOrchardTaskList", "农场乐园限定任务",
                                taskType, sceneCode,
                                (k) -> probeOrchardOptionalPlayStatus(sceneCode, taskType),
                                (k) -> probeOrchardOptionalPlayExhausted(sceneCode, taskType))
                                .withScene("ORCHARD").withSource("ANTFARM_ORCHARD");
                        if (rightsTimesLimit > 1 && rightsTimes + 1 < rightsTimesLimit) {
                            // 多档里程碑的中间档（这次做完还有余量）：列表要打满才变完成，
                            // 列表复核会把它误判"未完成"，进而挡住后续档位
                            playSite = playSite.withTrustResponse();
                        }
                        Outcome outcome = TaskAttemptPolicy.handle(
                                policyKey, label, null,
                                () -> attemptFinishOptionalPlayTask(sceneCode, taskType, label), Log::farm,
                                playSite);
                        // 被当日标记挡下（已试过）不算推进，否则每轮都白转一遍
                        if (outcome != Outcome.TRIED_TODAY && outcome != Outcome.SKIPPED) {
                            progressed = true;
                        }
                    }
                }
                if (!progressed) {
                    break;
                }
                TimeUtil.sleep(1500);
            }
        } catch (Throwable th) {
            Log.i(TAG, "queryOptionalPlay err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /** 乐园限定任务单轮最大重拉次数：正常由「本轮无任何可执行/可领取动作」提前收工，此上限只防服务端恒回 TODO 时死循环。 */
    private static final int MAX_OPTIONAL_PLAY_ROUNDS = 12;

    /** 乐园限定任务完成上报：先走抽抽乐任务完成接口（antieptask.finishTaskantorchard）。 */
    private static Outcome attemptFinishOptionalPlayTask(String sceneCode, String taskType, String label) {
        try {
            JSONObject jo = new JSONObject(AntOrchardRpcCall.finishDrawTask(sceneCode, taskType));
            // 400000040「不支持rpc调用」/ 400000001「任务未配置」属预期失败：静默、不拉黑，交备用方案
            boolean expectedFail = MessageUtil.isUnsupportedRpc(jo)
                    || "400000001".equals(jo.optString("code", "").trim());
            if (!expectedFail) {
                MessageUtil.checkResultCodeAndMarkTaskBlackList("AntOrchardTaskList", label, jo);
                TimeUtil.sleep(500);
                if (MessageUtil.checkSuccess(TAG, jo)) {
                    Log.farm("农场乐园🧾️完成[" + label + "]");
                    return Outcome.DONE;
                }
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                return Outcome.RETRY;
            }
            // 400000040 不支持 rpc 调用 → 交回统一策略代为伪申报
            if (TaskAlternative.hit(jo, sceneCode)) {
                return Outcome.UNSUPPORTED;
            }
            return Outcome.UNABLE;
        } catch (Throwable t) {
            Log.i(TAG, "attemptFinishOptionalPlayTask err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }

    /** 乐园限定任务是否已打满当日次数（按 sceneCode+taskType 匹配，rightsTimes >= rightsTimesLimit）。 */
    private boolean probeOrchardOptionalPlayExhausted(String sceneCode, String taskType) {
        try {
            JSONObject jo = new JSONObject(AntOrchardRpcCall.queryOptionalPlay());
            if (!MessageUtil.checkSuccess(TAG, jo) || !jo.has("taskTriggerPlayInfo")) {
                return false;
            }
            JSONObject playInfo = jo.optJSONObject("taskTriggerPlayInfo");
            JSONArray taskList = playInfo == null ? null : playInfo.optJSONArray("taskList");
            for (int i = 0; taskList != null && i < taskList.length(); i++) {
                JSONObject task = taskList.optJSONObject(i);
                if (task == null || !taskType.equals(task.optString("taskType"))
                        || !sceneCode.equals(task.optString("sceneCode"))) {
                    continue;
                }
                int limit = task.optInt("rightsTimesLimit", 0);
                return limit > 0 && task.optInt("rightsTimes", 0) >= limit;
            }
        } catch (Throwable t) {
            Log.i(TAG, "probeOrchardOptionalPlayExhausted err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /** 列表状态探针：重拉乐园限定任务列表，按 sceneCode+taskType 匹配该任务当前状态。 */
    private static TaskAttemptPolicy.ProbeResult probeOrchardOptionalPlayStatus(String sceneCode, String taskType) {
        return TaskAttemptPolicy.probeByNestedList(TAG, AntOrchardRpcCall::queryOptionalPlay,
                jo -> MessageUtil.checkSuccess(TAG, jo),
                jo -> {
                    JSONObject playInfo = jo.optJSONObject("taskTriggerPlayInfo");
                    return playInfo == null ? null : playInfo.optJSONArray("taskList");
                },
                task -> taskType.equals(task.optString("taskType")) && sceneCode.equals(task.optString("sceneCode"))
                        ? task.optString("taskStatus") : null);
    }

    public static void initAntOrchardTaskListMap(boolean AutoAntOrchardTaskList, boolean orchardListTask) {
        try {
            //初始化AntOrchardTaskListMap
            AntOrchardTaskListMap.load();
            // 1. 定义黑名单（需要添加的任务）和白名单（需要移除的任务）
            // 预置黑名单集中登记在 TaskBlacklist（4 条浏览/游戏类已释放）
            Set<String> blackList = TaskBlacklist.presetBlackList("AntOrchard", "AntOrchardTaskList");

            Set<String> whiteList = new HashSet<>();// 从黑名单中移除该任务
            //whiteList.add("逛一芝麻树");
            // 可继续添加更多白名单任务
            for (String task : blackList) {
                AntOrchardTaskListMap.add(task, task);
            }

            if (orchardListTask) {
                String result = AntOrchardRpcCall.orchardListTask();
                JSONObject jo = new JSONObject(result);
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    JSONArray taskArray = jo.optJSONArray("taskList");
                    if (taskArray == null) {
                        return;
                    }
                    for (int i = 0; i < taskArray.length(); i++) {
                        jo = taskArray.optJSONObject(i);
                        if (jo == null) {
                            continue;
                        }
                        JSONObject displayConfig = jo.optJSONObject("taskDisplayConfig");
                        if (displayConfig != null && displayConfig.has("title")) {
                            String title = displayConfig.optString("title");
                            if (!title.isEmpty()) {
                                AntOrchardTaskListMap.add(title, title);
                            }
                        }
                    }
                }
                //保存任务到配置文件
                AntOrchardTaskListMap.save();
                Log.record("同步任务🉑农芭芭场肥料任务列表");

                //自动按模块初始化设定调整黑名单和白名单
                if (AutoAntOrchardTaskList) {
                    // 初始化黑白名单（使用集合统一操作）
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields AntOrchard = config.getModelFieldsMap().get("AntOrchard");
                    SelectModelField AntOrchardTaskList = (SelectModelField) AntOrchard.get("AntOrchardTaskList");
                    if (AntOrchardTaskList == null) {
                        return;
                    }

                    // 2. 批量添加黑名单任务（确保存在）
                    Set<String> currentValues = AntOrchardTaskList.getValue();//该处直接返回列表地址
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                AntOrchardTaskList.add(task, 0);
                            }
                        }

                        MessageUtil.registerTaskWhiteList("AntOrchardTaskList", whiteList);
                    }
                    // 4. 保存配置
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲芭芭农场肥料任务自动设置: " + AntOrchardTaskList.getValue());
                    } else {
                        Log.record("农场肥料任务黑白名单设置失败");
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "initAntOrchardTaskListMap err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 处理可用场景列表
     */

    public static void initPlantScene(JSONObject jo) {
        try {
            JSONArray sceneArray = jo.optJSONArray("enableSwitchSceneList");
            if (sceneArray == null) {
                return;
            }
            if (sceneArray == null) {
                return;
            }
            PlantSceneIdMap.load();
            for (int i = 0; i < sceneArray.length(); i++) {
                String scene = sceneArray.getString(i);
                PlantSceneIdMap.add(scene, scene);
            }
            PlantSceneIdMap.save();
        } catch (Throwable t) {
            Log.i(TAG, "initPlantScene err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void handleEnableScenes(JSONObject jo) {
        try {

            JSONArray sceneArray = jo.optJSONArray("enableSwitchSceneList");
            if (sceneArray == null) {
                return;
            }
            enableSceneList.clear();
            for (int i = 0; i < sceneArray.length(); i++) {
                String scene = sceneArray.getString(i);
                enableSceneList.add(scene);

                // 主场景处理
                if ("main".equals(scene)) {
                    if (jo.optString("currentPlantScene", "").equals(scene) || switchPlantScene(PlantScene.main)) {
                        // 处理限时挑战活动
                        //limitedTimeChallenge();
                        //querySubplotsActivity("WISH");
                        //querySubplotsActivity("CAMP_TAKEOVER");
                    }
                }

                // 余额宝场景处理
                if ("yeb".equals(scene)) {
                    JSONObject yebInfo = jo.optJSONObject("yebSceneActivityInfo");
                    if (yebInfo == null) {
                        continue;
                    }
                    if ("NOT_PLANTED".equals(yebInfo.optString("yebSceneStatus", ""))) {
                        enableSceneList.remove(scene);
                    } else if (yebInfo.optBoolean("revenueNotReceived")) {
                        queryYebRevenueDetail();
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "handleEnableScenes err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /** 常规施肥方式（设置值/常规200/超额204/超额219），仅用于常规/主场景 */
    private int spreadModeValue() {
        try {
            Integer mode = spreadMode == null ? null : spreadMode.getValue();
            return mode == null ? SPREAD_MODE_SETTING : mode;
        } catch (Throwable t) {
            return SPREAD_MODE_SETTING;
        }
    }

    /** 选了固定档位（常规200/超额204/超额219）时，主场景自动纳入施肥、不要求场景设置 */
    private boolean isFixedSpreadMode() {
        return spreadModeValue() != SPREAD_MODE_SETTING;
    }

    /**
     * 主场景施满目标次数：固定档位直接取 200/204/219，设置值取主场景配置次数并按 219 封顶。
     *
     * <p>设置值模式未配置主场景或次数无效时返回 -1。
     */
    private int mainSpreadTarget() {
        int mode = spreadModeValue();
        if (mode == SPREAD_MODE_200) {
            return 200;
        }
        if (mode == SPREAD_MODE_204) {
            return 204;
        }
        if (mode == SPREAD_MODE_219) {
            return 219;
        }
        Integer limit = orchardSpreadManureSceneList == null ? null : orchardSpreadManureSceneList.get("main");
        if (limit == null || limit <= 0) {
            return -1;
        }
        return Math.min(limit, MAIN_SPREAD_TARGET_MAX);
    }

    /** 自动换种开关 */
    private boolean changeSeedEnabled() {
        return Boolean.TRUE.equals(orchardChangeSeed.getValue());
    }

    /** 队长身份来自小队亲密度那次查询的当日标记，查不到就当普通账号 */
    private boolean isTeamCaptainFromCache() {
        return userId != null && !userId.isEmpty()
                && Boolean.TRUE.equals(Status.hasFlagToday(OrchardTeamIntimacy.roleTag(true, userId)));
    }

    private boolean isTeamMemberFromCache() {
        return userId != null && !userId.isEmpty()
                && Boolean.TRUE.equals(Status.hasFlagToday(OrchardTeamIntimacy.roleTag(false, userId)));
    }

    /** 施肥进度是「点」，1 点 = 0.01% */
    private static String formatPercent(int value) {
        return String.format(Locale.US, "%.2f%%", value / 100.0);
    }

    private int stopThresholdPoint() {
        try {
            Integer idx = manureStopThreshold == null ? null : manureStopThreshold.getValue();
            return idx == null ? 1 : idx;
        } catch (Throwable t) {
            return 1;
        }
    }

    /**
     * 换种检测点：条件不满足时纯本地返回，零请求。
     *
     * <p>身份判定不出来时按普通账号继续浇，不会停死在进度上。
     */
    private boolean tryChangeSeed(String where) {
        try {
            if (!changeSeedEnabled()) {
                return false;
            }
            boolean captain = curIsCaptain || isTeamCaptainFromCache();
            return OrchardChangeSeed.changeSeedIfNeeded(captain, curSeedLevel, curSeedTotalValue,
                    curSeedPercent, curSeedPriceValue, curSeedPrice, curSeedName, curSeedCode,
                    10, curSeedCanChange);
        } catch (Throwable t) {
            Log.i(TAG, "tryChangeSeed err(" + where + "):");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    /**
     * 队员让路：进度已到换种窗口就停，再浇纯属浪费次数，留给队长下一轮换。
     *
     * <p>每天只提示一次，避免刷屏。
     */
    private boolean memberShouldWait() {
        try {
            if (!changeSeedEnabled()) {
                return false;
            }
            if (curIsCaptain || isTeamCaptainFromCache() || !isTeamMemberFromCache()) {
                return false;
            }
            boolean shouldWait = OrchardChangeSeed.reachChangeLevel(curSeedLevel)
                    && OrchardChangeSeed.inChangeWindow(curSeedTotalValue, curSeedPercent);
            if (shouldWait && !Status.hasFlagToday("orchardMain::memberWait")) {
                Status.flagToday("orchardMain::memberWait");
                Log.record("芭芭农场💩施肥[队员已到"
                        + String.format(Locale.US, "%.2f", OrchardChangeSeed.percentOf(curSeedTotalValue, curSeedPercent))
                        + "%][等待队长换种]");
            }
            return shouldWait;
        } catch (Throwable t) {
            return false;
        }
    }

    private static double parsePercent(String value) {
        try {
            return Double.parseDouble(value);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String percentText(double value) {
        return String.format(Locale.US, "%.2f%%", value);
    }

    /**
     * 处理余额宝场景的施肥回包。
     *
     * <p>yeb 回包结构与主场景不同：没有 currentStage/statistics，进度藏在
     * yebSceneSpreadResult.plantProgressInfo 里，走主场景那套解析会拿到空数据。
     */
    private void logYebSpreadResult(JSONObject jo) {
        String nameText = "#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]";
        try {
            int cost = 0;
            String taobaoDataStr = jo.optString("taobaoData", "");
            if (!taobaoDataStr.isEmpty()) {
                JSONObject taobaoData = new JSONObject(taobaoDataStr);
                cost = taobaoData.optInt("currentCost", 0);
                int leftHappyPoint = taobaoData.optInt("leftHappyPoint", -1);
                if (leftHappyPoint >= 0) {
                    lastYebLeftHappyPoint = leftHappyPoint;
                }
            }
            JSONObject yebResult = jo.optJSONObject("yebSceneSpreadResult");
            if (yebResult != null) {
                int times = yebResult.optInt("spreadTimesOnce", 1);
                if (cost > 0 && times > 0) {
                    lastYebSpreadCost = cost / times;
                }
            }
            JSONObject progressInfo = yebResult == null ? null
                    : yebResult.optJSONObject("plantProgressInfo");
            if (progressInfo == null) {
                Log.farm("芭芭农场🌳余额宝场景施肥#消耗[" + cost + "g]" + nameText);
                return;
            }
            int times = yebResult.optInt("spreadTimesOnce", 1);
            int level = progressInfo.optInt("currentLevel", -1);
            int spreadProgress = progressInfo.optInt("spreadProgress", -1);
            double levelProgress = parsePercent(progressInfo.optString("levelProgress", ""));
            double levelLeftProgress = parsePercent(progressInfo.optString("levelLeftProgress", ""));
            if (levelProgress >= 0) {
                // 同一等级内、非当天首次施肥才计算增量，跨等级或首次只显示当前值
                boolean canCompare = lastYebLevelProgress >= 0 && lastYebLevel == level && spreadProgress > times;
                double delta = canCompare ? levelProgress - lastYebLevelProgress : -1;
                // 进度回退成负数时直接忽略，按当前进度显示，不触发停止
                if (delta < 0) {
                    canCompare = false;
                }
                String progressText = canCompare
                        ? "进度+" + percentText(delta)
                        : "进度" + percentText(levelProgress);
                String levelText = level > 0 ? "等级" + level : "";
                String leftText = levelLeftProgress >= 0 ? " 升级还需" + percentText(levelLeftProgress) : "";
                String countText = spreadProgress >= 0 ? "已施肥" + spreadProgress + "次" : "";
                Log.farm("芭芭农场🌳余额宝场景施肥#消耗[" + cost + "g] " + levelText
                        + progressText + leftText + countText + nameText);
                // 施肥增量不超过停止阈值：当日停止，避免一直白扣肥料
                double thresholdPercent = stopThresholdPoint() / 100.0;
                if (canCompare && delta <= thresholdPercent) {
                    Status.flagToday("spreadManureLimit:yeb", userId);
                    Log.record("余额宝场景施肥只加" + percentText(delta) + "进度今日停止施肥！");
                    if (spreadStopReason == null) {
                        spreadStopReason = "进度只+" + percentText(delta);
                    }
                }
                lastYebLevel = level;
                lastYebLevelProgress = levelProgress;
            } else {
                Log.farm("芭芭农场🌳余额宝场景施肥#消耗[" + cost + "g]"
                        + (spreadProgress >= 0 ? "已施肥" + spreadProgress + "次" : "") + nameText);
            }
            if (yebResult.optBoolean("triggerAward")) {
                JSONObject awardExtend = yebResult.optJSONObject("awardExtend");
                String amount = awardExtend == null ? "" : awardExtend.optString("PRIZE_AMOUNT", "");
                if (!amount.isEmpty()) {
                    Log.farm("芭芭农场🎁余额宝施肥奖励#获得[" + amount + "g肥料]");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "logYebSpreadResult err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 处理淘宝数据（果树生长状态）
     */
    private void handleTaobaoData(String taobaoData) {
        try {
            JSONObject jo = new JSONObject(taobaoData);
            // gameInfo.plantInfo 是链式裸取，任一层缺失都会抛异常，整轮果树状态同步失败
            JSONObject gameInfo = jo.optJSONObject("gameInfo");
            JSONObject plantInfo = gameInfo == null ? null : gameInfo.optJSONObject("plantInfo");
            if (plantInfo == null) {
                Log.record("芭芭农场 跳过#缺少字段 gameInfo.plantInfo");
                return;
            }
            JSONObject seedStage = plantInfo.optJSONObject("seedStage");
            if (seedStage == null) {
                // 空地：把快照清掉，否则换种逻辑会拿上一轮的旧数据判断
                curSeedLevel = 0;
                curSeedTotalValue = 0;
                curSeedPercent = 0d;
                curSeedPriceValue = "";
                curSeedPrice = -1d;
                curSeedName = "";
                curSeedCode = "";
                curSeedCanChange = null;
                return;
            }
            // 换种快照：服务端百分比优先，缺失时由 OrchardChangeSeed 按等级内点数换算兜底
            curSeedLevel = seedStage.optInt("stageLevel", 0);
            curSeedTotalValue = seedStage.optInt("totalValue", 0);
            curSeedPercent = seedStage.optDouble("currentLevelProgressPercentage", 0d);
            curSeedPriceValue = seedStage.optString("priceValue", "");
            curSeedPrice = OrchardChangeSeed.priceOf(seedStage);
            curSeedName = seedStage.optString("seedName", seedStage.optString("seedTitle", ""));
            curSeedCode = seedStage.optString("seedCode", "");
            JSONObject changeSeedInfo = plantInfo.optJSONObject("changeSeedInfo");
            curSeedCanChange = changeSeedInfo != null && changeSeedInfo.has("canChangeSeed")
                    ? changeSeedInfo.optBoolean("canChangeSeed", false) : null;

            // 检查是否可兑换
            if (plantInfo.optBoolean("canExchange", false)) {
                Log.farm("农场果树似乎可以兑换了！");
                Toast.show("芭芭农场果树似乎可以兑换了！");
            }
            // 更新施肥进度
            if (seedStage.has("totalValue")) {
                fertilizerProgress = seedStage.optInt("totalValue", 0);
            }
        } catch (Throwable t) {
            Log.i(TAG, "handleTaoBaoData err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 农场施肥逻辑
     */
    private void orchardSpreadManure() {
        spreadStopReason = null;
        breakthrough219TriedThisRun = false;
        try {
            // 轮数上限：doSpreadManure 恒回 true 时原实现会无限施肥
            int spreadRound = 0;
            // 切到余额宝场景施肥过，结束后要切回主场景，否则会影响后续依赖主场景的任务
            boolean switchedToYeb = false;
            while (spreadRound++ < MAX_SPREAD_MANURE_ROUNDS) {
                boolean hasSpread = false;
                // 遍历可用场景进行施肥
                for (PlantScene scene : PlantScene.getEntries()) {
                    // 固定常规施肥档位主场景自动纳入：不要求勾选场景、不要求填次数
                    boolean sceneSelected = orchardSpreadManureSceneList.contains(scene.name())
                            || (isFixedSpreadMode() && scene == PlantScene.main);
                    if (enableSceneList.contains(scene.name()) && sceneSelected) {
                        // 切换场景
                        if (!switchPlantScene(scene)) {
                            continue;
                        }
                        if (scene == PlantScene.yeb) {
                            switchedToYeb = true;
                        }
                        // 检查是否可施肥
                        if (!canSpreadManure(scene)) {
                            continue;
                        }
                        // 执行施肥
                        if (doSpreadManure(scene)) {
                            hasSpread = true;
                            break;
                        }
                    }
                }

                // 查询施肥活动奖励
                querySpreadManureActivity();

                // 等待间隔时间：按配置的范围随机
                randomSleepByConfig(executeInterval.getValue());

                if (!hasSpread) {
                    break;
                }
            }
            // 余额宝场景施过肥则切回主场景，后面的换种与其它任务都按主场景执行
            if (switchedToYeb && !switchPlantScene(PlantScene.main)) {
                Log.i(TAG, "切回主场景失败");
            }
            // 轮末再查一次换种：覆盖「最后一次浇水刚好把进度送进窗口」
            tryChangeSeed("轮末");
            // 停止原因只在真有原因时打，正常做完不刷这条
            if (spreadStopReason != null) {
                Log.record("芭芭农场施肥⏹️停止原因[" + spreadStopReason + "]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "orchardSpreadManure err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 执行施肥操作
     */
    private boolean doSpreadManure(PlantScene scene) {
        try {
            // 主场景：队员让路（进度已到换种窗口就停，留给队长换种）+ 换种检测（浇前）
            if (scene == PlantScene.main) {
                if (memberShouldWait()) {
                    spreadStopReason = "队员已到换种窗口，等待队长换种";
                    return false;
                }
                tryChangeSeed("浇前");
            }
            String sceneName = scene.name();
            int mainTarget = -1;
            int mainUsed = 0;
            if (scene == PlantScene.main) {
                mainUsed = Math.max(0, MAIN_DAILY_WATER_LIMIT - lastMainLeftTimes);
                mainTarget = mainSpreadTarget();
                // 施满超过 200：目标 205-219 在剩余 20 次窗口内先走道具20连，失败后按 204 兜底
                if (mainTarget > 204) {
                    if (Status.hasFlagToday(FLAG_BREAKTHROUGH_219_DONE)) {
                        spreadStopReason = "施满今日已到顶(" + mainTarget + " 已收工)";
                        return false;
                    }
                    if (mainUsed >= mainTarget - BREAKTHROUGH_219_ITEM_TIMES && mainUsed < MAIN_DAILY_WATER_LIMIT
                            && !breakthrough219TriedThisRun && !Status.hasFlagToday(FLAG_219_FAILED_TODAY)) {
                        breakthrough219TriedThisRun = true;
                        int progressBefore = fertilizerProgress;
                        int itemCount = OrchardBreakthrough.breakthrough219();
                        if (itemCount > 0) {
                            int counted = itemCount >= 2
                                    ? Math.min(itemCount, BREAKTHROUGH_219_ITEM_TIMES) : BREAKTHROUGH_219_ITEM_TIMES;
                            int mainBase = Math.min(mainUsed, MAIN_DAILY_WATER_LIMIT - 1);
                            int total = mainBase + counted;
                            int deltaPoint = progressBefore > 0 ? fertilizerProgress - progressBefore : -1;
                            String progressTag = deltaPoint < 0 ? "" : deltaPoint > 0
                                    ? "[进度+" + formatPercent(deltaPoint) + "]" : "[进度未涨]";
                            Status.flagToday(FLAG_BREAKTHROUGH_219_DONE);
                            Log.farm("芭芭农场🎯突破[施" + total + "次][主施" + mainBase
                                    + "][道具" + counted + "][今日到顶]" + progressTag);
                            spreadStopReason = "施满今日已到顶(" + total + " 完成)";
                            return false;
                        }
                        // 道具未消耗（兑换失败/被拦）：落当日失败标记，避免每轮都白扣肥料
                        Status.flagToday(FLAG_219_FAILED_TODAY);
                        Log.farm("芭芭农场🎯突破[道具未消耗][施满" + mainTarget + "未成][改走一键5次补到204]");
                    }
                }
            }
            String wua = getWua();
            // 一键施肥5次需要 5 倍肥料；余额只够单次时退回单次，避免服务端「肥料不够」报错。
            // 超过 200 的收尾步骤必须批量：201-204 用一键5次收尾，205-219 用道具20连收尾
            boolean batch;
            if (scene == PlantScene.main) {
                boolean useBatch = Boolean.TRUE.equals(useBatchSpread.getValue());
                int batchTarget = mainTarget;
                if (mainTarget > 204 && Status.hasFlagToday(FLAG_219_FAILED_TODAY)) {
                    batchTarget = 204;
                }
                // 可施肥次数>5且未进入收尾窗口时，按5次施肥；否则单次补齐，避免超目标
                boolean normalBatch = useBatch && lastMainLeftTimes > 5 && batchTarget - mainUsed > 5;
                // 接近突破触发点时停止批量，避免 5 次步进越过 目标-20 / 目标-5 / 199 这些触发点
                int triggerPoint = -1;
                if (mainTarget > 204) {
                    triggerPoint = Status.hasFlagToday(FLAG_219_FAILED_TODAY)
                            ? MAIN_DAILY_WATER_LIMIT - 1
                            : mainTarget - BREAKTHROUGH_219_ITEM_TIMES;
                } else if (mainTarget > MAIN_DAILY_WATER_LIMIT) {
                    triggerPoint = mainTarget - 5;
                }
                if (normalBatch && triggerPoint > 0 && mainUsed < triggerPoint && mainUsed + 5 > triggerPoint) {
                    normalBatch = false;
                }
                if (mainTarget > 204) {
                    if (Status.hasFlagToday(FLAG_219_FAILED_TODAY)) {
                        batch = mainUsed >= MAIN_DAILY_WATER_LIMIT - 1 || normalBatch;
                    } else {
                        batch = normalBatch;
                    }
                } else if (mainTarget > MAIN_DAILY_WATER_LIMIT) {
                    // 201-204：目标前 5 次窗口强制一键施肥5次，其余满足条件时按5次施肥
                    batch = mainUsed >= mainTarget - 5 || normalBatch;
                } else {
                    batch = normalBatch;
                }
            } else {
                batch = Boolean.TRUE.equals(useBatchSpread.getValue());
            }
            if (batch && scene == PlantScene.main && lastMainHappyPoint >= 0
                    && lastMainHappyPoint < lastMainWateringCost * 5) {
                batch = false;
                Log.i(TAG, "主场景肥料不足一键5次，改为单次施肥");
            }
            if (batch && scene == PlantScene.yeb && lastYebLeftHappyPoint >= 0
                    && lastYebSpreadCost > 0 && lastYebLeftHappyPoint < lastYebSpreadCost * 5) {
                batch = false;
                Log.i(TAG, "余额宝场景肥料不足一键5次，改为单次施肥");
            }
            String result = AntOrchardRpcCall.orchardSpreadManure(sceneName, batch, wua);
            JSONObject jo = new JSONObject(result);

            // 场景侧的业务拒绝（P03 场景未就绪 / P14 摇钱树已达持仓金额上限）再请求也不会变，
            // 打当日标记后当天不再重放批量请求，也避免被当成 error 打印
            String resultCode = jo.optString("resultCode", "");
            if ("P03".equals(resultCode) || "P14".equals(resultCode)) {
                Status.flagToday("spreadManureLimit:" + sceneName, userId);
                Log.record("农场施肥⏭️[" + sceneName + "]被拒：" + jo.optString("memo", resultCode));
                return false;
            }

            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return false;
            }

            // 余额宝场景回包结构与主场景不同（没有 currentStage/statistics），单独解析
            if (scene == PlantScene.yeb) {
                logYebSpreadResult(jo);
                return true;
            }

            // taobaoData 是字符串包着的 JSON：缺失时 new JSONObject("") 会抛异常，整轮施肥失败
            JSONObject taobaoData = parseJsonQuietly(jo.optString("taobaoData", ""));
            if (taobaoData == null) {
                Log.record("芭芭农场 跳过#缺少字段 taobaoData");
                return false;
            }
            int cost = taobaoData.optInt("currentCost", 0);
            Log.farm("芭芭农场🌳" + scene.nickname() + "施肥#消耗[" + cost + "g肥料]");

            // 检查施肥进度
            if (taobaoData.has("currentStage")) {
                JSONObject stage = taobaoData.optJSONObject("currentStage");
                if (stage == null) {
                    return false;
                }
                int newProgress = stage.optInt("totalValue", fertilizerProgress);
                // 增量不超过停止阈值就当天停手：点了再点也只是浪费肥料
                // 阈值是「百分比档位」，进度单位是点（1 点 = 0.01%），这里换算成点再比
                int delta = newProgress - fertilizerProgress;
                int thresholdPoint = stopThresholdPoint();
                if (thresholdPoint > 0 && delta <= thresholdPoint) {
                    Log.record("施肥只加" + formatPercent(delta) + "进度今日停止施肥！");
                    spreadStopReason = "进度只+" + formatPercent(delta);
                    Status.flagToday("spreadManureLimit:" + sceneName, userId);
                }
                fertilizerProgress = newProgress;
            }
            // 换种检测（浇后）：覆盖「这一发刚好把进度送进窗口」的情况
            if (scene == PlantScene.main) {
                tryChangeSeed("浇后");
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "doSpreadManure err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }


    private String getWua() {
        if (wuaList == null) {
            try {
                String content = FileUtil.readFromFile(FileUtil.getWuaFile());
                if (content != null && !content.trim().isEmpty()) {
                    wuaList = content.split("\n");
                } else {
                    wuaList = new String[0];
                }
            } catch (Throwable ignored) {
                wuaList = new String[0];
            }
        }
        if (wuaList.length > 0) {
            // 修复：修正数组索引边界
            int index = RandomUtil.nextInt(0, wuaList.length);
            return wuaList[index];
        }
        return ""; // 返回空字符串而不是null
    }

    /**
     * 检查是否可以施肥
     */
    private boolean canSpreadManure(PlantScene scene) {
        // 检查是否达到今日限制
        if (Status.hasFlagToday("spreadManureLimit:" + scene.name())) {
            return false;
        }

        Integer limit = orchardSpreadManureSceneList.get(scene.name());
        // 合并模式主场景不要求填次数，占位取 200，真实终点由 219/204 策略决定
        boolean autoMain = isFixedSpreadMode() && scene == PlantScene.main;
        if (limit == null && !autoMain) {
            return false;
        }
        if (autoMain) {
            limit = 200;
        }

        try {
            switch (scene) {
                case main:
                    // 主场景施肥检查
                    JSONObject mainAccount = new JSONObject(AntOrchardRpcCall.orchardSyncIndex());
                    if (!MessageUtil.checkResultCode(TAG, mainAccount)) {
                        return false;
                    }
                    JSONObject accountInfo = mainAccount.optJSONObject("farmMainAccountInfo");
                    if (accountInfo == null) {
                        return false;
                    }
                    // happyPoint 是字符串数字：Integer.parseInt("") 会抛 NumberFormatException
                    int happyPoint = parseIntQuietly(accountInfo.optString("happyPoint", ""), 0);
                    int wateringCost = accountInfo.optInt("wateringCost", 0);
                    int leftTimes = accountInfo.optInt("wateringLeftTimes", 0);
                    // 219 突破要按「剩几次」决定时机，一键5次要按余额判断够不够，先存下来
                    lastMainHappyPoint = happyPoint;
                    lastMainWateringCost = wateringCost;
                    lastMainLeftTimes = leftTimes;

                    return happyPoint >= wateringCost && (200 - leftTimes) < limit;

                case yeb:
                    // 余额宝场景施肥检查
                    JSONObject yebProgress = new JSONObject(AntOrchardRpcCall.orchardIndex());
                    if (!MessageUtil.checkResultCode(TAG, yebProgress) || !yebProgress.has("yebScenePlantInfo")) {
                        return false;
                    }
                    // 链式裸取：yebScenePlantInfo 存在不代表 plantProgressInfo 存在
                    JSONObject yebScenePlantInfo = yebProgress.optJSONObject("yebScenePlantInfo");
                    JSONObject progressInfo = yebScenePlantInfo == null ? null : yebScenePlantInfo.optJSONObject("plantProgressInfo");
                    if (progressInfo == null) {
                        return false;
                    }
                    int currentProgress = progressInfo.optInt("spreadProgress", 0);
                    int dailyLimit = progressInfo.optInt("dailySpreadLimit", 0);

                    return currentProgress < limit && limit < dailyLimit;

                default:
                    return false;
            }
        } catch (Throwable t) {
            Log.i(TAG, "canSpreadManure err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    /**
     * 切换种植场景
     */
    private boolean switchPlantScene(PlantScene scene) {
        try {
            String sceneName = scene.name();
            String result = AntOrchardRpcCall.switchPlantScene(sceneName);
            return MessageUtil.checkResultCode(TAG, new JSONObject(result));
        } catch (Throwable t) {
            Log.i(TAG, "switchPlantScene err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    /**
     * 查询施肥活动奖励
     */
    private void querySpreadManureActivity() {
        try {
            JSONObject jo = new JSONObject(AntOrchardRpcCall.orchardIndex());
            if (MessageUtil.checkResultCode(TAG, jo) && jo.has("spreadManureActivity")) {
                JSONObject activity = jo.optJSONObject("spreadManureActivity");
                if (activity == null) {
                    return;
                }
                JSONObject stage = activity.optJSONObject("spreadManureStage");
                if (stage == null) {
                    return;
                }
                if ("FINISHED".equals(stage.optString("status", ""))) {
                    String result = AntOrchardRpcCall.receiveTaskAward(stage.optString("sceneCode", ""), stage.optString("taskType", ""));
                    JSONObject awardJo = new JSONObject(result);
                    if (MessageUtil.checkResultCode(TAG, awardJo)) {
                        int awardCount = awardJo.optInt("incAwardCount", 0);
                        Log.farm("芭芭农场🎁丰收礼包#获得[" + awardCount + "g肥料]");
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "querySpreadManureActivity err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 农场任务列表处理
     */
    /** 收肥料厂已产出的肥料锅：canCollect 为 true 表示有达门槛锅；G03「太少」跳过该锅，其它失败本轮停止不重刷。 */
    private void collectOrchardManurePots(JSONObject listJo) {
        try {
            JSONObject mf = listJo.optJSONObject("manureFactory");
            if (mf == null || !mf.optBoolean("canCollect", false)) {
                return;
            }
            JSONObject manure = mf.optJSONObject("manure");
            JSONArray pots = manure == null ? null : manure.optJSONArray("manurePotList");
            if (pots == null || pots.length() == 0) {
                return;
            }
            int potCount = 0;
            long totalNum = 0L;
            for (int i = 0; i < pots.length(); i++) {
                JSONObject pot = pots.optJSONObject(i);
                if (pot == null || pot.optLong("manurePotNum", 0L) <= 0L) {
                    continue;
                }
                String potNo = pot.optString("manurePotNO", "");
                if (potNo.isEmpty()) {
                    continue;
                }
                JSONObject res = new JSONObject(AntOrchardRpcCall.collectManurePot(potNo));
                if (res.optBoolean("success", false) && "100".equals(res.optString("resultCode", ""))) {
                    potCount++;
                    totalNum += (long) res.optDouble("collectManurePotNum", 0d);
                } else if ("G03".equals(res.optString("resultCode", ""))) {
                    TimeUtil.sleep(500);
                    continue;
                } else {
                    Log.i(TAG, "肥料厂收肥本轮暂停#稍后轮次再试");
                    break;
                }
                TimeUtil.sleep(800);
            }
            if (potCount > 0) {
                Log.farm("肥料厂收肥🧹收取[" + potCount + "个]肥料锅#获得肥料[" + totalNum + "]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "collectOrchardManurePots err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void orchardListTask() {
        try {
            String result = AntOrchardRpcCall.orchardListTask();
            JSONObject jo = new JSONObject(result);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            collectOrchardManurePots(jo);

            boolean inTeam = jo.optBoolean("inTeam", false);
            Log.record(inTeam ? "当前为芭芭农场 team 模式（合种/帮帮种已开启）" : "当前为普通单人农场模式");

            // 处理签到任务：has() 只证明 key 存在，值可能是 null
            JSONObject signTaskInfo = jo.optJSONObject("signTaskInfo");
            if (signTaskInfo != null) {
                handleSignTask(signTaskInfo);
            }

            // 处理任务列表
            JSONArray taskArray = jo.optJSONArray("taskList");
            if (taskArray == null) {
                return;
            }
            handleTaskList(taskArray);

            // 触发已完成任务的奖励
            triggerTbTask();
        } catch (Throwable t) {
            Log.i(TAG, "orchardListTask err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 处理签到任务
     */
    private void handleSignTask(JSONObject signInfo) {
        if (Status.hasFlagToday("orchardSign")) {
            return;
        }

        try {
            JSONObject currentSign = signInfo.optJSONObject("currentSignItem");
            if (currentSign == null) {
                return;
            }
            if (currentSign.optBoolean("signed", false)) {
                Log.record("农场今日已签到");
                Status.flagToday("orchardSign", userId);
                return;
            }

            // 执行签到
            String result = AntOrchardRpcCall.orchardSign();
            JSONObject signJo = new JSONObject(result);
            if (MessageUtil.checkResultCode(TAG, signJo)) {
                // 签到成功但不回签到明细时，后续天数/奖励都拿不到，直接结束本次签到处理
                JSONObject newSignTaskInfo = signJo.optJSONObject("signTaskInfo");
                JSONObject newSignInfo = newSignTaskInfo == null ? null : newSignTaskInfo.optJSONObject("currentSignItem");
                if (newSignInfo == null) {
                    Log.record("农场签到 跳过#缺少字段 signTaskInfo.currentSignItem");
                    return;
                }
                int continuousDays = newSignInfo.optInt("currentContinuousCount", 0);
                int award = newSignInfo.optInt("awardCount", 0);
                Log.farm("农场任务📅七天签到[第" + continuousDays + "天]#获得[" + award + "g肥料]");
                Status.flagToday("orchardSign", userId);
            }
        } catch (Throwable t) {
            Log.i(TAG, "handleSignTask err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 处理任务列表
     */
    private void handleTaskList(JSONArray taskArray) {
        try {
            for (int i = 0; i < taskArray.length(); i++) {
                JSONObject jo = taskArray.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                String taskStatus = jo.optString("taskStatus", "");
                if (TaskStatus.RECEIVED.name().equals(taskStatus)) {
                    continue;
                }

                // 跳过黑名单任务
                String groupId = jo.optString("groupId", "");
                JSONObject displayConfig = jo.optJSONObject("taskDisplayConfig");
                String title = displayConfig != null ? displayConfig.optString("title", "未知任务") : "未知任务";
                if (AntOrchardTaskList.getValue().contains(title)) {
                    // 黑名单里的任务原本直接跳过。这类多为游戏或跳转第三方，
                    // 正常流程做不了，先交给链接/小游戏执行器试一次（每日有次数上限）。
                    if (TaskStatus.TODO.name().equals(taskStatus)) {
                        try {
                            com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                                    new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask(
                                            "AntOrchardTaskList", title,
                                            jo.optString("desc", ""),
                                            jo.optString("targetUrl", ""),
                                            taskStatus)
                                            .bizKey(groupId));
                        } catch (Throwable t) {
                            Log.printStackTrace("果园黑名单任务交执行器失败", t);
                        }
                    }
                    continue;
                }

                if (TaskStatus.TODO.name().equals(taskStatus)) {
                    // 底线：交易/支付类一律不申报、一次即**永久**拉黑（绝不伪造）。
                    // taskId 与 groupId 都查：服务端两处键名不统一，实测"充值"类任务正是靠 groupId 识别的。
                    // 注：TaskAttemptPolicy 内部还会按 bizKey（taskId）再拦一次，这里补上 groupId 这个漏网口子。
                    if (TaskAlternative.isTransactionTask(jo.optString("taskId"))
                            || TaskAlternative.isTransactionTask(groupId)) {
                        MessageUtil.MarkTaskBlackListPermanent("AntOrchard", "AntOrchardTaskList",
                                "农场肥料任务", title);
                        Log.farm("肥料任务⏭️交易/履约类[" + title + "]#不申报，已永久拉黑");
                        continue;
                    }
                    if (!finishOrchardTask(jo)) {
                        continue;
                    }
                    TimeUtil.sleep(500);
                }

                // 处理已完成的任务奖励（已在triggerTbTask中统一处理）
            }
        } catch (Throwable t) {
            Log.i(TAG, "handleTaskList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 完成农场肥料任务。
     * <p>完成与否**以任务列表为准**（响应不可信），走统一策略 {@link TaskAttemptPolicy}：
     * 400000040「不支持rpc调用」时由策略代为伪申报（本家场景 {@code ORCHARD} / 来源 {@code ANTFARM_ORCHARD}），
     * 做不了的当日只试一次、临时故障留待下一轮。
     */
    /**
     * 多档浮球浏览任务（如「玩一玩xx」多档访问即得）：按「TODO 推一档 → FINISHED 领档 → 回 TODO 下一档」循环推满。
     * <p>每次 finish 后列表先变 FINISHED，领档走 triggerTbTask 后才结算并回 TODO；只发一次循环不够，必须逐档领。
     */
    private boolean runOrchardMultiStageFloat(JSONObject task, String title, String sceneCode, String taskId) {
        try {
            String plantType = task.optString("taskPlantType", "ANTIEP");
            int gotBefore = task.optInt("alreadyReceiveAwardCount", 0);
            int rightsBefore = task.optInt("rightsTimes", 0);
            final JSONObject[] lastItem = new JSONObject[1];
            GameTask.MultiStageResult ms = GameTask.runMultiStageTask(
                    () -> {
                        try {
                            JSONObject jo = new JSONObject(AntOrchardRpcCall.orchardListTask());
                            JSONObject found = GameTask.findInArray(jo.optJSONArray("taskList"), "taskId", taskId);
                            lastItem[0] = found;
                            return found;
                        } catch (Throwable t) {
                            return null;
                        }
                    },
                    () -> AntOrchardRpcCall.finishTask(sceneCode, taskId),
                    () -> {
                        try {
                            JSONObject jo = new JSONObject(AntOrchardRpcCall.triggerTbTask(taskId, plantType));
                            return MessageUtil.checkResultCode(TAG, jo);
                        } catch (Throwable t) {
                            return false;
                        }
                    });
            int afterGot = lastItem[0] != null
                    ? lastItem[0].optInt("alreadyReceiveAwardCount", gotBefore) : gotBefore;
            int gained = Math.max(0, afterGot - gotBefore);
            if (gained > 0) {
                Log.farm("肥料领取🎖️任务[" + title + "]奖励#获得[" + gained + "g]");
            }
            if (ms.finishedAll) {
                Status.flagToday("orchard::tbAward::" + taskId, userId);
                Log.farm("肥料任务🧾️完成[" + title + "]");
                return true;
            }
            return ms.rightsTimes > rightsBefore || gained > 0;
        } catch (Throwable t) {
            Log.i(TAG, "runOrchardMultiStageFloat err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    private boolean finishOrchardTask(JSONObject task) {
        try {
            // 原来连续两次裸取 taskDisplayConfig，字段缺失/为 null 时抛异常被 catch 成 false，
            // 与「任务不可做」难以区分；这里一次判空后复用
            JSONObject displayConfig = task.optJSONObject("taskDisplayConfig");
            if (displayConfig == null || !displayConfig.has("title")) {
                return false;
            }
            String title = displayConfig.optString("title", "");
            String actionType = task.optString("actionType", "");
            String sceneCode = task.optString("sceneCode");
            String taskId = task.optString("taskId");

            // 多档浮球浏览任务（MULTI_STAGE / _FLOATBALL）：一档一结并领档，不走动作码也不被游戏上报分支短路
            if ("MULTI_STAGE".equals(actionType) || taskId.contains("FLOATBALL")) {
                return runOrchardMultiStageFloat(task, title, sceneCode, taskId);
            }

            // 游戏类任务统一走游戏上报入口（农场的游戏订单类常被标成 VISIT，所以不能按 actionType 排除；
            // 浏览类由入口内的标题判据排除后仍走下方原流程）
            {
                final String taskKey = taskId;
                GameTask.GameReportOutcome gameOutcome = GameTask.handleTargetUrlTask(
                        displayConfig.optString("targetUrl", ""), "nongchangleyuan", taskKey, title,
                        GameTask.buildTaskHint(title, displayConfig),
                        () -> TaskAttemptPolicy.isDone(probeOrchardTaskStatus(taskKey)));
                if (gameOutcome != GameTask.GameReportOutcome.NOT_GAME) {
                    if (gameOutcome == GameTask.GameReportOutcome.COMPLETED) {
                        Log.farm("肥料任务🧾️完成[" + title + "]");
                    }
                    return true;
                }
            }

            // 处理广告任务（VISIT、XLIGHT类型）
            if ("VISIT".equals(actionType) || "XLIGHT".equals(actionType)) {
                int rightsTimes = task.optInt("rightsTimes", 0);
                int rightsTimesLimit = task.optInt("rightsTimesLimit", 0);

                // 从extend字段获取限制次数
                JSONObject extend = task.optJSONObject("extend");
                if (extend != null && rightsTimesLimit <= 0) {
                    String limitStr = extend.optString("rightsTimesLimit", "");
                    if (!limitStr.isEmpty()) {
                        try {
                            rightsTimesLimit = Integer.parseInt(limitStr);
                        } catch (Exception ignored) {
                            // 坏值等于没给：这条任务按单档跑，留痕
                            Log.i(TAG, "rightsTimesLimit 非法，按单档处理: " + limitStr);
                        }
                    }
                }

                int timesToDo = (rightsTimesLimit > 0) ? (rightsTimesLimit - rightsTimes) : 1;
                if (timesToDo <= 0) {
                    return true;
                }
                // 上限保护：服务端偶尔把 rightsTimesLimit 编码成肥料数额（如 3500），
                // 直接按差值循环会连发上千次请求、每次都 sleep，等于把模块卡死半天。
                if (timesToDo > MAX_FERTILIZER_TIMES_PER_RUN) {
                    Log.i(TAG, "rightsTimesLimit - rightsTimes = " + timesToDo
                            + " 超出单轮上限，按 " + MAX_FERTILIZER_TIMES_PER_RUN + " 次执行");
                    timesToDo = MAX_FERTILIZER_TIMES_PER_RUN;
                }

                for (int cnt = 0; cnt < timesToDo; cnt++) {
                    // 定位键必须带档位：多次任务每推进一档都是新的尝试，不带档位会让第一档落下的
                    // 当日标记把后续档位全挡下、任务永远停在第一档
                    Outcome outcome = TaskAttemptPolicy.handle(
                            "orchard::fertilizer::" + taskId + "#" + (rightsTimes + cnt),
                            title, null,
                            () -> attemptFinishOrchardTask(sceneCode, title, taskId), Log::farm,
                            orchardFertilizerSite(taskId, sceneCode, cnt < timesToDo - 1));
                    // 做不了就收手，不再空转剩余次数
                    if (outcome == Outcome.UNABLE || outcome == Outcome.TRIED_TODAY
                            || outcome == Outcome.SKIPPED) {
                        break;
                    }
                    TimeUtil.sleep(500);
                }
                return true;
            }

            // 触发型任务（TRIGGER / ADD_HOME / PUSH_SUBSCRIBE）与其余兜底类型（SYSTEM_SWITCH / 外跳淘宝等）：
            // 响应成功 ≠ 服务端已推进，统一交策略按任务列表核对
            TaskAttemptPolicy.handle("orchard::fertilizer::" + taskId, title, null,
                    () -> attemptFinishOrchardTask(sceneCode, title, taskId), Log::farm,
                    orchardFertilizerSite(taskId, sceneCode, false));
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "finishOrchardTask err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    /**
     * 农场肥料任务的调用点信息：黑名单列表 {@code AntOrchardTaskList}；
     * 伪申报用本家场景 {@code ORCHARD} + 来源 {@code ANTFARM_ORCHARD}
     * （取自 {@code com.alipay.antiep.finishTask} 请求里的 sceneCode/source）。
     *
     * @param middleTier 多档任务的中间档（这次做完还有余量）：列表要打满才变完成，
     *                   列表复核会把它误判"未完成"、进而挡住后续档位，故这一档跳过复核、以响应为准
     */
    private static TaskAttemptPolicy.Site orchardFertilizerSite(String taskId, String sceneCode, boolean middleTier) {
        TaskAttemptPolicy.Site site = new TaskAttemptPolicy.Site("AntOrchardTaskList", "农场肥料任务",
                taskId, sceneCode, (k) -> probeOrchardTaskStatus(taskId))
                // 本家值：ORCHARD + ANTFARM_ORCHARD
                .withScene("ORCHARD").withSource("ANTFARM_ORCHARD");
        return middleTier ? site.withTrustResponse() : site;
    }

    /**
     * 肥料任务完成上报：响应不可信，成败由 {@link TaskAttemptPolicy} 按任务列表核对；
     * 「不支持rpc调用」（400000040）交回策略代为伪申报。
     */
    private static Outcome attemptFinishOrchardTask(String sceneCode, String title, String taskId) {
        try {
            // 注意：这里 taskId 作为 taskType 参数传递（该 RPC 的参数名就叫 taskType）
            JSONObject jo = new JSONObject(AntOrchardRpcCall.finishTask(sceneCode, taskId));
            // 首选接口对多数任务必然回 400000040「不支持rpc调用」/ 400000001「任务未配置」，属预期失败：
            // 静默判定，交给备用方案与任务列表核对，不打印告警也不拉黑
            boolean expectedFail = MessageUtil.isUnsupportedRpc(jo)
                    || "400000001".equals(jo.optString("code", "").trim());
            if (!expectedFail) {
                // 响应触发的拉黑先入缓冲：列表确认完成则丢弃（见 TaskAttemptPolicy）
                MessageUtil.checkResultCodeAndMarkTaskBlackList("AntOrchardTaskList", title, jo);
                if (MessageUtil.checkSuccess(TAG, jo)) {
                    Log.farm("肥料任务🧾完成[" + title + "]");
                    return Outcome.DONE;
                }
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                return Outcome.RETRY;
            }
            // 400000040 不支持rpc调用 → 交回统一策略代为伪申报
            if (TaskAlternative.hit(jo, sceneCode)) {
                return Outcome.UNSUPPORTED;
            }
            return Outcome.UNABLE;
        } catch (Throwable t) {
            Log.error("attemptFinishOrchardTask err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }

    /** 肥料任务列表探针：重拉 {@code orchardListTask}，按 taskId 找该任务当前状态。 */
    private static TaskAttemptPolicy.ProbeResult probeOrchardTaskStatus(String taskId) {
        // taskId 为空时定位不了（会把同样没有 taskId 的任务串成一条），按"拉取失败"处理：不做任何判定
        if (taskId == null || taskId.isEmpty()) {
            return TaskAttemptPolicy.ProbeResult.UNKNOWN;
        }
        return TaskAttemptPolicy.probeByList(TAG, AntOrchardRpcCall::orchardListTask, "taskList",
                jo -> MessageUtil.checkResultCode(TAG, jo),
                task -> taskId.equals(task.optString("taskId")) ? task.optString("taskStatus") : null);
    }

    /** 抽抽乐任务列表探针：重拉 listDrawTasks，按 sceneCode+taskType 匹配当前状态。 */
    private static TaskAttemptPolicy.ProbeResult probeOrchardDrawTaskStatus(String sceneCode, String taskType) {
        return TaskAttemptPolicy.probeByList(TAG, AntOrchardRpcCall::listDrawTasks, "taskInfoList",
                jo -> MessageUtil.checkResultCode(TAG, jo),
                taskInfo -> {
                    JSONObject base = taskInfo.optJSONObject("taskBaseInfo");
                    if (base == null) {
                        return null;
                    }
                    return sceneCode.equals(base.optString("sceneCode"))
                            && taskType.equals(base.optString("taskType"))
                            ? base.optString("taskStatus") : null;
                });
    }

    /**
     * 触发淘宝任务奖励（领取所有已完成任务的奖励）
     */
    private void triggerTbTask() {
        try {
            String response = AntOrchardRpcCall.orchardListTask();
            JSONObject jo = new JSONObject(response);

            if (MessageUtil.checkResultCode(TAG, jo)) {
                JSONArray taskList = jo.optJSONArray("taskList");
                if (taskList == null) {
                    return;
                }
                for (int i = 0; i < taskList.length(); i++) {
                    JSONObject task = taskList.optJSONObject(i);
                    if (task == null) {
                        continue;
                    }
                    if (!"FINISHED".equals(task.optString("taskStatus", ""))) {
                        continue;
                    }

                    // 缺 taskDisplayConfig 的交易任务没有可读名字，跳过该条即可
                    JSONObject taskDisplayConfig = task.optJSONObject("taskDisplayConfig");
                    if (taskDisplayConfig == null) {
                        continue;
                    }
                    String title = taskDisplayConfig.optString("title", "");
                    int awardCount = task.optInt("awardCount", 0);
                    String taskId = task.optString("taskId", "");
                    String taskPlantType = task.optString("taskPlantType", "");

                    // 跳过淘宝类型的任务（需要手动操作）
                    //if ("TAOBAO".equals(taskPlantType)) {
                    //    continue;
                    //}

                    String triggerResponse = AntOrchardRpcCall.triggerTbTask(taskId, taskPlantType);
                    JSONObject triggerJo = new JSONObject(triggerResponse);
                    if (MessageUtil.checkResultCode(TAG, triggerJo)) {
                        Log.farm("肥料领取🎖️任务[" + title + "]奖励#获得[" + awardCount + "g]");
                    } else {
                        // 领奖收口：领奖响应不可信（102 / 限流可能已发放），先按任务列表复核"已领到"，
                        // 未确认才交自动拉黑（顺序由 TaskAward 固定，调用点写不反）
                        TaskAward.confirmReceivedOrBlackList("肥料领取🎖️",
                                k -> probeOrchardTaskStatus(taskId), taskId, title,
                                () -> MessageUtil.checkResultCodeAndMarkTaskBlackList("AntOrchardTaskList", title, triggerJo),
                                msg -> Log.farm(msg));
                    }
                }
            } else {
                Log.record("获取任务列表失败: " + jo.optString("resultDesc", ""));
            }
        } catch (Throwable t) {
            Log.i(TAG, "triggerTbTask err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /* ==================== 农场首页浮球游戏（FLOAT_BALL_TASK） ==================== */

    /**
     * 农场首页浮球任务（{@code FLOAT_BALL_TASK}）的单任务契约。
     *
     * <p>字段含义：{@code appId} 是游戏小程序标识（进入/事件上报用）；{@code taskId} 是权益任务
     * {@code iepTaskId}（finishTask 的 taskType）；{@code sceneCode} 是权益场景 {@code iepSceneCode}；
     * {@code duration} 是服务端要求游玩并上报的秒数。
     */
    private static class HomeGameTask {
        final String key;
        final String appId;
        final String taskId;
        final String sceneCode;
        final String title;
        final int duration;

        HomeGameTask(String key, String appId, String taskId, String sceneCode, String title, int duration) {
            this.key = key;
            this.appId = appId;
            this.taskId = taskId;
            this.sceneCode = sceneCode;
            this.title = title;
            this.duration = duration;
        }
    }

    /** 浮球任务单步请求的延迟执行接口（避免依赖 java.util.function 的 API 级别）。 */
    private interface HomeGameRequest {
        String request();
    }

    /**
     * 农场首页浮球游戏任务（{@code FLOAT_BALL_TASK}）。
     *
     * <p><b>这个功能是干嘛的</b>：芭芭农场首页的「信息流（feeds）」和「投放位（indexDelivery）」里
     * 会挂一类小游戏任务，权益类型为 {@code benefitType=FLOAT_BALL_TASK}。服务端在权益里下发
     * 游戏 appId、任务 taskId、场景 sceneCode，以及需要停留的秒数 {@code bizInfo.floatBallDuration}。
     * 本方法把可做的任务捞出来，按「通知游戏 → 进入游戏 → 首帧 → 加载完成 → 上报游玩时长 →
     * 上报 game_play → finishTask」推进；任何一步失败就停下，留待下一轮重试（已完成的步骤有当日标记）。
     *
     * <p><b>产什么收益</b>：每完成一个浮球任务发一次肥料
     * （{@code finishAwardResultVO.deltaAwardCount}，单位 g）。这是肥料来源，
     * 与摇钱树（余额宝收益）和会员金豆是三条互不相干的链路。
     *
     * <p><b>防重复</b>：每一步都记当日标记（{@link Status#flagToday(String, String)}，跨天自动清空）；
     * finishTask 的 outBizNo 按「当天 + 任务」固定，进程中断后重跑也由服务端按幂等号去重，不会重复领奖。
     */
    private void orchardHomeGameTasks() {
        if (userId == null || userId.isEmpty()) {
            return;
        }
        try {
            JSONObject feeds = queryHomeGameSource("feeds");
            JSONObject delivery = queryHomeGameSource("delivery");
            if (feeds == null && delivery == null) {
                // 两个来源都查不到：queryHomeGameSource 里已经留过痕，这里不重复刷日志
                return;
            }
            Map<String, HomeGameTask> tasks = new LinkedHashMap<>();
            collectHomeGameTasks(feeds, "feeds", tasks);
            collectHomeGameTasks(delivery, "delivery", tasks);
            if (tasks.isEmpty()) {
                Log.record("农场首页浮球🎮今日暂无可做任务");
                return;
            }
            for (HomeGameTask task : tasks.values()) {
                runHomeGameTask(task);
            }
        } catch (Throwable t) {
            Log.error("农场首页浮球🎮任务处理异常");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 查询浮球任务的来源页：feeds（首页信息流）或 delivery（首页投放位）。
     *
     * @return 查询成功的响应；失败或无返回时为 {@code null}
     */
    private JSONObject queryHomeGameSource(String source) {
        String raw;
        try {
            raw = "feeds".equals(source)
                    ? AntOrchardRpcCall.orchardIndexFeeds()
                    : AntOrchardRpcCall.orchardIndexDelivery();
        } catch (Throwable t) {
            Log.error("农场首页浮球🎮[" + source + "]查询异常");
            Log.printStackTrace(TAG, t);
            return null;
        }
        if (raw == null || raw.isEmpty()) {
            Log.error("农场首页浮球🎮[" + source + "]查询无返回");
            return null;
        }
        try {
            JSONObject jo = new JSONObject(raw);
            if (!isOrchardRpcSuccessResponse(jo)) {
                Log.error("农场首页浮球🎮[" + source + "]查询失败#响应=" + MessageUtil.briefResponse(raw));
                return null;
            }
            return jo;
        } catch (Throwable t) {
            Log.error("农场首页浮球🎮[" + source + "]响应解析失败#响应=" + MessageUtil.briefResponse(raw));
            Log.printStackTrace(TAG, t);
            return null;
        }
    }

    /**
     * 从 feeds / delivery 响应里抽取 {@code FLOAT_BALL_TASK} 任务，按 {@code sceneCode:taskId:appId} 去重。
     *
     * <p>两个来源的报文结构不同：feeds 的权益在 {@code feedsInfoList[].itemOutExtMap.orchardBenefitInfo}
     * （可能是对象，也可能是 JSON 字符串），appId 在 {@code gameItem.gameItemId}；
     * delivery 的权益在 {@code indexDeliveryList[].deliveryBenefitInfo}，appId 在 {@code contentId}。
     */
    private void collectHomeGameTasks(JSONObject page, String source, Map<String, HomeGameTask> tasks) {
        if (page == null) {
            return;
        }
        JSONArray entries = page.optJSONArray("feeds".equals(source) ? "feedsInfoList" : "indexDeliveryList");
        if (entries == null) {
            Log.record("农场首页浮球🎮[" + source + "]列表为空，跳过");
            return;
        }
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) {
                continue;
            }
            JSONObject benefit;
            if ("feeds".equals(source)) {
                benefit = null;
                JSONObject ext = entry.optJSONObject("itemOutExtMap");
                Object raw = ext == null ? null : ext.opt("orchardBenefitInfo");
                if (raw instanceof JSONObject) {
                    benefit = (JSONObject) raw;
                } else if (raw instanceof String) {
                    // 服务端有时把这段权益当字符串下发；解析不了就按"没有权益"处理
                    try {
                        benefit = new JSONObject((String) raw);
                    } catch (Throwable ignored) {
                        benefit = null;
                    }
                }
            } else {
                benefit = entry.optJSONObject("deliveryBenefitInfo");
            }
            if (benefit == null || !"FLOAT_BALL_TASK".equals(benefit.optString("benefitType"))) {
                continue;
            }

            JSONObject game = entry.optJSONObject("gameItem");
            String appId = ("feeds".equals(source)
                    ? (game == null ? "" : game.optString("gameItemId"))
                    : entry.optString("contentId")).trim();
            String taskId = benefit.optString("iepTaskId").trim();
            String sceneCode = benefit.optString("iepSceneCode").trim();
            JSONObject bizInfo = benefit.optJSONObject("bizInfo");
            int duration = bizInfo == null ? 0 : bizInfo.optInt("floatBallDuration", 0);

            // 契约不完整时不做：缺 appId/taskId/sceneCode 或时长非正，后续任何一步都会被服务端拒绝
            if (appId.isEmpty() || taskId.isEmpty() || sceneCode.isEmpty() || duration <= 0) {
                Log.record("农场首页浮球🎮[" + source + "]任务契约不完整，跳过#响应=" + MessageUtil.briefResponse(entry.toString()));
                continue;
            }
            // 时长上限保护：避免异常契约把整个农场模块卡在超长等待里
            if (duration > MAX_HOME_GAME_DURATION_SECONDS) {
                Log.record("农场首页浮球🎮[" + taskId + "]游玩时长 " + duration + "s 超过单轮上限 "
                        + MAX_HOME_GAME_DURATION_SECONDS + "s，跳过");
                continue;
            }

            String title = game == null ? "" : game.optString("gameName");
            if (title.isEmpty()) {
                title = taskId;
            }
            String key = sceneCode + ":" + taskId + ":" + appId;
            if (tasks.containsKey(key)) {
                // 同一任务可能同时出现在信息流和投放位，按键去重，避免重复游玩/重复领奖
                continue;
            }
            tasks.put(key, new HomeGameTask(key, appId, taskId, sceneCode, title, duration));
        }
    }

    /**
     * 推进单个浮球任务：通知 → 进入 → 首帧 → 加载完成 → 游玩时长 → game_play → 完成领奖。
     */
    private void runHomeGameTask(HomeGameTask task) {
        if (Status.hasFlagToday(homeGameFlag(task.key, "done"))) {
            return;
        }
        // outBizNo 当天固定：中断重跑时服务端按幂等号去重，不会重复发奖
        // （前缀刻意短，避免 taskId+appId 较长时超过 outBizNo 长度上限）
        String outBizNo = "home_" + task.taskId + "_" + task.appId + "_" + homeGameDayKey();
        if (!Status.hasFlagToday(homeGameFlag(task.key, "notice"))) {
            Log.record("农场首页浮球🎮开始任务[" + task.title + "]#需游玩" + task.duration + "s");
        }

        // 1) 通知农场侧准备进入该游戏（浮球任务的业务前置，少了它后续事件不计数）
        if (!runHomeGameStep(task, "notice", () -> AntOrchardRpcCall.noticeGame(task.appId))) {
            return;
        }
        // 2) 进入游戏
        if (!runHomeGameStep(task, "enter", () -> AntOrchardRpcCall.enterHomeGame(task.appId))) {
            return;
        }
        // 3) 首帧、4) 加载完成：游戏侧用这两个事件作为"确实打开过游戏"的证据
        if (!runHomeGameStep(task, "frame", () -> AntOrchardRpcCall.reportHomeGameEvent(
                task.appId, "GAME_FIRST_FRAME", outBizNo + "_frame"))) {
            return;
        }
        if (!runHomeGameStep(task, "loaded", () -> AntOrchardRpcCall.reportHomeGameEvent(
                task.appId, "loading_completed", outBizNo + "_loaded"))) {
            return;
        }
        // 5) 按服务端要求的时长真实等待后分段上报（首段 31s，其后每段 30s）
        if (!Status.hasFlagToday(homeGameFlag(task.key, "duration"))) {
            try {
                if (!GameCenterPlayRpcCall.reportPlayDurationInChunks(
                        task.appId, task.duration, HOME_GAME_PLAY_SOURCE)) {
                    Log.error("农场首页浮球🎮[" + task.title + "]游玩时长上报失败，留待下一轮");
                    return;
                }
                Status.flagToday(homeGameFlag(task.key, "duration"), userId);
            } catch (Throwable t) {
                Log.error("农场首页浮球🎮[" + task.title + "]游玩时长上报异常，留待下一轮");
                Log.printStackTrace(TAG, t);
                return;
            }
        }
        // 6) 游玩事件（带毫秒时长），服务端据此判定任务达成，之后才有资格 finishTask
        if (!runHomeGameStep(task, "play", () -> AntOrchardRpcCall.reportHomeGameEvent(
                task.appId, "game_play", outBizNo + "_played", task.duration * 1000L))) {
            return;
        }
        // 7) 完成任务并确认发奖
        finishHomeGameTask(task, outBizNo);
    }

    /**
     * 执行浮球任务的一步请求，成功后写入当日标记（失败不写，下一轮从该步重试）。
     */
    private boolean runHomeGameStep(HomeGameTask task, String step, HomeGameRequest request) {
        String flag = homeGameFlag(task.key, step);
        if (Status.hasFlagToday(flag)) {
            return true;
        }
        String raw;
        try {
            raw = request.request();
        } catch (Throwable t) {
            Log.error("农场首页浮球🎮[" + task.title + "]步骤[" + step + "]请求异常");
            Log.printStackTrace(TAG, t);
            return false;
        }
        JSONObject jo;
        try {
            jo = raw == null ? null : new JSONObject(raw);
        } catch (Throwable t) {
            Log.error("农场首页浮球🎮[" + task.title + "]步骤[" + step + "]响应解析失败#响应=" + MessageUtil.briefResponse(raw));
            return false;
        }
        if (!isOrchardRpcSuccessResponse(jo)) {
            Log.error("农场首页浮球🎮[" + task.title + "]步骤[" + step + "]失败#响应=" + MessageUtil.briefResponse(raw));
            return false;
        }
        Status.flagToday(flag, userId);
        return true;
    }

    /**
     * 提交浮球任务完成并核对发奖。
     *
     * <p>与 AG 一致：请求前先写「已提交」当日标记，进程被杀也不会把未知发奖结果当成"还能再领一次"；
     * 只有拿到明确的 {@code finishAwardResultVO.deltaAwardCount > 0} 才记「已完成」。
     * 明确失败（服务端返回业务错误）会撤回「已提交」标记，下一轮可重试（outBizNo 不变，仍受幂等保护）。
     */
    private void finishHomeGameTask(HomeGameTask task, String outBizNo) {
        String submittedFlag = homeGameFlag(task.key, "submitted");
        String doneFlag = homeGameFlag(task.key, "done");
        if (Status.hasFlagToday(submittedFlag) && !Status.hasFlagToday(doneFlag)) {
            // 上次已提交但没拿到明确发奖：当天不再重复提交，避免把未知结果当成可重领
            Log.record("农场首页浮球🎮[" + task.title + "]完成请求已提交但发奖未确认，今日不再重复提交");
            return;
        }
        // 先记账再请求
        Status.flagToday(submittedFlag, userId);
        String raw;
        try {
            raw = AntOrchardRpcCall.finishTask(task.sceneCode, task.taskId, outBizNo, HOME_GAME_ENTRY_SOURCE);
        } catch (Throwable t) {
            Log.error("农场首页浮球🎮[" + task.title + "]完成请求异常，保留待确认状态");
            Log.printStackTrace(TAG, t);
            return;
        }
        JSONObject jo;
        try {
            jo = raw == null ? null : new JSONObject(raw);
        } catch (Throwable t) {
            Log.error("农场首页浮球🎮[" + task.title + "]完成响应解析失败#响应=" + MessageUtil.briefResponse(raw));
            Log.printStackTrace(TAG, t);
            return;
        }
        if ("400000057".equals(jo.optString("code", "").trim())) {
            // 任务实例已失效（多为跨天残留的旧实例）：不再重试也不报错
            Status.flagToday(doneFlag, userId);
            Log.record("农场首页浮球🎮[" + task.title + "]任务实例已失效#跳过");
            return;
        }
        if (!isOrchardRpcSuccessResponse(jo)) {
            // 明确失败：撤回待确认标记，下一轮可重试
            Status.clearFlag(submittedFlag);
            Log.error("农场首页浮球🎮[" + task.title + "]完成失败#响应=" + MessageUtil.briefResponse(raw));
            return;
        }
        JSONObject awardInfo = jo.optJSONObject("finishAwardResultVO");
        int award = awardInfo == null ? 0 : awardInfo.optInt("deltaAwardCount", 0);
        if (award <= 0) {
            // 请求已受理但没有业务发奖：保留待确认标记，避免重复领取
            Log.record("农场首页浮球🎮[" + task.title + "]完成已受理但未取得发奖确认#响应=" + MessageUtil.briefResponse(raw));
            return;
        }
        Status.flagToday(doneFlag, userId);
        Log.farm("农场首页浮球🎮[" + task.title + "]#获得[" + award + "g肥料]");
    }

    /** 浮球任务当日步骤标记：Status 跨天自动清空，标记里带 uid，避免多账号互相挡。 */
    private String homeGameFlag(String key, String step) {
        return "orchardHomeGame::" + userId + "::" + key + "::" + step;
    }

    /** 当天日期键（yyyyMMdd），用于构造当天的固定幂等号。 */
    private static String homeGameDayKey() {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
    }

    /**
     * 浮球链路各接口的成功判定。
     *
     * <p>这几个接口的成功标识不统一：可能给 {@code success/isSuccess}，也可能只给
     * {@code resultCode=100/200/SUCCESS}（甚至 {@code memo=SUCCESS}），故按并集判。
     * 这里不复用 {@code MessageUtil.checkResultCode}：它要求 success 时 desc 必须为"处理成功"，
     * 对这些接口会误判失败。
     */
    private static boolean isOrchardRpcSuccessResponse(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        if (jo.optBoolean("success") || jo.optBoolean("isSuccess")) {
            return true;
        }
        Object resultCode = jo.opt("resultCode");
        if (resultCode instanceof Number) {
            int code = ((Number) resultCode).intValue();
            if (code == 100 || code == 200) {
                return true;
            }
        } else if (resultCode instanceof String) {
            String code = (String) resultCode;
            if ("SUCCESS".equalsIgnoreCase(code) || "100".equals(code) || "200".equals(code)) {
                return true;
            }
        }
        return "SUCCESS".equalsIgnoreCase(jo.optString("memo"));
    }

    /**
     * 领取七日礼包
     */
    private void drawLotteryPlus(JSONObject lotteryInfo) {
        if (Status.hasFlagToday("orchardLotteryPlus")) {
            return;
        }

        try {
            if (!lotteryInfo.has("userSevenDaysGiftsItem")) {
                return;
            }

            JSONObject giftItem = lotteryInfo.optJSONObject("userSevenDaysGiftsItem");
            if (giftItem == null) {
                return;
            }
            JSONArray dailyGifts = giftItem.optJSONArray("userEverydayGiftItems");
            if (dailyGifts == null) {
                return;
            }
            String itemId = lotteryInfo.optString("itemId", "");

            // 检查今日是否已领取
            for (int i = 0; i < dailyGifts.length(); i++) {
                JSONObject daily = dailyGifts.optJSONObject(i);
                if (daily == null) {
                    continue;
                }
                if (daily.optString("itemId", "").equals(itemId) && daily.optBoolean("received", false)) {
                    Log.record("芭芭农场七日礼包当日奖励已领取");
                    Status.flagToday("orchardLotteryPlus", userId);
                    return;
                }
            }

            // 领取礼包
            String result = AntOrchardRpcCall.drawLottery();
            JSONObject drawJo = new JSONObject(result);
            if (MessageUtil.checkResultCode(TAG, drawJo)) {
                // M 已把这里改成逐层判空：抽奖成功但明细缺失时只是看不到具体奖励，
                // 原来三层链式裸取会抛异常，连「今日已领」标记都落不下去
                JSONObject lotteryPlusInfo = drawJo.optJSONObject("lotteryPlusInfo");
                JSONObject sevenDaysGiftsItem = lotteryPlusInfo == null
                        ? null : lotteryPlusInfo.optJSONObject("userSevenDaysGiftsItem");
                JSONArray awardArray = sevenDaysGiftsItem == null
                        ? null : sevenDaysGiftsItem.optJSONArray("userEverydayGiftItems");
                if (awardArray == null) {
                    Log.record("芭芭农场七日礼包 跳过#缺少字段 lotteryPlusInfo.userSevenDaysGiftsItem");
                    return;
                }

                for (int i = 0; i < awardArray.length(); i++) {
                    JSONObject award = awardArray.optJSONObject(i);
                    if (award == null) {
                        continue;
                    }
                    if (award.optString("itemId", "").equals(itemId)) {
                        int count = award.optInt("awardCount", 1);
                        Log.farm("芭芭农场🎁七日礼包#获得[" + count + "g肥料]");
                        Status.flagToday("orchardLotteryPlus", userId);
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "drawLotteryPlus err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 获取额外信息（每日肥料包）
     */
    private void extraInfoGet() {
        rabbitAmount = -1;
        rabbitMaxAmount = -1;
        if (Status.hasFlagToday("orchard::fertilizerPacket")) {
            // 肥料包今天领过了，但兔子快照还得拿，否则兔子一整天都收不了
            if (!orchardRabbitGain.getValue()) {
                return;
            }
        }
        try {
            String result = AntOrchardRpcCall.extraInfoGet();
            JSONObject jo = new JSONObject(result);
            if (MessageUtil.checkResultCode(TAG, jo)) {
                // 兔子自产肥料快照：data.selfProduct（部分版本嵌在 extraData 下），缺失就当没开通
                JSONObject rabbitData = jo.optJSONObject("data");
                JSONObject rabbitSelf = rabbitData == null ? null : rabbitData.optJSONObject("selfProduct");
                if (rabbitSelf == null) {
                    JSONObject rabbitExtra = rabbitData == null ? null : rabbitData.optJSONObject("extraData");
                    rabbitSelf = rabbitExtra == null ? null : rabbitExtra.optJSONObject("selfProduct");
                }
                if (rabbitSelf != null) {
                    try {
                        rabbitAmount = Double.parseDouble(rabbitSelf.optString("amount", "-1"));
                    } catch (Throwable ignored) {
                        rabbitAmount = -1;
                    }
                    rabbitMaxAmount = rabbitSelf.optInt("maxAmount", -1);
                }
                if (Status.hasFlagToday("orchard::fertilizerPacket")) {
                    return;
                }
                // M 已把这里改成逐层判空：三层链式裸取任一缺失都会让「今日肥料包」静默失效
                JSONObject extraInfoData = jo.optJSONObject("data");
                JSONObject extraData = extraInfoData == null ? null : extraInfoData.optJSONObject("extraData");
                JSONObject fertilizerPacket = extraData == null ? null : extraData.optJSONObject("fertilizerPacket");
                if (fertilizerPacket == null) {
                    Log.record("每日肥料 跳过#缺少字段 data.extraData.fertilizerPacket");
                    return;
                }
                String status = fertilizerPacket.optString("status", "");
                if ("todayFertilizerFinish".equals(status)) {
                    // 服务端回读：今日这个包已是「已领完」态（响应同时带 tomorrowFertilizerNum）→ 落当日标记
                    Status.flagToday("orchard::fertilizerPacket", userId);
                    return;
                }
                if ("todayFertilizerWaitTake".equals(status)) {
                    int fertilizerNum = fertilizerPacket.optInt("todayFertilizerNum", 0);
                    String takeResult = AntOrchardRpcCall.extraInfoSet();
                    if (MessageUtil.checkResultCode(TAG, new JSONObject(takeResult))) {
                        Log.farm("每日肥料💩[" + fertilizerNum + "g]");
                    }
                    // 回读确认服务端已离开「待领取」态才落当日标记；状态未知时宁可不打，下轮再查
                    JSONObject verify = new JSONObject(AntOrchardRpcCall.extraInfoGet());
                    // 回读校验还是三层链式裸取，缺字段会抛异常被外层 catch 吞掉，标记永远落不下去
                    JSONObject verifyData = verify.optJSONObject("data");
                    JSONObject verifyExtraData = verifyData == null ? null : verifyData.optJSONObject("extraData");
                    JSONObject verifyPacket = verifyExtraData == null ? null : verifyExtraData.optJSONObject("fertilizerPacket");
                    if (MessageUtil.checkResultCode(TAG, verify)
                            && verifyPacket != null
                            && !"todayFertilizerWaitTake".equals(verifyPacket.optString("status", ""))) {
                        Status.flagToday("orchard::fertilizerPacket", userId);
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "extraInfoGet err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 好友助力
     */
    private void orchardAssistFriend() {
        if (Status.hasFlagToday("orchardAssistLimit")) {
            return;
        }

        Set<String> friendList = assistFriendList.getValue();
        if (friendList == null || friendList.isEmpty()) {
            return;
        }

        try {
            for (String friendId : friendList) {
                if (Status.hasFlagToday("orchardAssist:" + friendId)) {
                    continue;
                }

                String result = AntOrchardRpcCall.achieveBeShareP2P(friendId);
                JSONObject jo = new JSONObject(result);
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    Log.farm("芭芭农场🌳助力好友[" + UserIdMap.getShowName(friendId) + "]");
                } else if ("600000027".equals(jo.optString("code"))) {
                    Status.flagToday("orchardAssistLimit", userId);
                    return;
                }

                Status.flagToday("orchardAssist:" + friendId, userId);
                TimeUtil.sleep(5000);
            }
        } catch (Throwable t) {
            Log.i(TAG, "orchardAssistFriend err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 查询子场景活动（许愿、营地接管等）
     */
    private void querySubplotsActivity(String activityType) {
        try {
            String result = AntOrchardRpcCall.querySubplotsActivity(activityType);
            JSONObject jo = new JSONObject(result);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }

            JSONArray activityList = jo.optJSONArray("subplotsActivityList");
            if (activityList == null) {
                return;
            }
            for (int i = 0; i < activityList.length(); i++) {
                JSONObject activity = activityList.optJSONObject(i);
                if (activity == null) {
                    continue;
                }
                if (!activityType.equals(activity.optString("activityType", ""))) {
                    continue;
                }

                if ("WISH".equals(activityType)) {
                    handleWishActivity(activity);
                } else if ("CAMP_TAKEOVER".equals(activityType)) {
                    handleCampTakeoverActivity(activity);
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "querySubplotsActivity err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 处理许愿活动
     */
    private void handleWishActivity(JSONObject activity) {
        try {
            String activityId = activity.optString("activityId", "");
            String status = activity.optString("status", "");

            // 已完成则领取奖励
            if ("FINISHED".equals(status)) {
                String result = AntOrchardRpcCall.receiveOrchardRights(activityId, "WISH");
                JSONObject jo = new JSONObject(result);
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    int amount = jo.optInt("amount", 0);
                    Log.farm("农场许愿✨完成承诺#获得[" + amount + "g肥料]");
                    querySubplotsActivity("WISH"); // 重新查询状态
                }
                return;
            }

            // 未开始则许下承诺
            if ("NOT_STARTED".equals(status)) {
                Integer mainCount = orchardSpreadManureSceneList.get("main");
                int targetCount = mainCount != null && mainCount >= 10 ? 10 : (mainCount != null && mainCount >= 3 ? 3 : 0);

                if (targetCount > 0) {
                    // extend 是字符串包着的 JSON：缺失/空串时 new JSONObject 会直接抛异常（M 同款改法）
                    String extendStr = activity.optString("extend", "");
                    if (extendStr.isEmpty()) {
                        Log.record("农场许愿 跳过#缺少字段 extend");
                        return;
                    }
                    JSONObject extend = new JSONObject(extendStr);
                    JSONArray options = extend.optJSONArray("wishActivityOptionList");
                    if (options == null) {
                        return;
                    }

                    for (int i = 0; i < options.length(); i++) {
                        JSONObject option = options.optJSONObject(i);
                        if (option == null) {
                            continue;
                        }
                        if (option.optInt("taskRequire", 0) == targetCount) {
                            String result = AntOrchardRpcCall.triggerSubplotsActivity(activityId, "WISH", option.optString("optionKey", ""));
                            if (MessageUtil.checkResultCode(TAG, new JSONObject(result))) {
                                Log.farm("农场许愿✨许下承诺[每日施肥" + targetCount + "次]");
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "handleWishActivity err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 处理营地接管活动
     */
    private void handleCampTakeoverActivity(JSONObject activity) {
        try {
            // 同许愿活动：extend 缺失/空串时 new JSONObject 抛异常，整轮营地接管被跳过
            String extendStr = activity.optString("extend", "");
            if (extendStr.isEmpty()) {
                Log.record("营地接管 跳过#缺少字段 extend");
                return;
            }
            JSONObject extend = new JSONObject(extendStr);
            JSONObject currentInfo = extend.optJSONObject("currentActivityInfo");
            if (currentInfo == null) {
                return;
            }
            String status = currentInfo.optString("activityStatus", "");

            // 待选择奖励
            if ("TO_CHOOSE_PRIZE".equals(status)) {
                JSONArray prizes = currentInfo.optJSONArray("recommendPrizeList");
                if (prizes == null) {
                    return;
                }
                for (int i = 0; i < prizes.length(); i++) {
                    JSONObject prize = prizes.optJSONObject(i);
                    if (prize == null) {
                        continue;
                    }
                    if ("FEILIAO".equals(prize.optString("prizeType", ""))) {
                        String result = AntOrchardRpcCall.choosePrize(prize.optString("sendOrderId", ""));
                        JSONObject jo = new JSONObject(result);
                        if (MessageUtil.checkResultCode(TAG, jo)) {
                            // 选择成功但明细缺失时只丢日志，不影响已选择结果
                            JSONObject currentActivityInfo = jo.optJSONObject("currentActivityInfo");
                            JSONObject currentPrize = currentActivityInfo == null ? null : currentActivityInfo.optJSONObject("currentPrize");
                            String prizeName = currentPrize == null ? "" : currentPrize.optString("prizeName", "");
                            Log.farm("速成奖励✨接受挑战#选择[" + prizeName + "]");
                        }
                        break;
                    }
                }
            }

            // 待完成任务
            if ("TO_DO_TASK".equals(status)) {
                JSONArray tasks = currentInfo.optJSONArray("taskList");
                if (tasks == null) {
                    return;
                }
                handleTaskList(tasks);
                querySubplotsActivity("CAMP_TAKEOVER"); // 重新查询状态
            }
        } catch (Throwable t) {
            Log.i(TAG, "handleCampTakeoverActivity err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 查询余额宝收益
     */
    private void queryYebRevenueDetail() {
        try {
            String result = AntOrchardRpcCall.yebPlantSceneRevenuePage();
            JSONObject jo = new JSONObject(result);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                // 服务端常回 error 3000「系统出错，正在排查」⇒ 详情列表拿不到。
                // 但调用点的判据 yebSceneActivityInfo.revenueNotReceived=true 本身就是「有未领收益」的证据，
                // 故不再直接放弃，改为直接触发摇钱树（没收益时服务端会拒绝，不会误领）。
                Log.record("摇钱树收益详情未获取，改走直接触发：响应=" + MessageUtil.briefResponse(result));
                triggerYebMoneyTreeOnce();
                return;
            }

            JSONArray revenueList = jo.optJSONArray("yebRevenueDetailList");
            if (revenueList == null) {
                Log.record("摇钱树收益详情结构异常：响应=" + MessageUtil.briefResponse(result));
                triggerYebMoneyTreeOnce();
                return;
            }
            for (int i = 0; i < revenueList.length(); i++) {
                JSONObject revenue = revenueList.optJSONObject(i);
                if (revenue == null) {
                    continue;
                }
                if ("I".equals(revenue.optString("orderStatus"))) {
                    triggerYebMoneyTreeOnce();
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryYebRevenueDetail err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 触发摇钱树领奖：无论成败都留痕（原实现失败时静默，导致「到底是没收益还是接口不通」无法判断）。
     */
    private void triggerYebMoneyTreeOnce() {
        try {
            String triggerResult = AntOrchardRpcCall.triggerYebMoneyTree();
            JSONObject triggerJo = new JSONObject(triggerResult);
            // 该接口响应内容在 result 对象里（外层无 resultCode/success），checkResultCode 会误判失败，
            // 故优先看 result 是否存在；无 result 时才退回通用判定
            JSONObject result = triggerJo.optJSONObject("result");
            boolean ok = result != null || MessageUtil.checkResultCode(TAG, triggerJo);
            if (!ok) {
                Log.record("摇钱树触发未成功：响应=" + MessageUtil.briefResponse(triggerResult));
                return;
            }
            // 只记「已受理」：金额是触发响应当次返回的值，不作为「已到账收益」上报
            JSONObject awardInfo = result != null ? result.optJSONObject("awardInfo") : null;
            String amount = awardInfo != null ? awardInfo.optString("totalAmount", "") : "";
            Log.farm("芭芭农场🌳领取奖励[摇钱树]" + (amount.isEmpty() ? "" : "#" + amount + "元余额宝收益"));
        } catch (Throwable t) {
            Log.i(TAG, "triggerYebMoneyTree err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 砸金蛋
     */
    private void smashedGoldenEgg(int unsmashedGoldenEggs) {
        try {
            // 循环砸蛋，因为你的RPC方法不支持批量
            for (int i = 0; i < unsmashedGoldenEggs; i++) {
                String response = AntOrchardRpcCall.smashedGoldenEgg();
                JSONObject jo = new JSONObject(response);

                if (MessageUtil.checkResultCode(TAG, jo)) {

                    JSONObject goldenEggInfoVO = jo.optJSONObject("goldenEggInfoVO");
                    int unsmashedGoldenEggsNow = goldenEggInfoVO != null ? goldenEggInfoVO.optInt("unsmashedGoldenEggs") : 0;
                    JSONArray batchSmashedList = jo.optJSONArray("batchSmashedList");
                    if (batchSmashedList != null && batchSmashedList.length() > 0) {
                        for (int j = 0; j < batchSmashedList.length(); j++) {
                            JSONObject smashedItem = batchSmashedList.optJSONObject(j);
                            if (smashedItem != null) {
                                int manureCount = smashedItem.optInt("manureCount", 0);
                                boolean jackpot = smashedItem.optBoolean("jackpot", false);
                                String unsmashedGoldenEggsString = "";
                                if (unsmashedGoldenEggsNow >= 0) {
                                    unsmashedGoldenEggsString = "[剩蛋" + unsmashedGoldenEggsNow + "个]";
                                }

                                String jackpotMessage = jackpot ? "（触发大奖）" : "";
                                Log.farm("砸出肥料🎖️" + manureCount + "g" + unsmashedGoldenEggsString + jackpotMessage + "#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                            }
                        }
                    }

                } else {
                    Log.record("砸金蛋失败: " + jo.optString("resultDesc", "未知错误"));
                }

                // 每次砸蛋后等待一下
                TimeUtil.sleep(500);
            }
        } catch (Throwable t) {
            Log.i(TAG, "smashedGoldenEgg err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 领取小组件回访奖励
     */
    private void receiveOrchardVisitAward() {
        try {
            String response = AntOrchardRpcCall.receiveOrchardVisitAward();
            JSONObject jo = new JSONObject(response);

            if (!jo.optBoolean("success", false)) {
                Log.record("领取回访奖励失败: " + response);
                return;
            }

            JSONArray awardList = jo.optJSONArray("orchardVisitAwardList");
            if (awardList == null || awardList.length() == 0) {
                Log.record("领取回访奖励失败: 无奖励，可能已领取过");
                Status.flagToday("orchardWidgetDailyAward", userId);
                return;
            }

            for (int i = 0; i < awardList.length(); i++) {
                JSONObject awardObj = awardList.optJSONObject(i);
                if (awardObj == null) {
                    continue;
                }

                int awardCount = awardObj.optInt("awardCount", 0);
                String awardDesc = awardObj.optString("awardDesc", "");

                Log.farm("回访奖励[" + awardDesc + "] " + awardCount + " g肥料");
            }
            Status.flagToday("orchardWidgetDailyAward", userId);
        } catch (Throwable t) {
            Log.i(TAG, "receiveOrchardVisitAward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 限时挑战活动
     */
    private void limitedTimeChallenge() {
        try {
            // 使用无参版本，因为你的RPC方法不支持参数
            String response = AntOrchardRpcCall.orchardSyncIndex();
            JSONObject root = new JSONObject(response);

            if (!MessageUtil.checkResultCode(TAG, root)) {
                Log.record("orchardSyncIndex 查询失败: " + response);
                return;
            }

            JSONObject challenge = root.optJSONObject("limitedTimeChallenge");
            if (challenge == null) {
                Log.record("limitedTimeChallenge 字段不存在或为 null");
                return;
            }

            int currentRound = challenge.optInt("currentRound", 0);
            if (currentRound <= 0) {
                Log.record("currentRound 无效：" + currentRound);
                return;
            }

            JSONArray taskArray = challenge.optJSONArray("limitedTimeChallengeTasks");
            if (taskArray == null) {
                Log.record("limitedTimeChallengeTasks 字段不存在或不是数组");
                return;
            }

            int targetIdx = currentRound - 1;
            if (targetIdx < 0 || targetIdx >= taskArray.length()) {
                Log.record("当前轮数 " + currentRound + " 对应下标 " + targetIdx + " 超出数组长度: " + taskArray.length());
                return;
            }

            JSONObject roundTask = taskArray.optJSONObject(targetIdx);
            if (roundTask == null) {
                Log.record("第 " + currentRound + " 轮任务不存在");
                return;
            }

            boolean ongoing = roundTask.optBoolean("ongoing", false);
            String MtaskStatus = roundTask.optString("taskStatus");
            String MtaskId = roundTask.optString("taskId");
            int MawardCount = roundTask.optInt("awardCount", 0);

            if ("FINISHED".equals(MtaskStatus) && ongoing) {
                Log.record("第 " + currentRound + " 轮 奖励未领取，尝试领取");
                String awardResp = AntOrchardRpcCall.receiveTaskAward("ORCHARD_LIMITED_TIME_CHALLENGE", MtaskId);
                JSONObject joo = new JSONObject(awardResp);
                if (MessageUtil.checkResultCode(TAG, joo)) {
                    Log.farm("第 " + currentRound + " 轮 限时任务🎁[肥料 * " + MawardCount + "]");
                } else {
                    String desc = joo.optString("desc", "未知错误");
                    Log.record("芭芭农场 限时任务 错误：" + desc);
                }
                return;
            }

            if (!"TODO".equals(roundTask.optString("taskStatus"))) {
                Log.record("警告：第 " + currentRound + " 轮任务非 TODO，状态=" + roundTask.optString("taskStatus"));
                return;
            }

            JSONArray childTasks = roundTask.optJSONArray("childTaskList");
            if (childTasks == null) {
                Log.record("警告：第 " + currentRound + " 轮无子任务列表");
                return;
            }

            Log.record("开始处理第 " + currentRound + " 轮的 " + childTasks.length() + " 个子任务");

            for (int i = 0; i < childTasks.length(); i++) {
                JSONObject child = childTasks.optJSONObject(i);
                if (child == null || !"TODO".equals(child.optString("taskStatus"))) {
                    continue;
                }

                String childTaskId = child.optString("taskId", "未知ID");
                String actionType = child.optString("actionType");
                String groupId = child.optString("groupId");
                String sceneCode = child.optString("sceneCode");

                if ("GROUP_1_STEP_3_GAME_WZZT_30s".equals(groupId)) {
                    continue;
                }

                Log.record("------ 开始处理子任务 " + i + " | ID=" + childTaskId + " ------");

                switch (actionType) {
                    case "SPREAD_MANURE":
                        int taskRequire = child.optInt("taskRequire", 0);
                        int taskProgress = child.optInt("taskProgress", 0);
                        int need = taskRequire - taskProgress;
                        if (need > 0) {
                            Log.record("施肥任务需补充 " + need + " 次");
                            for (int j = 0; j < need; j++) {
                                // 修复：传递正确的wua参数
                                String wua = getWua();
                                String spreadResultStr = AntOrchardRpcCall.orchardSpreadManure("main", false, wua);
                                Log.record("施肥第 " + (j + 1) + " 次结果：" + spreadResultStr);
                                JSONObject resultJson = new JSONObject(spreadResultStr);
                                if (!MessageUtil.checkResultCode(TAG, resultJson)) {
                                    Log.record("芭芭农场 orchardSpreadManure 错误：" + resultJson.optString("resultDesc"));
                                    return;
                                }
                            }
                            Log.record("施肥任务成功完成 " + need + " 次");
                        }
                        break;

                    case "GAME_CENTER":
                        String r = AntOrchardRpcCall.noticeGame("2021004165643274");
                        JSONObject jr = new JSONObject(r);
                        if (MessageUtil.checkResultCode(TAG, jr)) {
                            Log.record("游戏任务触发成功 → 子任务应当自动完成");
                        } else {
                            Log.record("游戏任务触发失败，返回: " + r);
                        }
                        break;

                    case "VISIT":
                        // 广告任务处理（简化为直接完成）
                        JSONObject displayCfg = child.optJSONObject("taskDisplayConfig");
                        if (displayCfg == null || displayCfg.optString("targetUrl", "").isEmpty()) {
                            Log.record("任务没有 taskDisplayConfig，无法继续");
                            continue;
                        }

                        // 对于VISIT类型的任务，尝试直接调用finishTask
                        // 注意：这里childTaskId作为taskType参数传递
                        String finishResult = AntOrchardRpcCall.finishTask(sceneCode, childTaskId);
                        JSONObject finishJo = new JSONObject(finishResult);
                        if (MessageUtil.checkResultCode(TAG, finishJo)) {
                            Log.record("广告任务触发成功");
                        } else {
                            Log.record("广告任务触发失败: " + finishResult);
                        }
                        break;

                    default:
                        Log.record("无法处理的任务类型：" + childTaskId + " | actionType=" + actionType);
                        break;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "limitedTimeChallenge err:");
            Log.printStackTrace(TAG, t);
        }
    }

    // 内部枚举定义
    public enum PlantScene {
        main("主场景"), yeb("余额宝场景");

        private final String nickname;

        PlantScene(String nickname) {
            this.nickname = nickname;
        }

        public String nickname() {
            return nickname;
        }

        public static PlantScene[] getEntries() {
            return values();
        }

        // 用于获取选项列表的静态方法
        public static List<String> getList() {
            List<String> list = new ArrayList<>();
            for (PlantScene scene : values()) {
                list.add(scene.name());
            }
            return list;
        }
    }

    public interface DriveAnimalType {
        int NONE = 0;
        int ALL = 1;
        String[] nickNames = {"不操作", "驱赶所有"};
    }

    public enum TaskStatus {
        TODO, FINISHED, RECEIVED
    }
}