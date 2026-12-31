package com.sesame.wu.model.task.antFarm;

import android.os.Build;

import com.sesame.wu.entity.AlipayAntFarmDoFarmTaskList;
import com.sesame.wu.entity.AlipayAntFarmDrawMachineTaskList;
import com.sesame.wu.entity.GameCenterMallItem;
import com.sesame.wu.model.task.antForest.AntForestRpcCall;
import com.sesame.wu.model.task.antGame.GameTask;
import com.sesame.wu.util.idMap.AntFarmDoFarmTaskListMap;
import com.sesame.wu.util.idMap.AntFarmDrawMachineTaskListMap;
import com.sesame.wu.util.idMap.GameCenterMallItemMap;
import lombok.Getter;

import org.json.JSONArray;
import org.json.JSONObject;

import com.sesame.wu.data.*;
import com.sesame.wu.data.ModelFields;
import com.sesame.wu.data.ModelGroup;
import com.sesame.wu.data.TokenConfig;
import com.sesame.wu.data.modelFieldExt.*;
import com.sesame.wu.data.task.ModelTask;
import com.sesame.wu.data.task.TaskAttemptPolicy;
import com.sesame.wu.data.task.TaskAttemptPolicy.Outcome;
import com.sesame.wu.data.task.TaskAward;
import com.sesame.wu.data.modelFieldExt.ChoiceModelField;
import com.sesame.wu.entity.AlipayUser;
import com.sesame.wu.entity.CustomOption;
import com.sesame.wu.entity.FarmOrnaments;
import com.sesame.wu.model.base.TaskAlternative;
import com.sesame.wu.model.base.TaskCommon;
import com.sesame.wu.model.extensions.ExtensionsHandle;
import com.sesame.wu.model.normal.answerAI.AnswerAI;
import com.sesame.wu.rpc.intervallimit.RpcIntervalLimit;
import com.sesame.wu.util.*;
import com.sesame.wu.util.idMap.FarmOrnamentsIdMap;
import com.sesame.wu.util.idMap.UserIdMap;

import java.util.*;
import java.util.concurrent.TimeUnit;

public class AntFarm extends ModelTask {

    /** 日志里的模块名：check() 与 run() 入口共用，避免两处叫法不一致 */
    private static final String MODULE_NAME = "蚂蚁庄园";
    private static final String TAG = AntFarm.class.getSimpleName();

    /** 亲密家庭成员上限，满员后不再提交分享邀请 */
    private static final int FAMILY_MEMBER_LIMIT = 6;

    /**
     * 公益捐蛋当日标记：当天已经捐过一次公益蛋。只归「每日捐蛋」自己用。
     * <p>持久化 key，**不能改名**。
     */
    private static final String FLAG_CHARITY_DONATION_DONE = "farm::donation";

    /**
     * S2 捐蛋「今日已捐成」标记：只归「爱心鸡结号 | 自动捐蛋」自己用。
     * <p>持久化 key，**不能改名**。
     */
    private static final String FLAG_COMPETITION_DONATED_TODAY = "antFarm::competitionDonatedToday";

    /**
     * S2 捐蛋「今日已放弃」标记：只在服务端明确回绝（活动不可用 / 参数非法 / 业务限制）时落下，
     * 表示当天不再尝试。**可重试的失败不落这个标记**。
     * <p>持久化 key，**不能改名**。
     */
    private static final String FLAG_COMPETITION_DONATE_TRIED = "antFarm::competitionDonateTried";

    /**
     * 小鸡乐园「刷任务」当日跳过标记：上报后服务端未刷新出新的宝箱次数时当天不再刷，
     * 避免每轮运行都重发一次任务上报。持久化 key，**不能改名**。
     */
    private static final String FLAG_GAME_DRAW_TASK_SKIP = "antFarm::gameDrawTaskSkip";

    /**
     * 雇佣 NPC：当天已处理过的 NPC 标记前缀（后接枚举名）。
     * <p>为什么按天标记：自家农场同时只能有一只 NPC，每轮都先遣返再重雇既费饲料也会撞「数量超限」；
     * 打过标记说明这只今天的任务已经拉过、奖励已经领过，本轮不必再换雇。持久化 key，**不能改名**。
     */
    private static final String FLAG_HIRE_NPC_DONE = "antFarm::hireNpcDone::";

    /** 投喂被服务端拒绝的「饲料槽已满」结果码（按码判据，不认文案） */
    private static final String CODE_FEED_TROUGH_FULL = "331";

    /**
     * 小鸡乐园单次对局的轮次上限。
     * <p>为什么需要：{@code remainingGameCount} 由服务端下发，只要它恒回正值，{@link #recordFarmGame}
     * 的 do-while 就会每 2s 无限重刷一遍；正常对局次数远小于此值，故加个硬上限兜底。
     */
    private static final int MAX_GAME_ROUNDS = 20;
    /** 排行榜翻页上限：服务端恒回 hasNext=true 且列表为空时原实现会原地打转 */
    private static final int MAX_RANKING_PAGE = 50;
    /** 开宝箱轮数上限：服务端恒回同一个 quotaCanUse 时原实现会无限开箱 */
    private static final int MAX_DRAW_AWARD_ROUNDS = 50;
    /** 字符串字段转 JSON：空串/非法 JSON 返回 null，调用方据此跳过当前条目，不再抛异常打断整轮 */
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

    /**
     * 本轮投喂时服务端回了「饲料槽已满」(结果码见 {@link #CODE_FEED_TROUGH_FULL})：本轮不再投喂；
     * 槽满后每 10 秒级的重试只是白打接口，每轮开头重置（见 run()）。
     */
    private boolean feedTroughFullThisRun = false;

    /**
     * S2 捐蛋失败退避时长：命中「可重试」失败后，至少隔这么久才会再发一次请求。
     * <p>它比默认「执行间隔(分钟)」= 50 分钟短，所以默认配置下等价于「每轮都重试」；
     * 只有把执行间隔调到 10 分钟以下时，这个退避才会真正起作用（防止轰炸接口）。
     */
    private static final long COMPETITION_RETRY_BACKOFF_MS = 10 * 60 * 1000L;

    /**
     * S2 失败结果码：命中即判定「当天不再重试」（活动不可用 / 参数非法 / 业务限制 / 不支持 rpc）。
     * <p>其余失败（尤其 102 服务端繁忙、网络异常、响应里取不到码）一律按可重试处理 ——
     * 宁可多试一次，也不要因为一次抖动就把当天的爱心值机会丢掉。
     */
    private static final Set<String> COMPETITION_NO_RETRY_CODES = new HashSet<>(Arrays.asList(
            "DONATION_COMPETITION01", "DONATION_COMPETITION02",
            "400000040",
            "20020012", "TASK_ID_INVALID", "ILLEGAL_ARGUMENT", "PROMISE_TEMPLATE_NOT_EXIST",
            "331", "1009", "DRAW_MACHINE07", "CAMP_TRIGGER_ERROR"));

    /**
     * 当日已捐出的爱心蛋总数（<b>公益 + 爱心鸡结号 合计</b>）。
     * <p>供「每日捐蛋 | 总量上限」使用：两处捐蛋都记这一份账，谁先捐谁先占额度。
     * <p>走 Status 的当日整型标记，随 status.json 每日重置自动清零。持久化 key，**不能改名**。
     */
    private static final String FLAG_DONATION_TOTAL_TODAY = "antFarm::donationTotalToday";

    private String ownerFarmId;
    private String ownerUserId;
    private String ownerGroupId;
    private Animal[] animals;
    private Animal ownerAnimal = new Animal();
    private int foodStock;
    private int foodStockLimit;
    private String rewardProductNum;
    private RewardFriend[] rewardList;
    private double benevolenceScore;
    private double harvestBenevolenceScore;
    private int unReceiveTaskAward = 0;
    private double finalScore = 0d;
    private int foodInTrough = 0;

    private FarmTool[] farmTools;

    @Override
    public String getName() {
        return "庄园";
    }

    @Override
    public ModelGroup getGroup() {
        return ModelGroup.FARM;
    }

    private BooleanModelField AutoAntFarmDoFarmTaskList;
    private SelectModelField AntFarmDoFarmTaskList;
    private StringModelField sleepTime;
    private IntegerModelField sleepMinutes;
    private BooleanModelField enableSleep;      // 小鸡睡觉开关
    private BooleanModelField feedAnimal;
    private BooleanModelField rewardFriend;
    private ChoiceModelField sendBackAnimalWay;
    private ChoiceModelField sendBackAnimalType;
    private SelectModelField sendBackAnimalList;
    private ChoiceModelField recallAnimalType;
    private BooleanModelField receiveFarmToolReward;
    private BooleanModelField recordFarmGame;
    private ListModelField.ListJoinCommaToStringModelField farmGameTime;
    private BooleanModelField gameCenterBuyMallItem;
    private SelectAndCountModelField gameCenterBuyMallItemList;
    private BooleanModelField kitchen;
    private BooleanModelField useSpecialFood;
    @Getter
    private IntegerModelField useSpecialFoodCountLimit;
    private BooleanModelField useNewEggTool;
    private BooleanModelField harvestProduce;
    private ChoiceModelField donationType;
    private IntegerModelField donationAmount;
    private IntegerModelField donationTotalLimit;             // 每日捐蛋 | 总量上限(0不限)
    private BooleanModelField receiveFarmTaskAward;
    private BooleanModelField useAccelerateTool;
    private SelectModelField useAccelerateToolOptions;
    private BooleanModelField feedFriendAnimal;
    private SelectAndCountModelField feedFriendAnimalList;
    private ChoiceModelField notifyFriendType;
    private SelectModelField notifyFriendList;
    private BooleanModelField acceptGift;
    private SelectAndCountModelField visitFriendList;
    private BooleanModelField chickenDiary;
    private BooleanModelField drawMachine;
    private BooleanModelField AutoAntFarmDrawMachineTaskList;
    private SelectModelField AntFarmDrawMachineTaskList;
    private BooleanModelField IPexchangeBenefit;
    private BooleanModelField ornamentsDressUp;
    private SelectModelField ornamentsDressUpList;
    private IntegerModelField ornamentsDressUpDays;
    /** 雇佣小鸡总开关：关掉时好友雇佣与 NPC 雇佣一起不执行（M 的同名开关，默认见 getFields 注释） */
    private BooleanModelField hireAnimalEnable;
    private ChoiceModelField hireAnimalType;
    private SelectModelField hireAnimalList;
    /** 雇佣小鸡 | NPC 选项：勾哪只就当天雇哪只并做它的任务 */
    private SelectModelField hireNpcList;
    private BooleanModelField drawGameCenterAward;
    private BooleanModelField competition;                    // 爱心鸡结号(S2) | 开启
    private BooleanModelField competitionReceiveTask;          // 爱心鸡结号 | 领取奖励
    private BooleanModelField competitionDonate;               // 爱心鸡结号 | 自动捐蛋
    private IntegerModelField competitionDonateAmount;         // 爱心鸡结号 | 自动捐蛋数量
    private BooleanModelField competitionStealRank;            // 爱心鸡结号 | 偷榜
    private IntegerModelField competitionStealMinutes;         // 爱心鸡结号 | 偷榜提前分钟数
    private IntegerModelField competitionStealLimit;           // 爱心鸡结号 | 偷榜捐献上限(0不限)
    /** S2 可重试失败的退避截止时间（内存态；进程重启即清零＝立刻重试，无副作用） */
    private long competitionRetryAt = 0L;
    /**
     * 本轮是否已被服务端限流（领奖返回 102）。
     * 命中后本轮不再继续领其余饲料任务：服务端对领奖的 102 是临时性的，
     * 一轮里连着刷 3 次只是白刷（每轮开头重置，见 {@link #run()}）。
     */
    private boolean farmTaskAwardBusy = false;
    private BooleanModelField useBigEaterTool;
    private BooleanModelField useFullRewardTool;         // 道具满时自动使用一次后领奖
    //private ChoiceModelField getFeedType;
    private SelectModelField getFeedList;
    private BooleanModelField family;
    private SelectModelField familyOptions;
    private SelectModelField notInviteList; // 新增：不邀请列表
    private ChoiceModelField familyShareMode;  // 好友分享动作：选中邀请/选中不邀请
    private BooleanModelField leyuanDailyTask;  // 小鸡乐园任务（服务端任务列表驱动）

    @Override
    public ModelFields getFields() {
        ModelFields modelFields = new ModelFields();
        modelFields.addField(receiveFarmTaskAward = new BooleanModelField("receiveFarmTaskAward", "饲料任务及奖励", false));
        modelFields.addField(AutoAntFarmDoFarmTaskList = new BooleanModelField("AutoAntFarmDoFarmTaskList", "庄园饲料 | 自动黑白名单", true));
        modelFields.addField(AntFarmDoFarmTaskList = new SelectModelField("AntFarmDoFarmTaskList", "庄园饲料 | 黑名单列表", new LinkedHashSet<>(), AlipayAntFarmDoFarmTaskList::getList));
        modelFields.addField(useNewEggTool = new BooleanModelField("useNewEggTool", "新蛋卡 | 使用", false));
        modelFields.addField(useAccelerateTool = new BooleanModelField("useAccelerateTool", "加速卡 | 使用", false));
        modelFields.addField(useAccelerateToolOptions = new SelectModelField("useAccelerateToolOptions", "加速卡 | 选项", new LinkedHashSet<>(), CustomOption::getUseAccelerateToolOptions));
        modelFields.addField(useBigEaterTool = new BooleanModelField("useBigEaterTool", "加饭卡 | 使用", false));
        modelFields.addField(useFullRewardTool = new BooleanModelField("useFullRewardTool", "道具满时自动使用一次后领奖", false));
        modelFields.addField(useSpecialFood = new BooleanModelField("useSpecialFood", "特殊食品 | 使用", false));
        modelFields.addField(useSpecialFoodCountLimit = new IntegerModelField("useSpecialFoodCountLimit", "特殊食品 | " + "使用上限(无限:0)", 0));
        modelFields.addField(rewardFriend = new BooleanModelField("rewardFriend", "打赏好友", false));
        modelFields.addField(recallAnimalType = new ChoiceModelField("recallAnimalType", "召回小鸡", RecallAnimalType.ALWAYS, RecallAnimalType.nickNames));
        modelFields.addField(feedAnimal = new BooleanModelField("feedAnimal", "投喂小鸡", false));
        modelFields.addField(feedFriendAnimal = new BooleanModelField("feedFriendAnimal", "帮喂小鸡 | 开启", true));
        modelFields.addField(feedFriendAnimalList = new SelectAndCountModelField("feedFriendAnimalList", "帮喂小鸡 | " + "好友列表", new LinkedHashMap<>(), AlipayUser::getList, "请填写帮喂次数(每日)"));
        // 雇佣小鸡总开关默认开：它管的是「已有的好友雇佣」+ 新加的 NPC 雇佣，
        // 默认关会把升级前就在用的好友雇佣静默停掉；NPC 列表默认空，等于不启用新功能
        modelFields.addField(hireAnimalEnable = new BooleanModelField("hireAnimal", "雇佣小鸡 | 开关", true));
        modelFields.addField(hireAnimalType = new ChoiceModelField("hireAnimalType", "雇佣小鸡 | 动作", HireAnimalType.NONE, HireAnimalType.nickNames));
        modelFields.addField(hireAnimalList = new SelectModelField("hireAnimalList", "雇佣小鸡 | 好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        // 注：Sesame-Wu 的 ModelField 没有 M 的 setDependsOn（条件显示），这里只能平铺，
        // 由 run() 里的总开关判断实际是否执行
        modelFields.addField(hireNpcList = new SelectModelField("hireNpcList", "雇佣小鸡 | NPC选项", new LinkedHashSet<>(), CustomOption::getAntFarmHireNpcOptions));
        modelFields.addField(sendBackAnimalWay = new ChoiceModelField("sendBackAnimalWay", "遣返小鸡 | 方式", SendBackAnimalWay.NORMAL, SendBackAnimalWay.nickNames));
        modelFields.addField(sendBackAnimalType = new ChoiceModelField("sendBackAnimalType", "遣返小鸡 | 动作", SendBackAnimalType.NONE, SendBackAnimalType.nickNames));
        modelFields.addField(sendBackAnimalList = new SelectModelField("sendFriendList", "遣返小鸡 | 好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(notifyFriendType = new ChoiceModelField("notifyFriendType", "通知赶鸡 | 动作", NotifyFriendType.NONE, NotifyFriendType.nickNames));
        modelFields.addField(notifyFriendList = new SelectModelField("notifyFriendList", "通知赶鸡 | 好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(ornamentsDressUp = new BooleanModelField("ornamentsDressUp", "装扮焕新 | 开启", false));
        modelFields.addField(ornamentsDressUpList = new SelectModelField("ornamentsDressUpList", "装扮焕新 | 套装列表", new LinkedHashSet<>(), FarmOrnaments::getList));
        modelFields.addField(ornamentsDressUpDays = new IntegerModelField("ornamentsDressUpDays", "装扮焕新 | 焕新频率(天)", 7));
        modelFields.addField(drawMachine = new BooleanModelField("drawMachine", "装扮抽抽乐", false));
        modelFields.addField(AutoAntFarmDrawMachineTaskList = new BooleanModelField("AutoAntFarmDrawMachineTaskList", "抽抽乐 | 自动黑白名单", true));
        modelFields.addField(AntFarmDrawMachineTaskList = new SelectModelField("AntFarmDrawMachineTaskList", "抽抽乐 | 黑名单列表", new LinkedHashSet<>(), AlipayAntFarmDrawMachineTaskList::getList));
        modelFields.addField(IPexchangeBenefit = new BooleanModelField("IPexchangeBenefit", "抽抽乐兑换 | 开启", false));
        modelFields.addField(donationType = new ChoiceModelField("donationType", "每日捐蛋 | 方式", DonationType.ZERO, DonationType.nickNames));
        modelFields.addField(donationAmount = new IntegerModelField("donationAmount", "每日捐蛋 | 倍数(每项)", 1));
        modelFields.addField(donationTotalLimit = new IntegerModelField("donationTotalLimit", "每日捐蛋 | 总量上限(0不限)", 0, 0, 10000));
        modelFields.addField(competition = new BooleanModelField("competition", "爱心鸡结号 | 开启", false));
        modelFields.addField(competitionReceiveTask = new BooleanModelField("competitionReceiveTask", "爱心鸡结号 | 领取奖励", false));
        modelFields.addField(competitionDonate = new BooleanModelField("competitionDonate", "爱心鸡结号 | 自动捐蛋", false));
        modelFields.addField(competitionDonateAmount = new IntegerModelField("competitionDonateAmount", "爱心鸡结号 | 自动捐蛋数量", 5, 0, 1000));
        modelFields.addField(competitionStealRank = new BooleanModelField("competitionStealRank", "爱心鸡结号 | 偷榜", false));
        modelFields.addField(competitionStealMinutes = new IntegerModelField("competitionStealMinutes", "爱心鸡结号 | 偷榜提前分钟数", 30, 0, 240));
        modelFields.addField(competitionStealLimit = new IntegerModelField("competitionStealLimit", "爱心鸡结号 | 偷榜捐献上限(0不限)", 0, 0, 1000));
        modelFields.addField(family = new BooleanModelField("family", "亲密家庭 | 开启", false));
        modelFields.addField(familyOptions = new SelectModelField("familyOptions", "亲密家庭 | 选项", new LinkedHashSet<>(), CustomOption::getAntFarmFamilyOptions));
        modelFields.addField(notInviteList = new SelectModelField("notInviteList", "亲密家庭 | 好友分享名单", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(familyShareMode = new ChoiceModelField("familyShareMode", "亲密家庭 | 好友分享动作", FamilyShareMode.INVITE_SELECTED, FamilyShareMode.nickNames));
        modelFields.addField(enableSleep = new BooleanModelField("enableSleep", "小鸡睡觉 | 允许睡觉", false));
        modelFields.addField(sleepTime = new StringModelField("sleepTime", "小鸡睡觉 | 时间", "2001"));
        modelFields.addField(sleepMinutes = new IntegerModelField("sleepMinutes", "小鸡睡觉 | 时长(分钟)", 10 * 59, 1, 10 * 60));
        modelFields.addField(recordFarmGame = new BooleanModelField("recordFarmGame", "小鸡乐园 | 游戏改分(星星球、登山赛、飞行赛、揍小鸡)", false));
        List<String> farmGameTimeList = new ArrayList<>();
        farmGameTimeList.add("2200-2400");
        modelFields.addField(farmGameTime = new ListModelField.ListJoinCommaToStringModelField("farmGameTime", "小鸡乐园 " + "| 游戏时间(范围)", farmGameTimeList));
        modelFields.addField(drawGameCenterAward = new BooleanModelField("drawGameCenterAward", "小鸡乐园 | 游戏宝箱", false));
        modelFields.addField(leyuanDailyTask = new BooleanModelField("leyuanDailyTask", "小鸡乐园 | 乐园任务领奖", false));
        modelFields.addField(gameCenterBuyMallItem = new BooleanModelField("gameCenterBuyMallItem", "小鸡乐园 | 乐园集市", false));
        modelFields.addField(gameCenterBuyMallItemList = new SelectAndCountModelField("gameCenterBuyMallItemList", "小鸡乐园 | 兑奖", new LinkedHashMap<>(), GameCenterMallItem::getList, "请填写兑奖次数(每日)"));
        modelFields.addField(kitchen = new BooleanModelField("kitchen", "小鸡厨房", false));
        modelFields.addField(chickenDiary = new BooleanModelField("chickenDiary", "小鸡日记", false));
        modelFields.addField(harvestProduce = new BooleanModelField("harvestProduce", "收取爱心鸡蛋", false));
        modelFields.addField(receiveFarmToolReward = new BooleanModelField("receiveFarmToolReward", "收取道具奖励", false));
        //modelFields.addField(getFeedType = new ChoiceModelField("getFeedType", "一起拿饲料 | 动作", GetFeedType.NONE, GetFeedType.nickNames));
        //modelFields.addField(getFeedList = new SelectModelField("getFeedList", "一起拿饲料 | 好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(acceptGift = new BooleanModelField("acceptGift", "收麦子", false));
        modelFields.addField(visitFriendList = new SelectAndCountModelField("visitFriendList", "送麦子 | 好友列表", new LinkedHashMap<>(), AlipayUser::getList, "请填写赠送次数(每日)"));
        return modelFields;
    }

    @Override
    public void boot(ClassLoader classLoader) {
        super.boot(classLoader);
        RpcIntervalLimit.addIntervalLimit("com.alipay.antfarm.enterFarm", 2000);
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
            farmTaskAwardBusy = false;
            feedTroughFullThisRun = false;
            if (enterFarm() == null) {
                return;
            }

            //初始任务列表
            if (!Status.hasFlagToday("BlackList::initAntFarm")) {
                initAntFarmTaskListMap(AutoAntFarmDoFarmTaskList.getValue(), AutoAntFarmDrawMachineTaskList.getValue(), drawMachine.getValue());
                Status.flagToday("BlackList::initAntFarm");
            }

            if (rewardFriend.getValue()) {
                rewardFriend();
            }

            if (sendBackAnimalType.getValue() != SendBackAnimalType.NONE) {
                sendBackAnimal();
            }

            if (!AnimalInteractStatus.HOME.name().equals(ownerAnimal.animalInteractStatus)) {
                if ("ORCHARD".equals(ownerAnimal.locationType)) {
                    Log.farm("庄园通知📣[你家的小鸡给拉去除草了！]");
                    JSONObject joRecallAnimal = new JSONObject(AntFarmRpcCall.orchardRecallAnimal(ownerAnimal.animalId, ownerAnimal.currentFarmMasterUserId));
                    int manureCount = joRecallAnimal.optInt("manureCount", 0);
                    Log.farm("召回小鸡📣收获[" + manureCount + "g肥料]");
                } else {
                    syncAnimalStatusAtOtherFarm(ownerAnimal.currentFarmId);
                    boolean guest = false;
                    // 服务端可能下发枚举外的新状态：安全解析，未知值只记一条日志，
                    // 不能让整轮任务（含后面的自动喂食）被异常带走
                    SubAnimalType subAnimalType = null;
                    try {
                        subAnimalType = SubAnimalType.valueOf(ownerAnimal.subAnimalType);
                    } catch (Throwable ignored) {
                    }
                    if (subAnimalType == null) {
                        Log.record("小鸡不在庄园" + " " + ownerAnimal.subAnimalType);
                    } else {
                        switch (subAnimalType) {
                            case GUEST:
                                guest = true;
                                Log.record("小鸡到好友家去做客了");
                                break;
                            case NORMAL:
                                Log.record("小鸡太饿，离家出走了");
                                break;
                            case PIRATE:
                                Log.record("小鸡外出探险了");
                                break;
                            case WORK:
                                Log.record("小鸡出去工作啦");
                                break;
                        }
                    }

                    boolean hungry = false;
                    String userName = UserIdMap.getMaskName(AntFarmRpcCall.farmId2UserId(ownerAnimal.currentFarmId));
                    AnimalFeedStatus feedStatus = null;
                    try {
                        feedStatus = AnimalFeedStatus.valueOf(ownerAnimal.animalFeedStatus);
                    } catch (Throwable ignored) {
                    }
                    if (feedStatus == AnimalFeedStatus.HUNGRY) {
                        hungry = true;
                        Log.record("小鸡在[" + userName + "]的庄园里挨饿");
                    } else if (feedStatus == AnimalFeedStatus.EATING) {
                        Log.record("小鸡在[" + userName + "]的庄园里吃得津津有味");
                    } else if (feedStatus == null) {
                        Log.record("小鸡状态未知" + " " + ownerAnimal.animalFeedStatus);
                    }

                    boolean recall = false;
                    switch ((int) recallAnimalType.getValue()) {
                        case RecallAnimalType.ALWAYS:
                            recall = true;
                            break;
                        case RecallAnimalType.WHEN_THIEF:
                            recall = !guest;
                            break;
                        case RecallAnimalType.WHEN_HUNGRY:
                            recall = hungry;
                            break;
                    }
                    if (recall) {
                        recallAnimal(ownerAnimal.animalId, ownerAnimal.currentFarmId, ownerFarmId, userName);
                        syncAnimalStatus(ownerFarmId);
                        // 召回是异步生效的：立刻 sync 可能还读到「在别家」，隔几秒补一次，免得本轮漏喂
                        if (!AnimalInteractStatus.HOME.name().equals(ownerAnimal.animalInteractStatus)) {
                            TimeUtil.sleep(3000);
                            syncAnimalStatus(ownerFarmId);
                        }
                    }
                }
            }

            if (receiveFarmToolReward.getValue()) {
                listFarmTool();
                receiveToolTaskReward();
            }

            if (recordFarmGame.getValue()) {
                long currentTimeMillis = System.currentTimeMillis();
                for (String time : farmGameTime.getValue()) {
                    if (TimeUtil.checkInTimeRange(currentTimeMillis, time)) {
                        recordFarmGame(GameType.starGame);
                        recordFarmGame(GameType.jumpGame);
                        recordFarmGame(GameType.flyGame);
                        recordFarmGame(GameType.hitGame);
                        break;
                    }
                }
            }

            if (gameCenterBuyMallItem.getValue()) {
                gameCenterBuyMallItem();
            }

            // 小鸡乐园任务（服务端任务列表驱动，独立于乐园集市）
            if (leyuanDailyTask.getValue()) {
                queryOptionalPlay();
            }

            if (kitchen.getValue()) {
                collectDailyFoodMaterial(ownerUserId);
                collectDailyLimitedFoodMaterial();
                // 新增：判断小鸡是否在睡觉，如果在睡觉则跳过厨房操作
                if (AnimalFeedStatus.SLEEPY.name().equals(ownerAnimal.animalFeedStatus)) {
                    Log.record("小鸡正在睡觉🛌，跳过小鸡厨房👨🏻‍🍳制作");
                } else {
                    cook(ownerUserId);
                }
            }

            if (chickenDiary.getValue()) {
                queryChickenDiary("");
                queryChickenDiaryList();
            }

            if (useNewEggTool.getValue()) {
                useFarmTool(ownerFarmId, ToolType.NEWEGGTOOL);
                syncAnimalStatus(ownerFarmId);
            }

            if (harvestProduce.getValue() && benevolenceScore >= 1) {
                Log.record("有可收取的爱心鸡蛋");
                harvestProduce(ownerFarmId);
            }

            // 公益捐蛋与爱心鸡结号(S2)捐蛋是两件独立的事，各跑各的、互不回退：
            //   · 公益按「每日捐蛋 | 方式/倍数」执行 —— 它同时是每天「爱心捐赠」饲料任务的完成条件，
            //     所以每天都跑一次，保证这个任务不被 S2 挤掉；
            //   · S2 按「爱心鸡结号 | 自动捐蛋」执行，失败自己退避重试，不影响公益。
            // 顺序上公益先跑：蛋紧张时优先保证每日捐蛋任务。
            if (donationType.getValue() != DonationType.ZERO) {
                donation();
            }

            if (competition.getValue()) {
                competition();
            }

            if (receiveFarmTaskAward.getValue()) {
                listFarmTask(TaskStatus.TODO);
                listFarmTask(TaskStatus.FINISHED);
            }

            if (AnimalInteractStatus.HOME.name().equals(ownerAnimal.animalInteractStatus)) {
                if (AnimalFeedStatus.HUNGRY.name().equals(ownerAnimal.animalFeedStatus)) {
                    Log.record("小鸡在挨饿");
                    if (feedAnimal.getValue()) {
                        feedAnimal(ownerFarmId);
                    }
                } else if (AnimalFeedStatus.EATING.name().equals(ownerAnimal.animalFeedStatus)) {
                    if (useAccelerateTool.getValue()) {
                        useAccelerateTool();
                        TimeUtil.sleep(1000);
                    }
                    //使用加饭卡
                    if (useBigEaterTool.getValue()) {
                        useFarmTool(ownerFarmId, AntFarm.ToolType.BIG_EATER_TOOL);
                    }
                    if (feedAnimal.getValue()) {
                        autoFeedAnimal();
                        TimeUtil.sleep(1000);
                    }
                }

                checkUnReceiveTaskAward();
            }

            // 小鸡换装
            if (ornamentsDressUp.getValue()) {
                ornamentsDressUp();
            }

            // 到访小鸡送礼
            visitAnimal();

            // 送麦子
            visitFriend();

            // 帮好友喂鸡
            if (feedFriendAnimal.getValue()) {
                feedFriend();
            }

            // 通知好友赶鸡
            if (notifyFriendType.getValue() != NotifyFriendType.NONE) {
                notifyFriend();
            }

            // 抽抽乐
            if (drawMachine.getValue()) {
                drawMachineGroups();

            }

            // 雇佣小鸡：总开关同时管好友与 NPC。
            // 顺序必须先好友再 NPC —— 好友雇佣会按「可雇佣位 = 3 - animals.length」算名额，
            // NPC 也是 animals 里的一员，先雇 NPC 会白白占掉一个好友名额
            if (hireAnimalEnable.getValue()) {
                if (hireAnimalType.getValue() != HireAnimalType.NONE) {
                    hireAnimal();
                }
                hireNpc();
            }
            
            /*  注释掉有问题的代码
             if (getFeedType.getValue() != GetFeedType.NONE) {
                letsGetChickenFeedTogether();
            }*/

            if (family.getValue()) {
                family();
            }

            // 亲密家庭请客与特殊食品都会消耗美食：先让家庭请客完成，再用剩余美食
            if (useSpecialFood.getValue()) {
                useSpecialFood();
            }

            // 开宝箱
            if (drawGameCenterAward.getValue()) {
                drawGameCenterAward();
            }

            // 小鸡睡觉&起床
            animalSleepAndWake();

        } catch (Throwable t) {
            Log.i(TAG, "AntFarm.start.run err:");
            Log.printStackTrace(TAG, t);
        }
    }

    public static void initAntFarmTaskListMap(boolean AutoAntFarmDoFarmTaskList, boolean AutoAntFarmDrawMachineTaskList, boolean drawMachine) {
        try {
            //初始化AntFarmDoFarmTaskListMap
            AntFarmDoFarmTaskListMap.load();
            // 预置黑名单集中登记在 TaskBlacklist（含每条目的取舍理由）
            Set<String> blackList = TaskBlacklist.presetBlackList("AntFarm", "AntFarmDoFarmTaskList");
            Set<String> whiteList = new HashSet<>();// 从黑名单中移除该任务
            //whiteList.add("逛一逛树");
            for (String task : blackList) {
                AntFarmDoFarmTaskListMap.add(task, task);
            }

            JSONObject jo = new JSONObject(AntFarmRpcCall.listFarmTask());
            if (MessageUtil.checkMemo(TAG, jo)) {
                JSONArray ja = jo.optJSONArray("farmTaskList");
                if (ja == null) {
                    return;
                }
                for (int i = 0; i < ja.length(); i++) {
                    jo = ja.optJSONObject(i);
                    if (jo == null) {
                        continue;
                    }
                    String title = jo.optString("title", "");
                    // 缺标题的任务无法与黑名单/开关匹配，空字符串会把配置写脏
                    if (!title.isEmpty()) {
                        AntFarmDoFarmTaskListMap.add(title, title);
                    }
                }
            }
            //保存任务到配置文件
            AntFarmDoFarmTaskListMap.save();
            Log.record("同步任务🉑庄园饲料任务列表");

            //自动按模块初始化设定调整黑名单和白名单
            if (AutoAntFarmDoFarmTaskList) {
                // 初始化黑白名单（使用集合统一操作）
                ConfigV2 config = ConfigV2.INSTANCE;
                ModelFields AntFarm = config.getModelFieldsMap().get("AntFarm");
                SelectModelField AntFarmDoFarmTaskList = (SelectModelField) AntFarm.get("AntFarmDoFarmTaskList");
                if (AntFarmDoFarmTaskList == null) {
                    return;
                }
                // 2. 批量添加黑名单任务（确保存在）
                Set<String> currentValues = AntFarmDoFarmTaskList.getValue();//该处直接返回列表地址
                if (currentValues != null) {
                    for (String task : blackList) {
                        if (!currentValues.contains(task)) {
                            AntFarmDoFarmTaskList.add(task, 0);
                        }
                    }
                }
                currentValues = AntFarmDoFarmTaskList.getValue();//该处直接返回列表地址
                if (currentValues != null) {

                    MessageUtil.registerTaskWhiteList("AntFarmDoFarmTaskList", whiteList);
                }
                // 4. 保存配置
                if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                    Log.record("黑白名单🈲庄园饲料任务自动设置: " + AntFarmDoFarmTaskList.getValue());
                } else {
                    Log.record("庄园饲料任务黑白名单设置失败");
                }
            }

            //初始化AntFarmDrawMachineTaskListMap
            AntFarmDrawMachineTaskListMap.load();
            // 预置黑名单集中登记在 TaskBlacklist。
            // 原「消耗饲料换机会」及 5 条游戏/开宝箱类已释放（服务端不校验真参与，一发即 success）
            blackList = TaskBlacklist.presetBlackList("AntFarm", "AntFarmDrawMachineTaskList");

            whiteList = new HashSet<>();// 从黑名单中移除该任务
            //whiteList.add("逛一逛树");
            for (String task : blackList) {
                AntFarmDrawMachineTaskListMap.add(task, task);
            }

            if (drawMachine) {
                jo = new JSONObject(AntFarmRpcCall.queryLoveCabin(UserIdMap.getCurrentUid()));
                if (MessageUtil.checkMemo(TAG, jo)) {
                    jo = new JSONObject(AntFarmRpcCall.listFarmDrawTask("ANTFARM_DAILY_DRAW_TASK"));
                    if (MessageUtil.checkMemo(TAG, jo)) {
                        JSONArray farmTaskList = jo.optJSONArray("farmTaskList");
                        if (farmTaskList == null) {
                            return;
                        }
                        for (int i = 0; i < farmTaskList.length(); i++) {
                            jo = farmTaskList.optJSONObject(i);
                            if (jo == null) {
                                continue;
                            }
                            String title = jo.optString("title", "");
                            if (!title.isEmpty()) {
                                AntFarmDrawMachineTaskListMap.add(title, title);
                            }
                        }
                        JSONObject queryDrawMachineActivityjo = new JSONObject(AntFarmRpcCall.queryDrawMachineActivity("ipDrawMachine", "dailyDrawMachine"));
                        if (MessageUtil.checkMemo(TAG, queryDrawMachineActivityjo)) {
                            if (queryDrawMachineActivityjo.has("otherDrawMachineActivityIds")) {
                                // has() 只能证明 key 存在，值为 null/类型不符时裸 get 仍会抛异常，
                                // 一抛就把整个抽奖任务清单同步中断，后面所有任务都登记不上
                                JSONArray otherActivityIds = queryDrawMachineActivityjo.optJSONArray("otherDrawMachineActivityIds");
                                if (otherActivityIds != null && otherActivityIds.length() > 0) {
                                    jo = new JSONObject(AntFarmRpcCall.listFarmDrawTask("ANTFARM_IP_DRAW_TASK"));
                                    if (MessageUtil.checkMemo(TAG, jo)) {
                                        farmTaskList = jo.optJSONArray("farmTaskList");
                                        if (farmTaskList == null) {
                                            return;
                                        }
                                        for (int i = 0; i < farmTaskList.length(); i++) {
                                            jo = farmTaskList.optJSONObject(i);
                                            if (jo == null) {
                                                continue;
                                            }
                                            String title = jo.optString("title", "");
                                            if (!title.isEmpty()) {
                                                AntFarmDrawMachineTaskListMap.add(title, title);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                //保存任务到配置文件
                AntFarmDrawMachineTaskListMap.save();
                Log.record("同步任务🉑庄园装扮抽抽乐任务列表");

                //自动按模块初始化设定调整黑名单和白名单
                if (AutoAntFarmDrawMachineTaskList) {
                    // 初始化黑白名单（使用集合统一操作）
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields AntFarm = config.getModelFieldsMap().get("AntFarm");
                    SelectModelField AntFarmDrawMachineTaskList = (SelectModelField) AntFarm.get("AntFarmDrawMachineTaskList");
                    if (AntFarmDrawMachineTaskList == null) {
                        return;
                    }
                    Set<String> currentValues = AntFarmDrawMachineTaskList.getValue();//该处直接返回列表地址
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                AntFarmDrawMachineTaskList.add(task, 0);
                            }
                        }
                        MessageUtil.registerTaskWhiteList("AntFarmDrawMachineTaskList", whiteList);
                    }
                    // 4. 保存配置
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲庄园装扮抽抽乐任务自动设置: " + AntFarmDrawMachineTaskList.getValue());
                    } else {
                        Log.record("庄园装扮抽抽乐任务黑白名单设置失败");
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "initAntFarmTaskListMap err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void animalSleepAndWake() {
        if (!enableSleep.getValue()) {
            Log.record("小鸡睡觉开关已关闭，跳过睡觉逻辑");
            return;
        }
        String sleepTimeStr = sleepTime.getValue();
        if ("-1".equals(sleepTimeStr)) {
            return;
        }
        animalWakeUpNow();
        Calendar animalSleepTimeCalendar = TimeUtil.getTodayCalendarByTimeStr(sleepTimeStr);
        if (animalSleepTimeCalendar == null) {
            return;
        }
        Integer sleepMinutesInt = sleepMinutes.getValue();
        Calendar animalWakeUpTimeCalendar = (Calendar) animalSleepTimeCalendar.clone();
        animalWakeUpTimeCalendar.add(Calendar.MINUTE, sleepMinutesInt);
        long animalSleepTime = animalSleepTimeCalendar.getTimeInMillis();
        long animalWakeUpTime = animalWakeUpTimeCalendar.getTimeInMillis();
        if (animalSleepTime > animalWakeUpTime) {
            Log.record("小鸡睡觉设置有误，请重新设置");
            return;
        }
        Calendar now = TimeUtil.getNow();
        boolean afterSleepTime = now.compareTo(animalSleepTimeCalendar) > 0;
        boolean afterWakeUpTime = now.compareTo(animalWakeUpTimeCalendar) > 0;
        if (afterSleepTime && afterWakeUpTime) {
            // 睡觉时间后
            if (hasSleepToday()) {
                return;
            }
            Log.record("已错过小鸡今日睡觉时间");
            return;
        }
        if (afterSleepTime) {
            // 睡觉时间内
            if (!hasSleepToday()) {
                animalSleepNow();
            }
            animalWakeUpTime(animalWakeUpTime);
            return;
        }
        // 睡觉时间前
        animalWakeUpTimeCalendar.add(Calendar.HOUR_OF_DAY, -24);
        if (now.compareTo(animalWakeUpTimeCalendar) <= 0) {
            animalWakeUpTime(animalWakeUpTimeCalendar.getTimeInMillis());
        }
        animalSleepTime(animalSleepTime);
        animalWakeUpTime(animalWakeUpTime);
    }

    private JSONObject enterFarm() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterFarm("", UserIdMap.getCurrentUid()));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return null;
            }
            JSONObject globalConfig = jo.optJSONObject("dynamicGlobalConfig");
            rewardProductNum = globalConfig != null ? globalConfig.optString("rewardProductNum") : "";
            JSONObject joFarmVO = jo.optJSONObject("farmVO");
            if (joFarmVO == null) {
                Log.i(TAG, "enterFarm 响应缺少 farmVO，本轮跳过");
                return null;
            }
            foodStock = joFarmVO.optInt("foodStock", 0);
            foodStockLimit = joFarmVO.optInt("foodStockLimit", 0);
            harvestBenevolenceScore = joFarmVO.optDouble("harvestBenevolenceScore", 0d);
            parseSyncAnimalStatusResponse(joFarmVO.toString());
            JSONObject masterUserInfo = joFarmVO.optJSONObject("masterUserInfoVO");
            ownerUserId = masterUserInfo != null ? masterUserInfo.optString("userId") : "";
            if (ownerUserId.isEmpty()) {
                Log.i(TAG, "enterFarm 响应缺少农场主信息，本轮跳过");
                return null;
            }
            ownerGroupId = getFamilyGroupId(ownerUserId);

            // activityData 字段存在但值为 null 时 has() 为真、optJSONObject 为 null：原写法在这里 NPE，
            // 后面的喂食/领奖/捐蛋整轮都被跳过
            JSONObject activityData = jo.optJSONObject("activityData");
            if (activityData != null && activityData.has("springGifts")) {
                JSONArray springGifts = activityData.optJSONArray("springGifts");
                if (springGifts != null) {
                    for (int i = 0; i < springGifts.length(); i++) {
                        JSONObject springGift = springGifts.optJSONObject(i);
                        if (springGift == null) {
                            continue;
                        }
                        String foodType = springGift.optString("foodType");
                        int giftIndex = springGift.optInt("giftIndex");
                        String foodSubType = springGift.optString("foodSubType");
                        int foodCount = springGift.optInt("foodCount");
                        AntFarmRpcCall.clickForGiftV2(foodType, giftIndex);
                        if (MessageUtil.checkMemo(TAG, jo)) {
                            Log.farm("惊喜礼包🎁[" + foodSubType + "*" + foodCount + "]");
                        }
                    }
                }
            }

            // lotteryPlusInfo 只用于额外抽奖，缺失不该影响主流程
            JSONObject lotteryPlusInfo = jo.optJSONObject("lotteryPlusInfo");
            if (lotteryPlusInfo != null) {
                drawLotteryPlus(lotteryPlusInfo);
            }
            JSONObject subFarmVO = joFarmVO.optJSONObject("subFarmVO");
            if (acceptGift.getValue() && subFarmVO != null && subFarmVO.has("giftRecord") && foodStockLimit - foodStock >= 10) {
                acceptGift();
            }
            return jo;
        } catch (Throwable t) {
            Log.i(TAG, "enterFarm err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

    private void autoFeedAnimal() {
        syncAnimalStatus(ownerFarmId);
        if (!AnimalFeedStatus.EATING.name().equals(ownerAnimal.animalFeedStatus)) {
            return;
        }
        double foodHaveEatten = 0d;
        double consumeSpeed = 0d;
        long nowTime = System.currentTimeMillis();
        for (Animal animal : animals) {
            foodHaveEatten += (nowTime - animal.startEatTime) / 1000 * animal.consumeSpeed;
            consumeSpeed += animal.consumeSpeed;
        }
        // consumeSpeed 为 0 时会除出 Infinity，转 long 后溢出成一个极远的时间点，
        // 子任务被排到遥遥无期，蹲点投喂链路就此静默断掉。退化到 30 秒后重查。
        long nextFeedTime;
        if (consumeSpeed <= 0d) {
            nextFeedTime = nowTime + 30_000L;
        } else {
            double remainMs = (foodInTrough - foodHaveEatten) / consumeSpeed * 1000;
            nextFeedTime = nowTime + (remainMs > 0 ? (long) remainMs : 30_000L);
        }
        String taskId = "FA|" + ownerFarmId;
        if (hasChildTask(taskId)) {
            removeChildTask(taskId);
        }
        addChildTask(new ChildModelTask(taskId, "FA", () -> feedAnimal(ownerFarmId), nextFeedTime));
        Log.record("添加蹲点投喂🥣[" + UserIdMap.getCurrentMaskName() + "]在[" + TimeUtil.getCommonDate(nextFeedTime) + "]执行");
    }

    private void animalSleepTime(long animalSleepTime) {
        String sleepTaskId = "AS|" + animalSleepTime;
        if (!hasChildTask(sleepTaskId)) {
            addChildTask(new ChildModelTask(sleepTaskId, "AS", this::animalSleepNow, animalSleepTime));
            Log.record("添加定时睡觉🛌[" + UserIdMap.getCurrentMaskName() + "]在[" + TimeUtil.getCommonDate(animalSleepTime) + "]执行");
        }
    }

    private void animalWakeUpTime(long animalWakeUpTime) {
        String wakeUpTaskId = "AW|" + animalWakeUpTime;
        if (!hasChildTask(wakeUpTaskId)) {
            addChildTask(new ChildModelTask(wakeUpTaskId, "AW", this::animalWakeUpNow, animalWakeUpTime));
            Log.record("添加定时起床🔆[" + UserIdMap.getCurrentMaskName() + "]在[" + TimeUtil.getCommonDate(animalWakeUpTime) + "]执行");
        }
    }

    private Boolean hasSleepToday() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryLoveCabin(ownerUserId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return false;
            }
            jo = jo.optJSONObject("sleepNotifyInfo");
            if (jo == null) {
                return false;
            }
            return jo.optBoolean("hasSleepToday", false);
        } catch (Throwable t) {
            Log.i(TAG, "hasSleepToday err:");
            Log.printStackTrace(t);
        }
        return false;
    }

    private Boolean animalSleepNow() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryLoveCabin(UserIdMap.getCurrentUid()));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return false;
            }
            JSONObject sleepNotifyInfo = jo.optJSONObject("sleepNotifyInfo");
            if (sleepNotifyInfo == null) {
                return false;
            }
            if (!sleepNotifyInfo.optBoolean("canSleep", false)) {
                Log.record("小鸡无需睡觉🛌");
                return false;
            }
            if (family.getValue() && !StringUtil.isEmpty(ownerGroupId)) {
                return familySleep(ownerGroupId);
            }
            return animalSleep();
        } catch (Throwable t) {
            Log.i(TAG, "animalSleepNow err:");
            Log.printStackTrace(t);
        }
        return false;
    }

    private Boolean animalWakeUpNow() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryLoveCabin(UserIdMap.getCurrentUid()));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return false;
            }
            JSONObject ownAnimal = jo.optJSONObject("ownAnimal");
            if (ownAnimal == null) {
                return false;
            }
            JSONObject sleepInfo = ownAnimal.optJSONObject("sleepInfo");
            if (sleepInfo == null) {
                return false;
            }
            if (sleepInfo.optInt("countDown", 0) == 0) {
                return false;
            }
            if (sleepInfo.optLong("sleepBeginTime", 0L) + TimeUnit.MINUTES.toMillis(sleepMinutes.getValue()) <= System.currentTimeMillis()) {
                if (jo.has("spaceType")) {
                    return familyWakeUp();
                }
                return animalWakeUp();
            } else {
                Log.record("小鸡无需起床🔆");
            }
        } catch (Throwable t) {
            Log.i(TAG, "animalWakeUpNow err:");
            Log.printStackTrace(t);
        }
        return false;
    }

    private Boolean animalSleep() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.sleep());
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("小鸡睡觉🛌");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "animalSleep err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private Boolean animalWakeUp() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.wakeUp());
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("小鸡起床🔆");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "animalWakeUp err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void syncAnimalStatus(String farmId) {
        try {
            String s = AntFarmRpcCall.syncAnimalStatus(farmId);
            parseSyncAnimalStatusResponse(s);
        } catch (Throwable t) {
            Log.i(TAG, "syncAnimalStatus err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void syncAnimalStatusAtOtherFarm(String farmId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterFarm(farmId, ""));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            // 原来 farmVO.subFarmVO 是一条链式裸取：任一层缺失 / 类型不符都会抛异常，
            // 整轮同步动物状态直接失败；拆开逐层判空
            JSONObject farmVO = jo.optJSONObject("farmVO");
            jo = farmVO == null ? null : farmVO.optJSONObject("subFarmVO");
            if (jo == null) {
                Log.record("进入农场 跳过#缺少字段 farmVO.subFarmVO");
                return;
            }
            JSONArray jaAnimals = jo.optJSONArray("animals");
            if (jaAnimals == null) {
                return;
            }
            for (int i = 0; i < jaAnimals.length(); i++) {
                jo = jaAnimals.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (jo.optString("masterFarmId", "").equals(ownerFarmId)) {
                    Animal newOwnerAnimal = new Animal();
                    JSONObject animal = jaAnimals.optJSONObject(i);
                    if (animal == null) {
                        continue;
                    }
                    newOwnerAnimal.animalId = animal.optString("animalId", "");
                    newOwnerAnimal.currentFarmId = animal.optString("currentFarmId", "");
                    newOwnerAnimal.currentFarmMasterUserId = animal.optString("currentFarmMasterUserId", "");
                    newOwnerAnimal.masterFarmId = ownerFarmId;
                    newOwnerAnimal.animalBuff = animal.optString("animalBuff", "");
                    newOwnerAnimal.locationType = animal.optString("locationType", "");
                    newOwnerAnimal.subAnimalType = animal.optString("subAnimalType", "");
                    animal = animal.optJSONObject("animalStatusVO");
                    if (animal == null) {
                        continue;
                    }
                    newOwnerAnimal.animalFeedStatus = animal.optString("animalFeedStatus", "");
                    newOwnerAnimal.animalInteractStatus = animal.optString("animalInteractStatus", "");
                    ownerAnimal = newOwnerAnimal;
                    break;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "syncAnimalStatusAtOtherFarm err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void rewardFriend() {
        try {
            if (rewardList != null) {
                for (RewardFriend rewardFriend : rewardList) {
                    JSONObject jo = new JSONObject(AntFarmRpcCall.rewardFriend(rewardFriend.consistencyKey, rewardFriend.friendId, rewardProductNum, rewardFriend.time));
                    if (MessageUtil.checkMemo(TAG, jo)) {
                        double rewardCount = benevolenceScore - jo.optDouble("farmProduct", 0d);
                        benevolenceScore -= rewardCount;
                        Log.farm("打赏好友💰[" + UserIdMap.getMaskName(rewardFriend.friendId) + "]#得" + rewardCount + "颗爱心鸡蛋");
                    }
                }
                rewardList = null;
            }
        } catch (Throwable t) {
            Log.i(TAG, "rewardFriend err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void recallAnimal(String animalId, String currentFarmId, String masterFarmId, String user) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.recallAnimal(animalId, currentFarmId, masterFarmId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                retryRecallAnimal(animalId, currentFarmId, masterFarmId, user);
                return;
            }
            double foodHaveStolen = jo.optDouble("foodHaveStolen", 0d);
            Log.farm("召回小鸡📣偷吃[" + user + "]饲料" + foodHaveStolen + "g");
            // 这里不需要加
            // add2FoodStock((int)foodHaveStolen);
        } catch (Throwable t) {
            Log.i(TAG, "recallAnimal err:");
            Log.printStackTrace(TAG, t);
            retryRecallAnimal(animalId, currentFarmId, masterFarmId, user);
        }
    }

    /** 召回失败后 10 秒静默重试一次：重试失败不再记日志（失败原因上一条已记过），成功照常记录 */
    private void retryRecallAnimal(String animalId, String currentFarmId, String masterFarmId, String user) {
        String taskId = "RA|" + animalId;
        if (hasChildTask(taskId)) {
            removeChildTask(taskId);
        }
        addChildTask(new ChildModelTask(taskId, "RA", () -> {
            try {
                JSONObject jo = new JSONObject(AntFarmRpcCall.recallAnimal(animalId, currentFarmId, masterFarmId));
                if (MessageUtil.checkMemo(TAG, jo)) {
                    double foodHaveStolen = jo.optDouble("foodHaveStolen", 0d);
                    Log.farm("召回小鸡📣偷吃[" + user + "]饲料" + foodHaveStolen + "g");
                }
            } catch (Throwable t) {
                Log.i(TAG, "retryRecallAnimal err:");
                Log.printStackTrace(TAG, t);
            }
        }, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10)));
    }

    private void sendBackAnimal() {
        if (animals == null) {
            return;
        }
        try {
            for (Animal animal : animals) {
                // NPC 是雇主自己雇来的（不是偷吃小鸡），不能走「遣返偷吃小鸡」这条链路
                if (AnimalInteractStatus.STEALING.name().equals(animal.animalInteractStatus) && !SubAnimalType.GUEST.name().equals(animal.subAnimalType) && !SubAnimalType.WORK.name().equals(animal.subAnimalType) && !isNpcAnimal(animal)) {
                    // 赶鸡
                    String user = AntFarmRpcCall.farmId2UserId(animal.masterFarmId);
                    boolean isSendBackAnimal = sendBackAnimalList.getValue().contains(user);
                    if (sendBackAnimalType.getValue() != SendBackAnimalType.BACK) {
                        isSendBackAnimal = !isSendBackAnimal;
                    }
                    if (!isSendBackAnimal) {
                        continue;
                    }
                    int sendTypeInt = sendBackAnimalWay.getValue();
                    user = UserIdMap.getMaskName(user);
                    JSONObject jo = new JSONObject(AntFarmRpcCall.sendBackAnimal(SendBackAnimalWay.nickNames[sendTypeInt], animal.animalId, animal.currentFarmId, animal.masterFarmId));
                    if (MessageUtil.checkMemo(TAG, jo)) {
                        String s;
                        if (sendTypeInt == SendBackAnimalWay.HIT) {
                            if (jo.has("hitLossFood")) {
                                s = "胖揍小鸡🤺[" + user + "]，掉落[" + jo.optInt("hitLossFood", 0) + "g]";
                                if (jo.has("finalFoodStorage")) {
                                    foodStock = jo.optInt("finalFoodStorage", 0);
                                }
                            } else {
                                s = "[" + user + "]的小鸡躲开了攻击";
                            }
                        } else {
                            s = "驱赶小鸡🧶[" + user + "]";
                        }
                        Log.farm(s);
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "sendBackAnimal err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void receiveToolTaskReward() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.listToolTaskDetails());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            JSONArray jaList = jo.optJSONArray("list");
            if (jaList == null) {
                return;
            }
            for (int i = 0; i < jaList.length(); i++) {
                JSONObject joItem = jaList.optJSONObject(i);
                if (joItem == null) {
                    continue;
                }
                if (!TaskStatus.FINISHED.name().equals(joItem.optString("taskStatus"))) {
                    continue;
                }
                // bizInfo 缺失时 new JSONObject("") 会抛异常，整轮道具奖励都领不到
                JSONObject bizInfo = parseJsonQuietly(joItem.optString("bizInfo", ""));
                if (bizInfo == null) {
                    Log.record("农场道具 跳过#缺少字段 bizInfo");
                    continue;
                }
                String awardType = bizInfo.optString("awardType");
                ToolType toolType = ToolType.valueOf(awardType);
                int awardCount = bizInfo.optInt("awardCount", 0);
                if (isToolFull(toolType)) {
                    // 满仓腾位：先按道具自身使用条件消耗一张，回查库存确认腾出容量后再领奖
                    boolean slotReleased = false;
                    if (useFullRewardTool.getValue() && canReleaseRewardSlot(toolType)) {
                        if (useFarmTool(ownerFarmId, toolType)) {
                            if (ToolType.ACCELERATETOOL.equals(toolType)) {
                                Status.useAccelerateToolToday();
                            }
                            listFarmTool();
                            slotReleased = !isToolFull(toolType);
                            if (!slotReleased) {
                                Log.record("领取道具[" + toolType.nickName() + "]#已消耗一张但容量未释放，保留待领奖");
                            }
                        }
                    }
                    if (!slotReleased && !toolType.equals(ToolType.NEWEGGTOOL)) {
                        Log.record("领取道具[" + toolType.nickName() + "]#已满，暂不领取");
                        continue;
                    }
                    if (!slotReleased) {
                        // 新蛋卡维持原有行为：满仓时使用一张后继续领奖
                        useFarmTool(ownerFarmId, ToolType.NEWEGGTOOL);
                    }
                }
                String taskType = joItem.optString("taskType", "");
                String taskTitle = bizInfo.optString("taskTitle", "");
                jo = new JSONObject(AntFarmRpcCall.receiveToolTaskReward(awardType, awardCount, taskType));
                if (MessageUtil.checkMemo(TAG, jo)) {
                    Log.farm("领取道具🎖️[" + taskTitle + "-" + toolType.nickName() + "]#" + awardCount + "张");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "receiveToolTaskReward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /** 指定道具是否已达持有上限（farmTools 为最近一次 listFarmTool 的快照） */
    private boolean isToolFull(ToolType toolType) {
        for (FarmTool farmTool : farmTools) {
            if (farmTool.toolType == toolType) {
                return farmTool.toolCount >= farmTool.toolHoldLimit;
            }
        }
        return false;
    }

    /**
     * 满仓腾位前判断该道具当前是否可用：
     * 加速卡受当日使用次数限制；加饭卡要求小鸡在家且正在进食；其余道具交给接口判断可用性。
     * 使用失败时不会领取奖励，保留待领奖状态。
     */
    private boolean canReleaseRewardSlot(ToolType toolType) {
        if (ToolType.ACCELERATETOOL.equals(toolType)) {
            return Status.canUseAccelerateToolToday();
        }
        if (ToolType.BIG_EATER_TOOL.equals(toolType)) {
            return AnimalInteractStatus.HOME.name().equals(ownerAnimal.animalInteractStatus)
                    && AnimalFeedStatus.EATING.name().equals(ownerAnimal.animalFeedStatus);
        }
        return true;
    }

    private void harvestProduce(String farmId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.harvestProduce(farmId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            double harvest = jo.optDouble("harvestBenevolenceScore", 0d);
            harvestBenevolenceScore = jo.optDouble("finalBenevolenceScore", 0d);
            Log.farm("收取鸡蛋🥚[" + harvest + "颗]#剩余" + harvestBenevolenceScore + "颗");
        } catch (Throwable t) {
            Log.i(TAG, "harvestProduce err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /* 捐赠爱心鸡蛋 */
    private void donation() {
        if (!canDonationToday()) {
            return;
        }
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.listActivityInfo());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            JSONArray activityInfos = jo.optJSONArray("activityInfos");
            if (activityInfos == null) {
                return;
            }
            for (int i = 0; i < activityInfos.length(); i++) {
                jo = activityInfos.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                int donationTotal = jo.optInt("donationTotal", 0);
                int donationLimit = jo.optInt("donationLimit", 0);

                int donationNum = Math.min(donationAmount.getValue(), donationLimit - donationTotal);
                if (donationNum == 0) {
                    continue;
                }
                String activityId = jo.optString("activityId", "");
                String projectName = jo.optString("projectName", "");
                String projectId = jo.optString("projectId", "");
                int projectDonationNum = getProjectDonationNum(projectId);
                donationNum = Math.min(donationNum, donationAmount.getValue() - projectDonationNum % donationAmount.getValue());
                // 每日捐蛋总量上限（公益与爱心鸡结号共用一份额度）：剩余不足时按剩余收敛，可能小于单次倍数
                int quota = remainingDonationQuotaToday();
                if (quota <= 0) {
                    Log.record("公益捐蛋⏸️已达每日捐蛋总量上限" + donationTotalLimit.getValue() + "#本轮停止");
                    return;
                }
                donationNum = Math.min(donationNum, quota);
                if (donationNum <= 0) {
                    continue;
                }
                boolean isDonation;
                if (donationNum == donationAmount.getValue()) {
                    isDonation = donation(activityId, projectName, donationNum, 1);
                } else {
                    isDonation = donation(activityId, projectName, 1, donationNum);
                }
                if (isDonation && donationType.getValue() != DonationType.ALL) {
                    return;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "donation err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void donation(int donateNum) {
        try {
            // 每日捐蛋总量上限守卫：本重载当前无调用点，但保留守卫以免日后接入时绕过额度
            int quota = remainingDonationQuotaToday();
            if (quota <= 0) {
                Log.record("公益捐蛋⏸️已达每日捐蛋总量上限" + donationTotalLimit.getValue() + "#跳过");
                return;
            }
            donateNum = Math.min(donateNum, quota);
            JSONObject jo = new JSONObject(AntFarmRpcCall.listActivityInfo());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            if (!jo.has("activityInfos")) {
                return;
            }

            JSONArray activityInfos = jo.optJSONArray("activityInfos");
            if (activityInfos == null) {
                return;
            }

            // 收集可捐蛋项目
            java.util.ArrayList<JSONObject> availableList = new java.util.ArrayList<>();
            for (int i = 0; i < activityInfos.length(); i++) {
                JSONObject activityInfo = activityInfos.optJSONObject(i);
                if (activityInfo == null) {
                    continue;
                }
                int available = activityInfo.optInt("donationLimit", 0) - activityInfo.optInt("donationTotal", 0);
                if (available > 0) {
                    availableList.add(activityInfo);
                }
            }

            if (availableList.isEmpty()) {
                return;
            }

            // 平均分配
            int remaining = donateNum;
            int size = availableList.size();
            for (int i = 0; i < size && remaining > 0; i++) {
                JSONObject activityInfo = availableList.get(i);
                int available = activityInfo.optInt("donationLimit", 0) - activityInfo.optInt("donationTotal", 0);

                // 计算分配数量
                int assign;
                if (i == size - 1) {
                    assign = remaining;
                } else {
                    assign = donateNum / size;
                    if (i < donateNum % size) {
                        assign++;
                    }
                }

                // 不超过可捐限额和剩余数量
                assign = Math.min(assign, available);
                assign = Math.min(assign, remaining);

                if (assign > 0) {
                    String activityId = activityInfo.optString("activityId", "");
                    String projectName = activityInfo.optString("projectName", "");
                    // 自营项目必须指定标的物，取不到就跳过（服务端会以「没有指定标的物」拒绝）
                    JSONObject donationTarget = "SOLDBY".equals(activityInfo.optString("projectType"))
                            ? getSoldByDonationTarget(activityInfo.optString("projectId"))
                            : null;
                    donation(activityId, projectName, assign, donationTarget);
                    remaining -= assign;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "donation err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean donation(String activityId, String activityName, int donationAmount, int count) {
        return donation(activityId, activityName, donationAmount, count, null);
    }

    private Boolean donation(String activityId, String activityName, int donationAmount, int count,
                             JSONObject donationTarget) {
        boolean isDonation = false;
        for (int i = 0; i < count; i++) {
            if (!donation(activityId, activityName, donationAmount, donationTarget)) {
                break;
            }
            isDonation = true;
            TimeUtil.sleep(1000L);
        }
        return isDonation;
    }

    private Boolean donation(String activityId, String activityName, int donationAmount) {
        return donation(activityId, activityName, donationAmount, null);
    }

    private Boolean donation(String activityId, String activityName, int donationAmount,
                             JSONObject donationTarget) {
        if (harvestBenevolenceScore < donationAmount) {
            return false;
        }
        try {
            String result = donationTarget == null
                    ? AntFarmRpcCall.donation(activityId, donationAmount)
                    : AntFarmRpcCall.donation(activityId, donationAmount,
                            donationTarget.optString("batchId"),
                            donationTarget.optString("projectId"),
                            donationTarget.optString("targetId"));
            JSONObject jo = new JSONObject(result);
            // 自营项目缺标的物属于正常跳过，不当成错误
            if (jo.optString("memo").contains("没有指定标的物")) {
                return false;
            }
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return false;
            }
            jo = jo.optJSONObject("donation");
            if (jo == null) {
                return false;
            }
            harvestBenevolenceScore = jo.optDouble("harvestBenevolenceScore", 0d);
            int donationTimesStat = jo.optInt("donationTimesStat", 0);
            Log.farm("公益捐赠❤️[捐爱心蛋:" + activityName + "]捐赠" + donationAmount + "颗爱心蛋#累计捐赠" + donationTimesStat + "次");
            // 公益自己的当日标记：公益每天只捐一次（与 S2 无关，两边各跑各的）
            Status.flagToday(FLAG_CHARITY_DONATION_DONE);
            // 计入每日捐蛋总量，供「每日捐蛋 | 总量上限」核算（与 S2 共用一份额度）
            addDonationTotalToday(donationAmount);
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "donation err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }


    //偷榜捐蛋

    /**
     * 爱心鸡结号(S2赛季)自动化：领奖 + 定向捐蛋 + 偷榜调度。
     * <p>
     * S2 为<b>周活动</b>：每周一 00:00:00 ~ 周日 20:00:00 为一轮。
     * <p>
     * <b>与公益捐蛋完全解耦</b>：这里只管 S2，捐不成也不会去动公益 ——
     * 公益由调用方按「每日捐蛋」自己的开关独立执行。两件事各记各自的当日标记。
     * <p>
     * 活跃判据用「多信号取或」：轮次号、活动数据字段、捐蛋项目三者任一命中即算有活动。
     * 原先只看 {@code rankRoundId} + 单组活动字段，服务端字段一改就永远判成「无活动」，
     * 表现为每天都跳过爱心鸡结号。
     */
    private void competition() {
        // 失败退避：距上次「可重试失败」未满退避时长，本轮整个结号流程都跳过
        // （连同领奖一起跳过，避免在接口不稳时反复空打）
        if (System.currentTimeMillis() < competitionRetryAt) {
            Log.record("爱心鸡结号❤️距上次失败未满" + (COMPETITION_RETRY_BACKOFF_MS / 60000)
                    + "分钟，本轮跳过#下次" + TimeUtil.getCommonDate(competitionRetryAt));
            return;
        }
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterDonationCompetitionRank());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                Log.record("爱心鸡结号❤️入口信息查询失败：" + jo);
                handleCompetitionFailure(jo, "入口查询");
                return;
            }
            Log.i("爱心鸡结号❤️当前爱心值" + jo.optInt("benevolenceScore"));

            // 领奖与捐蛋解耦：没开自动捐蛋、不在轮次内，也照样把该领的领掉
            if (competitionReceiveTask.getValue()) {
                receiveCompetitionAward(jo);
                receiveCompetitionTaskAwards();
            }

            // 偷榜定时任务（周日20:00前 N 分钟执行一次）
            if (competitionStealRank.getValue() && isCompetitionRoundActive()) {
                setupStealRankTask();
            }

            // 自动捐蛋
            if (!competitionDonate.getValue()) {
                return;
            }
            if (!isCompetitionRoundActive()) {
                Log.record("爱心鸡结号❤️已过周活动时间窗口(周日20:00后)，本轮不捐蛋");
                return;
            }
            if (Status.hasFlagToday(FLAG_COMPETITION_DONATED_TODAY)) {
                Log.i("爱心鸡结号❤️今日 S2 捐蛋已完成，跳过");
                return;
            }
            if (Status.hasFlagToday(FLAG_COMPETITION_DONATE_TRIED)) {
                Log.i("爱心鸡结号❤️今日 S2 捐蛋已被服务端回绝，不再尝试");
                return;
            }

            // 捐蛋项目：多信号都命中就直接让 donateToCompetition 去取，否则这里兜底探测
            String projectId = "";
            String projectName = "";
            if (findCompetitionRoundId(jo).isEmpty() && !hasCompetitionActivityData(jo)) {
                JSONObject project = queryCompetitionProject();
                projectId = project == null ? "" : project.optString("projectId", "");
                projectName = project == null ? "" : project.optString("projectName", "");
                if (projectId.isEmpty()) {
                    Log.record("爱心鸡结号❤️未确认到活跃轮次，本轮不捐蛋");
                    return;
                }
                Log.record("爱心鸡结号❤️活动字段未命中，但能取到捐蛋项目，按有活动处理");
            } else {
                Log.i("爱心鸡结号❤️判定 S2 活跃");
            }

            donateToCompetition(projectId, projectName);
        } catch (Throwable t) {
            Log.i(TAG, "competition err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * S2 失败的统一处理：可重试 → 设退避等下一轮；服务端明确回绝 → 落标记当天不再试。
     */
    private void handleCompetitionFailure(JSONObject jo, String scene) {
        if (isCompetitionRetryable(jo)) {
            competitionRetryAt = System.currentTimeMillis() + COMPETITION_RETRY_BACKOFF_MS;
            Log.record("爱心鸡结号❤️" + scene + "失败(可重试)，"
                    + (COMPETITION_RETRY_BACKOFF_MS / 60000) + "分钟后重试");
        } else {
            Status.flagToday(FLAG_COMPETITION_DONATE_TRIED);
            Log.record("爱心鸡结号❤️" + scene + "被服务端回绝(不可重试)，今日不再尝试");
        }
    }

    /**
     * S2 失败是否值得重试。
     * <p>默认「值得」：网络抖动、102 服务端繁忙、响应里取不到码，都按可重试处理 ——
     * 宁可多试一次，也不要因为一次抖动把当天的爱心值机会丢掉。
     * 只有命中 {@link #COMPETITION_NO_RETRY_CODES} 的明确回绝才判定为不值得。
     */
    private static boolean isCompetitionRetryable(JSONObject jo) {
        if (jo == null) {
            return true;
        }
        if (MessageUtil.isServerBusy(jo)) {
            return true;      // 102：服务端临时繁忙，必须重试
        }
        if (MessageUtil.isUnsupportedRpc(jo)) {
            return false;     // 400000040：接口不支持，重试无意义
        }
        String code = jo.optString("resultCode", jo.optString("code", "")).trim();
        return code.isEmpty() || !COMPETITION_NO_RETRY_CODES.contains(code);
    }

    /**
     * 当日剩余可捐蛋额度。
     * <p>上限为 0（默认）表示不限，返回 {@link Integer#MAX_VALUE}。
     * <p>额度由公益和爱心鸡结号<b>共用</b>：谁先捐谁先占，避免两个功能加起来超支。
     */
    private int remainingDonationQuotaToday() {
        int limit = donationTotalLimit.getValue();
        if (limit <= 0) {
            return Integer.MAX_VALUE;
        }
        return Math.max(limit - Status.getIntFlagToday(FLAG_DONATION_TOTAL_TODAY), 0);
    }

    /**
     * 记账：把本次捐出的蛋数累加到当日总量。
     * <p>公益和爱心鸡结号捐成功后都要调，否则总量上限会漏算。
     */
    private void addDonationTotalToday(int amount) {
        if (amount <= 0) {
            return;
        }
        Status.setIntFlagToday(FLAG_DONATION_TOTAL_TODAY,
                Status.getIntFlagToday(FLAG_DONATION_TOTAL_TODAY) + amount);
    }

    /**
     * S2 轮次号：服务端字段名/层级不唯一，按候选路径探测，取不到返回空串。
     */
    private static String findCompetitionRoundId(JSONObject jo) {
        String[] keys = {"rankRoundId", "roundId"};
        for (String key : keys) {
            String value = jo.optString(key, "");
            if (!value.isEmpty()) {
                return value;
            }
        }
        for (String wrapper : new String[]{"rankRoundInfo", "competitionRankInfo", "donationCompetitionInfo"}) {
            JSONObject sub = jo.optJSONObject(wrapper);
            if (sub == null) {
                continue;
            }
            for (String key : keys) {
                String value = sub.optString(key, "");
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return "";
    }

    /**
     * S2 活动数据是否存在：已知字段任一命中即算（比只看单个字段更抗字段改名/改层级）。
     */
    private static boolean hasCompetitionActivityData(JSONObject jo) {
        for (String key : new String[]{"competitionTaskInfo", "donationCompetitionLevelConfigs", "benevolenceScore"}) {
            if (jo.has(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 查 S2 捐蛋项目（{@code animationInfo.competitionProjectInfo}），失败返回 {@code null}。
     */
    private static JSONObject queryCompetitionProject() {
        try {
            JSONObject info = new JSONObject(AntFarmRpcCall.queryCompetitionEntranceInfo());
            JSONObject animationInfo = info.optJSONObject("animationInfo");
            return animationInfo == null ? null : animationInfo.optJSONObject("competitionProjectInfo");
        } catch (Throwable t) {
            Log.i(TAG, "queryCompetitionProject err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

    /**
     * 自动捐蛋到 S2 项目（爱心鸡结号）。
     * <p>防重与重试：
     * <ul>
     *   <li>成功 → 落 {@link #FLAG_COMPETITION_DONATED_TODAY}，当天不再捐；</li>
     *   <li>可重试失败（网络抖动 / 102 繁忙 / 响应没法判定）→ 只更新内存退避时间，下一轮再试；</li>
     *   <li>服务端明确回绝 → 落 {@link #FLAG_COMPETITION_DONATE_TRIED}，当天不再尝试；</li>
     *   <li>两次判定都没成时回读项目累计捐赠数（{@code userProjectDonationNum}），
     *       涨了就认定其实捐上了，避免重复捐。</li>
     * </ul>
     * <p>「没蛋」「取不到项目」不落任何标记：下轮条件具备时自然重试。
     * <p>这里**不会**去碰公益捐蛋 —— 两者是独立的功能。
     */
    private void donateToCompetition(String projectId, String projectName) {
        try {
            int amount = competitionDonateAmount.getValue();
            if (amount <= 0) {
                return;
            }
            int have = (int) harvestBenevolenceScore;
            if (have <= 0) {
                Log.record("爱心鸡结号❤️当前无蛋可捐，下轮再看");
                return;
            }
            if (projectId.isEmpty()) {
                JSONObject project = queryCompetitionProject();
                projectId = project == null ? "" : project.optString("projectId", "");
                projectName = project == null ? "" : project.optString("projectName", "");
            }
            if (projectId.isEmpty()) {
                Log.record("爱心鸡结号❤️未获取到捐蛋项目，保留后续重试");
                return;
            }
            // 每日捐蛋总量上限（与公益共用一份额度）：剩余不足时按剩余收敛
            int quota = remainingDonationQuotaToday();
            if (quota <= 0) {
                Log.record("爱心鸡结号❤️已达每日捐蛋总量上限" + donationTotalLimit.getValue() + "，本轮不捐");
                return;
            }
            int n = Math.min(Math.min(amount, have), quota);
            int beforeNum = queryProjectDonationNum(projectId);   // 捐前基准（-1=读不到）
            Log.farm("爱心鸡结号❤️自动捐蛋" + n + "枚到项目[" + projectName + "]");
            DonateResult result = donationCompetition(projectId, projectName, n);
            if (result == DonateResult.SUCCESS) {
                Status.flagToday(FLAG_COMPETITION_DONATED_TODAY);
                return;
            }
            // 响应没判定成功：回读累计捐赠数，涨了说明其实捐上了
            int afterNum = queryProjectDonationNum(projectId);
            if (beforeNum >= 0 && afterNum > beforeNum) {
                Log.record("爱心鸡结号❤️响应未判定成功，但项目累计捐赠" + beforeNum + "→" + afterNum + "，按已捐处理");
                Status.flagToday(FLAG_COMPETITION_DONATED_TODAY);
                return;
            }
            if (result == DonateResult.GIVE_UP) {
                Status.flagToday(FLAG_COMPETITION_DONATE_TRIED);
                Log.record("爱心鸡结号❤️S2 捐蛋被服务端回绝(不可重试，累计" + beforeNum + "→" + afterNum + ")，今日不再尝试");
            } else {
                competitionRetryAt = System.currentTimeMillis() + COMPETITION_RETRY_BACKOFF_MS;
                Log.record("爱心鸡结号❤️本轮 S2 捐蛋失败(累计" + beforeNum + "→" + afterNum + ")，"
                        + (COMPETITION_RETRY_BACKOFF_MS / 60000) + "分钟后重试");
            }
        } catch (Throwable t) {
            Log.i(TAG, "donateToCompetition err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 领取竞赛等级奖励（爱心值里程碑）。
     */
    private void receiveCompetitionAward(JSONObject jo) {
        try {
            JSONArray levelAwardInfoList = jo.optJSONArray("levelAwardInfoList");
            if (levelAwardInfoList == null || levelAwardInfoList.length() == 0) {
                Log.record("爱心鸡结号❤️领取：无等级奖励列表");
                return;
            }
            int claimed = 0;
            for (int i = 0; i < levelAwardInfoList.length(); i++) {
                JSONObject item = levelAwardInfoList.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String status = item.optString("status");
                if (!"unclaimed".equals(status)) {
                    continue;
                }
                String rightsId = item.optString("rightsId");
                if (rightsId.isEmpty()) {
                    continue;
                }
                JSONObject rjo = new JSONObject(AntFarmRpcCall.receiveDonationLevelReward(rightsId));
                if (MessageUtil.checkMemo(TAG, rjo)) {
                    claimed++;
                    Log.farm("爱心鸡结号❤️领取等级奖励[" + item.optString("levelName") + "] rightsId=" + rightsId);
                }
                TimeUtil.sleep(1000L);
            }
            if (claimed > 0) {
                Log.record("爱心鸡结号❤️本次领取" + claimed + "个等级爱心值奖励");
            } else {
                Log.record("爱心鸡结号❤️无待领取的等级爱心值奖励");
            }
        } catch (Throwable t) {
            Log.i(TAG, "receiveCompetitionAward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 领取竞赛任务奖励（每日首捐、轮次-500颗蛋等任务）。
     */
    private void receiveCompetitionTaskAwards() {
        loveChickenTaskList();
    }

    /**
     * 判断是否在活动轮次内（周一00:00 ~ 周日20:00）。
     * 轮次外只领奖不捐蛋不偷榜。
     */
    private boolean isCompetitionRoundActive() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int dow = cal.get(java.util.Calendar.DAY_OF_WEEK);
        int hour = cal.get(java.util.Calendar.HOUR_OF_DAY);
        return !(dow == java.util.Calendar.SUNDAY && hour >= 20);
    }

    /**
     * 偷榜定时任务：计算到周日20:00前 N 分钟的时间并调度执行。
     * <p>已经错过本周时间点时顺延到下周，避免设了个过去的时刻导致永不执行。
     */
    private void setupStealRankTask() {
        int minutes = competitionStealMinutes.getValue();
        if (minutes <= 0) {
            return;
        }
        java.util.Calendar target = java.util.Calendar.getInstance();
        target.set(java.util.Calendar.HOUR_OF_DAY, 20);
        target.set(java.util.Calendar.MINUTE, 0);
        target.set(java.util.Calendar.SECOND, 0);
        target.set(java.util.Calendar.MILLISECOND, 0);
        int dow = target.get(java.util.Calendar.DAY_OF_WEEK);
        int daysUntilSunday = (java.util.Calendar.SATURDAY - dow + 1) % 7;
        target.add(java.util.Calendar.DAY_OF_MONTH, daysUntilSunday);
        long stealRankTime = target.getTimeInMillis() - (long) minutes * 60 * 1000;
        if (stealRankTime <= System.currentTimeMillis()) {
            target.add(java.util.Calendar.DAY_OF_MONTH, 7);
            stealRankTime = target.getTimeInMillis() - (long) minutes * 60 * 1000;
        }
        String taskId = "competitionStealRank_" + minutes;
        if (!hasChildTask(taskId)) {
            addChildTask(new ChildModelTask(taskId, "COMPETITION_STEAL", this::stealRankS2, stealRankTime));
            Log.record("爱心鸡结号❤️已设置偷榜[定时]在 " + TimeUtil.getCommonDate(stealRankTime) + " 执行");
        }
    }

    /**
     * 偷榜：读取排行，捐赠至超过当前第1名（定向捐到 S2 项目）。
     */
    private void stealRankS2() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterDonationCompetitionRank());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            JSONObject home = jo.optJSONObject("donationRankHomeInfo");
            if (home == null) {
                Log.record("爱心鸡结号❤️偷榜：无排行信息");
                return;
            }
            JSONArray list = home.optJSONArray("userDonationRankList");
            if (list == null || list.length() == 0) {
                Log.record("爱心鸡结号❤️偷榜：排行榜为空");
                return;
            }
            String myId = UserIdMap.getCurrentUid();
            int myDonation = 0, myRank = 0, rank1Donation = 0;
            for (int i = 0; i < list.length(); i++) {
                JSONObject u = list.optJSONObject(i);
                if (u == null) {
                    continue;
                }
                int rank = u.optInt("rankOrder");
                int dn = u.optInt("donationNum");
                if (rank == 1) {
                    rank1Donation = dn;
                }
                if (myId != null && myId.equals(u.optString("userId"))) {
                    myDonation = dn;
                    myRank = rank;
                }
            }
            if (myRank == 1) {
                Log.record("爱心鸡结号❤️偷榜：已第1名(捐" + myDonation + ")，无需操作");
                return;
            }
            int need = rank1Donation - myDonation + 1;
            if (need <= 0) {
                need = 1;
            }
            int have = (int) harvestBenevolenceScore;
            if (have <= 0) {
                Log.record("爱心鸡结号❤️偷榜：当前无蛋可捐");
                return;
            }
            // 蛋不够就不捐：捐了也超不过第1名
            if (have < need) {
                Log.record("爱心鸡结号❤️偷榜⏭️跳过：手上的蛋不够超过第1名(有" + have + "需" + need
                        + "，当前第" + myRank + "名捐" + myDonation + "，第1名捐" + rank1Donation + ")");
                return;
            }
            int n = need;
            // 上限按最终捐献量判定
            int stealLimit = competitionStealLimit.getValue();
            if (stealLimit > 0 && n > stealLimit) {
                Log.record("爱心鸡结号❤️偷榜⏭️跳过：需捐" + n + "超过上限" + stealLimit
                        + "(当前第" + myRank + "名捐" + myDonation + "，第1名捐" + rank1Donation + ")");
                return;
            }
            // 每日捐蛋总量额度不够也不捐：捐了也超不过第1名，还白占公益的额度
            int quota = remainingDonationQuotaToday();
            if (quota < need) {
                Log.record("爱心鸡结号❤️偷榜⏭️跳过：每日捐蛋额度不足(剩余" + quota + "需" + need
                        + "，上限" + donationTotalLimit.getValue() + ")");
                return;
            }
            // 定向捐到 S2 项目
            JSONObject info = new JSONObject(AntFarmRpcCall.queryCompetitionEntranceInfo());
            String projectId = null, projectName = null;
            JSONObject anim = info.optJSONObject("animationInfo");
            if (anim != null) {
                JSONObject cpi = anim.optJSONObject("competitionProjectInfo");
                if (cpi != null) {
                    projectId = cpi.optString("projectId");
                    projectName = cpi.optString("projectName");
                }
            }
            if (projectId == null || projectId.isEmpty()) {
                Log.record("爱心鸡结号❤️偷榜：未获取到捐蛋项目，跳过（无法定向到 S2）");
                return;
            }
            Log.i("爱心鸡结号❤️偷榜：当前第" + myRank + "名捐" + myDonation + "，第1名捐" + rank1Donation + "，尝试再捐" + n);
            donationCompetition(projectId, projectName, n);
        } catch (Throwable t) {
            Log.i(TAG, "stealRankS2 err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /** S2 定向捐蛋的结果分类 */
    private enum DonateResult {
        /** 捐成功 */
        SUCCESS,
        /** 临时性失败（网络 / 繁忙 / 判定不了），过一会儿值得重试 */
        RETRY_LATER,
        /** 服务端明确回绝（活动不可用 / 参数非法 / 业务限制），当天别再试了 */
        GIVE_UP
    }

    /**
     * S2 定向捐蛋：使用 projectId（抓包确认字段），成功后刷新爱心蛋余额。
     *
     * @return 成功 / 可重试失败 / 服务端明确回绝
     */
    private DonateResult donationCompetition(String projectId, String projectName, int donationAmount) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.donationCompetition(projectId, donationAmount));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return isCompetitionRetryable(jo) ? DonateResult.RETRY_LATER : DonateResult.GIVE_UP;
            }
            // 只用响应刷新余额；缺字段时保留原值，不做本地估算（估算会与服务端漂移叠加）
            try {
                JSONObject d = jo.optJSONObject("donation");
                if (d == null) {
                    return null;
                }
                harvestBenevolenceScore = d.optDouble("harvestBenevolenceScore", 0d);
            } catch (Throwable ignore) {
                Log.record("爱心鸡结号❤️捐蛋响应缺少 donation 字段，余额暂不更新");
            }
            Log.farm("爱心鸡结号❤️[捐爱心蛋:" + projectName + "]捐赠" + donationAmount + "颗爱心蛋");
            // 计入每日捐蛋总量，供「每日捐蛋 | 总量上限」核算（与公益共用一份额度）
            addDonationTotalToday(donationAmount);
            return DonateResult.SUCCESS;
        } catch (Throwable t) {
            // 网络异常 / 响应不是合法 JSON：都是临时性的，按可重试处理
            Log.i(TAG, "donationCompetition err:");
            Log.printStackTrace(TAG, t);
            return DonateResult.RETRY_LATER;
        }
    }

    /**
     * 读项目累计捐赠数（{@code userProjectDonationNum}）。
     * <p>与 {@link #getProjectDonationNum} 的区别：查询失败 / 字段缺失返回 {@code -1}，
     * 把「读不到」与「真的是 0 次」区分开（读不到时不做"是否已捐上"的推断）。
     */
    private int queryProjectDonationNum(String projectId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.getProjectInfo(projectId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return -1;
            }
            return jo.optInt("userProjectDonationNum", -1);
        } catch (Throwable t) {
            Log.i(TAG, "queryProjectDonationNum err:");
            Log.printStackTrace(TAG, t);
        }
        return -1;
    }

    private void loveChickenTaskList() {
        try {
            // 报名参与活动：幂等且不消耗资源，每日仅尝试一次，避免无意义重复请求
            if (!Status.hasFlagToday("farm::loveChickenParticipate")) {
                Status.flagToday("farm::loveChickenParticipate");
                JSONObject participate = new JSONObject(AntFarmRpcCall.participateCompetition());
                if (loveChickenRes(participate)) {
                    Log.record("爱心鸡结号🐔已报名参与活动");
                } else {
                    Log.i(TAG, "loveChickenTaskList 报名返回:" + participate);
                }
                TimeUtil.sleep(500);
            }
            boolean pending = false;
            for (int round = 0; round < 3; round++) {
                JSONObject jo = new JSONObject(AntFarmRpcCall.listCompetitionTask());
                if (!loveChickenRes(jo)) {
                    Log.i(TAG, "loveChickenTaskList 查询失败:" + jo);
                    return;
                }
                JSONArray taskList = jo.optJSONArray("taskList");
                if (taskList == null || taskList.length() == 0) {
                    Log.record("爱心鸡结号🐔任务列表为空");
                    return;
                }
                String sceneCode = jo.optString("taskSceneCode");
                if (sceneCode.isEmpty()) {
                    // 上游默认任务场景码
                    sceneCode = "ANTFARM_PK_COMPETITION";
                }
                boolean claimed = false;
                for (int i = 0; i < taskList.length(); i++) {
                    JSONObject task = taskList.optJSONObject(i);
                    if (task == null) {
                        continue;
                    }
                    String taskType = task.optString("taskType");
                    String taskStatus = task.optString("taskStatus");
                    int canReceiveAwardCount = task.optInt("canReceiveAwardCount");
                    if (taskType.isEmpty() || !"FINISHED".equals(taskStatus) || canReceiveAwardCount <= 0) {
                        continue;
                    }
                    String title = task.optString("title", taskType);
                    JSONObject result = new JSONObject(
                            AntFarmRpcCall.receiveTaskAwardantfarm(canReceiveAwardCount, sceneCode, taskType));
                    if (loveChickenRes(result)) {
                        Log.farm("爱心鸡结号🐔领取[" + title + "]奖励x" + canReceiveAwardCount
                                + "(已领" + task.optInt("alreadyReceiveStageAwardCount") + "次)");
                        claimed = true;
                    } else {
                        Log.error("爱心鸡结号🐔领取[" + title + "]奖励失败: 响应=" + MessageUtil.briefJson(result));
                    }
                    TimeUtil.sleep(500);
                }
                if (!claimed) {
                    pending = false;
                    break;
                }
                pending = true;
                TimeUtil.sleep(1000);
            }
            if (pending) {
                Log.record("爱心鸡结号🐔任务奖励已提交，等待下轮回查确认");
            }
        } catch (Throwable t) {
            Log.i(TAG, "loveChickenTaskList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 结号活动响应判定，等价于上游 ResChecker.checkRes：
     * 兼容 success / isSuccess / resultCode(200|SUCCESS|100) / memo=="SUCCESS" 四种成功标识
     */
    private boolean loveChickenRes(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        if (jo.optBoolean("success") || jo.optBoolean("isSuccess")) {
            return true;
        }
        String resultCode = jo.optString("resultCode");
        if ("200".equals(resultCode) || "100".equals(resultCode) || "SUCCESS".equalsIgnoreCase(resultCode)) {
            return true;
        }
        return "SUCCESS".equals(jo.optString("memo"));
    }

    private void receiveDonationCompetitionProgressAward() {
        try {
            //领取捐蛋对应星星数进度奖励
            JSONObject jo = new JSONObject(AntFarmRpcCall.receiveDonationCompetitionProgressAward());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            if (jo.has("totalAddStarNum")) {
                int totalAddStarNum = jo.optInt("totalAddStarNum");
                Log.farm("捐蛋排位🥚累计领取进度奖励星星" + totalAddStarNum);
            }
            
            // 提取 userStarNum 变化
            JSONObject beforeLevelInfo = jo.optJSONObject("beforeLevelInfo");
            JSONObject afterLevelInfo = jo.optJSONObject("afterLevelInfo");
            if (beforeLevelInfo != null && afterLevelInfo != null) {
                int beforeStarNum = beforeLevelInfo.optInt("userStarNum");
                int afterStarNum = afterLevelInfo.optInt("userStarNum");
                String beforeLevelName = beforeLevelInfo.optString("levelName");
                String afterLevelName = afterLevelInfo.optString("levelName");
                int starChange = afterStarNum - beforeStarNum;
                Log.farm("捐蛋排位🥚排位情况["+beforeLevelName+"]("+beforeStarNum + ")→["+afterLevelName+"](" + afterStarNum + ")(+"+starChange+")");
            }
        } catch (Throwable t) {
            Log.i(TAG, "receiveDonationCompetitionProgressAward err:");
            Log.printStackTrace(TAG, t);
        }
    }


    private int getProjectDonationNum(String projectId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.getProjectInfo(projectId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return 0;
            }
            return jo.optInt("userProjectDonationNum");
        } catch (Throwable t) {
            Log.i(TAG, "getProjectDonationNum err:");
            Log.printStackTrace(TAG, t);
        }
        return 0;
    }

    private Boolean canDonationToday() {
        if (Status.hasFlagToday(FLAG_CHARITY_DONATION_DONE)) {
            return false;
        }
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.getCharityAccount(ownerUserId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return false;
            }
            JSONArray charityRecords = jo.optJSONArray("charityRecords");
            if (charityRecords == null) {
                return false;
            }
            if (charityRecords.length() == 0) {
                return true;
            }
            jo = charityRecords.optJSONObject(0);
            if (jo == null) {
                return false;
            }
            long charityTime = jo.optLong("charityTime", System.currentTimeMillis());
            if (TimeUtil.isLessThanNowOfDays(charityTime)) {
                return true;
            }
            Status.flagToday(FLAG_CHARITY_DONATION_DONE);
        } catch (Throwable t) {
            Log.i(TAG, "canDonationToday err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void recordFarmGame(GameType gameType) {
        try {
            // remainingGameCount 由服务端下发，一直回正值就会每 2s 无限刷一遍；
            // 用轮次上限兜底，正常对局次数远小于此值
            int loopCount = 0;
            do {
                if (++loopCount > MAX_GAME_ROUNDS) {
                    Log.i(TAG, "小鸡乐园🎮游玩次数超过上限，本轮停止");
                    break;
                }
                // 每轮至少 2 秒，十几轮下来可能跨进只收能量时间
                if (TaskCommon.abortLoop()) {
                    return;
                }
                try {
                    JSONObject jo = new JSONObject(AntFarmRpcCall.initFarmGame(gameType.name()));
                    if (!MessageUtil.checkMemo(TAG, jo)) {
                        return;
                    }
                    // gameAward 缺失时按「未达成」继续，不能因为少一个字段就不玩这一轮
                    JSONObject gameAward = jo.optJSONObject("gameAward");
                    if (gameAward != null && gameAward.optBoolean("level3Get", false)) {
                        return;
                    }
                    if (jo.optInt("remainingGameCount", 1) == 0) {
                        return;
                    }
                    jo = new JSONObject(AntFarmRpcCall.recordFarmGame(gameType.name()));
                    if (!MessageUtil.checkMemo(TAG, jo)) {
                        return;
                    }
                    JSONArray awardInfos = jo.optJSONArray("awardInfos");
                    if (awardInfos == null) {
                        break;
                    }
                    StringBuilder award = new StringBuilder();
                    for (int i = 0; i < awardInfos.length(); i++) {
                        JSONObject awardInfo = awardInfos.optJSONObject(i);
                        if (awardInfo == null) {
                            continue;
                        }
                        award.append(awardInfo.optString("awardName", "")).append("*").append(awardInfo.optInt("awardCount", 0));
                    }
                    if (jo.has("receiveFoodCount")) {
                        award.append(";肥料*").append(jo.optString("receiveFoodCount", ""));
                    }
                    Log.farm("小鸡乐园🎮游玩[" + gameType.gameName() + "]#获得[" + award + "]");
                    if (jo.optInt("remainingGameCount", 0) > 0) {
                        continue;
                    }
                    break;
                } finally {
                    TimeUtil.sleep(2000);
                }
            } while (true);
        } catch (Throwable t) {
            Log.i(TAG, "recordFarmGame err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void listFarmTask(TaskStatus Mode) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.listFarmTask());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            String taskSceneCode = jo.optString("taskSceneCode",
                    jo.optString("sceneCode", "ANTFARM_FOOD_TASK"));
            JSONObject signList = jo.optJSONObject("signList");
            if (signList == null) {
                return;
            }
            if (sign(signList)) {
                TimeUtil.sleep(1000);
            }
            JSONArray ja = jo.optJSONArray("farmTaskList");
            if (ja == null) {
                return;
            }
            for (int i = 0; i < ja.length(); i++) {
                // 饲料任务几十个、每个都有等待，跨窗口时实时收手
                if (TaskCommon.abortLoop()) {
                    return;
                }
                jo = ja.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                TaskStatus taskStatus = TaskStatus.valueOf(jo.optString("taskStatus", ""));
                String title = jo.optString("title", "");
                //黑名单任务跳过
                if (AntFarmDoFarmTaskList.getValue().contains(title)) {
                    if (taskStatus == TaskStatus.FINISHED) {
                        receiveFarmTaskAward(jo);
                    } else if (taskStatus == TaskStatus.TODO) {
                        // 黑名单里的任务原本直接跳过。这类多为游戏或跳转第三方，
                        // 正常流程做不了，先交给链接/小游戏执行器试一次（每日有次数上限）。
                        try {
                            com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                                    new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask(
                                            "AntFarmDoFarmTaskList", title,
                                            jo.optString("desc", ""),
                                            jo.optString("targetUrl", ""),
                                            taskStatus.name())
                                            .bizKey(jo.optString("taskId", "")));
                        } catch (Throwable t) {
                            Log.printStackTrace("饲料黑名单任务交执行器失败", t);
                        }
                    }
                    continue;
                }
                if (taskStatus == TaskStatus.RECEIVED || taskStatus != Mode) {
                    continue;
                }
                if (taskStatus == TaskStatus.TODO) {
                    // 多阶段任务（如「玩一玩小游戏」）每次只推进一档，需要按
                    // rightsTimesLimit - rightsTimes 循环推满；单阶段任务 limit<=1，循环 1 次行为不变。
                    // 上限 100：部分版本 rightsTimesLimit 编码的是肥料额而非次数，避免循环爆量。
                    int rightsTimes = jo.optInt("rightsTimes", 0);
                    int rightsLimit = jo.optInt("rightsTimesLimit", 0);
                    int rounds = rightsLimit > 1 ? Math.min(rightsLimit - rightsTimes, 100) : 1;
                    if (rounds < 1) {
                        rounds = 1;
                    }
                    boolean submitted = true;
                    for (int r = 0; r < rounds; r++) {
                        if (!doFarmTask(jo, taskSceneCode)) {
                            submitted = false;
                            break;
                        }
                        if (r + 1 < rounds) {
                            TimeUtil.sleep(RandomUtil.nextInt(800, 1500));
                        }
                    }
                    if (!submitted) {
                        continue;
                    }
                }
                if (taskStatus == TaskStatus.FINISHED && !receiveFarmTaskAward(jo)) {
                    continue;
                }
                TimeUtil.sleep(1000);
            }
        } catch (Throwable t) {
            Log.i(TAG, "listFarmTask err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean sign(JSONObject SignList) {
        if (Status.hasFlagToday("farm::sign")) {
            return false;
        }
        boolean signed = false;
        try {
            String currentSignKey = SignList.optString("currentSignKey", "");
            JSONArray signList = SignList.optJSONArray("signList");
            if (signList == null) {
                return false;
            }
            for (int i = 0; i < signList.length(); i++) {
                JSONObject jo = signList.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (!currentSignKey.equals(jo.optString("signKey", ""))) {
                    continue;
                }
                if (jo.optBoolean("signed")) {
                    Log.record("庄园今日已签到");
                    signed = true;
                    return false;
                }
                int awardCount = jo.optInt("awardCount", 0);
                if (awardCount + foodStock > foodStockLimit) {
                    return false;
                }
                int currentContinuousCount = jo.optInt("currentContinuousCount", 0);
                jo = new JSONObject(AntFarmRpcCall.sign());
                if (MessageUtil.checkMemo(TAG, jo)) {
                    foodStock = jo.optInt("foodStock", 0);
                    Log.farm("饲料任务📅签到[坚持" + currentContinuousCount + "天]#获得[" + awardCount + "g饲料]");
                    signed = true;
                    return true;
                }
                return false;
            }
        } catch (Throwable t) {
            Log.i(TAG, "sign err:");
            Log.printStackTrace(TAG, t);
        } finally {
            if (signed) {
                Status.flagToday("farm::sign");
            }
        }
        return false;
    }

    private Boolean doVideoTask(String title) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryTabVideoUrl());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                //检查并标记黑名单任务
                MessageUtil.checkResultCodeAndMarkTaskBlackList("AntFarmDoFarmTaskList", title, jo);
                return false;
            }
            String videoUrl = jo.optString("videoUrl", "");
            String contentId = videoUrl.substring(videoUrl.indexOf("&contentId=") + 1, videoUrl.indexOf("&refer"));
            jo = new JSONObject(AntFarmRpcCall.videoDeliverModule(contentId));
            if (jo.optBoolean("success")) {
                TimeUtil.sleep(15100);
                jo = new JSONObject(AntFarmRpcCall.videoTrigger(contentId));
                if (jo.optBoolean("success")) {
                    return true;
                }
            }
            Log.record(jo.optString("resultMsg"));
            Log.i(jo.toString());
            //检查并标记黑名单任务
            MessageUtil.checkResultCodeAndMarkTaskBlackList("AntFarmDoFarmTaskList", title, jo);
        } catch (Throwable t) {
            Log.i(TAG, "doVideoTask err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private Boolean doAnswerTask(String title) {
        try {
            JSONObject jo = new JSONObject(DadaDailyRpcCall.home("100"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                //检查并标记黑名单任务
                MessageUtil.checkResultCodeAndMarkTaskBlackList("AntFarmDoFarmTaskList", title, jo);
                return false;
            }
            JSONObject question = jo.optJSONObject("question");
            if (question == null) {
                return false;
            }
            long questionId = question.optLong("questionId", 0L);
            JSONArray labels = question.optJSONArray("label");
            if (labels == null) {
                return false;
            }
            String answer = AnswerAI.getAnswer(question.optString("title"), JsonUtil.jsonArrayToList(labels));
            if (answer == null || answer.isEmpty()) {
                answer = labels.getString(0);
            }
            jo = new JSONObject(DadaDailyRpcCall.submit("100", answer, questionId));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                //检查并标记黑名单任务
                MessageUtil.checkResultCodeAndMarkTaskBlackList("AntFarmDoFarmTaskList", title, jo);
                return false;
            }
            JSONObject extInfo = jo.optJSONObject("extInfo");
            if (extInfo == null) {
                return false;
            }
            boolean correct = jo.optBoolean("correct", false);
            String award = extInfo.optString("award", "");
            Log.record("庄园答题📝回答" + (correct ? "正确" : "错误") + "#获得[" + award + "g饲料]");
            if (jo.has("operationConfigList")) {
                JSONArray operationConfigList = jo.optJSONArray("operationConfigList");
                if (operationConfigList == null) {
                    return false;
                }
                savePreviewQuestion(operationConfigList);
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "doAnswerTask err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void savePreviewQuestion(JSONArray operationConfigList) {
        try {
            for (int i = 0; i < operationConfigList.length(); i++) {
                JSONObject jo = operationConfigList.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                String type = jo.optString("type", "");
                if (Objects.equals(type, "PREVIEW_QUESTION")) {
                    String question = jo.optString("title", "");
                    JSONArray ja = new JSONArray(jo.optString("actionTitle", ""));
                    for (int j = 0; j < ja.length(); j++) {
                        jo = ja.optJSONObject(j);
                        if (jo == null) {
                            continue;
                        }
                        if (jo.optBoolean("correct", false)) {
                            TokenConfig.saveAnswer(question, jo.optString("title", ""));
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "saveAnswerList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /** 庄园多阶段任务列表探针：每次重拉列表取本任务最新项（含最新 taskStatus/rightsTimes），供多档循环判状态。 */
    private static JSONObject probeFarmTaskItem(String taskId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.listFarmTask());
            return GameTask.findInArray(jo.optJSONArray("farmTaskList"), "taskId", taskId);
        } catch (Throwable t) {
            return null;
        }
    }

    private Boolean doFarmTask(JSONObject task, String taskSceneCode) {
        boolean isDoTask = false;
        try {
            String title = task.optString("title", "");
            String bizKey = task.optString("bizKey", "");
            String taskId = task.optString("taskId");
            String taskType = task.optString("taskType", "");
            if (bizKey.contains("HEART_DONAT") || bizKey.equals("BAIDUJS_202512") || bizKey.equals("BABAFARM_TB")) {
                return false;
            }
            // 由业务逻辑自行处理的类型：COOK=厨房集肥料、SLEEP=睡觉、HIRE_LOW_ACTIVITY=雇佣小鸡
            // 这些任务的肥料/奖励由对应的业务链在自己的流程里自动收取，不需要通过 RPC 完成
            if ("COOK".equals(taskType) || "SLEEP".equals(taskType) || "HIRE_LOW_ACTIVITY".equals(taskType)) {
                Log.farm("饲料任务⏭️[" + title + "]由" + taskType + "业务链负责，跳过RPC");
                return false;
            }
            // 庄园多阶段浮球（MINI_GAME_MULTI_STAGE_VISIT_FLOAT_BALL）：按档位 finishTask + 领档循环，不走厂商动作码
            if (task.optString("taskPlayType", "").contains("MULTI_STAGE")) {
                String foodSc = "ANTFARM_FOOD_TASK";
                JSONObject dc = task.optJSONObject("deliveryControlItem");
                java.util.regex.Matcher sm = java.util.regex.Pattern.compile("sceneCode:([^~]+)")
                        .matcher(dc == null ? "" : dc.optString("iepTaskTracer", ""));
                if (sm.find()) {
                    foodSc = sm.group(1);
                }
                final String msSc = foodSc;
                int beforeRights = task.optInt("rightsTimes", 0);
                GameTask.MultiStageResult ms = GameTask.runMultiStageTask(
                        () -> probeFarmTaskItem(taskId),
                        () -> AntFarmRpcCall.finishTask(bizKey, msSc),
                        () -> {
                            JSONObject cur = probeFarmTaskItem(taskId);
                            return cur != null && Boolean.TRUE.equals(receiveFarmTaskAward(cur));
                        });
                return ms.finishedAll || ms.rightsTimes > beforeRights;
            }
            // 游戏任务走厂商动作/游戏行为上报，不落 doFarmTask 伪申报（会触发 1009 风控）
            String targetUrl = task.optString("targetUrl", "");
            int rightsTimes = task.optInt("rightsTimes", 0);
            int rightsLimit = task.optInt("rightsTimesLimit", 1);
            String gameKey = bizKey + (rightsLimit > 1 ? "#" + rightsTimes : "");
            String hint = GameTask.buildTaskHint(title, task);
            // 纯浏览/llrw 任务跳过游戏上报与游戏行为兜底，直接走下方本家 doFarmTask 申报
            boolean pureBrowse = GameTask.isPureBrowseTask(title, hint) || GameTask.isLlrwBrowseKey(bizKey, taskId);
            GameTask.GameReportOutcome gameOutcome = pureBrowse ? GameTask.GameReportOutcome.NOT_GAME
                    : GameTask.handleTargetUrlTask(targetUrl, "zhuangyuan",
                            gameKey, title, hint,
                            () -> TaskAttemptPolicy.isDone(probeFarmStatus(bizKey)),
                            0, new GameTask.BlacklistTarget("AntFarmDoFarmTaskList", title));
            if (gameOutcome != GameTask.GameReportOutcome.NOT_GAME) {
                isDoTask = gameOutcome == GameTask.GameReportOutcome.COMPLETED;
            } else if (!pureBrowse && ("Game".equals(task.optString("categorizationSecondLevel"))
                    || task.optString("taskPlayType", "").startsWith("MINI_GAME")
                    || bizKey.contains("multistage_gametask"))) {
                String bfFlag = "GameFarmBehavior::" + bizKey;
                if (!Boolean.TRUE.equals(Status.hasFlagToday(bfFlag))) {
                    Status.flagToday(bfFlag);
                    String appId = GameTask.extractGameAppId(targetUrl);
                    if (appId != null && appId.length() >= 12) {
                        GameEventReporter.reportPlayBehavior(appId, "zhuangyuan");
                    }
                }
                return false;
            } else if ("VIDEO_TASK".equals(taskId)) {
                // 视频任务：普通申报接口做不了，必须把"观看行为"伪造出来（见 doVideoTask）。
                // 完成判定以任务列表为准（探针复核），响应不可信；
                // 由 TaskAttemptPolicy 管节流与失败分类：同一天同一任务只伪造一次，失败不再每轮白等 15 秒
                Outcome outcome = TaskAttemptPolicy.handle("farm::video::" + title, title, null,
                        () -> attemptFarmTask(title, bizKey, taskId, taskSceneCode), Log::farm,
                        new TaskAttemptPolicy.Site("AntFarmDoFarmTaskList", "庄园饲料任务", bizKey, taskSceneCode,
                                TaskAlternative.DEFAULT_VERSION,
                                () -> doVideoTask(title),
                                (k) -> probeFarmStatus(bizKey)));
                isDoTask = outcome == Outcome.DONE || outcome == Outcome.TRIGGERED;
            } else if ("ANSWER".equals(taskId)) {
                isDoTask = doAnswerTask(title);
            } else {
                // 完成判定以任务列表为准，不以 doFarmTask 响应为准（见 TaskAttemptPolicy）
                Outcome outcome = TaskAttemptPolicy.handle("farm::task::" + bizKey, title, null,
                        () -> attemptFarmTask(title, bizKey, taskId, taskSceneCode), Log::farm,
                        new TaskAttemptPolicy.Site("AntFarmDoFarmTaskList", "庄园饲料任务", bizKey, taskSceneCode,
                                TaskAlternative.DEFAULT_VERSION,
                                (k) -> probeFarmStatus(bizKey)));
                isDoTask = outcome == Outcome.DONE || outcome == Outcome.TRIGGERED;
            }

            if (isDoTask) {
                Log.farm("饲料任务🧾完成[" + title + "]");
            } else {
                //Log.record("任务执行失败或跳过: " + title);
            }
        } catch (Throwable t) {
            Log.i(TAG, "doFarmTask err:");
            Log.printStackTrace(TAG, t);
        }
        return isDoTask;
    }

    /**
     * 饲料任务的完成尝试：两条腿——先试 {@code finishTask}，失败再走 {@code doFarmTask} 伪申报。
     * <p>结论按 {@link Outcome} 分类，交由 {@link TaskAttemptPolicy} 决定当天是否再试；
     * 完成与否一律以任务列表为准（{@link #probeFarmStatus}），响应不可信。
     * <p>这里**不返回 {@link Outcome#UNSUPPORTED}**：本方法的第二条腿
     * （{@code doFarmTask}，version 与场景码都和 {@link TaskAlternative} 的默认值一致）
     * 就是策略兜底伪申报本身，返回 UNSUPPORTED 只会把同一发请求原样再打一遍。
     */
    private Outcome attemptFarmTask(String title, String bizKey, String taskId, String taskSceneCode) {
        try {
            if (!taskId.isEmpty() && taskSceneCode != null && !taskSceneCode.isEmpty()) {
                JSONObject joFinish = new JSONObject(AntFarmRpcCall.finishTask(taskId, taskSceneCode));
                if (MessageUtil.checkSuccess(TAG, joFinish)) {
                    return Outcome.DONE;
                }
            }
            JSONObject jo = new JSONObject(AntFarmRpcCall.doFarmTask(bizKey, taskSceneCode));
            //检查并标记黑名单任务（此处是庄园饲料任务，应写入饲料黑名单而非抽抽乐）
            MessageUtil.checkResultCodeAndMarkTaskBlackList("AntFarmDoFarmTaskList", title, jo);
            if (MessageUtil.checkResultCode(TAG, jo)) {
                return Outcome.DONE;
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                return Outcome.RETRY;
            }
            // 留痕：标题被服务端改得完全不像时会落到这里（并可能被自动拉黑），
            // 日志里的 bizKey/taskId 用于后续把分派改成稳定字段
            Log.farm("饲料任务⚠️未完成[" + title + "]#bizKey=" + bizKey + "#taskId=" + taskId);
            return Outcome.UNABLE;
        } catch (Throwable t) {
            Log.i(TAG, "attemptFarmTask err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }

    /** 列表状态探针：重拉庄园饲料任务列表，按 bizKey 匹配该任务当前状态。 */
    private TaskAttemptPolicy.ProbeResult probeFarmStatus(String bizKey) {
        return TaskAttemptPolicy.probeByList(TAG, AntFarmRpcCall::listFarmTask, "farmTaskList",
                jo -> MessageUtil.checkMemo(TAG, jo),
                t -> bizKey.equals(t.optString("bizKey")) ? t.optString("taskStatus") : null);
    }

    private Boolean receiveFarmTaskAward(JSONObject task) {
        try {
            String taskId = task.optString("taskId", "");
            String awardType = task.optString("awardType", "");
            int awardCount = task.optInt("awardCount", 0);
            if (Objects.equals(awardType, "ALLPURPOSE")) {
                if (awardCount + foodStock > foodStockLimit) {
                    unReceiveTaskAward++;
                    // Log.record("领取" + awardCount + "克饲料后将超过[" + foodStockLimit + "克]上限，终止领取");
                    return false;
                }
            }
            JSONObject jo = new JSONObject(AntFarmRpcCall.receiveFarmTaskAward(taskId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                // 领奖收口：先按任务列表复核"已领到"，未确认才交自动拉黑（顺序由 TaskAward 固定）
                if (TaskAward.confirmReceivedOrBlackList("饲料领取🎖️任务",
                        k -> probeFarmStatus(task.optString("bizKey")), task.optString("bizKey"),
                        task.optString("title", ""),
                        () -> MessageUtil.checkResultCodeAndMarkTaskBlackList("AntFarmDoFarmTaskList",
                                task.optString("title", ""), jo),
                        msg -> Log.farm(msg))) {
                    return true;
                }
                if (MessageUtil.isServerBusy(jo) && !farmTaskAwardBusy) {
                    farmTaskAwardBusy = true;
                    Log.record("服务端繁忙🌧️本轮跳过剩余饲料任务领取");
                    return false;
                }
                return false;
            }
            if (awardType.equals("ALLPURPOSE")) {
                add2FoodStock(awardCount);
                String title = task.optString("title", "");
                Log.farm("饲料领取🎖️任务[" + title + "]奖励#获得[" + awardCount + "g]");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "receiveFarmTaskAward err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void checkUnReceiveTaskAward() {
        if (unReceiveTaskAward > 0) {
            Log.record("还有待领取的饲料");
            unReceiveTaskAward = 0;
            listFarmTask(TaskStatus.FINISHED);
        }
    }

    private void feedAnimal(String farmId) {
        if (feedTroughFullThisRun) {
            return;
        }
        try {
            syncAnimalStatus(ownerFarmId);
            if (foodStock < 180) {
                Log.record("剩余饲料不足以投喂小鸡");
                return;
            }
            JSONObject jo = new JSONObject(AntFarmRpcCall.feedAnimal(farmId));
            boolean ok = MessageUtil.checkMemo(TAG, jo);
            if (!ok && CODE_FEED_TROUGH_FULL.equals(jo.optString("resultCode"))) {
                // 服务端回读：饲料槽已满，本轮不再投喂（下一轮再看）
                feedTroughFullThisRun = true;
                Log.record("投喂小鸡⏭️饲料槽已满，本轮不再投喂");
                return;
            }
            if (ok) {
                int feedFood = foodStock - jo.optInt("foodStock", 0);
                add2FoodStock(-feedFood);
                Log.farm("投喂小鸡🥣消耗[" + feedFood + "g]#剩余[" + foodStock + "g饲料]");
                if (useAccelerateTool.getValue()) {
                    TimeUtil.sleep(1000);
                    useAccelerateTool();
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "feedAnimal err:");
            Log.printStackTrace(TAG, t);
        } finally {
            long updateTime = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
            String taskId = "UPDATE|FA|" + farmId;
            addChildTask(new ChildModelTask(taskId, "UPDATE", this::autoFeedAnimal, updateTime));
        }
    }

    private void listFarmTool() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.listFarmTool());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            JSONArray jaToolList = jo.optJSONArray("toolList");
            if (jaToolList == null) {
                return;
            }
            farmTools = new FarmTool[jaToolList.length()];
            for (int i = 0; i < jaToolList.length(); i++) {
                jo = jaToolList.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                farmTools[i] = new FarmTool();
                farmTools[i].toolId = jo.optString("toolId", "");
                farmTools[i].toolType = ToolType.valueOf(jo.optString("toolType", ""));
                farmTools[i].toolCount = jo.optInt("toolCount", 0);
                farmTools[i].toolHoldLimit = jo.optInt("toolHoldLimit", 20);
            }
        } catch (Throwable t) {
            Log.i(TAG, "listFarmTool err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void useAccelerateTool() {
        if (!Status.canUseAccelerateToolToday()) {
            return;
        }
        syncAnimalStatus(ownerFarmId);
        if ((!useAccelerateToolOptions.getValue().contains("useAccelerateToolContinue") && AnimalBuff.ACCELERATING.name().equals(ownerAnimal.animalBuff)) || (useAccelerateToolOptions.getValue().contains("useAccelerateToolWhenMaxEmotion") && finalScore != 100)) {
            return;
        }
        double consumeSpeed = 0d;
        double foodHaveEatten = 0d;
        long nowTime = System.currentTimeMillis() / 1000;
        for (Animal animal : animals) {
            if (animal.masterFarmId.equals(ownerFarmId)) {
                consumeSpeed = animal.consumeSpeed;
            }
            foodHaveEatten += animal.consumeSpeed * (nowTime - animal.startEatTime / 1000);
        }
        // consumeSpeed: g/s
        // AccelerateTool: -1h = -60m = -3600s
        while (foodInTrough - foodHaveEatten >= consumeSpeed * 3600 && useFarmTool(ownerFarmId, ToolType.ACCELERATETOOL)) {
            TimeUtil.sleep(1000);
            foodHaveEatten += consumeSpeed * 3600;
            Status.useAccelerateToolToday();
            if (!Status.canUseAccelerateToolToday()) {
                break;
            }
            if (!useAccelerateToolOptions.getValue().contains("useAccelerateToolContinue")) {
                break;
            }
        }
    }

    private Boolean useFarmTool(String targetFarmId, ToolType toolType) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.listFarmTool());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return false;
            }
            JSONArray jaToolList = jo.optJSONArray("toolList");
            if (jaToolList == null) {
                return false;
            }
            for (int i = 0; i < jaToolList.length(); i++) {
                jo = jaToolList.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (!toolType.name().equals(jo.optString("toolType", ""))) {
                    continue;
                }
                int toolCount = jo.optInt("toolCount");
                if (toolCount == 0) {
                    return false;
                }
                String toolId = jo.optString("toolId");
                jo = new JSONObject(AntFarmRpcCall.useFarmTool(targetFarmId, toolId, toolType.name()));
                if (MessageUtil.checkMemo(TAG, jo)) {
                    Log.farm("使用道具🎭[" + toolType.nickName() + "]#剩余" + (toolCount - 1) + "张");
                    return true;
                } else if (Objects.equals("3D16", jo.optString("resultCode", ""))) {
                    Status.flagToday("farm::useFarmToolLimit::" + toolType);
                }
                break;
            }
        } catch (Throwable t) {
            Log.i(TAG, "useFarmTool err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void feedFriend() {
        try {
            Map<String, Integer> feedFriendAnimalMap = feedFriendAnimalList.getValue();
            for (Map.Entry<String, Integer> entry : feedFriendAnimalMap.entrySet()) {
                String userId = entry.getKey();
                if (userId.equals(UserIdMap.getCurrentUid())) {
                    continue;
                }
                if (!Status.canFeedFriendToday(userId, entry.getValue())) {
                    continue;
                }
                JSONObject jo = new JSONObject(AntFarmRpcCall.enterFarm("", userId));
                if (!MessageUtil.checkMemo(TAG, jo)) {
                    continue;
                }
                // 好友农场结构缺失时只跳过该好友，不要中断整轮帮喂
                JSONObject friendFarmVO = jo.optJSONObject("farmVO");
                jo = friendFarmVO == null ? null : friendFarmVO.optJSONObject("subFarmVO");
                if (jo == null) {
                    Log.record("帮喂小鸡 跳过[" + UserIdMap.getMaskName(userId) + "]#缺少字段 farmVO.subFarmVO");
                    continue;
                }
                String friendFarmId = jo.optString("farmId", "");
                int foodInTrough = jo.optInt("foodInTrough", 0);
                
                // 食槽为空时帮喂
                if (foodInTrough == 0) {
                    JSONArray jaAnimals = jo.optJSONArray("animals");
                    if (jaAnimals == null) {
                        continue;
                    }
                    for (int j = 0; j < jaAnimals.length(); j++) {
                        JSONObject animal = jaAnimals.optJSONObject(j);
                        if (animal == null) {
                            continue;
                        }
                        String masterFarmId = animal.optString("masterFarmId", "");
                        
                        // 只处理好友自己的小鸡
                        if (masterFarmId.equals(friendFarmId)) {
                            // 检查小鸡是否太小
                            if (animal.optBoolean("littleChick", false)) {
                                Log.record("跳过帮喂：好友的小鸡太小");
                                break;
                            }
                            
                            JSONObject animalStatusVO = animal.optJSONObject("animalStatusVO");
                            if (animalStatusVO == null) {
                                continue;
                            }
                            String animalInteractStatus = animalStatusVO.optString("animalInteractStatus", "");
                            String animalFeedStatus = animalStatusVO.optString("animalFeedStatus", "");
                            
                            // 好友自己的小鸡在家且饥饿 → 帮喂
                            if (AnimalInteractStatus.HOME.name().equals(animalInteractStatus) 
                                && AnimalFeedStatus.HUNGRY.name().equals(animalFeedStatus)) {
                                feedFriendAnimal(friendFarmId);
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "feedFriend err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void feedFriendAnimal(String friendFarmId) {
        try {
            String userId = AntFarmRpcCall.farmId2UserId(friendFarmId);
            String maskName = UserIdMap.getMaskName(userId);
            Log.record("[" + maskName + "]的小鸡在挨饿");
            if (foodStock < 180) {
                Log.record("喂鸡饲料不足");
                checkUnReceiveTaskAward();
                if (foodStock < 180) {
                    return;
                }
            }
            String groupId = null;
            if (family.getValue()) {
                groupId = getFamilyGroupId(userId);
                if (StringUtil.isEmpty(groupId) || !Objects.equals(ownerGroupId, groupId)) {
                    groupId = null;
                }
            }
            if (feedFriendAnimal(friendFarmId, groupId)) {
                String s = StringUtil.isEmpty(groupId) ? "帮喂小鸡🥣帮喂好友" : "亲密家庭🏠帮喂成员";
                s = s + "[" + maskName + "]" + "的小鸡#剩余[" + foodStock + "g饲料]";
                Log.farm(s);
                Status.feedFriendToday(AntFarmRpcCall.farmId2UserId(friendFarmId));
            }
        } catch (Throwable t) {
            Log.i(TAG, "feedFriendAnimal err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean feedFriendAnimal(String friendFarmId, String groupId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.feedFriendAnimal(friendFarmId, groupId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                if (Objects.equals("391", jo.optString("resultCode"))) {
                    Status.flagToday("farm::feedFriendAnimalLimit");
                }
                return false;
            }
            int feedFood = foodStock - jo.optInt("foodStock", 0);
            if (feedFood > 0) {
                add2FoodStock(-feedFood);
                return true;
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "feedFriendAnimal err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void notifyFriend() {
        if (foodStock >= foodStockLimit) {
            return;
        }
        try {
            boolean hasNext = false;
            int pageStartSum = 0;
            // 翻页计数：只有服务端的 hasNext 一个刹车时，hasNext 恒 true + 空列表会死循环
            int pageCount = 0;
            String s;
            JSONObject jo;
            do {
                s = AntFarmRpcCall.rankingList(pageStartSum);
                jo = new JSONObject(s);
                if (!MessageUtil.checkMemo(TAG, jo)) {
                    break;
                }
                hasNext = jo.optBoolean("hasNext", false);
                JSONArray jaRankingList = jo.optJSONArray("rankingList");
                if (jaRankingList == null || jaRankingList.length() == 0) {
                    // 空列表说明分页到底（或服务端回了 hasNext=true 却没给数据），必须停
                    break;
                }
                pageStartSum += jaRankingList.length();
                for (int i = 0; i < jaRankingList.length(); i++) {
                    jo = jaRankingList.optJSONObject(i);
                    if (jo == null) {
                        continue;
                    }
                    String userId = jo.optString("userId", "");
                    String userName = UserIdMap.getMaskName(userId);
                    boolean isNotifyFriend = notifyFriendList.getValue().contains(userId);
                    if (notifyFriendType.getValue() != NotifyFriendType.NOTIFY) {
                        isNotifyFriend = !isNotifyFriend;
                    }
                    if (!isNotifyFriend || userId.equals(UserIdMap.getCurrentUid())) {
                        continue;
                    }
                    boolean starve = jo.has("actionType") && "starve_action".equals(jo.optString("actionType", ""));
                    if (jo.optBoolean("stealingAnimal", false) && !starve) {
                        jo = new JSONObject(AntFarmRpcCall.enterFarm("", userId));
                        if (!MessageUtil.checkMemo(TAG, jo)) {
                            continue;
                        }
                        JSONObject stealFarmVO = jo.optJSONObject("farmVO");
                        jo = stealFarmVO == null ? null : stealFarmVO.optJSONObject("subFarmVO");
                        if (jo == null) {
                            continue;
                        }
                        String friendFarmId = jo.optString("farmId", "");
                        JSONArray jaAnimals = jo.optJSONArray("animals");
                        if (jaAnimals == null) {
                            continue;
                        }
                        for (int j = 0; j < jaAnimals.length(); j++) {
                            jo = jaAnimals.optJSONObject(j);
                            if (jo == null) {
                                continue;
                            }
                            String animalId = jo.optString("animalId", "");
                            String masterFarmId = jo.optString("masterFarmId", "");
                            if (!masterFarmId.equals(friendFarmId) && !masterFarmId.equals(ownerFarmId)) {
                                jo = jo.optJSONObject("animalStatusVO");
                                if (jo == null) {
                                    continue;
                                }
                                if (notifyFriend(jo, friendFarmId, animalId, userName)) {
                                    break;
                                }
                            }
                        }
                    }
                }
            } while (hasNext && ++pageCount < MAX_RANKING_PAGE);
            Log.record("饲料剩余[" + foodStock + "g]");
        } catch (Throwable t) {
            Log.i(TAG, "notifyFriend err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean notifyFriend(JSONObject joAnimalStatusVO, String friendFarmId, String animalId, String user) {
        try {
            if (AnimalInteractStatus.STEALING.name().equals(joAnimalStatusVO.optString("animalInteractStatus", "")) && AnimalFeedStatus.EATING.name().equals(joAnimalStatusVO.optString("animalFeedStatus", ""))) {
                JSONObject jo = new JSONObject(AntFarmRpcCall.notifyFriend(animalId, friendFarmId));
                if (!MessageUtil.checkMemo(TAG, jo)) {
                    return false;
                }
                int rewardCount = (int) jo.optDouble("rewardCount", 0d);
                if (jo.optBoolean("refreshFoodStock", false)) {
                    foodStock = (int) jo.optDouble("finalFoodStock", 0d);
                } else {
                    add2FoodStock(rewardCount);
                }
                Log.farm("通知赶鸡📧提醒[" + user + "]被偷吃#获得[" + rewardCount + "g饲料]");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "notifyFriend err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void parseSyncAnimalStatusResponse(String resp) {
        try {
            JSONObject jo = new JSONObject(resp);
            if (!jo.has("subFarmVO")) {
                return;
            }
            // emotionInfo 只用于计算亲密值，缺失保持默认分即可
            JSONObject emotionInfo = jo.optJSONObject("emotionInfo");
            if (emotionInfo != null) {
                finalScore = emotionInfo.optDouble("finalScore", 0d);
            }
            JSONObject subFarmVO = jo.optJSONObject("subFarmVO");
            if (subFarmVO == null) {
                return;
            }
            if (subFarmVO.has("foodStock")) {
                foodStock = subFarmVO.optInt("foodStock", 0);
            }
            if (subFarmVO.has("foodInTrough")) {
                foodInTrough = subFarmVO.optInt("foodInTrough", 0);
            }
            // manureVO / manurePotList 逐层判空：缺了只说明没有可打扫的肥料盆
            JSONObject manureVO = subFarmVO.optJSONObject("manureVO");
            JSONArray manurePotList = manureVO == null ? null : manureVO.optJSONArray("manurePotList");
            if (manurePotList != null) {
                for (int i = 0; i < manurePotList.length(); i++) {
                    JSONObject manurePot = manurePotList.optJSONObject(i);
                    if (manurePot == null) {
                        continue;
                    }
                    if (manurePot.optInt("manurePotNum", 0) >= 100) {
                        JSONObject joManurePot = new JSONObject(AntFarmRpcCall.collectManurePot(manurePot.optString("manurePotNO", "")));
                        if (joManurePot.optBoolean("success")) {
                            int collectManurePotNum = joManurePot.optInt("collectManurePotNum", 0);
                            Log.farm("打扫鸡屎🧹获得[" + collectManurePotNum + "g肥料]");
                        }
                    }
                }
            }
            ownerFarmId = subFarmVO.optString("farmId", "");
            JSONObject farmProduce = subFarmVO.optJSONObject("farmProduce");
            if (farmProduce == null) {
                return;
            }
            benevolenceScore = farmProduce.optDouble("benevolenceScore", 0d);
            if (subFarmVO.has("rewardList")) {
                JSONArray jaRewardList = subFarmVO.optJSONArray("rewardList");
                if (jaRewardList == null) {
                    return;
                }
                if (jaRewardList.length() > 0) {
                    rewardList = new RewardFriend[jaRewardList.length()];
                    for (int i = 0; i < rewardList.length; i++) {
                        JSONObject joRewardList = jaRewardList.optJSONObject(i);
                        if (joRewardList == null) {
                            continue;
                        }
                        if (rewardList[i] == null) {
                            rewardList[i] = new RewardFriend();
                        }
                        rewardList[i].consistencyKey = joRewardList.optString("consistencyKey", "");
                        rewardList[i].friendId = joRewardList.optString("friendId", "");
                        rewardList[i].time = joRewardList.optString("time", "");
                    }
                }
            }
            JSONArray jaAnimals = subFarmVO.optJSONArray("animals");
            if (jaAnimals == null) {
                return;
            }
            animals = new Animal[jaAnimals.length()];
            for (int i = 0; i < animals.length; i++) {
                Animal animal = new Animal();
                JSONObject animalJsonObject = jaAnimals.optJSONObject(i);
                if (animalJsonObject == null) {
                    continue;
                }
                // NPC 条目可能缺字段：一律 opt 取值，避免一只 NPC 让整段 animals 解析中断
                //（中断后 animals 为 null，依赖它的雇佣/喂食/task 逻辑会静默跳过）
                animal.animalId = animalJsonObject.optString("animalId", "");
                animal.currentFarmId = animalJsonObject.optString("currentFarmId", "");
                animal.masterFarmId = animalJsonObject.optString("masterFarmId", "");
                animal.animalBuff = animalJsonObject.optString("animalBuff", "");
                animal.subAnimalType = animalJsonObject.optString("subAnimalType", "");
                animal.currentFarmMasterUserId = animalJsonObject.optString("currentFarmMasterUserId", "");
                animal.locationType = animalJsonObject.optString("locationType", "");
                JSONObject animalStatusVO = animalJsonObject.optJSONObject("animalStatusVO");
                if (animalStatusVO != null) {
                    animal.animalFeedStatus = animalStatusVO.optString("animalFeedStatus", "");
                    animal.animalInteractStatus = animalStatusVO.optString("animalInteractStatus", "");
                }
                animal.startEatTime = animalJsonObject.optLong("startEatTime");
                animal.beHiredEndTime = animalJsonObject.optLong("beHiredEndTime");
                animal.consumeSpeed = animalJsonObject.optDouble("consumeSpeed");
                animal.foodHaveEatten = animalJsonObject.optDouble("foodHaveEatten");
                if (animal.masterFarmId.equals(ownerFarmId)) {
                    ownerAnimal = animal;
                }
                animals[i] = animal;
            }
        } catch (Throwable t) {
            Log.i(TAG, "parseSyncAnimalStatusResponse err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void add2FoodStock(int i) {
        foodStock += i;
        if (foodStock > foodStockLimit) {
            foodStock = foodStockLimit;
        }
        if (foodStock < 0) {
            foodStock = 0;
        }
    }

    private void collectDailyFoodMaterial(String userId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterKitchen(userId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            boolean canCollectDailyFoodMaterial = jo.optBoolean("canCollectDailyFoodMaterial", false);
            int dailyFoodMaterialAmount = jo.optInt("dailyFoodMaterialAmount", 0);
            int garbageAmount = jo.optInt("garbageAmount", 0);
            if (jo.has("orchardFoodMaterialStatus")) {
                JSONObject orchardFoodMaterialStatus = jo.optJSONObject("orchardFoodMaterialStatus");
                if (orchardFoodMaterialStatus == null) {
                    return;
                }
                if ("FINISHED".equals(orchardFoodMaterialStatus.optString("foodStatus"))) {
                    jo = new JSONObject(AntFarmRpcCall.farmFoodMaterialCollect());
                    if ("100".equals(jo.optString("resultCode", ""))) {
                        Log.farm("小鸡厨房👨🏻‍🍳农场食材#领取[" + jo.optInt("foodMaterialAddCount", 0) + "g食材]");
                    } else {
                        Log.i(TAG, jo.toString());
                    }
                }
            }
            if (canCollectDailyFoodMaterial) {
                jo = new JSONObject(AntFarmRpcCall.collectDailyFoodMaterial(dailyFoodMaterialAmount));
                if (MessageUtil.checkMemo(TAG, jo)) {
                    Log.farm("小鸡厨房👨🏻‍🍳今日食材#领取[" + dailyFoodMaterialAmount + "g食材]");
                }
            }
            if (garbageAmount > 0) {
                jo = new JSONObject(AntFarmRpcCall.collectKitchenGarbage());
                if (MessageUtil.checkMemo(TAG, jo)) {
                    Log.farm("小鸡厨房👨🏻‍🍳收集厨余#获得[" + jo.optInt("recievedKitchenGarbageAmount", 0) + "g肥料]");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "collectDailyFoodMaterial err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void collectDailyLimitedFoodMaterial() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryFoodMaterialPack());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            boolean canCollectDailyLimitedFoodMaterial = jo.optBoolean("canCollectDailyLimitedFoodMaterial", false);
            if (canCollectDailyLimitedFoodMaterial) {
                int dailyLimitedFoodMaterialAmount = jo.optInt("dailyLimitedFoodMaterialAmount", 0);
                // 字段缺失/为 0 时发请求只会拿到失败；M 的改法是直接返回
                if (dailyLimitedFoodMaterialAmount <= 0) {
                    return;
                }
                jo = new JSONObject(AntFarmRpcCall.collectDailyLimitedFoodMaterial(dailyLimitedFoodMaterialAmount));
                if (MessageUtil.checkMemo(TAG, jo)) {
                    Log.farm("小鸡厨房👨🏻‍🍳领取[爱心食材店食材]#" + dailyLimitedFoodMaterialAmount + "g");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "collectDailyLimitedFoodMaterial err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void cook(String userId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterKitchen(userId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            int cookTimesAllowed = jo.optInt("cookTimesAllowed", 0);
            if (cookTimesAllowed > 0) {
                for (int i = 0; i < cookTimesAllowed; i++) {
                    jo = new JSONObject(AntFarmRpcCall.cook(userId));
                    if (MessageUtil.checkMemo(TAG, jo)) {
                        JSONObject cuisineVO = jo.optJSONObject("cuisineVO");
                        if (cuisineVO == null) {
                            continue;
                        }
                        Log.farm("小鸡厨房👨🏻‍🍳制作[" + cuisineVO.optString("name", "") + "]");
                    }
                    TimeUtil.sleep(RandomUtil.nextInt(150, 451));
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "cook err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private List<JSONObject> getSortedCuisineList(JSONArray cuisineList) {
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < cuisineList.length(); i++) {
            list.add(cuisineList.optJSONObject(i));
        }
        Collections.sort(list, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject jsonObject1, JSONObject jsonObject2) {
                int count1 = jsonObject1.optInt("count");
                int count2 = jsonObject2.optInt("count");
                return count2 - count1;
            }
        });
        return list;
    }

    /**
     * 使用特殊食品（美食）喂鸡：放在亲密家庭之后执行，确保家庭请客优先消耗美食。
     *
     * <p>先同步动物状态刷新 ownerAnimal 与 cuisineList，再判断小鸡是否在家并喂食。
     */
    private void useSpecialFood() {
        try {
            if (!Status.canUseSpecialFoodToday()) {
                return;
            }
            String resp = AntFarmRpcCall.syncAnimalStatus(ownerFarmId);
            JSONObject jo = new JSONObject(resp);
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            parseSyncAnimalStatusResponse(resp);
            if (!AnimalInteractStatus.HOME.name().equals(ownerAnimal.animalInteractStatus)
                    || AnimalFeedStatus.SLEEPY.name().equals(ownerAnimal.animalFeedStatus)
                    || !Status.canUseSpecialFoodToday()) {
                return;
            }
            JSONArray cuisineList = jo.optJSONArray("cuisineList");
            if (cuisineList != null && cuisineList.length() > 0) {
                useFarmFood(cuisineList);
            }
        } catch (Throwable t) {
            Log.i(TAG, "useSpecialFood err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void useFarmFood(JSONArray cuisineList) {
        try {
            List<JSONObject> list = getSortedCuisineList(cuisineList);
            for (int i = 0; i < list.size(); i++) {
                if (!useFarmFood(list.get(i))) {
                    return;
                }
                // 用食材是消耗类操作，连着做多道菜更容易被判成脚本行为（1009）
                TimeUtil.sleep(RandomUtil.nextInt(150, 451));
            }
        } catch (Throwable t) {
            Log.i(TAG, "useFarmFood err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean useFarmFood(JSONObject cuisine) {
        if (!Status.canUseSpecialFoodToday()) {
            return false;
        }
        try {
            String cookbookId = cuisine.optString("cookbookId", "");
            String cuisineId = cuisine.optString("cuisineId", "");
            String name = cuisine.optString("name", "");
            int count = cuisine.optInt("count", 0);
            for (int j = 0; j < count; j++) {
                JSONObject jo = new JSONObject(AntFarmRpcCall.useFarmFood(cookbookId, cuisineId));
                if (!MessageUtil.checkMemo(TAG, jo)) {
                    return false;
                }
                // 使用美食成功但缺 foodEffect 时，仅日志少一个数字
                JSONObject foodEffect = jo.optJSONObject("foodEffect");
                double deltaProduce = foodEffect == null ? 0d : foodEffect.optDouble("deltaProduce", 0d);
                Log.farm("使用美食🍱[" + name + "]#加速" + deltaProduce + "颗爱心鸡蛋");
                Status.useSpecialFoodToday();
                if (!Status.canUseSpecialFoodToday()) {
                    break;
                }
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "useFarmFood err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void drawLotteryPlus(JSONObject lotteryPlusInfo) {
        try {
            if (!lotteryPlusInfo.has("userSevenDaysGiftsItem")) {
                return;
            }
            String itemId = lotteryPlusInfo.optString("itemId", "");
            JSONObject jo = lotteryPlusInfo.optJSONObject("userSevenDaysGiftsItem");
            if (jo == null) {
                return;
            }
            JSONArray ja = jo.optJSONArray("userEverydayGiftItems");
            if (ja == null) {
                return;
            }
            for (int i = 0; i < ja.length(); i++) {
                jo = ja.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (jo.optString("itemId", "").equals(itemId)) {
                    if (!jo.optBoolean("received", false)) {
                        String singleDesc = jo.optString("singleDesc", "");
                        int awardCount = jo.optInt("awardCount", 0);
                        if (singleDesc.contains("饲料") && awardCount + foodStock > foodStockLimit) {
                            Log.record("暂停领取[" + awardCount + "]克饲料，上限为[" + foodStockLimit + "]克");
                            break;
                        }
                        jo = new JSONObject(AntFarmRpcCall.drawLotteryPlus());
                        if (MessageUtil.checkMemo(TAG, jo)) {
                            Log.farm("惊喜礼包🎁[" + singleDesc + "*" + awardCount + "]");
                        }
                    } else {
                        Log.record("当日奖励已领取");
                    }
                    break;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "drawLotteryPlus err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void visitFriend() {
        Map<String, Integer> map = visitFriendList.getValue();
        for (Map.Entry<String, Integer> entry : map.entrySet()) {
            String userId = entry.getKey();
            Integer countLimit = entry.getValue();
            if (userId.equals(UserIdMap.getCurrentUid())) {
                continue;
            }
            if (Status.canVisitFriendToday(userId, countLimit)) {
                visitFriend(userId, countLimit);
            }
        }
    }

    private void visitFriend(String userId, int countLimit) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterFarm(userId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            JSONObject farmVO = jo.optJSONObject("farmVO");
            if (farmVO == null) {
                return;
            }
            foodStock = farmVO.optInt("foodStock", 0);
            JSONObject subFarmVO = farmVO.optJSONObject("subFarmVO");
            if (subFarmVO == null) {
                return;
            }
            if (subFarmVO.optBoolean("visitedToday", true)) {
                Status.flagToday("farm::visitFriendLimit::" + userId);
                return;
            }
            String farmId = subFarmVO.optString("farmId", "");
            while (Status.canVisitFriendToday(userId, countLimit) && foodStock >= 10) {
                jo = new JSONObject(AntFarmRpcCall.visitFriend(farmId));
                if (!MessageUtil.checkMemo(TAG, jo)) {
                    break;
                }
                TimeUtil.sleep(1000);
                Status.visitFriendToday(userId);
                foodStock = jo.optInt("foodStock", 0);
                Log.farm("赠送麦子🌾赠送[" + UserIdMap.getMaskName(userId) + "]麦子#消耗[" + jo.optInt("giveFoodNum", 0) + "g饲料]");
                if (jo.optBoolean("isReachLimit")) {
                    Log.record("今日给[" + UserIdMap.getMaskName(userId) + "]送麦子已达上限");
                    Status.flagToday("farm::visitFriendLimit::" + userId);
                    break;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "visitFriend err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void acceptGift() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.acceptGift());
            if (MessageUtil.checkMemo(TAG, jo)) {
                int receiveFoodNum = jo.optInt("receiveFoodNum", 0);
                Log.farm("收取麦子🌾[" + receiveFoodNum + "g]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "acceptGift err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void queryChickenDiary(String queryDayStr) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryChickenDiary(queryDayStr));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONObject data = jo.optJSONObject("data");
            if (data == null) {
                return;
            }
            JSONObject chickenDiary = data.optJSONObject("chickenDiary");
            if (chickenDiary == null) {
                return;
            }
            String diaryDateStr = chickenDiary.optString("diaryDateStr", "");
            if (data.has("hasTietie")) {
                if (!data.optBoolean("hasTietie", true)) {
                    jo = new JSONObject(AntFarmRpcCall.diaryTietie(diaryDateStr, "NEW"));
                    if (MessageUtil.checkMemo(TAG, jo)) {
                        String prizeType = jo.optString("prizeType", "");
                        int prizeNum = jo.optInt("prizeNum", 0);
                        Log.farm("贴贴小鸡💞奖励[" + prizeType + "*" + prizeNum + "]");
                    }
                    if (!chickenDiary.has("statisticsList")) {
                        return;
                    }
                    JSONArray statisticsList = chickenDiary.optJSONArray("statisticsList");
                    if (statisticsList == null) {
                        return;
                    }
                    if (statisticsList.length() > 0) {
                        for (int i = 0; i < statisticsList.length(); i++) {
                            JSONObject tietieStatus = statisticsList.optJSONObject(i);
                            if (tietieStatus == null) {
                                continue;
                            }
                            String tietieRoleId = tietieStatus.optString("tietieRoleId", "");
                            jo = new JSONObject(AntFarmRpcCall.diaryTietie(diaryDateStr, tietieRoleId));
                            if (MessageUtil.checkMemo(TAG, jo)) {
                                String prizeType = jo.optString("prizeType", "");
                                int prizeNum = jo.optInt("prizeNum", 0);
                                Log.farm("贴贴小鸡💞奖励[" + prizeType + "*" + prizeNum + "]");
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryChickenDiary err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void queryChickenDiaryList() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryChickenDiaryList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            // data 缺失时原来直接 NPE，整轮日记任务中断
            JSONObject diaryData = jo.optJSONObject("data");
            JSONArray chickenDiaryBriefList = diaryData == null ? null : diaryData.optJSONArray("chickenDiaryBriefList");
            if (chickenDiaryBriefList != null && chickenDiaryBriefList.length() > 0) {
                for (int i = 0; i < chickenDiaryBriefList.length(); i++) {
                    jo = chickenDiaryBriefList.optJSONObject(i);
                    if (jo == null) {
                        continue;
                    }
                    if (!jo.optBoolean("read", true)) {
                        String dateStr = jo.optString("dateStr", "");
                        queryChickenDiary(dateStr);
                        TimeUtil.sleep(300);
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryChickenDiaryList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void visitAnimal() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.visitAnimal());
            if (!MessageUtil.checkMemo(TAG, jo) || !jo.has("talkConfigs")) {
                return;
            }

            JSONArray talkNodes = jo.optJSONArray("talkNodes");
            if (talkNodes == null) {
                return;
            }
            JSONArray talkConfigs = jo.optJSONArray("talkConfigs");
            if (talkConfigs == null) {
                return;
            }
            JSONObject data = talkConfigs.optJSONObject(0);
            if (data == null) {
                return;
            }
            String farmId = data.optString("farmId", "");
            jo = new JSONObject(AntFarmRpcCall.feedFriendAnimalVisit(farmId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            JSONArray actionNodes = null;
            for (int i = 0; i < talkNodes.length(); i++) {
                jo = talkNodes.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (jo.has("actionNodes")) {
                    actionNodes = jo.optJSONArray("actionNodes");
                    if (actionNodes == null) {
                        continue;
                    }
                    break;
                }
            }
            if (actionNodes == null) {
                return;
            }
            for (int i = 0; i < actionNodes.length(); i++) {
                jo = actionNodes.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (!"FEED".equals(jo.optString("type", ""))) {
                    continue;
                }
                String consistencyKey = jo.optString("consistencyKey", "");
                jo = new JSONObject(AntFarmRpcCall.visitAnimalSendPrize(consistencyKey));
                if (MessageUtil.checkMemo(TAG, jo)) {
                    String prizeName = jo.optString("prizeName", "");
                    String userMaskName = UserIdMap.getMaskName(AntFarmRpcCall.farmId2UserId(farmId));
                    Log.farm("小鸡到访💞投喂[" + userMaskName + "]#获得[" + prizeName + "]");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "visitAnimal err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /** 乐园任务场景码，仅处理该场景下的任务 */
    private static final String LEYUAN_DAILY_TASK_SCENE_CODE = "ANTFARM_LEYUAN_DAILY_TASK";
    /** 「玩游戏累计开宝箱」任务的固定 taskType，领奖前要求已开箱数达标 */
    private static final String LEYUAN_OPEN_BOX_TASK_TYPE = "2026cc_GAME_ljkbx";
    /** 开宝箱领奖前置数量 */
    private static final int LEYUAN_OPEN_BOX_TARGET_COUNT = 10;

    /**
     * 乐园限定活动：改为服务端任务列表驱动。
     * <p>
     * 浏览类任务（bizInfo.actionType=VIEW）在 TODO 或「已领但次数未满」时先提交完成，再回查领奖；
     * 领奖数量按 totalAwardCount-alreadyReceiveAwardCount 计算，并保留「累计开宝箱满 10 个」的前置条件。
     */
    private void queryOptionalPlay() {
        try {
            // 每个任务本轮最多上报一次：同一次运行内响应"成功"不代表服务端真的落态
            // （实测「抢先试玩爆款新游」这类 COUNT_DOWN 广告任务恒回成功却一直是 TODO），
            // 若不记已试集合会在多轮里重复领奖 + 重复申报
            Set<String> attempted = new HashSet<>();
            for (int round = 0; round < 3; round++) {
                JSONObject jo = new JSONObject(AntFarmRpcCall.queryOptionalPlay());
                if (!MessageUtil.checkSuccess(TAG, jo)) {
                    return;
                }
                JSONObject taskTriggerPlayInfo = jo.optJSONObject("taskTriggerPlayInfo");
                JSONArray taskList = taskTriggerPlayInfo == null ? null : taskTriggerPlayInfo.optJSONArray("taskList");
                if (taskList == null) {
                    return;
                }
                boolean progressed = false;
                for (int j = 0; j < taskList.length(); j++) {
                    JSONObject task = taskList.optJSONObject(j);
                    if (task == null) {
                        continue;
                    }
                    String sceneCode = task.optString("sceneCode");
                    if (!LEYUAN_DAILY_TASK_SCENE_CODE.equals(sceneCode)) {
                        continue;
                    }
                    String taskType = task.optString("taskType");
                    String taskStatus = task.optString("taskStatus");
                    JSONObject bizInfo = task.optJSONObject("bizInfo");
                    String title = bizInfo == null ? taskType : bizInfo.optString("title", taskType);
                    String actionType = bizInfo == null ? "" : bizInfo.optString("actionType");
                    if (taskType.isEmpty()) {
                        continue;
                    }
                    // 同一 taskType 可能分多阶段（rightsTimes 递增），用序号区分，避免误判为已试
                    String attemptKey = taskType + "#" + task.optInt("rightsTimes");

                    // 底线：交易/支付/充值类一律不申报、一次即永久拉黑，绝不伪造。
                    // 必须同时查 groupId：充值的 taskType 可能不含关键词，真正的判据在 groupId
                    String groupId = task.optString("groupId");
                    if (TaskAlternative.isTransactionTask(taskType)
                            || TaskAlternative.isTransactionTask(groupId)
                            || TaskAlternative.isTransactionTask(sceneCode)) {
                        MessageUtil.MarkTaskBlackListPermanent("AntFarm", "AntFarmDrawMachineTaskList",
                                "庄园乐园限定任务", title);
                        Log.farm("小鸡乐园⏭️交易/履约类[" + title + "]#不申报，已永久拉黑");
                        continue;
                    }

                    if ("FINISHED".equals(taskStatus)) {
                        // 前置条件未满足时保留待领取，不领奖也不算进展
                        if (LEYUAN_OPEN_BOX_TASK_TYPE.equals(taskType) && !hasOpenedEnoughGameCenterBoxes()) {
                            Log.farm("小鸡乐园🎖️[" + title + "]已完成但开箱数未达" + LEYUAN_OPEN_BOX_TARGET_COUNT + "个，暂不领奖");
                            continue;
                        }
                        int unreceived = task.optInt("totalAwardCount") - task.optInt("alreadyReceiveAwardCount");
                        int awardCountForReceive = unreceived > 0 ? unreceived
                                : (task.optInt("awardCount") > 0 ? task.optInt("awardCount")
                                : task.optInt("nextStageAwardCount"));
                        if (awardCountForReceive <= 0) {
                            Log.farm("小鸡乐园🎖️[" + title + "]缺少可领取奖励数量，跳过");
                            continue;
                        }
                        if (!attempted.add(attemptKey + "@award")) {
                            continue;
                        }
                        JSONObject joReceived = new JSONObject(
                                AntFarmRpcCall.receiveTaskAwardantfarm(awardCountForReceive, sceneCode, taskType));
                        if (MessageUtil.checkSuccess(TAG, joReceived)) {
                            JSONObject taskConfigResultVO = joReceived.optJSONObject("taskConfigResultVO");
                            String awardType = taskConfigResultVO == null ? "" : taskConfigResultVO.optString("awardType");
                            Log.farm("小鸡乐园🎖️领取[" + title + "]奖励[" + awardType + "*"
                                    + joReceived.optInt("incAwardCount") + "]");
                            progressed = true;
                        } else {
                            // 领奖失败保留原始响应，交给下一轮回查状态
                            Log.record("小鸡乐园🎖️[" + title + "]领奖失败:" + joReceived);
                        }
                        TimeUtil.sleep(500);
                    } else if ("TODO".equals(taskStatus) || "RECEIVED".equals(taskStatus)) {
                        // 浏览/游戏/时长任务：TODO 需先完成；RECEIVED 但次数未满属于可重复任务
                        int rightsTimes = task.optInt("rightsTimes");
                        int rightsTimesLimit = task.optInt("rightsTimesLimit");
                        if ("RECEIVED".equals(taskStatus) && rightsTimesLimit > 0 && rightsTimes >= rightsTimesLimit) {
                            continue;
                        }
                        if (!attempted.add(attemptKey)) {
                            continue;
                        }
                        // 多档任务的档位必须进定位键：TaskAttemptPolicy 的「当天只试一次」按键记账，
                        // 各档共用一个键会让首档落下的当日标记把后续档位全挡下、任务停在第一档。
                        // 单次任务保持原键，语义不变。
                        String policyKey = "farm::optionalplay::" + sceneCode + "/" + taskType
                                + (rightsTimesLimit > 1 ? "#" + rightsTimes : "");
                        String label = rightsTimesLimit > 1
                                ? title + "(" + (rightsTimes + 1) + "/" + rightsTimesLimit + ")" : title;
                        // 开箱类任务（累计开箱 N 个）由开箱流程处理，申报对它是无效动作，跳过申报
                        if ("ACC_UNWRAP".equals(actionType) || "UNWRAP".equals(actionType)
                                || LEYUAN_OPEN_BOX_TASK_TYPE.equals(taskType)) {
                            if (!Status.hasFlagToday("farm::optionalplay::unwrapSkip::" + taskType)) {
                                Status.flagToday("farm::optionalplay::unwrapSkip::" + taskType);
                                Log.record("小鸡乐园⏭️[" + title + "]#开箱类任务由开箱流程处理，跳过申报");
                            }
                            continue;
                        }
                        // 非浏览类（游戏/倒计时/时长）任务：统一游戏上报（倒计时极速结项），不走伪申报
                        if (!"VIEW".equals(actionType)) {
                            java.util.function.BooleanSupplier verifyDone =
                                    () -> TaskAttemptPolicy.isDone(probeOptionalPlayStatus(sceneCode, taskType));
                            GameTask.GameReportOutcome gameOutcome = GameTask.isCountDownGameTask(bizInfo)
                                    ? GameTask.finishDurationTaskFast(
                                            "farmOpt::" + sceneCode + "/" + taskType + "#" + rightsTimes,
                                            verifyDone,
                                            () -> AntFarmRpcCall.finishTask(taskType, sceneCode))
                                    : GameTask.handleTargetUrlTask(
                                            bizInfo.optString("targetUrl", ""), "zhuangyuan",
                                            taskType + "#" + rightsTimes, label, verifyDone,
                                            new GameTask.BlacklistTarget("AntFarmDrawMachineTaskList", title));
                            if (gameOutcome != GameTask.GameReportOutcome.NOT_GAME) {
                                if (gameOutcome == GameTask.GameReportOutcome.COMPLETED) {
                                    Log.farm("小鸡乐园✅[" + label + "]已上报");
                                    progressed = true;
                                } else {
                                    Log.record("小鸡乐园🎮[" + label + "]已尝试上报#结果=" + gameOutcome);
                                }
                                continue;
                            }
                            // 识别不出游戏 appId / 纯浏览判据命中：仍走下方原策略
                        }
                        // 走统一策略：完成后按列表核对，400000040 时由策略代为伪申报；
                        // 做不了的当天只试一次、临时故障留待下一轮
                        TaskAttemptPolicy.Site playSite = new TaskAttemptPolicy.Site(
                                "AntFarmDrawMachineTaskList", "庄园乐园限定任务",
                                taskType, sceneCode, TaskAlternative.DEFAULT_VERSION, null,
                                (k) -> probeOptionalPlayStatus(sceneCode, taskType),
                                (k) -> probeOptionalPlayExhausted(sceneCode, taskType));
                        if (rightsTimesLimit > 1 && rightsTimes + 1 < rightsTimesLimit) {
                            // 多档里程碑的中间档（这次做完还有余量）：列表要打满才变完成，
                            // 列表复核会把它误判"未完成"，进而挡住后续档位
                            playSite = playSite.withTrustResponse();
                        }
                        Outcome outcome = TaskAttemptPolicy.handle(policyKey, label, null,
                                () -> attemptOptionalPlayTask(sceneCode, taskType, label), Log::farm,
                                playSite);
                        // 只有真正推进了才算"本轮有新动作"：做不了（UNABLE）与临时故障（RETRY）
                        // 不该让外层重拉列表空转，被当日标记挡下（TRIED_TODAY）同样不算
                        if (outcome == Outcome.DONE || outcome == Outcome.TRIGGERED
                                || outcome == Outcome.AWARDED) {
                            progressed = true;
                        }
                    }
                }
                if (!progressed) {
                    break;
                }
                TimeUtil.sleep(1000);
            }
        } catch (Throwable th) {
            Log.i(TAG, "queryOptionalPlay err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /**
     * 乐园限定任务完成上报：{@code com.alipay.antieptask.finishTaskantfarm}。
     * <p>结论按 {@link Outcome} 分类，交由 {@link TaskAttemptPolicy} 决定当天是否再试；
     * 完成与否以任务列表为准（{@link #probeOptionalPlayStatus}），响应不可信。
     */
    private Outcome attemptOptionalPlayTask(String sceneCode, String taskType, String taskTitle) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.finishLeyuanTask(sceneCode, taskType));
            if (MessageUtil.checkSuccess(TAG, jo)) {
                Log.farm("小鸡乐园🧾完成[" + taskTitle + "]");
                return Outcome.DONE;
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                // 可重试/服务端繁忙不拉黑，留给下一轮
                return Outcome.RETRY;
            }
            // 不支持rpc调用（400000040）→ 由 TaskAttemptPolicy 代为伪申报
            if (TaskAlternative.hit(jo, sceneCode)) {
                return Outcome.UNSUPPORTED;
            }
            Log.record("小鸡乐园🧾[" + taskTitle + "]任务完成失败:" + jo);
            return Outcome.UNABLE;
        } catch (Throwable t) {
            Log.i(TAG, "attemptOptionalPlayTask err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }

    /** 乐园限定任务探针：重拉列表，按 sceneCode+taskType 匹配该任务当前状态（任务数组嵌在 taskTriggerPlayInfo 内层）。 */
    private TaskAttemptPolicy.ProbeResult probeOptionalPlayStatus(String sceneCode, String taskType) {
        return TaskAttemptPolicy.probeByNestedList(TAG, AntFarmRpcCall::queryOptionalPlay,
                jo -> MessageUtil.checkSuccess(TAG, jo),
                jo -> {
                    JSONObject playInfo = jo.optJSONObject("taskTriggerPlayInfo");
                    return playInfo == null ? null : playInfo.optJSONArray("taskList");
                },
                task -> taskType.equals(task.optString("taskType")) && sceneCode.equals(task.optString("sceneCode"))
                        ? task.optString("taskStatus") : null);
    }

    /**
     * 乐园限定任务打满判据：{@code rightsTimes} 已达 {@code rightsTimesLimit}。
     * <p>命中只打当日标记、不进黑名单——这类任务每日重置，次日随 status.json 跨天清空自动恢复尝试。
     */
    private boolean probeOptionalPlayExhausted(String sceneCode, String taskType) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryOptionalPlay());
            if (!MessageUtil.checkSuccess(TAG, jo)) {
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
            Log.i(TAG, "probeOptionalPlayExhausted err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /** 玩游戏累计开宝箱是否已达到领奖要求（以今日已开箱数为准） */
    private boolean hasOpenedEnoughGameCenterBoxes() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryGameList());
            JSONObject resData = jo.optJSONObject("resData");
            JSONObject drawRights = resData == null ? null : resData.optJSONObject("gameCenterDrawRights");
            if (drawRights == null) {
                drawRights = jo.optJSONObject("gameCenterDrawRights");
            }
            if (drawRights == null) {
                Log.farm("小鸡乐园🎖️无法确认已开箱数量，暂不领奖");
                return false;
            }
            int used = drawRights.optInt("usedQuota", -1);
            if (used < 0) {
                Log.farm("小鸡乐园🎖️无法确认已开箱数量，暂不领奖");
                return false;
            }
            return used >= LEYUAN_OPEN_BOX_TARGET_COUNT;
        } catch (Throwable th) {
            Log.i(TAG, "hasOpenedEnoughGameCenterBoxes err:");
            Log.printStackTrace(TAG, th);
            return false;
        }
    }

    //小鸡乐园兑奖
    // skuId, sku
    Map<String, JSONObject> skuInfo = new HashMap<>();

    private void gameCenterBuyMallItem() {
        try {
            // 清单当日拉一次即可：一次商城首页 + 每个 SPU 一次详情，且它同时是配置页兑奖选项的来源，
            // 不能完全不拉；拉不到 SKU 就不打标记，留给下一轮重试
            if (!Status.hasFlagToday("farm::mallSkuList") && getAllSkuInfo()) {
                Status.flagToday("farm::mallSkuList");
            }
            Map<String, Integer> buyList = gameCenterBuyMallItemList.getValue();
            for (Map.Entry<String, Integer> entry : buyList.entrySet()) {
                String skuId = entry.getKey();
                Integer count = entry.getValue();
                if (count == null || count < 0) {
                    continue;
                }
                while (Status.canGameCenterBuyMallItemToday(skuId, count) && BuyMallItem(skuId)) {
                    TimeUtil.sleep(3000);
                }
            }
            // 新开关已独立调度时不再重复执行，保留仅开启「乐园集市」用户的原有行为
            if (!leyuanDailyTask.getValue()) {
                queryOptionalPlay();
            }
        } catch (Throwable t) {
            Log.i(TAG, "gameCenterBuyMallItem err:");
            Log.printStackTrace(TAG, t);
        }
    }

    // 获取乐币购买商店列表
    private JSONArray getGameCenterMallItemList(String bizType) {
        JSONArray mallItemSimpleList = null;
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.getMallHome(bizType));
            if (MessageUtil.checkSuccess(TAG, jo)) {
                mallItemSimpleList = jo.optJSONArray("mallItemSimpleList");
            }
        } catch (Throwable th) {
            Log.i(TAG, "getGameCenterMallItemList err:");
            Log.printStackTrace(TAG, th);
        }
        return mallItemSimpleList;
    }

    // 获取乐园商店所有商品信息
    /**
     * 获取乐园商店所有商品信息。
     *
     * @return 是否真的取到 SKU（调用方据此决定要不要打当日标记，取不到时留给下一轮重试）
     */
    private boolean getAllSkuInfo() {
        try {
            int before = skuInfo.size();
            JSONArray mallItemSimpleList = getGameCenterMallItemList("ANTFARM_GAME_CENTER");
            if (mallItemSimpleList == null) {
                return false;
            }
            for (int i = 0; i < mallItemSimpleList.length(); i++) {
                JSONObject itemInfoVO = mallItemSimpleList.optJSONObject(i);
                if (itemInfoVO == null) {
                    continue;
                }
                getSkuInfoByItemInfoVO(itemInfoVO);
            }
            return skuInfo.size() > before;
        } catch (Throwable th) {
            Log.i(TAG, "getAllSkuInfo err:");
            Log.printStackTrace(TAG, th);
            return false;
        }
    }

    private void getSkuInfoBySpuId(String spuId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.getMallItemDetail(spuId));
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }
            // getMallItemDetail 的真实响应顶层是 mallItemDetail（不是 spuItemInfoVO）
            parseMallItemDetail(jo.optJSONObject("mallItemDetail"));
        } catch (Throwable th) {
            Log.i(TAG, "getSkuInfoBySpuId err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private void getSkuInfoByItemInfoVO(JSONObject spuItem) {
        try {
            String spuId = spuItem.optString("spuId", "");
            JSONObject jo = new JSONObject(AntFarmRpcCall.getMallItemDetail(spuId));
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }
            parseMallItemDetail(jo.optJSONObject("mallItemDetail"));
        } catch (Throwable th) {
            Log.i(TAG, "getSkuInfoByItemInfoVO err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /** 解析 getMallItemDetail 的 mallItemDetail，SKU 入库并保存映射。 */
    private void parseMallItemDetail(JSONObject mallItemDetail) {
        try {
            if (mallItemDetail == null) {
                return;
            }
            JSONArray mallSubItemDetailList = mallItemDetail.optJSONArray("mallSubItemDetailList");
            if (mallSubItemDetailList == null) {
                return;
            }
            String spuId = mallItemDetail.optString("spuId", "");
            for (int i = 0; i < mallSubItemDetailList.length(); i++) {
                JSONObject skuModel = mallSubItemDetailList.optJSONObject(i);
                if (skuModel == null) {
                    continue;
                }
                String skuId = skuModel.optString("skuId", "");
                String skuName = skuModel.optString("skuName", "");
                if (skuId.isEmpty() || skuName.isEmpty()) {
                    continue;
                }
                if (!skuModel.has("spuId") && !spuId.isEmpty()) {
                    skuModel.put("spuId", spuId);
                }
                skuInfo.put(skuId, skuModel);
                GameCenterMallItemMap.add(skuId, skuName);
            }
            GameCenterMallItemMap.save(UserIdMap.getCurrentUid());
        } catch (Throwable th) {
            Log.i(TAG, "parseMallItemDetail err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private Boolean BuyMallItem(String skuId) {
        if (skuInfo.isEmpty()) {
            getAllSkuInfo();
        }
        JSONObject sku = skuInfo.get(skuId);
        if (sku == null) {
            Log.record("小鸡乐园🎐找不到要兑奖的权益！");
            return false;
        }
        try {
            String skuName = sku.optString("skuName", "");
            JSONArray itemStatusList = sku.optJSONArray("itemStatusList");
            if (itemStatusList == null) {
                return false;
            }
            for (int i = 0; i < itemStatusList.length(); i++) {
                String itemStatus = itemStatusList.getString(i);
                if (ItemStatus.REACH_LIMIT.name().equals(itemStatus) || ItemStatus.REACH_USER_HOLD_LIMIT.name().equals(itemStatus) || ItemStatus.NO_ENOUGH_POINT.name().equals(itemStatus)) {
                    Log.record("乐币兑奖🎐[" + skuName + "]停止:" + AntFarm.ItemStatus.valueOf(itemStatus).nickName());
                    if (AntFarm.ItemStatus.REACH_LIMIT.name().equals(itemStatus)) {
                        Status.flagToday("farm::buyLimit::" + skuId);
                    }
                    return false;
                }
            }
            String spuId = sku.optString("spuId", "");
            if (BuyMallItem(spuId, skuId, skuName)) {
                return true;
            }
            getSkuInfoBySpuId(spuId);
        } catch (Throwable th) {
            Log.i(TAG, "BuyMallItem err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    public static Boolean BuyMallItem(String spuId, String skuId, String skuName) {
        try {
            if (BuyMallItem(spuId, skuId)) {
                Status.gameCenterBuyMallItemToday(skuId);
                int buyedCount = Status.getGameCenterBuyMallItemCountToday(skuId);
                Log.farm("乐币兑奖🎐[" + skuName + "]#第" + buyedCount + "次");
                return true;
            } else {
                Status.gameCenterBuyMallItemToday(skuId);
                return false;
            }
        } catch (Throwable th) {
            Log.i(TAG, "BuyMallItem err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    private static Boolean BuyMallItem(String spuId, String skuId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.buyMallItem(spuId, skuId));
            if (jo.has("errorMessage")) {
                String errorMessage = jo.optString("errorMessage");
                //如果出错今天停止兑换
                if (errorMessage.equals("系统繁忙，请稍后再试。")) {
                    Status.flagToday("farm::buyLimit::" + skuId);
                }
            }
            return MessageUtil.checkResultCode(TAG, jo);
        } catch (Throwable th) {
            Log.i(TAG, "BuyMallItem err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    // 固定延迟基础上叠加 0~60ms 随机抖动，避免触发时间过于规整
    private static void sleepWithJitter(int baseMillis) {
        TimeUtil.sleep(baseMillis + RandomUtil.nextInt(0, 61));
    }

    // 抽抽乐任务统计：跨场景累加，整个抽抽乐流程跑完只打一行
    // （原先在 doFarmDrawTask 里打，日场/IP 场各一条，一轮下来同一条统计重复出现）
    private int drawStatScenes;
    private int drawStatTotal;
    private int drawStatReceived;
    private int drawStatFinished;
    private int drawStatTodo;
    private int drawStatDone;
    private int drawStatSkipped;

    private void drawMachineGroups() {
        drawStatScenes = 0;
        drawStatTotal = 0;
        drawStatReceived = 0;
        drawStatFinished = 0;
        drawStatTodo = 0;
        drawStatDone = 0;
        drawStatSkipped = 0;
        try {
            drawMachineGroupsInner();
        } finally {
            if (drawStatScenes > 0) {
                Log.farm("抽抽乐📊任务统计[" + drawStatScenes + "场共" + drawStatTotal + "个]#已领=" + drawStatReceived
                        + "完成待领=" + drawStatFinished + "待做=" + drawStatTodo
                        + "已做=" + drawStatDone + "跳过=" + drawStatSkipped);
            }
        }
    }

    private void drawMachineGroupsInner() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryLoveCabin(UserIdMap.getCurrentUid()));
            if (MessageUtil.checkMemo(TAG, jo)) {
                drawMachine("ANTFARM_DAILY_DRAW_TASK", "dailyDrawMachine", "ipDrawMachine");

                JSONObject queryDrawMachineActivityjo = new JSONObject(AntFarmRpcCall.queryDrawMachineActivity("ipDrawMachine", "dailyDrawMachine"));
                if (MessageUtil.checkMemo(TAG, queryDrawMachineActivityjo)) {
                    if (!queryDrawMachineActivityjo.has("otherDrawMachineActivityIds")) {
                        return;
                    }
                    JSONArray otherActivityIds = queryDrawMachineActivityjo.optJSONArray("otherDrawMachineActivityIds");
                    if (otherActivityIds != null && otherActivityIds.length() > 0) {
                        drawMachine("ANTFARM_IP_DRAW_TASK", "ipDrawMachine", "dailyDrawMachine");
                        //自动抽奖
                        if (IPexchangeBenefit.getValue()) {
                            try {
                                jo = new JSONObject(AntFarmRpcCall.queryDrawMachineActivity("dailyDrawMachine", "ipDrawMachine"));
                                if (!MessageUtil.checkResultCode(TAG, jo)) {
                                    return;
                                }
                                JSONObject activity = jo.optJSONObject("drawMachineActivity");
                                if (activity == null) {
                                    return;
                                }
                                String activityId = activity.optString("activityId");
                                if (!activityId.isEmpty()) {
                                    //IPexchangeBenefit选择某种类型商品兑换
                                    //返回false表示有兑换的或碎片不足，返回true表示全部兑换完毕
                                    if (IPexchangeBenefit(activityId, "DRESS")) {
                                        if (IPexchangeBenefit(activityId, "REISSUE_CARD")) {
                                            if (IPexchangeBenefit(activityId, "DELICIOUS_FOOD")) {
                                                IPexchangeBenefit(activityId, "ANTFARM_IP_DRAW_MALL");
                                            }
                                        }
                                    }
                                }
                            } catch (Throwable t) {
                                Log.i(TAG, "drawMachine err:");
                                Log.printStackTrace(TAG, t);
                            }

                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryLoveCabin err:");
            Log.printStackTrace(t);
        }
    }

    private void drawMachine(String taskSceneCode, String scene, String otherScenes) {
        doFarmDrawTask(taskSceneCode);
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryDrawMachineActivity(otherScenes, scene));
            int drawTimes = jo.optInt("drawTimes", 0);
            for (int i = 0; i < drawTimes; i++) {
                if (TaskCommon.abortLoop()) {
                    Log.farm("抽抽乐⏸️进入仅收能量时间，剩余抽奖留到明天");
                    return;
                }
                if (!drawMachine(scene)) {
                    return;
                }
                sleepWithJitter(5000);
            }
        } catch (Throwable t) {
            Log.i(TAG, "drawMachine err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void doFarmDrawTask(String taskSceneCode) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.listFarmDrawTask(taskSceneCode));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            JSONArray farmTaskList = jo.optJSONArray("farmTaskList");
            if (farmTaskList == null) {
                return;
            }
            int total = farmTaskList.length();
            int received = 0, finished = 0, todo = 0, todoDone = 0, todoSkipped = 0;
            for (int i = 0; i < farmTaskList.length(); i++) {
                // 这个循环一轮可能跑好几分钟，跨进只收能量时间要立刻收手
                if (TaskCommon.abortLoop()) {
                    Log.farm("抽抽乐⏸️进入仅收能量时间，剩余任务留到明天");
                    return;
                }
                jo = farmTaskList.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                String taskStatus = jo.optString("taskStatus", "");
                String title = jo.optString("title", "");
                String taskId = jo.optString("taskId");
                if (TaskStatus.RECEIVED.name().equals(taskStatus)) {
                    received++;
                    continue;
                }
                if (TaskStatus.FINISHED.name().equals(taskStatus)) {
                    finished++;
                    String awardType = jo.optString("awardType");
                    receiveFarmDrawTaskAward(taskId, title, awardType, taskSceneCode);
                    continue;
                }
                //黑名单任务跳过
                if (AntFarmDrawMachineTaskList.getValue().contains(title)) {
                    todoSkipped++;
                    // 同上：黑名单任务先交给链接/小游戏执行器试一次
                    if (TaskStatus.TODO.name().equals(taskStatus)) {
                        try {
                            com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                                    new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask(
                                            "AntFarmDrawMachineTaskList", title,
                                            jo.optString("desc", ""),
                                            jo.optString("targetUrl", ""),
                                            taskStatus)
                                            .bizKey(taskId));
                        } catch (Throwable t) {
                            Log.printStackTrace("抽奖机黑名单任务交执行器失败", t);
                        }
                    }
                    Log.farm("抽抽乐⏭️跳过[" + title + "]#黑名单");
                    continue;
                }

                if (TaskStatus.TODO.name().equals(taskStatus)) {
                    todo++;
                    int rightsTimesLimit = jo.optInt("rightsTimesLimit");
                    int rightsTimes = jo.optInt("rightsTimes");
                    int remain = rightsTimesLimit - rightsTimes;
                    boolean matched = false;

                    if (taskId.contains("EXCHANGE") || taskId.contains("FKDWChuodong") || taskId.contains("GYG2") || taskId.equals("jiatingdongrirongrongwu")) {
                        for (int j = 0; j < remain; j++) {
                            JSONObject jodoFarmTask = new JSONObject(AntFarmRpcCall.doFarmTask(jo.optString("bizKey"), taskSceneCode));
                            //检查并标记黑名单任务
                            MessageUtil.checkResultCodeAndMarkTaskBlackList("AntFarmDrawMachineTaskList", title, jodoFarmTask);
                        }
                        TimeUtil.sleep(1000);
                        matched = true;
                    }
                    // 兜底：其余任务（商业化/玩游戏/开宝箱/浏览等）统一走完成接口。
                    // 不再按 title/desc 关键字分派：服务端文案一改就会整类任务不执行（列表拿到了却没有任何动作），
                    // 这里改为全部尝试，确实做不了的交给自动拉黑机制剔除
                    if (!matched) {
                        String bizKey = jo.optString("bizKey");
                        // 交易/履约类（如捐款任务）：finishTask 与 doFarmTask 都会被服务端判风险，直接不申报并永久拉黑
                        // （本路径不经 TaskAttemptPolicy.handle，拉黑只能在这里做）
                        if (TaskAlternative.isTransactionTask(bizKey)) {
                            MessageUtil.MarkTaskBlackListPermanent("AntFarm", "AntFarmDrawMachineTaskList",
                                    "庄园装扮抽抽乐任务", title);
                            todoSkipped++;
                            Log.farm("抽抽乐⏭️交易/履约类[" + title + "]#不申报，已永久拉黑");
                            continue;
                        }
                        // 服务端偶发返回 limit==times 的 TODO 任务，此时仍尝试一次，避免有任务却整轮不执行
                        int tryTimes = remain > 0 ? remain : 1;
                        String via = null;
                        for (int j = 0; j < tryTimes; j++) {
                            JSONObject jofinishTask = new JSONObject(AntFarmRpcCall.finishTask(taskId, taskSceneCode));
                            if (MessageUtil.checkSuccess(TAG, jofinishTask)) {
                                via = "finishTask";
                                continue;
                            }
                            // 游戏类任务的 taskType 服务端拒绝走 finishTask（400000040 不支持rpc调用），
                            // 再用任务的 bizKey 走一次 doFarmTask，两条路都失败才判定该任务做不了
                            JSONObject jodoFarmTask = bizKey.isEmpty()
                                    ? null
                                    : new JSONObject(AntFarmRpcCall.doFarmTask(bizKey, taskSceneCode));
                            if (jodoFarmTask != null && MessageUtil.checkSuccess(TAG, jodoFarmTask)) {
                                via = "doFarmTask";
                                continue;
                            }
                            //检查并标记黑名单任务
                            MessageUtil.checkResultCodeAndMarkTaskBlackList("AntFarmDrawMachineTaskList", title, jofinishTask);
                        }
                        TimeUtil.sleep(2000);
                        if (via != null) {
                            todoDone++;
                            Log.farm("抽抽乐🧾完成[" + title + "]#" + via);
                        } else {
                            todoSkipped++;
                            Log.farm("抽抽乐⚠️未完成[" + title + "]#taskId=" + taskId + "#remain=" + remain + "，需在支付宝内手动完成");
                        }
                    } else {
                        todoDone++;
                    }
                    TimeUtil.sleep(1000);
                }
                TimeUtil.sleep(2000);
                String awardType = jo.optString("awardType");
                receiveFarmDrawTaskAward(taskId, title, awardType, taskSceneCode);
            }
            // 统计累加到 drawStat*，由 drawMachineGroups 在抽抽乐全部场景跑完后统一打一行
            drawStatScenes++;
            drawStatTotal += total;
            drawStatReceived += received;
            drawStatFinished += finished;
            drawStatTodo += todo;
            drawStatDone += todoDone;
            drawStatSkipped += todoSkipped;
        } catch (Throwable t) {
            Log.i(TAG, "doFarmDrawActivityTimeTask err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void receiveFarmDrawTaskAward(String taskId, String title, String awardType, String taskSceneCode) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.receiveFarmDrawTimesTaskAward(taskId, awardType, taskSceneCode));
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("装扮抽奖🎖️领取[" + title + "]奖励");
            }
        } catch (Throwable t) {
            Log.i(TAG, "receiveFarmDrawTimesTaskAward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean drawMachine(String scene) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.drawMachine(scene));
            if (MessageUtil.checkMemo(TAG, jo)) {
                if (!jo.has("title")) {
                    jo = jo.optJSONObject("drawMachinePrize");
                }
                String title = jo.optString("title");
                Log.farm("装扮抽奖🎁抽中[" + title + "]");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "drawMachine err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    //返回false表示有兑换的或碎片不足，返回true表示全部兑换完毕
    public boolean IPexchangeBenefit(String activityId, String labelType) {
        try {
            String response = AntFarmRpcCall.getItemList(activityId, 10, 0);
            JSONObject respJson = new JSONObject(response);

            if (respJson.optBoolean("success", false) || "100000000".equals(respJson.optString("code"))) {
                int totalCent = 0;
                JSONObject mallAccount = respJson.optJSONObject("mallAccountInfoVO");
                if (mallAccount != null) {
                    JSONObject holdingCount = mallAccount.optJSONObject("holdingCount");
                    if (holdingCount != null) {
                        totalCent = holdingCount.optInt("cent", 0);
                    }
                }
                //Log.record("当前持有总碎片:" + (totalCent / 100));
                JSONArray itemVOList = respJson.optJSONArray("itemInfoVOList");
                if (itemVOList == null) {
                    return true;
                }

                List<JSONObject> allSkus = new ArrayList<>();
                for (int i = 0; i < itemVOList.length(); i++) {
                    JSONObject item = itemVOList.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    JSONArray labelTypeList = item.optJSONArray("labelTypeList");
                    if (labelTypeList == null) {
                        continue;
                    }
                    boolean isRightItem = false;
                    for (int j = 0; j < labelTypeList.length(); j++) {
                        String itemLabelType = labelTypeList.optString(j);
                        if (itemLabelType.contains(labelType)) {
                            isRightItem = true;
                        }
                    }
                    if (!isRightItem) {
                        continue;
                    }
                    boolean itemReachedLimit = isReachedLimit(item);
                    JSONObject minPriceObj = item.optJSONObject("minPrice");
                    int cent = minPriceObj != null ? minPriceObj.optInt("cent", 0) : 0;

                    JSONArray skuList = item.optJSONArray("skuModelList");
                    if (skuList == null) {
                        continue;
                    }
                    for (int j = 0; j < skuList.length(); j++) {
                        JSONObject sku = skuList.optJSONObject(j);
                        if (sku == null) {
                            continue;
                        }
                        sku.put("_spuId", item.optString("spuId"));
                        sku.put("_spuName", item.optString("spuName"));
                        sku.put("_isReachLimit", itemReachedLimit || isReachedLimit(sku));
                        sku.put("_cent", cent);
                        allSkus.add(sku);
                    }
                }
                // 按价格从高到低排序
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    allSkus.sort((JSONObject a, JSONObject b) -> Integer.compare(b.optInt("_cent", 0), a.optInt("_cent", 0)));
                } else {
                    // 低版本用 Collections.sort 兼容
                    Collections.sort(allSkus, new Comparator<JSONObject>() {
                        @Override
                        public int compare(JSONObject a, JSONObject b) {
                            return Integer.compare(b.optInt("_cent", 0), a.optInt("_cent", 0));
                        }
                    });
                }

                for (JSONObject sku : allSkus) {
                    if (sku.optBoolean("_isReachLimit")) {
                        continue;
                    }
                    int cent = sku.optInt("_cent", 0);
                    String skuName = sku.optString("skuName");

                    if (isNoEnoughPoint(sku) || (cent > 0 && totalCent < cent)) {
                        Log.record("兑换[" + labelType + "]类最高价值[" + skuName + "]碎片不足(持有" + (totalCent / 100) + "需" + (cent / 100) + ")");
                        return false;
                    }
                    break;
                }

                // 执行顺序兑换，按价格从高到低
                for (JSONObject sku : allSkus) {
                    if (sku.optBoolean("_isReachLimit")) {
                        continue;
                    }

                    String skuName = sku.optString("skuName");
                    int cent = sku.optInt("_cent", 0);
                    String extendInfo = sku.optString("skuExtendInfo");
                    int limitCount = extendInfo.contains("20次") ? 20 : (extendInfo.contains("5次") ? 5 : 1);

                    // 【核心逻辑】：如果当前项买不起，直接 return 停止，不再尝试后续更便宜的项目
                    if (isNoEnoughPoint(sku) || (cent > 0 && totalCent < cent)) {
                        Log.record("剩余碎片不足以兑换[" + labelType + "]类优先级项 [" + skuName + "] (需 " + (cent / 100) + ")，停止后续兑换任务");
                        return false;
                    }

                    int sessionExchangedCount = 0;
                    while (sessionExchangedCount < limitCount) {
                        // 预检查当前余额
                        if (cent > 0 && totalCent < cent) {
                            break;
                        }

                        String result = AntFarmRpcCall.exchangeBenefit(sku.optString("_spuId"), sku.optString("skuId"), activityId, "ANTFARM_IP_DRAW_MALL", "antfarm_villa");

                        JSONObject resObj = new JSONObject(result);
                        String resultCode = resObj.optString("resultCode");

                        if ("SUCCESS".equals(resultCode)) {
                            sessionExchangedCount++;
                            totalCent -= cent; // 减去花费
                            Log.farm("兑换装扮👔[" + labelType + "]类[" + skuName + "]#剩余碎片" + (totalCent / 100));
                            TimeUtil.sleep(800);
                        } else if ("NO_ENOUGH_POINT".equals(resultCode)) {
                            return false;
                        } else if (resultCode.contains("LIMIT") || resultCode.contains("MAX")) {
                            break;
                        } else {
                            break;
                        }
                    }
                }
                return true;
            } else {
                return false;
            }
        } catch (Exception e) {
            Log.printStackTrace("自动兑换异常", e);
        }
        return false;
    }

    private boolean isReachedLimit(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        if ("REACH_LIMIT".equals(jo.optString("itemStatus"))) {
            return true;
        }
        JSONArray list = jo.optJSONArray("itemStatusList");
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                String status = list.optString(i);
                if ("REACH_LIMIT".equals(status) || status.contains("LIMIT")) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isNoEnoughPoint(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        if ("NO_ENOUGH_POINT".equals(jo.optString("itemStatus"))) {
            return true;
        }
        JSONArray list = jo.optJSONArray("itemStatusList");
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                if ("NO_ENOUGH_POINT".equals(list.optString(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 雇佣自家农场的 NPC 并做它的任务：勾选里已有当前这只就只做任务，不在才遣返换雇；每只每天只处理一次。
     * <p>为什么失败只记一条日志、不做当天封禁：批次失效 / 冷却 / 数量超限都可能在后续轮次自行恢复，
     * 封掉反而会让当天彻底做不了。
     */
    private void hireNpc() {
        try {
            Set<String> selected = hireNpcList.getValue();
            if (selected == null || selected.isEmpty()) {
                return;
            }
            HireNpc target = null;
            for (HireNpc npc : HireNpc.values()) {
                if (selected.contains(npc.name()) && !Status.hasFlagToday(FLAG_HIRE_NPC_DONE + npc.name())) {
                    target = npc;
                    break;
                }
            }
            if (target == null) {
                // 勾选的 NPC 今天都处理过：保持现状、不再换雇，免得每轮重复遣返与雇佣（费饲料还占位置）
                return;
            }

            syncAnimalStatus(ownerFarmId);
            // 先看有没有空位：雇好友鸡那边就是这么判的，NPC 这边漏了，
            // 满位还硬雇只会拿到「庄园的小鸡太多了」，还会打成一条错误
            if (3 - animals.length <= 0) {
                Log.record("雇佣NPC🐤[当前没有空位]，跳过");
                return;
            }
            Animal current = findNpcAnimal();
            if (current == null && hiredAnyNpcToday()) {
                // 雇过却认不出来时打印真实字段：认不出会反复雇佣，最后只会拿到「数量超限」
                if (animals != null) {
                    for (Animal a : animals) {
                        Log.i(TAG, "未识别到NPC：animalId=" + a.animalId + " subAnimalType=" + a.subAnimalType
                                + " masterFarmId=" + a.masterFarmId + " interact=" + a.animalInteractStatus);
                    }
                }
            }
            if (current != null && !target.animalId.equals(current.animalId)) {
                if (!sendBackNpc(current)) {
                    return;
                }
                syncAnimalStatus(ownerFarmId);
                current = null;
            }
            if (current == null) {
                if (!hireNpcAnimal(target)) {
                    return;
                }
                TimeUtil.sleep(1000);
                syncAnimalStatus(ownerFarmId);
            }

            // 任务没拉成功就不打当日标记，下一轮继续补做（此时当前 NPC 已经是对的，不会再来回换雇）
            if (doNpcTask(target)) {
                Status.flagToday(FLAG_HIRE_NPC_DONE + target.name());
            }
        } catch (Throwable t) {
            Log.i(TAG, "hireNpc err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Animal findNpcAnimal() {
        if (animals == null) {
            return null;
        }
        for (Animal animal : animals) {
            if (isNpcAnimal(animal)) {
                return animal;
            }
        }
        return null;
    }

    /**
     * 服务端子类型或登记的活动批次 ID 任一命中即为 NPC。
     * <p>为什么要两条判据：服务端有时不给 subAnimalType=NPC，只回一个批次 ID 形态的 animalId，
     * 只认枚举会漏判。
     */
    private boolean isNpcAnimal(Animal animal) {
        return SubAnimalType.NPC.name().equals(animal.subAnimalType) || HireNpc.of(animal.animalId) != null;
    }

    /** 今天是否已经处理过任意一只 NPC（用来区分「本来就没有 NPC」和「雇了但认不出来」）。 */
    private boolean hiredAnyNpcToday() {
        for (HireNpc npc : HireNpc.values()) {
            if (Status.hasFlagToday(FLAG_HIRE_NPC_DONE + npc.name())) {
                return true;
            }
        }
        return false;
    }

    private boolean sendBackNpc(Animal npc) {
        HireNpc leaving = HireNpc.of(npc.animalId);
        String name = leaving == null ? "当前NPC" : leaving.nickName;
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.sendBackNpcAnimal(npc.animalId, npc.currentFarmId, npc.masterFarmId, true));
            String memo = jo.optString("memo");
            if ("SUCCESS".equals(memo)) {
                Log.farm("雇佣NPC🐤遣返[" + name + "]");
                return true;
            }
            // 领奖失败但动物其实已经离开：按实际状态确认，否则会永远卡在换雇这一步
            if (jo.toString().contains("NPC_ANIMAL03")) {
                syncAnimalStatus(ownerFarmId);
                if (findNpcAnimal() == null) {
                    Log.farm("雇佣NPC🐤遣返[" + name + "]");
                    return true;
                }
            }
            Log.record("雇佣NPC🐤遣返[" + name + "]失败#" + memo);
        } catch (Throwable t) {
            Log.i(TAG, "sendBackNpc err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private boolean hireNpcAnimal(HireNpc npc) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.hireNpcAnimal(npc.animalId, npc.source));
            String memo = jo.optString("memo");
            if ("SUCCESS".equals(memo)) {
                Log.farm("雇佣NPC🐤[" + npc.nickName + "]");
                return true;
            }
            Log.record("雇佣NPC🐤[" + npc.nickName + "]雇佣失败#" + memo);
        } catch (Throwable t) {
            Log.i(TAG, "hireNpcAnimal err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /**
     * 完成 NPC 任务并领奖：只申报 {@code taskMode=VIEW} 的任务，申报后重拉列表，最多两趟。
     *
     * @return 任务列表是否成功拿到（拿不到时不打当日标记，下一轮重试）
     */
    private boolean doNpcTask(HireNpc npc) {
        boolean listed = false;
        for (int round = 0; round < 2; round++) {
            JSONObject jo;
            try {
                jo = new JSONObject(AntFarmRpcCall.listNpcFarmTask(npc.taskSceneCode));
            } catch (Throwable t) {
                Log.i(TAG, "listNpcFarmTask err:");
                Log.printStackTrace(TAG, t);
                return listed;
            }
            String memo = jo.optString("memo");
            if (!"SUCCESS".equals(memo)) {
                Log.record("雇佣NPC🐤[" + npc.nickName + "]任务列表失败#" + memo);
                return listed;
            }
            listed = true;
            JSONArray ja = jo.optJSONArray("farmTaskList");
            if (ja == null || ja.length() == 0) {
                return true;
            }
            boolean acted = false;
            for (int i = 0; i < ja.length(); i++) {
                JSONObject task = ja.optJSONObject(i);
                if (task == null) {
                    continue;
                }
                String status = task.optString("taskStatus");
                String taskId = task.optString("taskId");
                String bizKey = task.optString("bizKey");
                if ("TODO".equals(status) && "VIEW".equals(task.optString("taskMode")) && !bizKey.isEmpty()) {
                    JSONObject r;
                    try {
                        r = new JSONObject(AntFarmRpcCall.doFarmTask(bizKey, npc.taskSceneCode));
                    } catch (Throwable t) {
                        Log.i(TAG, "doNpcTask err:");
                        Log.printStackTrace(TAG, t);
                        continue;
                    }
                    if ("SUCCESS".equals(r.optString("memo"))) {
                        acted = true;
                    } else {
                        Log.record("雇佣NPC🐤[" + npc.nickName + "]任务申报失败#" + r.optString("memo"));
                    }
                } else if ("FINISHED".equals(status) && !taskId.isEmpty()) {
                    String awardType = task.optString("awardType", "NPC_ANIMAL_FOOD");
                    int awardCount = task.optInt("awardCount");
                    JSONObject r;
                    try {
                        r = new JSONObject(AntFarmRpcCall.receiveNpcTaskAward(taskId, npc.taskSceneCode, awardType));
                    } catch (Throwable t) {
                        Log.i(TAG, "receiveNpcTaskAward err:");
                        Log.printStackTrace(TAG, t);
                        continue;
                    }
                    if ("SUCCESS".equals(r.optString("memo"))) {
                        acted = true;
                        Log.farm("雇佣NPC🐤[" + npc.nickName + "]任务奖励[" + awardCount + npc.awardUnitOf(awardType) + "]");
                    } else {
                        Log.record("雇佣NPC🐤[" + npc.nickName + "]领奖失败#" + r.optString("memo"));
                    }
                }
            }
            if (!acted) {
                return true;
            }
        }
        return true;
    }

    /* 雇佣好友小鸡 */
    private void hireAnimal() {
        try {
            syncAnimalStatus(ownerFarmId);
            if (!AnimalFeedStatus.EATING.name().equals(ownerAnimal.animalFeedStatus)) {
                return;
            }
            int count = 3 - animals.length;
            if (count <= 0) {
                return;
            }
            Log.farm("雇佣小鸡👷[当前可雇佣小鸡数量:" + count + "只]");
            if (foodStock < 50) {
                Log.record("饲料不足，暂不雇佣");
                return;
            }

            boolean hasNext;
            int pageStartSum = 0;
            // 同 notifyFriend：hasNext 恒 true + 空列表会让翻页死循环
            int pageCount = 0;
            Set<String> hireAnimalSet = hireAnimalList.getValue();
            do {
                JSONObject jo = new JSONObject(AntFarmRpcCall.rankingList(pageStartSum));
                if (!MessageUtil.checkMemo(TAG, jo)) {
                    return;
                }
                JSONArray rankingList = jo.optJSONArray("rankingList");
                if (rankingList == null || rankingList.length() == 0) {
                    break;
                }
                hasNext = jo.optBoolean("hasNext", false);
                pageStartSum += rankingList.length();
                for (int i = 0; i < rankingList.length() && count > 0; i++) {
                    jo = rankingList.optJSONObject(i);
                    if (jo == null) {
                        continue;
                    }
                    String userId = jo.optString("userId", "");
                    boolean isHireAnimal = hireAnimalSet.contains(userId);
                    if (hireAnimalType.getValue() != HireAnimalType.HIRE) {
                        isHireAnimal = !isHireAnimal;
                    }
                    if (!isHireAnimal || userId.equals(UserIdMap.getCurrentUid())) {
                        continue;
                    }
                    // 缺 actionTypeList 说明这个好友没有可雇佣动作，跳过即可
                    JSONArray actionTypeList = jo.optJSONArray("actionTypeList");
                    if (actionTypeList == null) {
                        continue;
                    }
                    String actionTypeListStr = actionTypeList.toString();
                    if (actionTypeListStr.contains("can_hire_action")) {
                        if (hireAnimalAction(userId)) {
                            count--;
                            autoFeedAnimal();
                        }
                    }
                }
            } while (hasNext && count > 0 && ++pageCount < MAX_RANKING_PAGE);

            if (count > 0) {
                Log.farm("没有足够的小鸡可以雇佣");
            }
        } catch (Throwable t) {
            Log.i(TAG, "hireAnimal err:");
            Log.printStackTrace(TAG, t);
        } finally {
            long updateTime = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
            String taskId = "UPDATE|HIRE|" + ownerFarmId;
            addChildTask(new ChildModelTask(taskId, "UPDATE", this::autoHireAnimal, updateTime));
        }
    }

    private void autoHireAnimal() {
        try {
            syncAnimalStatus(ownerFarmId);
            for (Animal animal : animals) {
                // NPC 不是雇来的工作小鸡，它的到期时间是当天有效，不该挂「蹲点回雇好友小鸡」的子任务
                if (!SubAnimalType.WORK.name().equals(animal.subAnimalType) || isNpcAnimal(animal)) {
                    continue;
                }
                String taskId = "HIRE|" + animal.animalId;
                if (!hasChildTask(taskId)) {
                    long beHiredEndTime = animal.beHiredEndTime;
                    addChildTask(new ChildModelTask(taskId, "HIRE", this::hireAnimal, beHiredEndTime));
                    Log.record("添加蹲点雇佣👷在[" + TimeUtil.getCommonDate(beHiredEndTime) + "]执行");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "autoHireAnimal err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean hireAnimalAction(String userId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterFarm("", userId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return false;
            }
            JSONObject hireFarmVO = jo.optJSONObject("farmVO");
            jo = hireFarmVO == null ? null : hireFarmVO.optJSONObject("subFarmVO");
            if (jo == null) {
                Log.record("雇佣小鸡 跳过#缺少字段 farmVO.subFarmVO");
                return false;
            }
            String farmId = jo.optString("farmId", "");
            JSONArray animals = jo.optJSONArray("animals");
            if (animals == null) {
                return false;
            }
            for (int i = 0, len = animals.length(); i < len; i++) {
                JSONObject animal = animals.optJSONObject(i);
                if (animal == null) {
                    continue;
                }
                // masterUserInfoVO 缺失时该动物不可能是目标用户的小鸡，跳过
                JSONObject masterUserInfoVO = animal.optJSONObject("masterUserInfoVO");
                if (masterUserInfoVO != null && Objects.equals(masterUserInfoVO.optString("userId", ""), userId)) {
                    String animalId = animal.optString("animalId", "");
                    jo = new JSONObject(AntFarmRpcCall.hireAnimal(farmId, animalId));
                    if (MessageUtil.checkMemo(TAG, jo)) {
                        foodStock = jo.optInt("foodStock", 0);
                        int reduceFoodNum = jo.optInt("reduceFoodNum", 0);
                        Log.farm("雇佣小鸡👷雇佣[" + UserIdMap.getMaskName(userId) + "]#消耗[" + reduceFoodNum + "g饲料]");
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "hireAnimalAction err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void drawGameCenterAward() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryGameList());
            if (jo.optBoolean("success")) {
                // 2. 获取宝箱领取权限数据
                JSONObject drawRights = jo.optJSONObject("gameCenterDrawRights");
                if (drawRights != null) {
                    // 3. 处理当前可开启的宝箱
                    int quotaCanUse = drawRights.optInt("quotaCanUse"); // 当前可开宝箱数
                    if (quotaCanUse > 0) {
                        Log.record("当前有 " + quotaCanUse + " 个宝箱待开启...");

                        // 轮数上限：quotaCanUse 由响应里的 gameCenterDrawRights 回写，
                        // 服务端若一直回同一个正数，原实现会无限开箱
                        int drawRound = 0;
                        while (quotaCanUse > 0 && drawRound++ < MAX_DRAW_AWARD_ROUNDS) {
                            // 调用开启宝箱接口
                            String drawResStr = AntFarmRpcCall.drawGameCenterAward(1);
                            JSONObject drawRes = new JSONObject(drawResStr);

                            if (drawRes.optBoolean("success")) {
                                // 更新剩余可开启次数
                                JSONObject nextRights = drawRes.optJSONObject("gameCenterDrawRights");
                                quotaCanUse = (nextRights != null) ? nextRights.optInt("quotaCanUse") : (quotaCanUse - 1);

                                // 解析奖励列表并拼接日志
                                JSONArray awardList = drawRes.optJSONArray("gameCenterDrawAwardList");
                                List<String> awardStrings = new ArrayList<>();
                                if (awardList != null) {
                                    for (int i = 0; i < awardList.length(); i++) {
                                        JSONObject item = awardList.optJSONObject(i);
                                        if (item == null) {
                                            continue;
                                        }
                                        String awardName = item.optString("awardName");
                                        int awardCount = item.optInt("awardCount");
                                        awardStrings.add(awardName + "*" + awardCount);
                                    }
                                }
                                String awardLog = String.join(",", awardStrings);
                                Log.farm("小鸡乐园🎁开宝箱得[" + awardLog + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                TimeUtil.sleep(3000);
                            } else {
                                Log.record("小鸡乐园开启宝箱失败: " + drawRes.optString("desc"));
                                break; // 开启失败则退出循环
                            }
                        }
                    }

                    // 4. 处理剩余任务（判断是否需要刷任务）
                    int limit = drawRights.optInt("quotaLimit"); // 每日上限
                    int used = drawRights.optInt("usedQuota");   // 今日已开数量
                    int remainToTask = limit - used;
                    // 已开数量 < 上限 且 无可用次数 → 触发任务刷取
                    if (remainToTask > 0 && quotaCanUse == 0) {
                        if (!Status.hasFlagToday(FLAG_GAME_DRAW_TASK_SKIP)) {
                            // 本地 quotaCanUse/used 已被本次开箱流程改过，不能当基线，先回读一次真实值
                            JSONObject beforeJo = new JSONObject(AntFarmRpcCall.queryGameList());
                            JSONObject beforeRights = beforeJo.optJSONObject("gameCenterDrawRights");
                            int beforeUsed = beforeRights != null ? beforeRights.optInt("usedQuota", used) : used;
                            int beforeQuota = beforeRights != null ? beforeRights.optInt("quotaCanUse", quotaCanUse) : quotaCanUse;
                            // report 是异步线程，上报完立刻回读会读到旧状态，这里用同步版
                            int successes = GameTask.Farm_ddply.reportSync("庄园", remainToTask);
                            if (successes > 0) {
                                JSONObject afterJo = new JSONObject(AntFarmRpcCall.queryGameList());
                                JSONObject afterRights = afterJo.optJSONObject("gameCenterDrawRights");
                                int afterQuota = afterRights != null ? afterRights.optInt("quotaCanUse", beforeQuota) : beforeQuota;
                                int afterUsed = afterRights != null ? afterRights.optInt("usedQuota", beforeUsed) : beforeUsed;
                                if (afterQuota > beforeQuota || afterUsed > beforeUsed) {
                                    Log.record("小鸡乐园🎁刷任务生效#可用次数[" + beforeQuota + "→" + afterQuota + "]");
                                } else {
                                    Status.flagToday(FLAG_GAME_DRAW_TASK_SKIP);
                                    Log.record("小鸡乐园🎁刷任务未推进#今日不再刷任务");
                                }
                            }
                        }
                    } else if (remainToTask <= 0) {
                        Log.record("今日 " + limit + " 个金蛋任务已全部满额");
                    }
                }

                // 异步任务完成
                TimeUtil.sleep(3000);
                
                
                /*
                JSONObject gameDrawAwardActivity = jo.getJSONObject("gameDrawAwardActivity");
                int canUseTimes = gameDrawAwardActivity.getInt("canUseTimes");
                while (canUseTimes > 0) {
                    try {
                        jo = new JSONObject(AntFarmRpcCall.drawGameCenterAward());
                        if (jo.optBoolean("success")) {
                            canUseTimes = jo.getInt("drawRightsTimes");
                            JSONArray gameCenterDrawAwardList = jo.getJSONArray("gameCenterDrawAwardList");
                            ArrayList<String> awards = new ArrayList<String>();
                            for (int i = 0; i < gameCenterDrawAwardList.length(); i++) {
                                JSONObject gameCenterDrawAward = gameCenterDrawAwardList.getJSONObject(i);
                                int awardCount = gameCenterDrawAward.getInt("awardCount");
                                String awardName = gameCenterDrawAward.getString("awardName");
                                awards.add(awardName + "*" + awardCount);
                            }
                            Log.farm("小鸡乐园🎮开宝箱得[" + StringUtil.collectionJoinString(",", awards) + "]");
                        }
                        else {
                            Log.i(TAG, "drawGameCenterAward falsed result: " + jo.toString());
                        }
                    }
                    catch (Throwable t) {
                        Log.printStackTrace(TAG, t);
                    }
                    finally {
                        TimeUtil.sleep(3000);
                    }
                }*/
            } else {
                Log.i(TAG, "queryGameList falsed result: " + jo.toString());
            }

        } catch (Throwable t) {
            Log.i(TAG, "drawGameCenterAward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    // 装扮焕新
    private void ornamentsDressUp() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.listOrnaments());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            List<JSONObject> list = new ArrayList<>();
            JSONArray achievementOrnaments = jo.optJSONArray("achievementOrnaments");
            if (achievementOrnaments == null) {
                return;
            }
            long takeOffTime = System.currentTimeMillis();
            for (int i = 0; i < achievementOrnaments.length(); i++) {
                jo = achievementOrnaments.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (!jo.optBoolean("acquired")) {
                    continue;
                }
                if (jo.has("takeOffTime")) {
                    takeOffTime = jo.optLong("takeOffTime", 0L);
                }
                String resourceKey = jo.optString("resourceKey", "");
                String name = jo.optString("name", "");
                if (ornamentsDressUpList.getValue().contains(resourceKey)) {
                    list.add(jo);
                }
                FarmOrnamentsIdMap.add(resourceKey, name);
            }
            FarmOrnamentsIdMap.save(UserIdMap.getCurrentUid());
            if (list.isEmpty() || takeOffTime + TimeUnit.DAYS.toMillis(ornamentsDressUpDays.getValue() - 15) > System.currentTimeMillis()) {
                return;
            }

            jo = list.get(RandomUtil.nextInt(0, list.size() - 1));
            if (saveOrnaments(jo)) {
                Log.farm("装扮焕新✨[" + jo.optString("name", "") + "]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "ornamentsDressUp err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean saveOrnaments(JSONObject ornaments) {
        try {
            String animalId = ownerAnimal.animalId;
            String farmId = ownerFarmId;
            // 装扮数据来自任务响应，sets 缺失时没有可保存的内容
            JSONArray sets = ornaments.optJSONArray("sets");
            if (sets == null) {
                Log.record("装扮 跳过#缺少字段 sets");
                return false;
            }
            String ornamentsSets = getOrnamentsSets(sets);
            JSONObject jo = new JSONObject(AntFarmRpcCall.saveOrnaments(animalId, farmId, ornamentsSets));
            return MessageUtil.checkMemo(TAG, jo);
        } catch (Throwable t) {
            Log.i(TAG, "saveOrnaments err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private String getOrnamentsSets(JSONArray sets) {
        StringBuilder ornamentsSets = new StringBuilder();
        try {
            for (int i = 0; i < sets.length(); i++) {
                JSONObject set = sets.optJSONObject(i);
                if (set == null) {
                    continue;
                }
                if (i > 0) {
                    ornamentsSets.append(",");
                }
                ornamentsSets.append(set.optString("id", ""));
            }
        } catch (Throwable t) {
            Log.i(TAG, "getOrnamentsSets err:");
            Log.printStackTrace(TAG, t);
        }
        return ornamentsSets.toString();
    }

    // 一起拿小鸡饲料
  /*  private void letsGetChickenFeedTogether() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.letsGetChickenFeedTogether());
            if (jo.optBoolean("success")) {
                String bizTraceId = jo.getString("bizTraceId");
                JSONArray p2pCanInvitePersonDetailList = jo.getJSONArray("p2pCanInvitePersonDetailList");
                
                int canInviteCount = 0;
                int hasInvitedCount = 0;
                List<String> userIdList = new ArrayList<>(); // 保存 userId
                for (int i = 0; i < p2pCanInvitePersonDetailList.length(); i++) {
                    JSONObject personDetail = p2pCanInvitePersonDetailList.getJSONObject(i);
                    String inviteStatus = personDetail.getString("inviteStatus");
                    String userId = personDetail.getString("userId");
                    
                    if (inviteStatus.equals("CAN_INVITE")) {
                        userIdList.add(userId);
                        canInviteCount++;
                    }
                    else if (inviteStatus.equals("HAS_INVITED")) {
                        hasInvitedCount++;
                    }
                }
                
                int invitedToday = hasInvitedCount;
                
                int remainingInvites = 5 - invitedToday;
                int invitesToSend = Math.min(canInviteCount, remainingInvites);
                
                if (invitesToSend == 0) {
                    return;
                }
                
                Set<String> getFeedSet = getFeedList.getValue();
                
                //if (getFeedType.getValue() == GetFeedType.GIVE) {
                    //for (String userId : userIdList) {
                        //if (invitesToSend <= 0) {
                            //                            Log.record("已达到最大邀请次数限制，停止发送邀请。");
                            //break;
                        //}
                        //if (getFeedSet.contains(userId)) {
                         //   jo = new JSONObject(AntFarmRpcCall.giftOfFeed(bizTraceId, userId));
                            //if (jo.optBoolean("success")) {
                                //Log.record("一起拿小鸡饲料🥡 [送饲料：" + UserIdMap.getMaskName(userId) + "]");
                                //invitesToSend--; // 每成功发送一次邀请，减少一次邀请次数
                            //}
                            //else {
                                //Log.record("邀请失败：" + jo);
                                //break;
                            //}
                        //}
                        //else {
                            //                            Log.record("用户 " + UserIdMap.getMaskName(userId) + "
                            // 不在勾选的好友列表中，不发送邀请。");
                     //   }
                  //  }
             //   }
                else {
                    Random random = new Random();
                    for (int j = 0; j < invitesToSend; j++) {
                        int randomIndex = random.nextInt(userIdList.size());
                        String userId = userIdList.get(randomIndex);
                        
                        jo = new JSONObject(AntFarmRpcCall.giftOfFeed(bizTraceId, userId));
                        if (jo.optBoolean("success")) {
                            Log.record("一起拿小鸡饲料🥡 [送饲料：" + UserIdMap.getMaskName(userId) + "]");
                        }
                        else {
                            Log.record("邀请失败：" + jo);
                            break;
                        }
                        userIdList.remove(randomIndex);
                    }
                }
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "letsGetChickenFeedTogether err:");
            Log.printStackTrace(t);
        }
    }  */

    private void family() {
        if (StringUtil.isEmpty(ownerGroupId)) {
            return;
        }
        // 检查 ExtensionsHandle 是否存在
        try {
            Class.forName("com.sesame.wu.model.extensions.ExtensionsHandle");
            ExtensionsHandle.handleAlphaRequest("antFarm", "doFamilyTask", null);
        } catch (ClassNotFoundException e) {
            Log.record("ExtensionsHandle 类未找到，跳过扩展处理");
        }
        try {
            JSONObject joenterFamily = enterFamily();
            JSONObject jo;
            if (joenterFamily == null) {
                return;
            }
            ownerGroupId = joenterFamily.optString("groupId", "");
            int familyAwardNum = joenterFamily.optInt("familyAwardNum", 0);
            boolean familySignTips = joenterFamily.optBoolean("familySignTips", false);
            JSONObject assignFamilyMemberInfo = joenterFamily.optJSONObject("assignFamilyMemberInfo");
            boolean feedFriendLimit = joenterFamily.optBoolean("feedFriendLimit", false);
            JSONArray familyAnimals = joenterFamily.optJSONArray("animals");
            if (familyAnimals == null) {
                return;
            }
            JSONArray EatTogetherUserIds = new JSONArray();
            // 修复：创建新的 JSONArray 副本，避免修改原始 familyAnimals
            JSONArray familyAnimalsExceptUser = new JSONArray();
            for (int i = 0; i < familyAnimals.length(); i++) {
                jo = familyAnimals.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                String userId = jo.optString("userId", "");
                EatTogetherUserIds.put(userId);
                if (!userId.equals(UserIdMap.getCurrentUid())) {
                    familyAnimalsExceptUser.put(jo);
                }
            }
            // 获取家庭成员ID列表
            List<String> familyUserIds = new ArrayList<>();
            JSONArray friendUserIds = new JSONArray();
            for (int i = 0; i < familyAnimals.length(); i++) {
                jo = familyAnimals.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                String animalId = jo.optString("animalId", "");
                String userId = jo.optString("userId", "");
                familyUserIds.add(userId);
                friendUserIds.put(userId);
                if (animalId.equals(ownerAnimal.animalId)) {
                    continue;
                }
                String farmId = jo.optString("farmId", "");
                JSONObject animalStatusVO = jo.optJSONObject("animalStatusVO");
                if (animalStatusVO == null) {
                    continue;
                }
                String animalFeedStatus = animalStatusVO.optString("animalFeedStatus", "");
                String animalInteractStatus = animalStatusVO.optString("animalInteractStatus", "");
                if (AnimalInteractStatus.HOME.name().equals(animalInteractStatus) && AnimalFeedStatus.HUNGRY.name().equals(animalFeedStatus)) {
                    if (familyOptions.getValue().contains("familyFeed")) {
                        feedFriendAnimal(farmId);
                    }
                }
            }

            // 家庭签到
            if (familySignTips && familyOptions.getValue().contains("familySign")) {
                familySign();
            }
            // 顶梁柱功能
            // assignRights 是可选子对象，原来连续两次裸取，缺失就抛异常中断家庭任务
            JSONObject assignRights = assignFamilyMemberInfo == null ? null : assignFamilyMemberInfo.optJSONObject("assignRights");
            if (assignRights != null && familyOptions.getValue().contains("assignRights") && !"USED".equals(assignRights.optString("status", ""))) {
                if (UserIdMap.getCurrentUid().equals(assignRights.optString("assignRightsOwner", ""))) {
                    assignFamilyMember(assignFamilyMemberInfo, familyUserIds);
                }
                /*else {
                    Log.record("家庭任务🏡[使用顶梁柱特权] 不是家里的顶梁柱！");
                     移除选项，避免重复检查
                    familyOptions.getValue().remove("assignRights");
                }*/
            }

            // 领取家庭奖励
            if (familyOptions.getValue().contains("familyClaimReward") && familyAwardNum > 0) {
                familyAwardList();
            }

            // 帮家庭成员喂鸡
            if (familyOptions.getValue().contains("feedFamilyAnimal") && !feedFriendLimit) {
                familyFeedFriendAnimal(familyAnimals);
            }

            JSONArray familyInteractActions = joenterFamily.optJSONArray("familyInteractActions");
            JSONObject eatTogetherConfig = joenterFamily.optJSONObject("eatTogetherConfig");
            if (eatTogetherConfig == null) {
                return;
            }
            //家庭请客吃饭
            boolean canEatTogether = true;
            if (familyInteractActions != null) {
                for (int i = 0; i < familyInteractActions.length(); i++) {
                    JSONObject familyInteractAction = familyInteractActions.optJSONObject(i);
                    if (familyInteractAction == null) {
                        continue;
                    }
                    if ("EatTogether".equals(familyInteractAction.optString("familyInteractType"))) {
                        canEatTogether = false;
                    }
                }
            }
            // 一起吃饭
            if (canEatTogether && familyOptions.getValue().contains("familyEatTogether") && eatTogetherConfig.has("periodItemList")) {
                familyEatTogether(ownerGroupId, EatTogetherUserIds);
            }

            // 道早安
            if (familyOptions.getValue().contains("deliverMsgSend")) {
                deliverMsgSend(familyAnimalsExceptUser, familyUserIds);
            }

            // 分享给好友
            if (familyOptions.getValue().contains("shareToFriends")) {
                familyShareToFriends(ownerGroupId, familyUserIds, notInviteList);
            }
        } catch (Throwable t) {
            Log.i(TAG, "family err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 顶梁柱功能
     */
    private void assignFamilyMember(JSONObject jsonObject, List<String> userIds) {
        try {
            userIds.remove(UserIdMap.getCurrentUid());
            if (userIds.isEmpty()) {
                return;
            }
            String beAssignUser = userIds.get(RandomUtil.nextInt(0, userIds.size() - 1));
            JSONArray assignConfigList = jsonObject.optJSONArray("assignConfigList");
            if (assignConfigList == null) {
                return;
            }
            if (assignConfigList.length() == 0) {
                return;
            }
            JSONObject assignConfig = assignConfigList.optJSONObject(RandomUtil.nextInt(0, assignConfigList.length() - 1));
            if (assignConfig == null) {
                return;
            }
            JSONObject jo = new JSONObject(AntFarmRpcCall.assignFamilyMember(assignConfig.optString("assignAction", ""), beAssignUser));
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("家庭任务🏡[使用顶梁柱特权] " + assignConfig.optString("assignDesc", ""));
            }
        } catch (Throwable t) {
            Log.i(TAG, "assignFamilyMember err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 帮家庭成员喂鸡
     */
    private void familyFeedFriendAnimal(JSONArray animals) {
        try {
            for (int i = 0; i < animals.length(); i++) {
                JSONObject animal = animals.optJSONObject(i);
                if (animal == null) {
                    continue;
                }
                JSONObject status = animal.optJSONObject("animalStatusVO");
                if (status == null) {
                    continue;
                }
                String interactStatus = status.optString("animalInteractStatus", "");
                String feedStatus = status.optString("animalFeedStatus", "");

                if (!AnimalInteractStatus.HOME.name().equals(interactStatus) || !AnimalFeedStatus.HUNGRY.name().equals(feedStatus)) {
                    continue;
                }

                String groupId = animal.optString("groupId", "");
                String farmId = animal.optString("farmId", "");
                String userId = animal.optString("userId", "");

                if (!UserIdMap.getUserIdSet().contains(userId)) {
                    Log.record(userId + " 不是你的好友！ 跳过家庭喂食");
                    continue;
                }

                String flagKey = "farm::feedFriendLimit::" + userId;
                if (Status.hasFlagToday(flagKey)) {
                    Log.record("[" + userId + "] 今日喂鸡次数已达上限（已记录）🥣，跳过");
                    continue;
                }

                JSONObject jo = new JSONObject(AntFarmRpcCall.feedFriendAnimal(farmId, groupId));
                if (!jo.optBoolean("success", false)) {
                    String code = jo.optString("resultCode");
                    if ("391".equals(code)) {
                        Status.flagToday(flagKey);
                        Log.record("[" + userId + "] 今日帮喂次数已达上限🥣，已记录为当日限制");
                    } else {
                        Log.record("喂食失败 user=" + userId + " code=" + code + " msg=" + jo.optString("memo"));
                    }
                    continue;
                }

                int foodStockAfter = jo.optInt("foodStock");
                String maskName = UserIdMap.getMaskName(userId);
                Log.farm("家庭任务🏠帮喂好友🥣[" + maskName + "]的小鸡180g #剩余" + foodStockAfter + "g");
            }
        } catch (Throwable t) {
            Log.i(TAG, "familyFeedFriendAnimal err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void familyEatTogether(String groupId, JSONArray EatTogetherUserIds) {
        long currentTime = System.currentTimeMillis();
        String periodName;
        if (TimeUtil.isAfterTimeStr(currentTime, "0600") && TimeUtil.isBeforeTimeStr(currentTime, "1100")) {
            periodName = "早餐";
        } else if (TimeUtil.isAfterTimeStr(currentTime, "1100") && TimeUtil.isBeforeTimeStr(currentTime, "1600")) {
            periodName = "午餐";
        } else if (TimeUtil.isAfterTimeStr(currentTime, "1600") && TimeUtil.isBeforeTimeStr(currentTime, "2000")) {
            periodName = "晚餐";
        } else {
            return;
        }
        try {
            JSONArray cuisines = queryRecentFarmFood(EatTogetherUserIds.length());
            if (cuisines == null) {
                return;
            }
            JSONObject jo = new JSONObject(AntFarmRpcCall.familyEatTogether(groupId, cuisines, EatTogetherUserIds));
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("亲密家庭🏠" + periodName + "请客#消耗美食" + EatTogetherUserIds.length() + "份#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                syncFamilyStatus(groupId);
            }
        } catch (Throwable t) {
            Log.i(TAG, "familyEatTogether err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 家庭「道早安」任务
     * <p>
     * <p>
     * <p>
     * 1）先通过 familyTaskTips 判断今日是否还有「道早安」任务：
     * - 请求方法：com.alipay.antfarm.familyTaskTips
     * - 请求体关键字段：
     * animals      -> 直接复用 enterFamily 返回的家庭 animals 列表
     * taskSceneCode-> "ANTFARM_FAMILY_TASK"
     * sceneCode    -> "ANTFARM"
     * source       -> "H5"
     * requestType  -> "NORMAL"
     * timeZoneId   -> "Asia/Shanghai"
     * - 响应 familyTaskTips 数组中存在 bizKey="GREETING" 且 taskStatus="TODO" 时，说明可以道早安
     * <p>
     * 2）未完成早安任务时，按顺序调用以下 RPC 获取 AI 文案并发送：
     * a. com.alipay.antfarm.deliverSubjectRecommend
     * -> 入参：friendUserIds（家庭其他成员 userId 列表），sceneCode="ChickFamily"，source="H5"
     * -> 取出：ariverRpcTraceId、eventId、eventName、sceneId、sceneName 等上下文
     * b. com.alipay.antfarm.DeliverContentExpand
     * -> 入参：上一步取到的 ariverRpcTraceId / eventId / eventName / sceneId / sceneName 等 + friendUserIds
     * -> 返回：AI 生成的 content 以及 deliverId
     * c. com.alipay.antfarm.QueryExpandContent
     * -> 入参：deliverId
     * -> 用于再次确认 content 与场景（可选安全校验）
     * d. com.alipay.antfarm.DeliverMsgSend
     * -> 入参：content、deliverId、friendUserIds、groupId（家庭 groupId）、sceneCode="ANTFARM"、spaceType="ChickFamily" 等
     * <p>
     * 额外增加保护：
     * - 仅在每天 06:00~10:00 之间执行
     * - 每日仅发送一次（本地 Status 标记 + 远端 familyTaskTips 双重判断）
     * - 自动从家庭成员列表中移除自己，避免接口报参数错误
     *
     * @param familyUserIds 家庭成员 userId 列表（包含自己，方法内部会移除当前账号）
     */
    private void deliverMsgSend(JSONArray familyAnimalsExceptUser, List<String> familyUserIds) {
        try {
            // 时间窗口控制：仅允许在「早安时间段」内自动发送（06:00 ~ 10:00）
            Calendar now = Calendar.getInstance();
            Calendar startTime = Calendar.getInstance();
            startTime.set(Calendar.HOUR_OF_DAY, 6);
            startTime.set(Calendar.MINUTE, 0);
            startTime.set(Calendar.SECOND, 0);
            startTime.set(Calendar.MILLISECOND, 0);

            Calendar endTime = Calendar.getInstance();
            endTime.set(Calendar.HOUR_OF_DAY, 10);
            endTime.set(Calendar.MINUTE, 0);
            endTime.set(Calendar.SECOND, 0);
            endTime.set(Calendar.MILLISECOND, 0);

            if (now.before(startTime) || now.after(endTime)) {
                //Log.record("家庭任务🏠道早安#当前时间不在 06:00-10:00，跳过");
                return;
            }

            if (StringUtil.isEmpty(ownerGroupId)) {
                Log.record("家庭任务🏠道早安#未检测到家庭 groupId，可能尚未加入家庭，跳过");
                return;
            }

            // 本地去重：一天只发送一次
            if (Status.hasFlagToday("antFarm::deliverMsgSend")) {
                //Log.record("家庭任务🏠道早安#今日已在本地发送过，跳过");
                return;
            }

            // 远端任务状态校验
            try {
                JSONObject taskTipsRes = new JSONObject(AntFarmRpcCall.familyTaskTips(familyAnimalsExceptUser));
                if (!MessageUtil.checkMemo(TAG, taskTipsRes)) {
                    Log.record("家庭任务🏠道早安#familyTaskTips 调用失败，跳过");
                    return;
                }

                JSONArray taskTips = taskTipsRes.optJSONArray("familyTaskTips");
                if (taskTips == null || taskTips.length() == 0) {
                    Log.record("家庭任务🏠道早安#远端无 GREETING 任务，可能今日已完成，跳过");

                    Status.flagToday("antFarm::deliverMsgSend");
                    return;
                }

                boolean hasGreetingTodo = false;
                for (int i = 0; i < taskTips.length(); i++) {
                    JSONObject item = taskTips.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String bizKey = item.optString("bizKey");
                    String taskStatus = item.optString("taskStatus");
                    if ("GREETING".equals(bizKey) && "TODO".equals(taskStatus)) {
                        hasGreetingTodo = true;
                        break;
                    }
                }

                if (!hasGreetingTodo) {
                    Log.record("家庭任务🏠道早安#GREETING 任务非 TODO 状态，跳过");
                    Status.flagToday("antFarm::deliverMsgSend");
                    return;
                }
            } catch (Throwable e) {
                Log.printStackTrace("familyTaskTips 解析失败，出于安全考虑跳过道早安：", e);
                return;
            }

            // 构建好友 userId 列表（去掉自己）
            List<String> userIdsCopy = new ArrayList<>(familyUserIds);
            userIdsCopy.remove(UserIdMap.getCurrentUid());
            if (userIdsCopy.isEmpty()) {
                Log.record("家庭任务🏠道早安#家庭成员仅自己一人，跳过");
                return;
            }

            JSONArray userIds = new JSONArray();
            for (String userId : userIdsCopy) {
                userIds.put(userId);
            }

            // 确认 AI 隐私协议
            JSONObject resp0 = new JSONObject(AntFarmRpcCall.OpenAIPrivatePolicy());
            if (!MessageUtil.checkMemo(TAG, resp0)) {
                Log.record("家庭任务🏠道早安#OpenAIPrivatePolicy 调用失败");
                return;
            }

            // 请求推荐早安场景
            JSONObject resp1 = new JSONObject(AntFarmRpcCall.deliverSubjectRecommend(userIds));
            if (!MessageUtil.checkMemo(TAG, resp1)) {
                Log.record("家庭任务🏠道早安#deliverSubjectRecommend 调用失败");
                return;
            }

            String ariverRpcTraceId = resp1.optString("ariverRpcTraceId", "");
            String eventId = resp1.optString("eventId", "");
            String eventName = resp1.optString("eventName", "");
            String memo = resp1.optString("memo");
            String resultCode = resp1.optString("resultCode");
            String sceneId = resp1.optString("sceneId", "");
            String sceneName = resp1.optString("sceneName", "");
            boolean success = resp1.optBoolean("success", true);

            // 调用 DeliverContentExpand
            JSONObject resp2 = new JSONObject(AntFarmRpcCall.deliverContentExpand(ariverRpcTraceId, eventId, eventName, memo, resultCode, sceneId, sceneName, success, userIds));
            if (!MessageUtil.checkMemo(TAG, resp2)) {
                Log.record("家庭任务🏠道早安#DeliverContentExpand 调用失败");
                return;
            }

            String deliverId = resp2.optString("deliverId", "");
            //String deliverId = System.currentTimeMillis()+UserIdMap.getCurrentUid();

            // 使用 deliverId 确认扩展内容
            JSONObject resp3 = new JSONObject(AntFarmRpcCall.QueryExpandContent(deliverId));
            if (!MessageUtil.checkMemo(TAG, resp3)) {
                Log.record("家庭任务🏠道早安#QueryExpandContent 调用失败");
                return;
            }

            String content = resp3.optString("content", "");

            // 最终发送早安消息
            JSONObject resp4 = new JSONObject(AntFarmRpcCall.deliverMsgSend(ownerGroupId, userIds, content, deliverId));
            if (MessageUtil.checkMemo(TAG, resp4)) {
                Log.farm("家庭任务🌈[道早安]" + content);
                Status.flagToday("antFarm::deliverMsgSend");
            }
        } catch (Throwable t) {
            Log.i(TAG, "deliverMsgSend err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 好友分享家庭
     */
    private void familyShareToFriends(String ownerGroupId, List<String> familyUserIds, SelectModelField notInviteList) {
        try {
            if (Status.hasFlagToday("antFarm::familyShareToFriends")) {
                return;
            }

            Set<String> selectedSet = notInviteList.getValue();
            List<AlipayUser> allUser = AlipayUser.getList();
            if (allUser.isEmpty()) {
                Log.record("allUser is empty");
                return;
            }

            // 家庭满员时不再提交邀请
            if (familyUserIds.size() >= FAMILY_MEMBER_LIMIT) {
                Log.record("家庭分享🏠家庭已满员(" + familyUserIds.size() + "/" + FAMILY_MEMBER_LIMIT + ")，跳过邀请");
                return;
            }

            boolean inviteSelectedOnly = familyShareMode.getValue() == FamilyShareMode.INVITE_SELECTED;
            if (inviteSelectedOnly && selectedSet.isEmpty()) {
                Log.record("家庭分享🏠分享动作为「选中邀请」但名单为空，跳过邀请");
                return;
            }

            String currentUid = UserIdMap.getCurrentUid();
            // 打乱顺序，实现随机选取
            List<AlipayUser> shuffledUsers = new ArrayList<>(allUser);
            Collections.shuffle(shuffledUsers);
            JSONArray inviteList = new JSONArray();
            for (AlipayUser user : shuffledUsers) {
                String uid = user.getId();
                if (uid == null || familyUserIds.contains(uid) || uid.equals(currentUid)) {
                    continue;
                }
                // 「选中邀请」只邀请名单内好友；「选中不邀请」排除名单内好友
                if (inviteSelectedOnly != selectedSet.contains(uid)) {
                    continue;
                }
                inviteList.put(uid);
                if (inviteList.length() >= 2) {
                    break;
                }
            }

            if (inviteList.length() == 0) {
                Log.record("没有符合分享条件的好友");
                return;
            }
            Log.record("家庭分享🏠邀请:" + inviteList);

            //JSONObject jo = new JSONObject(AntFarmRpcCall.inviteFriendVisitFamily(inviteList));
            for (int i = 0; i < inviteList.length(); i++) {
                String inviteUID = inviteList.getString(i);
                JSONObject jo = new JSONObject(AntFarmRpcCall.batchInviteP2P(ownerGroupId, inviteUID));
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    Log.farm("家庭任务🏠分享给好友[" + UserIdMap.getShowName(inviteUID) + "]");
                }
            }
            Status.flagToday("antFarm::familyShareToFriends");
        } catch (Throwable t) {
            Log.i(TAG, "familyShareToFriends err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 时间差格式化
     */
    private String formatDuration(long diffMillis) {
        long absSeconds = Math.abs(diffMillis) / 1000;

        long value;
        String unit;
        if (absSeconds < 60) {
            value = absSeconds;
            unit = "秒";
        } else if (absSeconds < 3600) {
            value = absSeconds / 60;
            unit = "分钟";
        } else if (absSeconds < 86400) {
            value = absSeconds / 3600;
            unit = "小时";
        } else if (absSeconds < 2592000) {
            value = absSeconds / 86400;
            unit = "天";
        } else if (absSeconds < 31536000) {
            value = absSeconds / 2592000;
            unit = "个月";
        } else {
            value = absSeconds / 31536000;
            unit = "年";
        }

        if (absSeconds < 1) {
            return "刚刚";
        } else if (diffMillis > 0) {
            return value + unit + "后";
        } else {
            return value + unit + "前";
        }
    }

    private String getFamilyGroupId(String userId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.queryLoveCabin(userId));
            if (MessageUtil.checkMemo(TAG, jo)) {
                return jo.optString("groupId");
            }
        } catch (Throwable t) {
            Log.i(TAG, "getGroupId err:");
            Log.printStackTrace(t);
        }
        return null;
    }

    private JSONObject enterFamily() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.enterFamily());
            if (MessageUtil.checkMemo(TAG, jo)) {
                return jo;
            }
        } catch (Throwable t) {
            Log.i(TAG, "enterFamily err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

    private Boolean familySleep(String groupId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.familySleep(groupId));
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("亲密家庭🏠小鸡睡觉");
                syncFamilyStatus(groupId);
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "familySleep err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private Boolean familyWakeUp() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.familyWakeUp());
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("亲密家庭🏠小鸡起床");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "familyWakeUp err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private void familyAwardList() {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.familyAwardList());
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return;
            }
            JSONArray ja = jo.optJSONArray("familyAwardRecordList");
            if (ja == null) {
                return;
            }
            for (int i = 0; i < ja.length(); i++) {
                jo = ja.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (jo.optBoolean("expired") || jo.optBoolean("received", true) || jo.has("linkUrl") || (jo.has("operability") && !jo.optBoolean("operability", false))) {
                    continue;
                }
                String rightId = jo.optString("rightId", "");
                String awardName = jo.optString("awardName", "");
                int count = jo.optInt("count", 1);
                receiveFamilyAward(rightId, awardName, count);
            }
        } catch (Throwable t) {
            Log.i(TAG, "familyAwardList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void receiveFamilyAward(String rightId, String awardName, int count) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.receiveFamilyAward(rightId));
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("亲密家庭🏠领取奖励[" + awardName + "*" + count + "]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "familyAwardList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void familyReceiveFarmTaskAward(String taskId, String title) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.familyReceiveFarmTaskAward(taskId));
            if (MessageUtil.checkMemo(TAG, jo)) {
                Log.farm("亲密家庭🏠提交任务[" + title + "]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "familyReceiveFarmTaskAward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private JSONArray queryRecentFarmFood(int needCount) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.syncAnimalStatus(ownerFarmId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return null;
            }
            JSONArray cuisineList = jo.optJSONArray("cuisineList");
            if (cuisineList == null) {
                return null;
            }
            if (cuisineList.length() == 0) {
                return null;
            }
            List<JSONObject> list = getSortedCuisineList(cuisineList);
            JSONArray result = new JSONArray();
            int count = 0;
            for (int i = 0; i < list.size() && count < needCount; i++) {
                jo = list.get(i);
                int countTemp = jo.optInt("count", 0);
                if (count + countTemp >= needCount) {
                    countTemp = needCount - count;
                    jo.put("count", countTemp);
                }
                count += countTemp;
                result.put(jo);
            }
            if (count == needCount) {
                return result;
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryRecentFarmFood err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

    private void familySign() {
        familyReceiveFarmTaskAward("FAMILY_SIGN_TASK", "每日签到");
    }

    private void syncFamilyStatus(String groupId) {
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.syncFamilyStatus(groupId, "INTIMACY_VALUE", ownerUserId));
            MessageUtil.checkMemo(TAG, jo);
        } catch (Throwable t) {
            Log.i(TAG, "syncFamilyStatus err:");
            Log.printStackTrace(TAG, t);
        }
    }

    public interface RecallAnimalType {

        int ALWAYS = 0;
        int WHEN_THIEF = 1;
        int WHEN_HUNGRY = 2;
        int NEVER = 3;

        String[] nickNames = {"始终召回", "偷吃召回", "饥饿召回", "暂不召回"};
    }

    public interface SendBackAnimalWay {

        int HIT = 0;
        int NORMAL = 1;

        String[] nickNames = {"攻击", "常规"};
    }

    public interface SendBackAnimalType {

        int NONE = 0;
        int BACK = 1;
        int NOT_BACK = 2;

        String[] nickNames = {"不遣返小鸡", "遣返已选好友", "遣返未选好友"};
    }

    public enum AnimalBuff {
        ACCELERATING, INJURED, NONE
    }

    public enum AnimalFeedStatus {
        HUNGRY, EATING, SLEEPY
    }

    public enum AnimalInteractStatus {
        HOME, GOTOSTEAL, STEALING
    }

    public enum SubAnimalType {
        // NPC：自家雇来的活动小鸡（大表鸽 / 黄金鸡 / 农场小鸡等），既不是来做客的也不是偷吃的
        NORMAL, GUEST, PIRATE, WORK, NPC
    }

    /**
     * 可雇佣的庄园 NPC：animalId 是活动批次 ID，活动切换后失效（失效只让雇佣失败，不影响其它功能）。
     * <p>为什么把场景码也塞进枚举：每只 NPC 的任务走各自的 taskSceneCode，
     * 用饲料任务那个场景码拉不到它的任务列表。
     */
    public enum HireNpc {
        DA_BIAO_GE("大表鸽", "20250901105101013088000000000006", "zhimaxiaoji_lianjin", "ANTFARM_ZHIMA_NPC_TASK", "粒芝麻"),
        // awardType 与饲料任务同值，单位只能按 NPC 定
        HUANG_JIN_JI("黄金鸡", "20250725105101013088000000000004", "licaixiaoji_2025_1", "ANTFARM_CAIFU_NPC_TASK", "份黄金票"),
        NONG_CHANG_XIAO_JI("农场小鸡", "20250613105101013088000000000002", "H5", "feiliaoji_202507", "g肥料");
        // 以下四只暂不启用；解除时把上行分号改回逗号
        // 淘金币需先 npcVisitAnimal 查到访并上报 IMPRESSION 才能雇，现有流程未实现
        // TAO_JIN_BI_XIAO_JI("淘金币小鸡", "202609201051013088000000000018", "H5", "ANTFARM_TAOJINBI_NPC_TASK", "个淘金币"),
        // DAO_DIAN_HONG_BAO_XIAO_JI("到店红包小鸡", "20260115105101013088000000000013", "H5", "ANTFARM_OFFLINE_PAY_NPC_TASK", "元红包"),
        // TONG_YONG_HONG_BAO_XIAO_JI("通用红包小鸡", "202607281051013088000000000015", "H5", "ANTFARM_PWGROWTH_NPC_TASK_A", "元红包"),
        // TONG_YONG_QUAN_BAO_XIAO_JI("通用券包小鸡", "202607281051013088000000000016", "H5", "ANTFARM_PWGROWTH_NPC_TASK_B", "元券包");

        private final String nickName;
        private final String animalId;
        private final String source;
        private final String taskSceneCode;
        /** 奖励单位；null 时按 awardType 推断 */
        private final String awardUnit;

        HireNpc(String nickName, String animalId, String source, String taskSceneCode, String awardUnit) {
            this.nickName = nickName;
            this.animalId = animalId;
            this.source = source;
            this.taskSceneCode = taskSceneCode;
            this.awardUnit = awardUnit;
        }

        /** 未指定单位时按 awardType 推断；认不出的类型原样显示，便于排查 */
        String awardUnitOf(String awardType) {
            if (awardUnit != null) {
                return awardUnit;
            }
            if (awardType == null || awardType.isEmpty()) {
                return "";
            }
            if (awardType.contains("FOOD")) {
                return "g饲料";
            }
            if (awardType.contains("GOLD")) {
                return "份黄金票";
            }
            return "份(" + awardType + ")";
        }

        /** 按 animalId 反查活动批次；批次失效或换了新批次时返回 null。 */
        static HireNpc of(String animalId) {
            for (HireNpc npc : values()) {
                if (npc.animalId.equals(animalId)) {
                    return npc;
                }
            }
            return null;
        }
    }

    public enum ToolType {
        STEALTOOL, ACCELERATETOOL, SHARETOOL, FENCETOOL, NEWEGGTOOL, DOLLTOOL, BIG_EATER_TOOL, ADVANCE_ORNAMENT_TOOL, ORDINARY_ORNAMENT_TOOL, RARE_ORNAMENT_TOOL;

        public static final CharSequence[] nickNames = {"蹭饭卡", "加速卡", "救济卡", "篱笆卡", "新蛋卡", "公仔补签卡", "加饭卡", "高级装扮补签", "普通装扮补签卡", "稀有装扮补签卡"};

        public CharSequence nickName() {
            return nickNames[ordinal()];
        }
    }

    public enum GameType {
        starGame, jumpGame, flyGame, hitGame;

        public static final CharSequence[] gameNames = {"星星球", "登山赛", "飞行赛", "欢乐揍小鸡"};

        public CharSequence gameName() {
            return gameNames[ordinal()];
        }
    }

    private static class Animal {
        public String animalId, currentFarmId, masterFarmId, animalBuff, subAnimalType, animalFeedStatus, animalInteractStatus;
        public String locationType;

        public String currentFarmMasterUserId;

        public Long startEatTime, beHiredEndTime;

        public Double consumeSpeed;

        public Double foodHaveEatten;
    }

    public enum TaskStatus {
        TODO, FINISHED, RECEIVED
    }

    private static class RewardFriend {
        public String consistencyKey, friendId, time;
    }

    private static class FarmTool {
        public ToolType toolType;
        public String toolId;
        public int toolCount, toolHoldLimit;
    }

    public interface HireAnimalType {

        int NONE = 0;
        int HIRE = 1;
        int NOT_HIRE = 2;

        String[] nickNames = {"不雇佣小鸡", "雇佣已选好友", "雇佣未选好友"};
    }

    //  public interface GetFeedType {

    //      int NONE = 0;
    //      int GIVE = 1;
    //     int RANDOM = 2;

    //    String[] nickNames = {"不赠送饲料", "赠送已选好友", "赠送随机好友"};
    // }

    public interface NotifyFriendType {

        int NONE = 0;
        int NOTIFY = 1;
        int NOT_NOTIFY = 2;

        String[] nickNames = {"不通知赶鸡", "通知已选好友", "通知未选好友"};
    }

    public interface DonationType {

        int ZERO = 0;
        int ONE = 1;
        int ALL = 2;

        String[] nickNames = {"不捐赠", "捐赠一个项目", "捐赠所有项目"};
    }

    /** 家庭好友分享动作：选中邀请 / 选中不邀请 */
    public interface FamilyShareMode {

        int INVITE_SELECTED = 0;
        int DONT_INVITE_SELECTED = 1;

        String[] nickNames = {"选中邀请", "选中不邀请"};
    }

    public enum ItemStatus {
        NO_ENOUGH_POINT, REACH_LIMIT, REACH_USER_HOLD_LIMIT;

        public static final String[] nickNames = {"乐园币不足", "兑换达到上限", "达到用户持有上限"};

        public String nickName() {
            return nickNames[ordinal()];
        }
    }
    /**
     * 取自营项目的可捐标的物。
     *
     * <p>自营项目必须指定 batchId / projectId / targetId，否则服务端会以
     * 「捐赠的是自营项目但是没有指定标的物」拒绝。这里取第一个未完成的标的。
     *
     * @return 取不到返回 null，调用方按「跳过该项目」处理
     */
    private JSONObject getSoldByDonationTarget(String projectId) {
        if (projectId == null || projectId.isEmpty()) {
            return null;
        }
        try {
            JSONObject jo = new JSONObject(AntFarmRpcCall.getSoldByProjectInfo(projectId));
            if (!MessageUtil.checkMemo(TAG, jo)) {
                return null;
            }
            JSONObject activityInfo = jo.optJSONObject("activityInfo");
            JSONArray batchInfo = activityInfo == null ? null : activityInfo.optJSONArray("batchInfo");
            if (batchInfo == null) {
                return null;
            }
            for (int i = 0; i < batchInfo.length(); i++) {
                JSONObject batch = batchInfo.optJSONObject(i);
                if (batch == null) {
                    continue;
                }
                JSONArray targetList = batch.optJSONArray("targetList");
                if (targetList == null) {
                    continue;
                }
                for (int j = 0; j < targetList.length(); j++) {
                    JSONObject target = targetList.optJSONObject(j);
                    if (target == null || target.optBoolean("finished")) {
                        continue;
                    }
                    JSONObject donationTarget = new JSONObject();
                    donationTarget.put("batchId", batch.optString("batchId"));
                    donationTarget.put("projectId", projectId);
                    donationTarget.put("targetId", target.optString("targetId"));
                    return donationTarget;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "getSoldByDonationTarget err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

}