package com.sesame.wu.model.task.antForest;

import static com.sesame.wu.model.normal.base.BaseModel.taskRpcRequest;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.telephony.TelephonyManager;
import android.util.DisplayMetrics;

import com.sesame.wu.hook.AuthCodeHelper;
import com.sesame.wu.util.XHelpers;
import com.sesame.wu.data.ConfigV2;
import com.sesame.wu.data.Model;
import com.sesame.wu.data.ModelFields;
import com.sesame.wu.data.ModelGroup;
import com.sesame.wu.data.RuntimeInfo;
import com.sesame.wu.data.TokenConfig;
import com.sesame.wu.data.modelFieldExt.BooleanModelField;
import com.sesame.wu.data.modelFieldExt.ChoiceModelField;
import com.sesame.wu.data.modelFieldExt.EmptyModelField;
import com.sesame.wu.data.modelFieldExt.IntegerModelField;
import com.sesame.wu.data.modelFieldExt.ListModelField;
import com.sesame.wu.data.modelFieldExt.SelectAndCountModelField;
import com.sesame.wu.data.modelFieldExt.SelectModelField;
import com.sesame.wu.data.modelFieldExt.StringModelField;
import com.sesame.wu.data.modelFieldExt.TextModelField;
import com.sesame.wu.data.task.ModelTask;
import com.sesame.wu.data.task.TaskAttemptPolicy;
import com.sesame.wu.data.task.TaskAttemptPolicy.Outcome;
import com.sesame.wu.data.task.TaskAward;
import com.sesame.wu.entity.AlipayAntForestHuntTaskList;
import com.sesame.wu.entity.AlipayAntForestVitalityTaskList;
import com.sesame.wu.entity.AlipayUser;
import com.sesame.wu.entity.CollectEnergyEntity;
import com.sesame.wu.entity.CustomOption;
import com.sesame.wu.entity.FriendWatch;
import com.sesame.wu.entity.KVNode;
import com.sesame.wu.entity.RpcEntity;
import com.sesame.wu.entity.VitalityBenefit;
import com.sesame.wu.entity.AlipayForestHunt;
import com.sesame.wu.hook.ApplicationHook;
import com.sesame.wu.hook.Toast;
import com.sesame.wu.model.base.TaskAlternative;
import com.sesame.wu.model.base.TaskCommon;
import com.sesame.wu.model.extensions.ExtensionsHandle;
import com.sesame.wu.model.normal.answerAI.AnswerAI;
import com.sesame.wu.model.normal.base.BaseModel;
import com.sesame.wu.model.task.antFarm.AntFarm.TaskStatus;
import com.sesame.wu.model.task.antFarm.AntFarmRpcCall;
import com.sesame.wu.model.task.antGame.LegacyGameTask;
import com.sesame.wu.rpc.intervallimit.FixedOrRangeIntervalLimit;
import com.sesame.wu.rpc.intervallimit.RpcIntervalLimit;
import com.sesame.wu.rpc.intervallimit.IntervalLimit;
import com.sesame.wu.ui.ObjReference;
import com.sesame.wu.util.AverageMath;
import com.sesame.wu.util.FileUtil;
import com.sesame.wu.util.JsonUtil;
import com.sesame.wu.util.ListUtil;
import com.sesame.wu.util.Log;
import com.sesame.wu.util.MessageUtil;
import com.sesame.wu.util.NotificationUtil;
import com.sesame.wu.util.RandomUtil;
import com.sesame.wu.util.Statistics;
import com.sesame.wu.util.Status;
import com.sesame.wu.util.StringUtil;
import com.sesame.wu.util.TaskBlacklist;
import com.sesame.wu.util.TimeUtil;
import com.sesame.wu.util.idMap.AntForestHuntTaskListMap;
import com.sesame.wu.util.idMap.AntForestVitalityTaskListMap;
import com.sesame.wu.util.idMap.UserIdMap;
import com.sesame.wu.util.idMap.VitalityBenefitIdMap;
import lombok.Getter;

/**
 * 蚂蚁森林V2
 */
public class AntForestV2 extends ModelTask {

    private static final String TAG = AntForestV2.class.getSimpleName();

    /** 森林乐园限定任务单轮最多重拉次数：只防服务端恒回 TODO 时死循环。 */
    /**
     * 乐园限定任务的轮次上限下限/上限：按任务实际阶段数算定，见 {@link #optionalPlayRoundLimit}。
     * <p>下限 12 是给足阶段数，上限 60 是防任务列表异常时长时间空转。
     */
    private static final int OPTIONAL_PLAY_ROUND_MIN = 12;
    private static final int OPTIONAL_PLAY_ROUND_MAX = 60;

    /** 森林集市「线上逛街」能量单轮最多重试次数：只防服务端恒回可发却不产生能量时死循环。 */
    private static final int MAX_MARKET_ENERGY_ROUNDS = 3;
    /** 能量雨卡连续使用上限：consumeProp 恒回 true 但道具没被扣掉时原实现会无限用卡 */
    private static final int MAX_ENERGY_RAIN_CARD_ROUNDS = 50;

    /**
     * 行为类任务（浇水/能量雨）伪造后等列表确认的轮询间隔与轮数。
     * <p>行为生效有延迟，不能无脑认定成功——行为已发但列表未确认时如实返回 false 留待下一轮，
     * 否则会立刻落当日标记，把"还没被服务端确认"的任务锁死（见 {@link #probeVitalityDone}）。
     */
    private static final long VITALITY_PROBE_INTERVAL_MS = 3000L;
    private static final int VITALITY_PROBE_ROUNDS = 3;

    private static final AverageMath offsetTimeMath = new AverageMath(5);

    private static final Map<String, Long> usingProps = new ConcurrentHashMap<>();

    private static final Map<String, String> dressMap;

    private static final Set<String> AntForestTaskTypeSet;

    static {
        dressMap = new HashMap<>();
        // position To positionType
        dressMap.put("tree__main", "treeMain");
        dressMap.put("bg__sky_0", "bgSky0");
        dressMap.put("bg__sky_cloud", "bgSkyCloud");
        dressMap.put("bg__ground_a", "bgGroundA");
        dressMap.put("bg__ground_b", "bgGroundB");
        dressMap.put("bg__ground_c", "bgGroundC");
        // positionType To position
        dressMap.put("treeMain", "tree__main");
        dressMap.put("bgSky0", "bg__sky_0");
        dressMap.put("bgSkyCloud", "bg__sky_cloud");
        dressMap.put("bgGroundA", "bg__ground_a");
        dressMap.put("bgGroundB", "bg__ground_b");
        dressMap.put("bgGroundC", "bg__ground_c");

        AntForestTaskTypeSet = new HashSet<>();
        AntForestTaskTypeSet.add("VITALITYQIANDAOPUSH"); //
        AntForestTaskTypeSet.add("ONE_CLICK_WATERING_V1"); // 给随机好友一键浇水
        AntForestTaskTypeSet.add("GYG_YUEDU_2"); // 去森林图书馆逛15s
        AntForestTaskTypeSet.add("GYG_TBRS"); // 逛一逛淘宝人生
        AntForestTaskTypeSet.add("TAOBAO_tab2_2023"); // 去淘宝看科普视频
        AntForestTaskTypeSet.add("GYG_diantao"); // 逛一逛点淘得红包
        AntForestTaskTypeSet.add("GYG-taote"); // 逛一逛淘宝特价版
        AntForestTaskTypeSet.add("NONGCHANG_20230818"); // 逛一逛淘宝芭芭农场
        // AntForestTaskTypeSet.add("GYG_haoyangmao_20240103");//逛一逛淘宝薅羊毛
        // AntForestTaskTypeSet.add("YAOYIYAO_0815");//去淘宝摇一摇领奖励
        // AntForestTaskTypeSet.add("GYG-TAOCAICAI");//逛一逛淘宝买菜
    }

    private final AtomicInteger taskCount = new AtomicInteger(0);

    private String selfId;

    private Integer tryCountInt;

    private Integer retryIntervalInt;

    private Integer advanceTimeInt;

    private Integer checkIntervalInt;

    private FixedOrRangeIntervalLimit collectIntervalEntity;

    private FixedOrRangeIntervalLimit doubleCollectIntervalEntity;

    private final AverageMath delayTimeMath = new AverageMath(5);

    private final ObjReference<Long> collectEnergyLockLimit = new ObjReference<>(0L);

    private final Object usePropLockObj = new Object();

    private BooleanModelField collectEnergy;
    private BooleanModelField expiredEnergy;
    private BooleanModelField energyRain;
    /** 能量雨结算前的随机等待（毫秒范围），模拟真人看完动画 */
    private StringModelField energyRainWait;
    private IntegerModelField advanceTime;
    private IntegerModelField tryCount;
    private IntegerModelField retryInterval;
    private SelectModelField dontCollectList;

    private BooleanModelField drawGameCenterAward;
    /** 森林乐园的生效时间段（开宝箱 + 限定任务共用） */
    private StringModelField forestGameTimeRange;
    private ChoiceModelField CollectSelfEnergyType;

    private IntegerModelField CollectSelfEnergyThreshold;
    private IntegerModelField collectRobExpandEnergy;
    private BooleanModelField collectWateringBubble;
    private BooleanModelField batchRobEnergy;
    private BooleanModelField balanceNetworkDelay;
    //PK能量
    private BooleanModelField pkEnergy;
    private ChoiceModelField whackModeName;
    private IntegerModelField whackModeGames;
    private IntegerModelField whackModeCount;
    private IntegerModelField earliestwhackMoleTime;

    // 定义运行模式名称数组（需提前声明，与原 Kotlin 中的 whackMoleModeNames 对应）

    private BooleanModelField collectProp;
    private StringModelField queryInterval;
    private StringModelField collectInterval;
    /** 收好友能量的间隔（毫秒），格式「最小-最大」，0 表示不限流。 */
    private StringModelField collectEnergyInterval;
    /**
     * 绿色行为（医疗健康 / 绿色租赁 / 绿植浏览 / 绿色行动）的浏览停留时长（秒），
     * 格式「最小-最大」，每次随机取一个值；填 0 表示不等待。
     */
    private StringModelField greenBehaviorStay;
    private StringModelField doubleCollectInterval;
    private ChoiceModelField doubleClickType;
    private ListModelField.ListJoinCommaToStringModelField doubleCardTime;
    @Getter
    private IntegerModelField doubleCountLimit;
    private IntegerModelField CollectBombEnergyLimit;
    private BooleanModelField useEnergyRainLimit;
    private BooleanModelField doubleCardConstant;
    private ChoiceModelField helpFriendCollectType;
    private SelectModelField helpFriendCollectList;

    private IntegerModelField helpFriendCollectListLimit;
    private IntegerModelField returnWater33;
    private IntegerModelField returnWater18;
    private IntegerModelField returnWater10;
    private BooleanModelField receiveForestTaskAward;
    /** 森林任务的生效时间段，空表示不限 */
    private StringModelField forestTaskTimeRange;
    /** 森林寻宝的生效时间段，空表示不限 */
    private StringModelField forestHuntTimeRange;

    private BooleanModelField AutoAntForestVitalityTaskList;
    private SelectModelField AntForestVitalityTaskList;
    private ChoiceModelField waterFriendType;
    private BooleanModelField waterFriendEnergySendChat;

    private BooleanModelField waterFriendEnergyFirst;
    private SelectAndCountModelField waterFriendList;

    private SelectAndCountModelField wateredFriendList;

    private BooleanModelField doubleWaterFriendEnergy;
    /** 本轮浇水已执行标志，防止水FriendEnergyFirst和最终调用重复执行 */
    private boolean wateringExecutedThisRound = false;
    private SelectModelField giveEnergyRainList;
    private BooleanModelField vitalityExchangeBenefit;
    private SelectAndCountModelField vitality_ExchangeBenefitList;
    private BooleanModelField collectGiftBox;
    private BooleanModelField medicalHealth;
    private BooleanModelField greenLife;

    /** 绿植浏览（GUANG_TASK）：15g 能量 + 5 积分 + 200 水滴，独立于森林集市 */
    private BooleanModelField marketBrowseTask;

    private BooleanModelField greenRent;
    private SelectModelField whoYouWantToGiveTo;
    private BooleanModelField youthPrivilege;
    /** 绿色行动打卡（绿色行为里的一类） */
    private BooleanModelField ecoLifeTick;
    /** 光盘行动打卡 */
    private BooleanModelField ecoLifeDish;
    /** 绿色行为整体的生效时间段 */
    private StringModelField greenBehaviorTimeRange;
    private BooleanModelField dress;
    private TextModelField dressDetailList;

    /** 无纸阅读：读免费电子书攒阅读时长换森林绿色能量（绿色行为，产出能量球） */
    private BooleanModelField forestRead;
    /** 每日换装：每天随机换一套已拥有的森林装扮（只影响外观，不产能量） */
    private BooleanModelField forestDailyDress;

    private static int totalCollected = 0;
    private static int totalHelpCollected = 0;
    private static boolean hasErrorWait = false;

    @Getter
    private Set<String> dontCollectMap = new HashSet<>();

    @Override
    public String getName() {
        return "森林";
    }

    @Override
    public ModelGroup getGroup() {
        return ModelGroup.FOREST;
    }

    private BooleanModelField loveteamWater;
    private IntegerModelField loveteamWaterNum;

    private BooleanModelField partnerteamWater;
    private IntegerModelField partnerteamWaterNum;
    private BooleanModelField ForestHunt;
    private BooleanModelField AutoAntForestHuntTaskList;
    private SelectModelField AntForestHuntTaskList;
    private BooleanModelField ForestHuntDraw;
    private BooleanModelField ForestHuntHelp;
    private SelectModelField ForestHuntHelpList;

    private SelectModelField continuousUseCardOptions;

    private IntegerModelField continuousUseShieldHour;
    private BooleanModelField NORMALForestHuntHelp;
    private BooleanModelField ACTIVITYForestHuntHelp;

    private BooleanModelField energyPvp;
    /** 1V1 回收竞猜自动答题 */
    private BooleanModelField pvpRecycleQuiz;
    /** 换对手最晚时间(24H制)：到点仍不敌才用换对手卡 */
    private IntegerModelField pvpChangeDefenderTime;

    @Override
    public ModelFields getFields() {
        ModelFields modelFields = new ModelFields();
        modelFields.addField(collectEnergy = new BooleanModelField("collectEnergy", "收取 | 收集能量", false));
        modelFields.addField(dontCollectList = new SelectModelField("dontCollectList", "收取 | 不收取能量列表", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(batchRobEnergy = new BooleanModelField("batchRobEnergy", "收取 | 一键收取", false));
        modelFields.addField(CollectSelfEnergyType = new ChoiceModelField("CollectSelfEnergyType", "收取 | 收单个能量球方式", CollectSelfType.ALL, CollectSelfType.nickNames));
        modelFields.addField(CollectSelfEnergyThreshold = new IntegerModelField("CollectSelfEnergyThreshold", "收取 | 收单个能量球阈值", 0, 0, 10000));
        modelFields.addField(pkEnergy = new BooleanModelField("pkEnergy", "收取 | PK榜收取", false));
        modelFields.addField(energyPvp = new BooleanModelField("energyPvp", "收取 | 1V1能量挑战", false));
        modelFields.addField(pvpRecycleQuiz = new BooleanModelField("pvpRecycleQuiz", "收取 | 1V1回收竞猜(无AI勿开)", false));
        modelFields.addField(pvpChangeDefenderTime = new IntegerModelField("pvpChangeDefenderTime", "收取 | 1V1换对手最晚时间(24H制)", 20, 10, 23));
        modelFields.addField(collectWateringBubble = new BooleanModelField("collectWateringBubble", "收取 | 收取金球", false));
        modelFields.addField(collectRobExpandEnergy = new IntegerModelField("collectRobExpandEnergy", "收取 | 倍卡额外能量(大于该值收取)", 100, 0, 1000000));
        modelFields.addField(expiredEnergy = new BooleanModelField("expiredEnergy", "收取 | 收取过期能量", false));
        modelFields.addField(CollectBombEnergyLimit = new IntegerModelField("CollectBombEnergyLimit", "收取 | 单个炸弹能量大于该值收取", 0, 0, 100000));
        modelFields.addField(collectGiftBox = new BooleanModelField("collectGiftBox", "收取 | 领取好友种树礼盒", false));
        modelFields.addField(queryInterval = new StringModelField("queryInterval", "收取节奏 | 查询间隔(毫秒或毫秒范围)", "500-1000"));
        modelFields.addField(collectInterval = new StringModelField("collectInterval", "收取节奏 | 收取间隔(毫秒或毫秒范围)", "1000" + "-1500"));
        modelFields.addField(collectEnergyInterval = new StringModelField("collectEnergyInterval", "收取节奏 | 收好友能量间隔(毫秒或毫秒范围)", "80-200"));
        modelFields.addField(doubleCollectInterval = new StringModelField("doubleCollectInterval", "收取节奏 | 双击间隔(毫秒或毫秒范围)", "50-150"));
        modelFields.addField(balanceNetworkDelay = new BooleanModelField("balanceNetworkDelay", "收取节奏 | 平衡网络延迟", true));
        modelFields.addField(advanceTime = new IntegerModelField("advanceTime", "收取节奏 | 提前时间(毫秒)", 0, Integer.MIN_VALUE, 500));
        modelFields.addField(tryCount = new IntegerModelField("tryCount", "收取节奏 | 尝试收取(次数)", 1, 0, 10));
        modelFields.addField(retryInterval = new IntegerModelField("retryInterval", "收取节奏 | 重试间隔(毫秒)", 1000, 0, 10000));
        modelFields.addField(energyRain = new BooleanModelField("energyRain", "能量雨 | 收集能量雨", false));
        modelFields.addField(energyRainWait = new StringModelField("energyRainWait", "能量雨 | 结算等待(范围)", "6000-20000"));
        modelFields.addField(giveEnergyRainList = new SelectModelField("giveEnergyRainList", "能量雨 | 赠送能量雨好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(useEnergyRainLimit = new BooleanModelField("useEnergyRainLimit", "能量雨 | 兑换使用限时能量雨卡", false));
        modelFields.addField(wateredFriendList = new SelectAndCountModelField("wateredFriendList", "浇水 | 统计应被好友浇水", new LinkedHashMap<>(), AlipayUser::getList, "请填写被浇水次数(用于核对金球)"));
        modelFields.addField(returnWater10 = new IntegerModelField("returnWater10", "浇水 | 返水10克需收能量", 0));
        modelFields.addField(returnWater18 = new IntegerModelField("returnWater18", "浇水 | 返水18克需收能量", 0));
        modelFields.addField(returnWater33 = new IntegerModelField("returnWater33", "浇水 | 返水33克需收能量", 0));
        modelFields.addField(waterFriendType = new ChoiceModelField("waterFriendType", "浇水 | 动作", WaterFriendType.WATER_00, WaterFriendType.nickNames));
        modelFields.addField(waterFriendList = new SelectAndCountModelField("waterFriendList", "浇水 | 好友列表", new LinkedHashMap<>(), AlipayUser::getList, "请填写浇水次数(每日)"));
        modelFields.addField(waterFriendEnergySendChat = new BooleanModelField("waterFriendEnergySendChat", "浇水 | 发送已浇水提醒", false));
        modelFields.addField(waterFriendEnergyFirst = new BooleanModelField("waterFriendEnergyFirst", "浇水 | 每次首先执行", false));
        modelFields.addField(doubleWaterFriendEnergy = new BooleanModelField("doubleWaterFriendEnergy", "浇水 | 强制检查重复一次", false));
        modelFields.addField(partnerteamWater = new BooleanModelField("partnerteamWater", "浇水 | 组队合种", false));
        modelFields.addField(partnerteamWaterNum = new IntegerModelField("partnerteamWaterNum", "浇水 | 组队合种(g)", 10, 10, 5000));
        modelFields.addField(loveteamWater = new BooleanModelField("loveteamWater", "浇水 | 真爱合种", false));
        modelFields.addField(loveteamWaterNum = new IntegerModelField("loveteamWaterNum", "浇水 | 真爱合种(g)", 20, 20, 10000));
        modelFields.addField(helpFriendCollectType = new ChoiceModelField("helpFriendCollectType", "复活能量 | 动作", HelpFriendCollectType.NONE, HelpFriendCollectType.nickNames));
        modelFields.addField(helpFriendCollectList = new SelectModelField("helpFriendCollectList", "复活能量 | 好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(helpFriendCollectListLimit = new IntegerModelField("helpFriendCollectListLimit", "复活能量 | 复活好友能量下限(大于该值复活)", 0, 0, 100000));
        modelFields.addField(receiveForestTaskAward = new BooleanModelField("receiveForestTaskAward", "森林任务 | 开启", false));
        modelFields.addField(forestTaskTimeRange = new StringModelField("forestTaskTimeRange", "森林任务 | 生效时间(范围)", "0000-2400"));
        modelFields.addField(AutoAntForestVitalityTaskList = new BooleanModelField("AutoAntForestVitalityTaskList", "森林任务 | 活力值自动黑白名单", true));
        modelFields.addField(AntForestVitalityTaskList = new SelectModelField("AntForestVitalityTaskList", "森林任务 | 活力值黑名单列表", new LinkedHashSet<>(), AlipayAntForestVitalityTaskList::getList));
        modelFields.addField(vitalityExchangeBenefit = new BooleanModelField("vitalityExchangeBenefit", "森林任务 | 活力值兑换权益", false));
        modelFields.addField(vitality_ExchangeBenefitList = new SelectAndCountModelField("vitality_ExchangeBenefitList", "森林任务 | 活力值权益列表", new LinkedHashMap<>(), VitalityBenefit::getList, "请填写兑换次数(每日)"));
        modelFields.addField(ForestHunt = new BooleanModelField("ForestHunt", "森林寻宝 | 开启", false));
        modelFields.addField(forestHuntTimeRange = new StringModelField("forestHuntTimeRange", "森林寻宝 | 生效时间(范围)", "0000-2400"));
        modelFields.addField(ForestHuntDraw = new BooleanModelField("ForestHuntDraw", "森林寻宝 | 抽奖", false));
        modelFields.addField(ForestHuntHelp = new BooleanModelField("ForestHuntHelp", "森林寻宝 | 助力", false));
        modelFields.addField(NORMALForestHuntHelp = new BooleanModelField("NORMALForestHuntHelp", "森林寻宝 | 普通场景强制助力", false));
        modelFields.addField(ACTIVITYForestHuntHelp = new BooleanModelField("ACTIVITYForestHuntHelp", "森林寻宝 | 活动场景强制助力", false));
        modelFields.addField(ForestHuntHelpList = new SelectModelField("ForestHuntHelpList", "森林寻宝 | 点击配置寻宝助力列表", new LinkedHashSet<>(), AlipayForestHunt::getList));
        modelFields.addField(AutoAntForestHuntTaskList = new BooleanModelField("AutoAntForestHuntTaskList", "森林寻宝 | 抽抽乐自动黑白名单", true));
        modelFields.addField(AntForestHuntTaskList = new SelectModelField("AntForestHuntTaskList", "森林寻宝 | 抽抽乐黑名单列表", new LinkedHashSet<>(), AlipayAntForestHuntTaskList::getList));
        modelFields.addField(drawGameCenterAward = new BooleanModelField("drawGameCenterAward", "森林乐园 | 游戏宝箱", true));
        modelFields.addField(forestGameTimeRange = new StringModelField("forestGameTimeRange", "森林乐园 | 生效时间(范围)", "0000-2400"));
        modelFields.addField(youthPrivilege = new BooleanModelField("youthPrivilege", "道具 | 青春特权森林道具", false));
        modelFields.addField(collectProp = new BooleanModelField("collectProp", "道具 | 收集道具", false));
        modelFields.addField(whoYouWantToGiveTo = new SelectModelField("whoYouWantToGiveTo", "道具 | 赠送道具好友列表", new LinkedHashSet<>(), AlipayUser::getList, "会赠送所有可送道具都给已选择的好友"));
        modelFields.addField(continuousUseCardOptions = new SelectModelField("continuousUseCardOptions", "道具 | 连续兑换使用卡片选项", new LinkedHashSet<>(), CustomOption::getContinuousUseCardOptions, "光盘行动需要先手动完成一次"));
        modelFields.addField(continuousUseShieldHour = new IntegerModelField("continuousUseShieldHour", "道具 | 保护罩剩余小时接续使用", 24, 1, 168));
        modelFields.addField(whackModeName = new ChoiceModelField("whackModeName", "6秒拼手速 | 运行模式", whackModeNames.CLOSE, whackModeNames.nickNames));
        modelFields.addField(whackModeGames = new IntegerModelField("whackModeGames", "6秒拼手速 | 激进模式局数", 5));
        modelFields.addField(whackModeCount = new IntegerModelField("whackModeCount", "6秒拼手速 | 兼容模式击打数", 15));
        modelFields.addField(earliestwhackMoleTime = new IntegerModelField("earliestwhackMoleTime", "6秒拼手速 | 最早执行(24小时制)", 8, 0, 23));
        modelFields.addField(greenBehaviorTimeRange = new StringModelField("greenBehaviorTimeRange", "绿色行为 | 生效时间(范围)", "0000-2400"));
        modelFields.addField(ecoLifeTick = new BooleanModelField("ecoLife", "绿色行为 | 绿色行动打卡", false));
        modelFields.addField(ecoLifeDish = new BooleanModelField("ecoLifeDish", "绿色行为 | 光盘行动打卡", false));
        modelFields.addField(greenBehaviorStay = new StringModelField("greenBehaviorStay", "绿色行为 | 浏览间隔(范围)", "30000-35000"));
        modelFields.addField(medicalHealth = new BooleanModelField("medicalHealth", "绿色行为 | 医疗健康", false));
        modelFields.addField(greenLife = new BooleanModelField("greenLife", "绿色行为 | 森林集市", false));
        modelFields.addField(marketBrowseTask = new BooleanModelField("marketBrowseTask", "绿色行为 | 绿植浏览", false));
        modelFields.addField(forestRead = new BooleanModelField("forestRead", "绿色行为 | 无纸阅读", false));
        modelFields.addField(greenRent = new BooleanModelField("greenRent", "绿色行为 | 绿色租赁", false));
        modelFields.addField(dress = new BooleanModelField("dress", "装扮 | 保护开启", false));
        modelFields.addField(dressDetailList = new TextModelField("dressDetailList", "装扮 | 装扮信息", ""));
        modelFields.addField(new EmptyModelField("dressDetailListClear", "装扮 | 装扮信息清除", () -> dressDetailList.reset()));
        modelFields.addField(forestDailyDress = new BooleanModelField("forestDailyDress", "装扮 | 每日随机更换森林装扮", false));
        return modelFields;
    }

    @Override
    public Boolean check() {
        if (RuntimeInfo.getInstance().getLong(RuntimeInfo.RuntimeInfoKey.ForestPauseTime) > System.currentTimeMillis()) {
            Log.record("异常等待中，暂不执行检测！");
            return false;
        }
        return true;
    }

    @Override
    public Boolean isSync() {
        return true;
    }

    @Override
    public void boot(ClassLoader classLoader) {
        super.boot(classLoader);
        // 两个接口各自持有独立的限流实例：IntervalLimit 的锁与时间戳都挂在实例上，
        // 共用同一个实例会让首页与好友页互相抢节流窗口
        RpcIntervalLimit.addIntervalLimit("alipay.antforest.forest.h5.queryHomePage",
                new FixedOrRangeIntervalLimit(queryInterval.getValue(), 10, 10000));
        RpcIntervalLimit.addIntervalLimit("alipay.antforest.forest.h5.queryFriendHomePage",
                new FixedOrRangeIntervalLimit(queryInterval.getValue(), 10, 10000));
        // 收好友能量的间隔走配置（默认 80ms），改配置即时生效，不用重启
        RpcIntervalLimit.addIntervalLimit("alipay.antmember.forest.h5.collectEnergy", new IntervalLimit() {
            private volatile long time = 0L;

            @Override
            public Integer getInterval() {
                // 配置格式「最小-最大」，如 80-200；填 0 表示不限流
                String cfg = collectEnergyInterval.getValue();
                if (cfg == null || cfg.trim().isEmpty()) {
                    return 80;
                }
                String[] parts = cfg.trim().split("-");
                try {
                    int min = Integer.parseInt(parts[0].trim());
                    int max = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : min;
                    if (min < 0) {
                        min = 0;
                    }
                    if (max < min) {
                        max = min;
                    }
                    return max == min ? min : RandomUtil.nextInt(min, max + 1);
                } catch (Throwable ignored) {
                    return 80;
                }
            }

            @Override
            public Long getTime() {
                return time;
            }

            @Override
            public void setTime(Long time) {
                this.time = time == null ? 0L : time;
            }
        });
        RpcIntervalLimit.addIntervalLimit("alipay.antmember.forest.h5.queryEnergyRanking", 100);
        RpcIntervalLimit.addIntervalLimit("alipay.antforest.forest.h5.fillUserRobFlag", 500);
        tryCountInt = tryCount.getValue();
        retryIntervalInt = retryInterval.getValue();
        advanceTimeInt = advanceTime.getValue();
        checkIntervalInt = BaseModel.getCheckInterval().getValue();
        dontCollectMap = dontCollectList.getValue();
        collectIntervalEntity = new FixedOrRangeIntervalLimit(collectInterval.getValue(), 50, 10000);
        doubleCollectIntervalEntity = new FixedOrRangeIntervalLimit(doubleCollectInterval.getValue(), 10, 5000);
        delayTimeMath.clear();
        AntForestRpcCall.init();
    }

    @Override
    public void run() {
        try {
            Log.record("执行开始-蚂蚁森林");
            NotificationUtil.setStatusTextExec();
            taskCount.set(0);
            selfId = UserIdMap.getCurrentUid();
            hasErrorWait = false;
            wateringExecutedThisRound = false;
            // 受限状态按「单次执行」算：号可能当天就解封，不能按天拦一整天
            resetForestRestrict();

            //LegacyGameTask.Orchard_ncscc.report("农场上车车", 1);
            if (!TaskCommon.IS_ENERGY_TIME && waterFriendEnergyFirst.getValue()) {
                waterFriendEnergy();
                wateringExecutedThisRound = true;
            }


            if (!TaskCommon.IS_ENERGY_TIME && useEnergyRainLimit.getValue()) {
                useEnergyRainCard();
            }

            if (!TaskCommon.IS_ENERGY_TIME && energyRain.getValue()) {
                energyRain();
            }

            // 两个打卡各自独立控制，任一开启就进 ecoLife（开通与首页查询是共用的）
            if (!TaskCommon.IS_ENERGY_TIME
                    && (ecoLifeTick.getValue() || ecoLifeDish.getValue())
                    && TimeUtil.isInTimeWindow(greenBehaviorTimeRange.getValue())) {
                ecoLife();
            }

            if (!TaskCommon.IS_ENERGY_TIME && youthPrivilege.getValue()) {
                // 青春特权道具（双击卡/能量罩/加速器）改走 listTaskopengreen：
                // 原实现用的 queryTaskList 对本场景返回空 forestTasksNew，三项道具从未触发领取
                queryVitalityYouthTaskList();
            }
            //连续兑换使用道具卡片
            if (!TaskCommon.IS_ENERGY_TIME) {
                continuousUseCardOptions();
            }

            if (!TaskCommon.IS_ENERGY_TIME && receiveForestTaskAward.getValue()
                    && TimeUtil.isInTimeWindow(forestTaskTimeRange.getValue())) {
                vantiepSign();
            }

            JSONObject selfHomeObject = collectSelfEnergy();
            try {
                JSONObject friendsObject = new JSONObject(AntForestRpcCall.queryEnergyRanking());
                if (MessageUtil.checkResultCode(TAG, friendsObject)) {
                    collectFriendsEnergy(friendsObject, "ordinary");
                    int pos = 20;
                    List<String> idList = new ArrayList<>();
                    // totalDatas 缺失时 while 条件里直接 NPE，整段好友收能量都不执行
                    JSONArray totalDatas = friendsObject.optJSONArray("totalDatas");
                    while (totalDatas != null && pos < totalDatas.length()) {
                        JSONObject friend = totalDatas.optJSONObject(pos);
                        if (friend == null) {
                            pos++;
                            continue;
                        }
                        idList.add(friend.optString("userId", ""));
                        pos++;
                        if (pos % 20 == 0) {
                            collectFriendsEnergy(idList, "ordinary");
                            idList.clear();
                        }
                    }
                    if (!idList.isEmpty()) {
                        collectFriendsEnergy(idList, "ordinary");
                    }
                }
                selfHomeObject = collectSelfEnergy();
            } catch (Throwable t) {
                Log.i(TAG, "queryEnergyRanking err:");
                Log.printStackTrace(TAG, t);
            }

            // PK榜收取与「自己能量」「好友榜能量」同属收能量操作，必须放在只收能量守卫之外。
            // 原先它在守卫块内，设置「只收能量时间」时会被一起跳过，与 collectSelfEnergy()
            // 和好友榜收取（均已在块外）行为不一致。
            if (pkEnergy.getValue()) {
                collectPKEnergy();
            }

            if (selfHomeObject != null) {
                String whackMoleStatus = selfHomeObject.optString("whackMoleStatus");
                if (!TaskCommon.IS_ENERGY_TIME && (Objects.equals("CAN_PLAY", whackMoleStatus) || Objects.equals("CAN_INITIATIVE_PLAY", whackMoleStatus) || Objects.equals("NEED_MORE_FRIENDS", whackMoleStatus))) {
                    if (!TaskCommon.IS_ENERGY_TIME) {
                    checkAndHandleWhackMole();
                }
                }
                boolean hasMore = false;
                do {
                    if (hasMore) {
                        hasMore = false;
                        selfHomeObject = querySelfHome();
                    }
                    if (collectWateringBubble.getValue()) {
                        // has() 只证明 key 存在，取出来可能是 null；null 当作「没有金球」
                        JSONArray wateringBubbles = selfHomeObject.optJSONArray("wateringBubbles");
                        if (wateringBubbles != null && wateringBubbles.length() > 0) {
                            for (int i = 0; i < wateringBubbles.length(); i++) {
                                // 每颗金球单独计数：原先声明在循环外，bubbles 为空时会复用上一次的值重复计入
                                int collected = 0;
                                JSONObject wateringBubble = wateringBubbles.optJSONObject(i);
                                if (wateringBubble == null) {
                                    continue;
                                }
                                String bizType = wateringBubble.optString("bizType", "");
                                String friendShowName = UserIdMap.getShowName(wateringBubble.optString("userId", ""));
                                switch (bizType) {
                                    case "jiaoshui": {
                                        JSONObject joEnergy = new JSONObject(AntForestRpcCall.collectEnergy(bizType, selfId, wateringBubble.optLong("id", 0L)));
                                        if (MessageUtil.checkResultCode("收取[我]的浇水金球", joEnergy)) {
                                            // 收取金球成功但缺 bubbles 时只说明没收到能量，不能抛异常中断整个循环
                                            JSONArray bubbles = joEnergy.optJSONArray("bubbles");
                                            for (int j = 0; bubbles != null && j < bubbles.length(); j++) {
                                                JSONObject bubble = bubbles.optJSONObject(j);
                                                if (bubble == null) {
                                                    continue;
                                                }
                                                collected += bubble.optInt("collectedEnergy", 0);
                                            }

                                            if (collected > 0) {
                                                //记录被浇水次数
                                                Status.wateredFriendToday(wateringBubble.optString("userId", ""));
                                                Statistics.addData(Statistics.DataType.WATEREDCOUNT, 1);
                                                String msg = "收取金球🍯[" + friendShowName + "]的浇水[" + collected + "g]";
                                                Log.forest(msg + "#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                                Toast.show(msg);
                                                totalCollected += collected;
                                                Statistics.addData(Statistics.DataType.COLLECTED, collected);
                                            } else {
                                                Log.record("收取[我]的浇水金球失败");
                                            }
                                        }
                                        break;
                                    }
                                    case "fuhuo": {
                                        JSONObject joEnergy = new JSONObject(AntForestRpcCall.collectRebornEnergy());
                                        if (MessageUtil.checkResultCode("收取[我]的复活金球", joEnergy)) {
                                            collected = joEnergy.optInt("energy", 0);
                                            String msg = "收取金球🍯复活[" + collected + "g]";
                                            Log.forest(msg + "#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                            Toast.show(msg);
                                            totalCollected += collected;
                                            Statistics.addData(Statistics.DataType.COLLECTED, collected);
                                        }
                                        break;
                                    }
                                    case "baohuhuizeng": {
                                        JSONObject joEnergy = new JSONObject(AntForestRpcCall.collectEnergy(bizType, selfId, wateringBubble.optLong("id", 0L)));
                                        if (MessageUtil.checkResultCodeString("收取[" + friendShowName + "]的复活回赠金球", joEnergy)) {
                                            // 收取金球成功但缺 bubbles 时只说明没收到能量，不能抛异常中断整个循环
                                            JSONArray bubbles = joEnergy.optJSONArray("bubbles");
                                            for (int j = 0; bubbles != null && j < bubbles.length(); j++) {
                                                JSONObject bubble = bubbles.optJSONObject(j);
                                                if (bubble == null) {
                                                    continue;
                                                }
                                                collected += bubble.optInt("collectedEnergy", 0);
                                            }
                                            if (collected > 0) {
                                                String msg = "收取金球🍯[" + friendShowName + "]复活回赠[" + collected + "g]";
                                                Log.forest(msg + "#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                                Toast.show(msg);
                                                totalCollected += collected;
                                                Statistics.addData(Statistics.DataType.COLLECTED, collected);
                                            } else {
                                                Log.record("收取[" + friendShowName + "]的复活回赠金球失败");
                                            }
                                        }
                                        break;
                                    }
                                }
                                TimeUtil.sleep(1000L);
                            }
                            if (wateringBubbles.length() >= 20) {
                                hasMore = true;
                            }
                        }
                    }
                    if (!TaskCommon.IS_ENERGY_TIME && collectProp.getValue()) {
                        // 同 wateringBubbles：has() 不保证非 null
                        JSONArray givenProps = selfHomeObject.optJSONArray("givenProps");
                        if (givenProps != null && givenProps.length() > 0) {
                            for (int i = 0; i < givenProps.length(); i++) {
                                JSONObject jo = givenProps.optJSONObject(i);
                                if (jo == null) {
                                    continue;
                                }
                                String giveConfigId = jo.optString("giveConfigId", "");
                                String giveId = jo.optString("giveId", "");
                                // propConfig 缺失只影响日志里的道具名
                                JSONObject propConfig = jo.optJSONObject("propConfig");
                                String propName = propConfig == null ? "" : propConfig.optString("propName", "");
                                jo = new JSONObject(AntForestRpcCall.collectProp(giveConfigId, giveId));
                                if (MessageUtil.checkSuccess(TAG, jo)) {
                                    Log.forest("领取道具🎭[" + propName + "]");
                                }
                                TimeUtil.sleep(1000L);
                            }
                            if (givenProps.length() >= 20) {
                                hasMore = true;
                            }
                        }
                    }
                } while (hasMore);
                //强制重复浇水一次
                if (!TaskCommon.IS_ENERGY_TIME && doubleWaterFriendEnergy.getValue()) {
                    if (!Status.hasFlagToday("Forest::doubleWaterFriendEnergy")) {
                        doubleWaterFriendEnergy();
                    }
                }

                if (!TaskCommon.IS_ENERGY_TIME && !wateringExecutedThisRound) {
                    waterFriendEnergy();
                }

                // 组队合种浇水
                //if (!TaskCommon.IS_ENERGY_TIME && partnerteamWater.getValue()) {
                //    if (partnerteamWaterNum.getValue() > 0 && partnerteamWaterNum.getValue() <= 5000) {
                //        partnerteamWater(partnerteamWaterNum.getValue());
                //    }
                //}

                //初始任务列表
                if (!Status.hasFlagToday("BlackList::initAntForest")) {
                    initAntForestTaskListMap(AutoAntForestVitalityTaskList.getValue(), AutoAntForestHuntTaskList.getValue(), receiveForestTaskAward.getValue(), ForestHunt.getValue());
                    Status.flagToday("BlackList::initAntForest");
                }

                // 组队合种浇水
                if (!TaskCommon.IS_ENERGY_TIME && partnerteamWater.getValue()) {
                    teamCooperateWater();
                }
                // 真爱合种浇水
                if (!TaskCommon.IS_ENERGY_TIME && loveteamWater.getValue()) {
                    if (loveteamWaterNum.getValue() >= 20 && loveteamWaterNum.getValue() <= 10000) {
                        loveteam(loveteamWaterNum.getValue());
                    }
                }

                // 森林寻宝
                if (!TaskCommon.IS_ENERGY_TIME && ForestHunt.getValue()
                        && TimeUtil.isInTimeWindow(forestHuntTimeRange.getValue())) {
                    ForestChouChouLe forestChouChouLe = new ForestChouChouLe();
                    // 寻宝与抽抽乐是同一个入口，共用上面那道时间窗
                    forestChouChouLe.chouChouLe(ForestHuntDraw.getValue(), ForestHuntHelp.getValue(), ForestHuntHelpList.getValue(), NORMALForestHuntHelp.getValue(), ACTIVITYForestHuntHelp.getValue(), AntForestHuntTaskList.getValue());
                }

                if (!TaskCommon.IS_ENERGY_TIME && expiredEnergy.getValue()) {
                    popupTask();
                }

                if (!TaskCommon.IS_ENERGY_TIME && receiveForestTaskAward.getValue()
                        && TimeUtil.isInTimeWindow(forestTaskTimeRange.getValue())) {
                    queryCommonSign();
                    queryTaskList();
                }

                if (!TaskCommon.IS_ENERGY_TIME) {
                giveProp();
            }
                if (!TaskCommon.IS_ENERGY_TIME && vitalityExchangeBenefit.getValue()) {
                    vitalityExchangeBenefit();
                }
                /* 森林集市 */
                if (!TaskCommon.IS_ENERGY_TIME && greenLife.getValue()) {
                    greenLife();
                }

                // 绿植浏览（独立任务，与森林集市无关）
                if (!TaskCommon.IS_ENERGY_TIME && marketBrowseTask.getValue()) {
                    GreenPlantBrowse.run();
                }

                // 绿色租赁
                if (!TaskCommon.IS_ENERGY_TIME && greenRent.getValue()) {
                    if (!Status.hasFlagToday("Forest::greenRent")) {
                        greenRent();
                        Status.flagToday("Forest::greenRent");
                    }
                }

                if (!TaskCommon.IS_ENERGY_TIME && medicalHealth.getValue()
                        && !Status.hasFlagToday("Forest::medicalHealth")) {
                    // 医疗健康 绿色医疗 16g*6能量
                    queryForestEnergy("FEEDS");
                    // 医疗健康 电子小票 4g*10能量
                    queryForestEnergy("BILL");
                    // 当日只跑一轮，避免每轮重复查询/产收
                    Status.flagToday("Forest::medicalHealth");
                }

                // 无纸阅读：绿色行为，读免费电子书攒阅读时长换森林能量
                if (!TaskCommon.IS_ENERGY_TIME && forestRead.getValue()) {
                    runForestRead();
                }

                if (!TaskCommon.IS_ENERGY_TIME && dress.getValue()) {
                    dress();
                }

                // 每日换装：每天随机换一套已拥有的装扮（与装扮保护互斥）
                if (!TaskCommon.IS_ENERGY_TIME && forestDailyDress.getValue()) {
                    runForestDailyDress();
                }

                if (!TaskCommon.IS_ENERGY_TIME) {
                    checkAndHandleWhackMole();
                }

                //森林乐园
                if (!TaskCommon.IS_ENERGY_TIME && drawGameCenterAward.getValue()
                        && TimeUtil.isInTimeWindow(forestGameTimeRange.getValue())) {
                    doforestgame();
                    queryOptionalPlay();
                }

                //1V1能量挑战
                if (energyPvp.getValue()) {
                    if (updateUserConfigEnergyPvp()) {
                        queryPvpHomeInfo(Boolean.TRUE.equals(pvpRecycleQuiz.getValue()));
                        Integer latestChangeHour = pvpChangeDefenderTime.getValue();
                        if (latestChangeHour != null) {
                            changeDefenderIfNeeded(latestChangeHour);
                        }
                        receivePvpRewards();
                    }

                }
                ForestEnergyInfo();

                // 倍卡额外能量放到最后收：此时本轮的能量（含异步收取的好友能量）才累积完，
                // 放在收取之前只能收到上一轮攒下的部分
                collectRobExpandEnergy();

            }
        } catch (Throwable t) {
            Log.i(TAG, "AntForestV2.run err:");
            Log.printStackTrace(TAG, t);
        } finally {
            try {
                synchronized (AntForestV2.this) {
                    int count = taskCount.get();
                    if (count > 0) {
                        AntForestV2.this.wait(TimeUnit.MINUTES.toMillis(30));
                        count = taskCount.get();
                    }
                    if (count > 0) {
                        Log.record("执行超时-蚂蚁森林");
                    } else if (count == 0) {
                        Log.record("执行结束-蚂蚁森林");
                    } else {
                        Log.record("执行完成-蚂蚁森林");
                    }
                }
            } catch (InterruptedException ie) {
                Log.i(TAG, "执行中断-蚂蚁森林");
            }
            Statistics.save();
            FriendWatch.save();
            NotificationUtil.updateLastExecText("收:" + totalCollected + " 帮:" + totalHelpCollected);
        }
    }

    private void ForestEnergyInfo() {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryHomePage());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONArray bubbles = jo.optJSONArray("bubbles");
            if (bubbles == null) {
                return;
            }
            int bubblesNumber = bubbles.length();

            if (!jo.has("userBaseInfo")) {
                return;
            }
            JSONObject userBaseInfo = jo.optJSONObject("userBaseInfo");
            if (userBaseInfo == null) {
                return;
            }
            int currentEnergy = userBaseInfo.optInt("currentEnergy", 0);
            int totalCertCount = userBaseInfo.optInt("totalCertCount", 0);
            if (!jo.has("userVitalityInfo")) {
                return;
            }
            JSONObject userVitalityInfo = jo.optJSONObject("userVitalityInfo");
            if (userVitalityInfo == null) {
                return;
            }
            int totalVitalityAmount = userVitalityInfo.optInt("totalVitalityAmount", 0);

            jo = new JSONObject(AntForestRpcCall.queryDynamicsIndex());
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }
            if (!jo.has("todayEnergySummary")) {
                return;
            }
            JSONObject todayEnergySummary = jo.optJSONObject("todayEnergySummary");
            if (todayEnergySummary == null) {
                return;
            }
            int obtainTotal = todayEnergySummary.optInt("obtainTotal", 0);
            int robbedTotal = todayEnergySummary.optInt("robbedTotal", 0);

            //获取能量日榜top
            jo = new JSONObject(AntForestRpcCall.queryTopEnergyRanking("energyRank", "day"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (!jo.has("myself")) {
                return;
            }
            JSONObject myself = jo.optJSONObject("myself");
            if (myself == null) {
                return;
            }
            int dayenergySummation = myself.optInt("energySummation", 0);
            int dayrank = myself.optInt("rank", 0);

            //获取能量周榜top
            jo = new JSONObject(AntForestRpcCall.queryTopEnergyRanking("energyRank", "week"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (!jo.has("myself")) {
                return;
            }
            myself = jo.optJSONObject("myself");
            if (myself == null) {
                return;
            }
            int weekenergySummation = myself.optInt("energySummation", 0);
            int weekrank = myself.optInt("rank", 0);

            //获取能量总榜top
            jo = new JSONObject(AntForestRpcCall.queryTopEnergyRanking("energyRank", "total"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (!jo.has("myself")) {
                return;
            }
            myself = jo.optJSONObject("myself");
            if (myself == null) {
                return;
            }
            int totalenergySummation = myself.optInt("energySummation", 0);
            int totalrank = myself.optInt("rank", 0);

            //获取偷我日榜top
            String dayenergySummationtop3 = "偷我日榜top3:";
            String userId;
            int energySummation;
            jo = new JSONObject(AntForestRpcCall.queryTopEnergyRanking("robRank", "day"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (!jo.has("friendRanking")) {
                return;
            }
            JSONArray friendRankings = jo.optJSONArray("friendRanking");
            if (friendRankings == null) {
                return;
            }
            //friendRankings.length()
            for (int i = 0; i < (Math.max(friendRankings.length(), 3)); i++) {
                JSONObject friendRanking = friendRankings.optJSONObject(i);
                if (friendRanking == null) {
                    continue;
                }
                energySummation = friendRanking.optInt("energySummation", 0);
                if (energySummation == 0) {
                    break;
                }
                userId = friendRanking.optString("userId", null);
                dayenergySummationtop3 = dayenergySummationtop3 + "[" + UserIdMap.getShowName(userId) + "]" + energySummation + "g;";
            }

            //获取偷我周榜top
            String weekenergySummationtop3 = "偷我周榜top3:";
            jo = new JSONObject(AntForestRpcCall.queryTopEnergyRanking("robRank", "week"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (!jo.has("friendRanking")) {
                return;
            }
            friendRankings = jo.optJSONArray("friendRanking");
            if (friendRankings == null) {
                return;
            }
            //friendRankings.length()
            for (int i = 0; i < (Math.max(friendRankings.length(), 3)); i++) {
                JSONObject friendRanking = friendRankings.optJSONObject(i);
                if (friendRanking == null) {
                    continue;
                }
                energySummation = friendRanking.optInt("energySummation", 0);
                if (energySummation == 0) {
                    break;
                }
                userId = friendRanking.optString("userId", null);
                weekenergySummationtop3 = weekenergySummationtop3 + "[" + UserIdMap.getShowName(userId) + "]" + energySummation + "g;";
            }
            String ForestInfo = "森林榜单🌳[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "](" + UserIdMap.getCurrentUid() + ")收取" + obtainTotal + "g;被收" + robbedTotal + "g;能量球" + bubblesNumber + "个;活力值" + totalVitalityAmount + ";当前能量" + currentEnergy + "g;证书" + totalCertCount + ";😡" + dayenergySummationtop3 + weekenergySummationtop3 + "😁日榜第" + dayrank + "名:" + dayenergySummation + "g;周榜第" + weekrank + "名:" + weekenergySummation + "g;总榜第" + totalrank + "名:" + totalenergySummation + "g;";
            //Toast.show(ForestInfo);
            //Log.forest("");
            Log.record(ForestInfo);
            //Log.forest("");

        } catch (Throwable th) {
            Log.i(TAG, "ForestEnergyInfo err:");
            Log.printStackTrace(TAG, th);
        }

    }

    private void collectPKEnergy() {
        if (isForestRestricted()) {
            logForestRestrictSkip("收取PK能量");
            return;
        }
        try {
            JSONObject pkObject = new JSONObject(AntForestRpcCall.queryTopEnergyChallengeRanking());
            if (!MessageUtil.checkResultCode(TAG + "获取PK排行榜失败:", pkObject)) {
                Log.error("获取PK排行榜失败: " + pkObject.optString("resultDesc")
                        + " | 响应=" + MessageUtil.briefJson(pkObject));
            } else {
                if (!pkObject.optString("rankMemberStatus", "").equals("JOIN")) {
                    Log.record("未加入PK排行榜");
                    return;
                }
                collectFriendsEnergy(pkObject, "PK");
                //继续处理靠后的PK好友
                JSONArray totalData = pkObject.optJSONArray("totalData");
                if (totalData == null || totalData.length() == 0) {
                    Log.record("PK好友排行榜为空，跳过");
                    return;
                }
                List<String> pkIdList = new ArrayList<>();
                for (int pos = 20; pos < totalData.length(); pos++) {
                    JSONObject pkFriend = totalData.optJSONObject(pos);
                    if (pkFriend == null) {
                        continue;
                    }
                    String userId = pkFriend.optString("userId", "");
                    if (Objects.equals(userId, selfId)) {
                        continue; //如果是自己则跳过
                    }
                    pkIdList.add(userId);
                    if (pkIdList.size() == 20) {
                        collectFriendsEnergy(pkIdList, "PK");
                        pkIdList.clear();
                    }
                }
                if (!pkIdList.isEmpty()) {
                    collectFriendsEnergy(pkIdList, "PK");
                }
                Log.record("收取PK能量完成！");
            }
        } catch (Exception e) {
            Log.printStackTrace(TAG, e);
        }
    }

    private void notifyMain() {
        if (taskCount.decrementAndGet() < 1) {
            synchronized (AntForestV2.this) {
                AntForestV2.this.notifyAll();
            }
        }
    }

    /** 蚂蚁森林账号受限提示文案（"您暂时无法使用蚂蚁森林，请X天后再试…"）。 */
    private static final String FOREST_RESTRICT_NOTICE = "暂时无法使用蚂蚁森林";




    /** 未记录到服务端原文时使用的提示文案。 */
    private static final String FOREST_RESTRICT_DEFAULT_TIP =
            "您暂时无法使用蚂蚁森林，请4天后再试，同时遵守《蚂蚁森林用户使用须知》";

    /** 本次执行是否出现账号受限。用瞬时状态而不是当日标记：号可能当天就解封，
     *  按天拦截会导致解封后一整天都不再执行。 */
    private static volatile boolean forestRestricted = false;

    /** 本次执行的受限原文，用于拼接跳过日志。 */
    private static volatile String forestRestrictTip = "";

    /** 本次执行已输出过跳过日志的模块，避免重复刷屏。 */
    private static final java.util.Set<String> restrictSkipLogged =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 每轮执行前重置，保证「单次执行」语义。 */
    public static synchronized void resetForestRestrict() {
        forestRestricted = false;
        forestRestrictTip = "";
        restrictSkipLogged.clear();
    }

    private static String forestRestrictTip() {
        String tip = forestRestrictTip;
        return tip == null || tip.isEmpty() ? FOREST_RESTRICT_DEFAULT_TIP : tip;
    }

    /** 本次执行是否已出现账号受限 */
    private static boolean isForestRestricted() {
        return forestRestricted;
    }

    /** 账号受限时的拦截日志：同一次执行里每个动作只打一条，避免刷屏 */
    private static void logForestRestrictSkip(String action) {
        if (!restrictSkipLogged.add(action)) {
            return;
        }
        Log.forest("蚂蚁森林🚫" + forestRestrictTip() + "，跳过" + action);
    }

    /** 从浇水/收取能量的返回文案中识别账号限制；本次执行只识别一次 */
    private static synchronized void checkForestRestrict(String resultDesc) {
        if (resultDesc == null || !resultDesc.contains(FOREST_RESTRICT_NOTICE) || forestRestricted) {
            return;
        }
        forestRestricted = true;
        forestRestrictTip = resultDesc;
        Log.forest("蚂蚁森林🚫" + resultDesc + "，本次执行不再进行好友浇水和收取好友/PK能量（组队/真爱合种除外）");
    }

    private JSONObject querySelfHome() {
        JSONObject userHomeObject = null;
        try {
            long start = System.currentTimeMillis();
            userHomeObject = new JSONObject(AntForestRpcCall.queryHomePage());
            long end = System.currentTimeMillis();
            long serverTime = userHomeObject.optLong("now", 0L);
            int offsetTime = offsetTimeMath.nextInteger((int) ((start + end) / 2 - serverTime));
            Log.i("服务器时间：" + serverTime + "，本地与服务器时间差：" + offsetTime);
            //兼容组队模式
            if (isTeam(userHomeObject)) {
                JSONObject teamHomeResult = userHomeObject.optJSONObject("teamHomeResult");
                JSONObject mainMember = teamHomeResult != null ? teamHomeResult.optJSONObject("mainMember") : null;
                //取出组队模式下的selfHomeObject
                if (mainMember != null) {
                    Iterator<String> keyIterator = mainMember.keys();
                    while (keyIterator.hasNext()) {
                        String key = keyIterator.next();
                        Object value = mainMember.get(key);
                        //将道具卡详情存为一般森林主页格式，以便统一解析
                        if (key.equals("usingUserProps")) {
                            key = "usingUserPropsNew";
                        }
                        // 核心方法：put()
                        // 效果：存在该 key 则覆盖原值，不存在则新增键值对
                        userHomeObject.put(key, value);
                    }
                }
                //userHomeObject = teamHomeResult != null ? teamHomeResult.optJSONObject("mainMember") : null;
            }
        } catch (Throwable t) {
            Log.printStackTrace(t);
        }
        return userHomeObject;
    }

    private JSONObject queryFriendHome(String userId) {
        JSONObject userHomeObject = null;
        try {
            long start = System.currentTimeMillis();
            userHomeObject = new JSONObject(AntForestRpcCall.queryFriendHomePage(userId));
            long end = System.currentTimeMillis();
            long serverTime = userHomeObject.optLong("now", 0L);
            int offsetTime = offsetTimeMath.nextInteger((int) ((start + end) / 2 - serverTime));
            Log.i("服务器时间：" + serverTime + "，本地与服务器时间差：" + offsetTime);
        } catch (Throwable t) {
            Log.printStackTrace(t);
        }
        return userHomeObject;
    }

    private JSONObject collectSelfEnergy() {
        try {
            JSONObject selfHomeObject = querySelfHome();
            if (selfHomeObject != null) {
                if (whackModeName.getValue() == whackModeNames.CLOSE) {
                    JSONObject propertiesObject = selfHomeObject.optJSONObject("properties");
                    if (propertiesObject != null) {
                        if (Objects.equals("Y", propertiesObject.optString("whackMole"))) {
                            if (com.sesame.wu.model.task.antForest.WhackMole.closeWhackMole()) {
                                Log.record("6秒拼手速关闭成功");
                            } else {
                                Log.record("6秒拼手速关闭失败");
                            }
                        }
                    }
                }
                String nextAction = selfHomeObject.optString("nextAction");
                if ("WhackMole".equalsIgnoreCase(nextAction)) {
                    Log.record("检测到6秒拼手速强制弹窗，先执行拼手速");
                    if (!TaskCommon.IS_ENERGY_TIME) {
                    checkAndHandleWhackMole();
                }
                }
                return collectUserEnergy(UserIdMap.getCurrentUid(), selfHomeObject, "ordinary");
            }
        } catch (Throwable t) {
            Log.printStackTrace(t);
        }
        return null;
    }

    private JSONObject collectFriendEnergy(String userId, String getType) {
        if (hasErrorWait) {
            return null;
        }
        try {
            JSONObject userHomeObject = queryFriendHome(userId);
            if (userHomeObject != null) {
                return collectUserEnergy(userId, userHomeObject, getType);
            }
        } catch (Throwable t) {
            Log.printStackTrace(t);
        }
        return null;
    }

    private JSONObject collectUserEnergy(String userId, JSONObject userHomeObject, String getType) {
        try {
            if (isForestRestricted() && !Objects.equals(userId, selfId)) {
                // 账号受限：不收取好友/PK能量，也不添加蹲点收取
                return userHomeObject;
            }
            if (!MessageUtil.checkResultCode(TAG, userHomeObject)) {
                checkForestRestrict(userHomeObject.optString("resultDesc", ""));
                return userHomeObject;
            }

            long serverTime = userHomeObject.optLong("now", 0L);
            boolean isSelf = Objects.equals(userId, selfId);
            String userName;
            boolean isCollectEnergy;
            //默认收炸弹能量
            boolean isBombCollectenergy = true;
            if (getType.equals("PK")) {
                JSONObject userBaseInfo = userHomeObject.optJSONObject("userBaseInfo");
                if (userBaseInfo == null) {
                    return null;
                }
                userName = userBaseInfo.optString("displayName") + "(PK森友)";
                isCollectEnergy = true;
            } else {
                userName = UserIdMap.getMaskName(userId);
                isCollectEnergy = collectEnergy.getValue() && !dontCollectMap.contains(userId);
            }

            if (isSelf) {
                Log.record("进入[" + userName + "]的蚂蚁森林");
                updateUsingPropsEndTime(userHomeObject);
            } else {
                if (isCollectEnergy) {
                    JSONArray jaProps = userHomeObject.optJSONArray("usingUserPropsNew");
                    if (jaProps == null) {
                        return null;
                    }
                    for (int i = 0; i < jaProps.length(); i++) {
                        JSONObject joProp = jaProps.optJSONObject(i);
                        if (joProp == null) {
                            continue;
                        }
                        if (Objects.equals("shield", joProp.optString("propGroup", ""))) {
                            if (joProp.optLong("endTime", 0L) > serverTime) {
                                Log.record("[" + userName + "]能量罩保护到[" + TimeUtil.getCommonDateS(joProp.optLong("endTime", 0L)) + "]");
                                isCollectEnergy = false;
                                JSONArray jaBubbles = userHomeObject.optJSONArray("bubbles");
                                if (jaBubbles == null) {
                                    continue;
                                }
                                for (int ii = 0; ii < jaBubbles.length(); ii++) {
                                    JSONObject canbubble = jaBubbles.optJSONObject(ii);
                                    if (canbubble == null) {
                                        continue;
                                    }
                                    long bubbleId = canbubble.optLong("id", 0L);
                                    switch (CollectStatus.valueOf(canbubble.optString("collectStatus", ""))) {
                                        case AVAILABLE:
                                            break;
                                        case WAITING:
                                            long produceTime = canbubble.optLong("produceTime", 0L);
                                            //如果保护罩不能覆盖能量成熟时间
                                            if (produceTime < joProp.optLong("endTime", 0L)) {
                                                break;
                                            }
                                            if (checkIntervalInt + checkIntervalInt / 2 > produceTime - serverTime) {
                                                if (hasChildTask(AntForestV2.getBubbleTimerTid(userId, bubbleId))) {
                                                    break;
                                                }
                                                addChildTask(new BubbleTimerTask(userId, bubbleId, produceTime, userName));
                                                Log.record("[" + userName + "]能量保护罩时间[" + TimeUtil.getCommonDate(joProp.optLong("endTime", 0L)) + "]#未覆盖能量球成熟时间[" + TimeUtil.getCommonDate(produceTime) + "]");
                                                Log.record("添加蹲点收取🪂[" + userName + "]在[" + TimeUtil.getCommonDate(produceTime) + "]执行");
                                            } else {
                                                Log.i("用户[" + userName + "]能量成熟时间: " + TimeUtil.getCommonDate(produceTime));
                                            }
                                            break;
                                    }
                                }
                                break;
                            }
                        }
                        if (Objects.equals("energyBombCard", joProp.optString("propGroup", ""))) {
                            if (joProp.optLong("endTime", 0L) > serverTime) {
                                Log.record("[" + userName + "]使用了炸弹卡");
                                if (userHomeObject.has("bubbles")) {
                                    JSONArray jaBubbles = userHomeObject.optJSONArray("bubbles");
                                    if (jaBubbles == null) {
                                        continue;
                                    }
                                    for (int ii = 0; ii < jaBubbles.length(); ii++) {
                                        JSONObject Bombubble = jaBubbles.optJSONObject(ii);
                                        if (Bombubble == null) {
                                            continue;
                                        }
                                        int remainEnergy = Bombubble.optInt("remainEnergy");
                                        //存在小于预设值
                                        if (remainEnergy < CollectBombEnergyLimit.getValue()) {
                                            isBombCollectenergy = false;
                                        } else {
                                            Log.record("[" + userName + "]炸弹能量[" + remainEnergy + "g]>设定值[" + CollectBombEnergyLimit.getValue() + "g]");
                                            isBombCollectenergy = true;
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (!isBombCollectenergy) {
                isCollectEnergy = false;
            }

            if (isCollectEnergy) {
                JSONArray jaBubbles = userHomeObject.optJSONArray("bubbles");
                if (jaBubbles == null) {
                    return null;
                }
                List<Long> bubbleIdList = new ArrayList<>();
                for (int i = 0; i < jaBubbles.length(); i++) {
                    JSONObject bubble = jaBubbles.optJSONObject(i);
                    if (bubble == null) {
                        continue;
                    }
                    int remainEnergy = bubble.optInt("remainEnergy");
                    long bubbleId = bubble.optLong("id", 0L);
                    switch (CollectStatus.valueOf(bubble.optString("collectStatus", ""))) {
                        case AVAILABLE:
                            //用阈值判断单个能量球需收取情况
                            if (CollectSelfEnergyType.getValue() == CollectSelfType.ALL) {
                                bubbleIdList.add(bubbleId);
                            } else if ((CollectSelfEnergyType.getValue() == CollectSelfType.OVER_THRESHOLD) && (remainEnergy >= CollectSelfEnergyThreshold.getValue())) {
                                bubbleIdList.add(bubbleId);
                            } else if (((CollectSelfEnergyType.getValue() == CollectSelfType.BELOW_THRESHOLD) && (remainEnergy <= CollectSelfEnergyThreshold.getValue()))) {
                                bubbleIdList.add(bubbleId);
                            }
                            break;
                        case WAITING:
                            long produceTime = bubble.optLong("produceTime", 0L);
                            if (checkIntervalInt + checkIntervalInt / 2 > produceTime - serverTime) {
                                if (hasChildTask(AntForestV2.getBubbleTimerTid(userId, bubbleId))) {
                                    break;
                                }
                                if (CollectSelfEnergyType.getValue() == CollectSelfType.ALL) {
                                    addChildTask(new BubbleTimerTask(userId, bubbleId, produceTime, userName));
                                    Log.record("添加蹲点收取🪂[" + userName + "]在[" + TimeUtil.getCommonDate(produceTime) + "]执行");
                                } else if ((CollectSelfEnergyType.getValue() == CollectSelfType.OVER_THRESHOLD) && (remainEnergy >= CollectSelfEnergyThreshold.getValue())) {
                                    addChildTask(new BubbleTimerTask(userId, bubbleId, produceTime, userName));
                                    Log.record("添加蹲点收取🪂[" + userName + "]在[" + TimeUtil.getCommonDate(produceTime) + "]执行");
                                } else if (((CollectSelfEnergyType.getValue() == CollectSelfType.BELOW_THRESHOLD) && (remainEnergy <= CollectSelfEnergyThreshold.getValue()))) {
                                    addChildTask(new BubbleTimerTask(userId, bubbleId, produceTime, userName));
                                    Log.record("添加蹲点收取🪂[" + userName + "]在[" + TimeUtil.getCommonDate(produceTime) + "]执行");
                                }
                            } else {
                                Log.i("用户[" + userName + "]能量成熟时间: " + TimeUtil.getCommonDate(produceTime));
                            }
                            break;
                    }
                }
                //兼容组队模式
                JSONObject selfHomeObject = new JSONObject(AntForestRpcCall.queryHomePage());
                //不是自己或者是自己不在组队模式全收的情况
                //if (batchRobEnergy.getValue() && (!isSelf || (CollectSelfEnergyType.getValue() == CollectSelfType.ALL && !isTeam(selfHomeObject)))) {
                //不在组队模式全收的情况
                if (batchRobEnergy.getValue() && (CollectSelfEnergyType.getValue() == CollectSelfType.ALL) && !isTeam(selfHomeObject)) {
                    Iterator<Long> iterator = bubbleIdList.iterator();
                    List<Long> batchBubbleIdList = new ArrayList<>();
                    while (iterator.hasNext()) {
                        batchBubbleIdList.add(iterator.next());
                        if (batchBubbleIdList.size() >= 6) {
                            collectEnergy(new CollectEnergyEntity(userId, userHomeObject, AntForestRpcCall.getCollectBatchEnergyRpcEntity(userId, batchBubbleIdList)), userName);
                            batchBubbleIdList = new ArrayList<>();
                        }
                    }
                    int size = batchBubbleIdList.size();
                    if (size > 0) {
                        if (size == 1) {
                            collectEnergy(new CollectEnergyEntity(userId, userHomeObject, AntForestRpcCall.getCollectEnergyRpcEntity(null, userId, batchBubbleIdList.get(0))), userName);
                        } else {
                            collectEnergy(new CollectEnergyEntity(userId, userHomeObject, AntForestRpcCall.getCollectBatchEnergyRpcEntity(userId, batchBubbleIdList)), userName);
                        }
                    }
                } else {
                    for (Long bubbleId : bubbleIdList) {
                        collectEnergy(new CollectEnergyEntity(userId, userHomeObject, AntForestRpcCall.getCollectEnergyRpcEntity(null, userId, bubbleId)), userName);
                    }
                }
            }

            return userHomeObject;
        } catch (Throwable t) {
            Log.i(TAG, "collectUserEnergy err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

    private void collectFriendsEnergy(List<String> idList, String getType) {
        try {
            if (hasErrorWait) {
                return;
            }
            if (isForestRestricted()) {
                logForestRestrictSkip("收取" + ("PK".equals(getType) ? "PK" : "好友") + "能量");
                return;
            }
            collectFriendsEnergy(new JSONObject(AntForestRpcCall.fillUserRobFlag(new JSONArray(idList).toString())), getType);
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
    }

    private void collectFriendsEnergy(JSONObject friendsObject, String getType) {
        if (hasErrorWait) {
            return;
        }
        if (isForestRestricted()) {
            logForestRestrictSkip("收取" + ("PK".equals(getType) ? "PK" : "好友") + "能量");
            return;
        }
        try {
            JSONArray jaFriendRanking = friendsObject.optJSONArray("friendRanking");
            if (jaFriendRanking == null) {
                return;
            }
            for (int i = 0, len = jaFriendRanking.length(); i < len; i++) {
                try {
                    JSONObject friendObject = jaFriendRanking.optJSONObject(i);
                    if (friendObject == null) {
                        continue;
                    }
                    String userId = friendObject.optString("userId", "");
                    if (Objects.equals(userId, selfId)) {
                        continue;
                    }
                    JSONObject userHomeObject = null;
                    if (getType.equals("PK")) {
                        boolean collectEnergy = true;
                        if (!friendObject.optBoolean("canCollectEnergy")) {
                            long canCollectLaterTime = friendObject.optLong("canCollectLaterTime", 0L);
                            if (canCollectLaterTime <= 0 || (canCollectLaterTime - System.currentTimeMillis() > checkIntervalInt)) {
                                collectEnergy = false;
                            }
                        }
                        if (collectEnergy) {
                            userHomeObject = collectFriendEnergy(userId, getType);
                        }
                    } else {
                        if (collectEnergy.getValue() && !dontCollectMap.contains(userId)) {
                            boolean collectEnergy = true;
                            if (!friendObject.optBoolean("canCollectEnergy")) {
                                long canCollectLaterTime = friendObject.optLong("canCollectLaterTime", 0L);
                                if (canCollectLaterTime <= 0 || (canCollectLaterTime - System.currentTimeMillis() > checkIntervalInt)) {
                                    collectEnergy = false;
                                }
                            }
                            if (collectEnergy) {
                                userHomeObject = collectFriendEnergy(userId, getType);
                            } /* else {
                  Log.i("不收取[" + UserIdMap.getNameById(userId) + "], userId=" + userId);
              }*/
                        }

                        if (helpFriendCollectType.getValue() != HelpFriendCollectType.NONE && friendObject.optBoolean("canProtectBubble") && !Status.hasFlagToday("forest::protectBubble")) {
                            boolean isHelpCollect = helpFriendCollectList.getValue().contains(userId);
                            if (helpFriendCollectType.getValue() != HelpFriendCollectType.HELP) {
                                isHelpCollect = !isHelpCollect;
                            }
                            if (isHelpCollect) {
                                if (userHomeObject == null) {
                                    userHomeObject = queryFriendHome(userId);
                                }
                                if (userHomeObject != null) {
                                    protectFriendEnergy(userHomeObject);
                                }
                            }
                        }
                        if (collectGiftBox.getValue() && friendObject.optBoolean("canCollectGiftBox", false)) {
                            if (userHomeObject == null) {
                                userHomeObject = queryFriendHome(userId);
                            }
                            if (userHomeObject != null) {
                                collectGiftBox(userHomeObject);
                            }
                        }
                    }
                } catch (Exception t) {
                    Log.i(TAG, "collectFriendEnergy err:");
                    Log.printStackTrace(TAG, t);
                }
            }
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
    }

    /**
     * 收能量类操作之间的随机间隔，复用「收好友能量间隔」配置（默认 80-200ms）。
     *
     * <p>收好友能量、PK 榜、收礼盒都是同一类高频写操作，用同一份配置，
     * 避免一处随机、一处固定形成可识别的时间特征。
     */
    private void collectEnergyDelay() {
        String cfg = collectEnergyInterval.getValue();
        int min = 80;
        int max = 200;
        if (cfg != null && !cfg.trim().isEmpty()) {
            String[] parts = cfg.trim().split("-");
            try {
                min = Integer.parseInt(parts[0].trim());
                if (parts.length > 1) {
                    max = Integer.parseInt(parts[1].trim());
                } else {
                    max = min;
                }
            } catch (Throwable ignored) {
                // 解析失败按默认 80~200
            }
        }
        if (min < 0) {
            min = 0;
        }
        if (max < min) {
            max = min;
        }
        if (max <= 0) {
            return;
        }
        TimeUtil.sleep(max == min ? min : RandomUtil.nextInt(min, max + 1));
    }

    private void collectGiftBox(JSONObject userHomeObject) {
        try {
            JSONObject giftBoxInfo = userHomeObject.optJSONObject("giftBoxInfo");
            JSONObject userEnergy = userHomeObject.optJSONObject("userEnergy");
            String userId = userEnergy == null ? UserIdMap.getCurrentUid() : userEnergy.optString("userId");
            if (giftBoxInfo != null) {
                JSONArray giftBoxList = giftBoxInfo.optJSONArray("giftBoxList");
                if (giftBoxList != null && giftBoxList.length() > 0) {
                    for (int ii = 0; ii < giftBoxList.length(); ii++) {
                        try {
                            JSONObject giftBox = giftBoxList.optJSONObject(ii);
                            if (giftBox == null) {
                                continue;
                            }
                            String giftBoxId = giftBox.optString("giftBoxId", "");
                            String title = giftBox.optString("title", "");
                            JSONObject giftBoxResult = new JSONObject(AntForestRpcCall.collectFriendGiftBox(giftBoxId, userId));
                            if (!MessageUtil.checkResultCode(TAG, giftBoxResult)) {
                                continue;
                            }
                            int energy = giftBoxResult.optInt("energy", 0);
                            Log.forest("礼盒能量🎁[" + UserIdMap.getMaskName(userId) + "-" + title + "]#" + energy + "g");
                            Statistics.addData(Statistics.DataType.COLLECTED, energy);
                        } catch (Throwable t) {
                            Log.printStackTrace(t);
                            break;
                        } finally {
                            collectEnergyDelay();
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
    }

    private void protectFriendEnergy(JSONObject userHomeObject) {
        try {
            JSONArray wateringBubbles = userHomeObject.optJSONArray("wateringBubbles");
            JSONObject userEnergy = userHomeObject.optJSONObject("userEnergy");
            String userId = userEnergy == null ? UserIdMap.getCurrentUid() : userEnergy.optString("userId");
            if (wateringBubbles != null && wateringBubbles.length() > 0) {
                for (int j = 0; j < wateringBubbles.length(); j++) {
                    try {
                        JSONObject wateringBubble = wateringBubbles.optJSONObject(j);
                        if (wateringBubble == null) {
                            continue;
                        }
                        if (!Objects.equals("fuhuo", wateringBubble.optString("bizType", ""))) {
                            continue;
                        }
                        // extInfo 缺失时按「没有剩余次数」处理，仍需打保护标记
                        JSONObject extInfo = wateringBubble.optJSONObject("extInfo");
                        if (extInfo == null || extInfo.optInt("restTimes", 0) == 0) {
                            Status.flagToday("forest::protectBubble");
                        }
                        if (!wateringBubble.optBoolean("canProtect", false)) {
                            continue;
                        }
                        int fullEnergy = wateringBubble.optInt("fullEnergy", 0);
                        if (fullEnergy < helpFriendCollectListLimit.getValue()) {
                            continue;
                        }
                        JSONObject joProtect = new JSONObject(AntForestRpcCall.protectBubble(userId));
                        if (!MessageUtil.checkResultCode(TAG, joProtect)) {
                            continue;
                        }
                        int vitalityAmount = joProtect.optInt("vitalityAmount", 0);

                        String str = "复活能量🚑[" + UserIdMap.getMaskName(userId) + "-" + fullEnergy + "g]" + (vitalityAmount > 0 ? "#活力值+" + vitalityAmount : "");
                        Log.forest(str);
                        totalHelpCollected += fullEnergy;
                        Statistics.addData(Statistics.DataType.HELPED, fullEnergy);

                        break;
                    } catch (Throwable t) {
                        Log.printStackTrace(t);
                        break;
                    } finally {
                        TimeUtil.sleep(500);
                    }
                }
            }
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
    }

    private void collectEnergy(CollectEnergyEntity collectEnergyEntity, String username) {
        collectEnergy(collectEnergyEntity, false, username);
    }

    private void collectEnergy(CollectEnergyEntity collectEnergyEntity, Boolean joinThread, String username) {
        if (hasErrorWait) {
            return;
        }
        if (isForestRestricted() && !Objects.equals(collectEnergyEntity.getUserId(), selfId)) {
            // 账号受限：不收取好友/PK（含蹲点）能量
            return;
        }
        Runnable runnable = () -> {
            try {
                String userId = collectEnergyEntity.getUserId();
                //usePropBeforeCollectEnergy(userId);
                RpcEntity rpcEntity = collectEnergyEntity.getRpcEntity();
                boolean needDouble = collectEnergyEntity.getNeedDouble();
                boolean needRetry = collectEnergyEntity.getNeedRetry();
                int tryCount = collectEnergyEntity.addTryCount();
                int collected = 0;
                long startTime;
                synchronized (collectEnergyLockLimit) {
                    long sleep;
                    if (needDouble) {
                        collectEnergyEntity.unsetNeedDouble();
                        sleep = doubleCollectIntervalEntity.getInterval() - System.currentTimeMillis() + collectEnergyLockLimit.get();
                    } else if (needRetry) {
                        collectEnergyEntity.unsetNeedRetry();
                        sleep = retryIntervalInt - System.currentTimeMillis() + collectEnergyLockLimit.get();
                    } else {
                        sleep = collectIntervalEntity.getInterval() - System.currentTimeMillis() + collectEnergyLockLimit.get();
                    }
                    if (sleep > 0) {
                        TimeUtil.sleep(sleep);
                    }
                    startTime = System.currentTimeMillis();
                    collectEnergyLockLimit.setForce(startTime);
                }
                ApplicationHook.requestObject(rpcEntity, 0, 0);
                long spendTime = System.currentTimeMillis() - startTime;
                if (balanceNetworkDelay.getValue()) {
                    delayTimeMath.nextInteger((int) (spendTime / 3));
                }
                if (rpcEntity.getHasError()) {
                    String errorCode = (String) XHelpers.callMethod(rpcEntity.getResponseObject(), "getString", "error");
                    if (Objects.equals("1004", errorCode)) {
                        if (BaseModel.getWaitWhenException().getValue() > 0) {
                            long waitTime = System.currentTimeMillis() + BaseModel.getWaitWhenException().getValue();
                            RuntimeInfo.getInstance().put(RuntimeInfo.RuntimeInfoKey.ForestPauseTime, waitTime);
                            NotificationUtil.updateStatusText("异常");
                            Log.record("触发异常,等待至" + TimeUtil.getCommonDate(waitTime));
                            hasErrorWait = true;
                            return;
                        }
                        TimeUtil.sleep(600 + RandomUtil.delay());
                    }
                    if (tryCount < tryCountInt) {
                        collectEnergyEntity.setNeedRetry();
                        collectEnergy(collectEnergyEntity, username);
                    }
                    return;
                }
                JSONObject jo = new JSONObject(rpcEntity.getResponseString());
                String resultCode = jo.optString("resultCode", "");
                if (!"SUCCESS".equalsIgnoreCase(resultCode)) {
                    if ("PARAM_ILLEGAL2".equals(resultCode)) {
                        Log.record("[" + username + "]" + "能量已被收取,取消重试 错误:" + jo.optString("resultDesc", ""));
                        return;
                    }
                    Log.record("[" + username + "]" + jo.optString("resultDesc", ""));
                    checkForestRestrict(jo.optString("resultDesc", ""));
                    if (isForestRestricted()) {
                        // 账号被限制（请X天后再试）：不再重试收取
                        return;
                    }
                    if (tryCount < tryCountInt) {
                        collectEnergyEntity.setNeedRetry();
                        collectEnergy(collectEnergyEntity, username);
                    }
                    return;
                }

                // 一键收取响应缺 bubbles 时说明没有可收的能量，直接返回即可
                JSONArray jaBubbles = jo.optJSONArray("bubbles");
                if (jaBubbles == null) {
                    Log.record("一键收取[" + username + "]#缺少字段 bubbles");
                    return;
                }

                int jaBubbleLength = jaBubbles.length();
                if (jaBubbleLength > 1) {
                    List<Long> newBubbleIdList = new ArrayList<>();
                    for (int i = 0; i < jaBubbleLength; i++) {
                        JSONObject bubble = jaBubbles.optJSONObject(i);
                        if (bubble == null) {
                            continue;
                        }
                        if (bubble.optBoolean("canBeRobbedAgain", false)) {
                            newBubbleIdList.add(bubble.optLong("id", 0L));
                        }
                        collected += bubble.optInt("collectedEnergy", 0);
                    }
                    if (collected > 0) {
                        FriendWatch.friendWatch(userId, collected);
                        String str;
                        // 炸弹卡只影响日志文案：has() 不保证值非 null，取不到就按没被炸处理
                        JSONObject bombCardEffect = jo.optJSONObject("bombCardEffect");
                        if (bombCardEffect != null) {
                            int explodeEnergy = bombCardEffect.optInt("explodeEnergy", 0);
                            str = "一键收取🪂[" + username + "]#" + collected + "g被炸" + explodeEnergy + "g";
                        } else {
                            str = "一键收取🪂[" + username + "]#" + collected + "g";
                        }
                        if (needDouble) {
                            Log.forest(str + "耗时[" + spendTime + "]ms[双击]");
                            Toast.show(str + "[双击]");
                        } else {
                            Log.forest(str + "耗时[" + spendTime + "]ms");
                            Toast.show(str);
                        }
                        totalCollected += collected;
                        Statistics.addData(Statistics.DataType.COLLECTED, collected);
                    } else {
                        Log.record("一键收取[" + username + "]的能量失败" + " " + "，UserID：" + userId + "，BubbleId：" + newBubbleIdList);
                    }
                    if (!newBubbleIdList.isEmpty()) {
                        collectEnergyEntity.setRpcEntity(AntForestRpcCall.getCollectBatchEnergyRpcEntity(userId, newBubbleIdList));
                        collectEnergyEntity.setNeedDouble();
                        collectEnergyEntity.resetTryCount();
                        collectEnergy(collectEnergyEntity, username);
                    }
                } else if (jaBubbleLength == 1) {
                    JSONObject bubble = jaBubbles.optJSONObject(0);
                    if (bubble == null) {
                        return;
                    }
                    collected += bubble.optInt("collectedEnergy", 0);
                    FriendWatch.friendWatch(userId, collected);
                    if (collected > 0) {
                        String str;
                        JSONObject bombCardEffect = jo.optJSONObject("bombCardEffect");
                        if (bombCardEffect != null) {
                            int explodeEnergy = bombCardEffect.optInt("explodeEnergy", 0);
                            str = "收取能量🪂[" + username + "]#" + collected + "g被炸" + explodeEnergy + "g";
                        } else {
                            str = "收取能量🪂[" + username + "]#" + collected + "g";
                        }

                        if (needDouble) {
                            Log.forest(str + "耗时[" + spendTime + "]ms[双击]");
                            Toast.show(str + "[双击]");
                        } else {
                            Log.forest(str + "耗时[" + spendTime + "]ms");
                            Toast.show(str);
                        }
                        totalCollected += collected;
                        Statistics.addData(Statistics.DataType.COLLECTED, collected);
                    } else {
                        Log.record("收取[" + username + "]的能量失败");
                        Log.i("，UserID：" + userId + "，BubbleId：" + bubble.optLong("id", 0L));
                    }
                    if (bubble.optBoolean("canBeRobbedAgain", false)) {
                        collectEnergyEntity.setNeedDouble();
                        collectEnergyEntity.resetTryCount();
                        collectEnergy(collectEnergyEntity, username);
                        return;
                    }
                    JSONObject userHome = collectEnergyEntity.getUserHome();
                    if (userHome == null) {
                        return;
                    }
                    String bizNo = userHome.optString("bizNo");
                    if (bizNo.isEmpty()) {
                        return;
                    }
                    int returnCount = 0;
                    if (returnWater33.getValue() > 0 && collected >= returnWater33.getValue()) {
                        returnCount = 33;
                    } else if (returnWater18.getValue() > 0 && collected >= returnWater18.getValue()) {
                        returnCount = 18;
                    } else if (returnWater10.getValue() > 0 && collected >= returnWater10.getValue()) {
                        returnCount = 10;
                    }
                    if (returnCount > 0) {
                        returnFriendWater(userId, bizNo, 1, returnCount);
                    }
                }
            } catch (Exception e) {
                Log.i("collectEnergy err:");
                Log.printStackTrace(e);
            } finally {
                Statistics.save();
                NotificationUtil.updateLastExecText("收:" + totalCollected + " 帮:" + totalHelpCollected);
                notifyMain();
            }
        };
        taskCount.incrementAndGet();
        if (joinThread) {
            runnable.run();
        } else {
            addChildTask(new ChildModelTask("CE|" + collectEnergyEntity.getUserId() + "|" + runnable.hashCode(), "CE", runnable));
        }
    }

    private void updateUsingPropsEndTime() throws JSONException {
        JSONObject joHomePage = new JSONObject(AntForestRpcCall.queryHomePage());
        TimeUtil.sleep(100);
        updateUsingPropsEndTime(joHomePage);
    }

    private void updateUsingPropsEndTime(JSONObject joHomePage) {
        try {
            // 组队版首页把在用道具放在 usingUserProps（个人版在 loginUserUsingPropNew），三个字段都取。
            // 用 optJSONArray 而非 getJSONArray：字段缺失时不应抛异常中断整个首页处理
            JSONArray ja = joHomePage.optJSONArray("loginUserUsingPropNew");
            if (ja == null || ja.length() == 0) {
                ja = joHomePage.optJSONArray("usingUserPropsNew");
            }
            if (ja == null || ja.length() == 0) {
                ja = joHomePage.optJSONArray("usingUserProps");
            }
            if (ja == null) {
                return;
            }
            for (int i = 0; i < ja.length(); i++) {
                JSONObject jo = ja.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                usingProps.put(jo.optString("propGroup", ""), jo.optLong("endTime", 0L));
            }
            forestExtensions();
        } catch (Throwable th) {
            Log.i(TAG, "updateUsingPropsEndTime err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /**
     * 收取倍卡额外能量（本轮收尾调用）。倍卡额度是本轮收取行为累积出来的，
     * 先收只能收到上一轮攒下的部分，本轮领到的要等到下一轮；且好友能量是异步收取，
     * 必须等子任务跑完再查，否则查到的仍是未累积的旧值。
     */
    private void collectRobExpandEnergy() {
        try {
            // 复用 querySelfHome：组队版首页把个人数据放在 teamHomeResult.mainMember 下，
            // 直接读根对象取不到在用道具，表现就是组队模式下倍卡整轮静默不收取
            JSONObject joHomePage = querySelfHome();
            if (joHomePage != null) {
                collectRobExpandEnergy(joHomePage);
            }
        } catch (Throwable th) {
            Log.i(TAG, "collectRobExpandEnergy err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /** 从首页响应里取出在用的倍卡并收取 */
    private void collectRobExpandEnergy(JSONObject joHomePage) {
        try {
            // 组队版首页把在用道具放在 usingUserProps（个人版在 loginUserUsingPropNew），三个字段都取
            JSONArray ja = joHomePage.optJSONArray("loginUserUsingPropNew");
            if (ja == null || ja.length() == 0) {
                ja = joHomePage.optJSONArray("usingUserPropsNew");
            }
            if (ja == null || ja.length() == 0) {
                ja = joHomePage.optJSONArray("usingUserProps");
            }
            if (ja == null) {
                Log.i(TAG, "额外能量⏭️未在使用倍卡");
                return;
            }
            for (int i = 0; i < ja.length(); i++) {
                // 单个道具结构异常不能中断整轮扫描：逐项兜住，取不到字段按跳过处理
                try {
                    JSONObject jo = ja.optJSONObject(i);
                    if (jo == null || !PropGroup.robExpandCard.name().equals(jo.optString("propGroup"))) {
                        continue;
                    }
                    collectRobExpandEnergy(jo.optString("extInfo"), jo.optString("propId"), jo.optString("propType"));
                } catch (Throwable th) {
                    Log.i(TAG, "collectRobExpandEnergy item err:");
                    Log.printStackTrace(TAG, th);
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "collectRobExpandEnergy err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private void collectRobExpandEnergy(String extInfo, String propId, String propType) {
        if (extInfo.isEmpty()) {
            return;
        }
        try {
            JSONObject jo = new JSONObject(extInfo);
            // 双精度解析：leftEnergy 可能是数字也可能是字符串，optDouble 两种都能吃，
            // 避免数字格式异常把整次扫描吞掉
            double leftEnergy = jo.optDouble("leftEnergy", 0);
            int threshold = collectRobExpandEnergy.getValue();
            boolean overLimitToday = Objects.equals(jo.optString("overLimitToday", "false"), "true");
            if (leftEnergy > threshold || (overLimitToday && leftEnergy > 0)) {
                collectRobExpandEnergy(propId, propType);
            } else {
                // 被阈值拦下不是服务端行为，留过程日志便于区分「没进分支」与「服务端拒绝」
                Log.i(TAG, "额外能量⏭️剩余[" + leftEnergy + "g]未超过阈值[" + threshold + "g]");
            }
        } catch (Throwable th) {
            Log.i(TAG, "collectRobExpandEnergy err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private void collectRobExpandEnergy(String propId, String propType) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.collectRobExpandEnergy(propId, propType));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                int collectEnergy = jo.optInt("collectEnergy");
                Log.forest("额外能量🎄收取[" + collectEnergy + "g]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                totalCollected += collectEnergy;
                Statistics.addData(Statistics.DataType.COLLECTED, collectEnergy);
            }
        } catch (Throwable th) {
            Log.i(TAG, "collectRobExpandEnergy err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private void queryForestEnergy(String scene) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryForestEnergy(scene));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            // M 已修：data.response 两层链式裸取，缺任一层都会抛异常让整轮「产生能量」失败
            jo = optDataResponse(jo);
            if (jo == null) {
                Log.record("森林能量 跳过[" + scene + "]#缺少字段 data.response");
                return;
            }
            JSONArray ja = jo.optJSONArray("energyGeneratedList");
            if (ja == null) {
                return;
            }
            if (ja.length() > 0) {
                harvestForestEnergy(scene, ja);
            }
            int remainBubble = jo.optInt("remainBubble");
            for (int i = 0; i < remainBubble; i++) {
                // 先「打开」再等一段浏览时间，最后才生成，符合真实操作顺序
                browseDelay();
                ja = produceForestEnergy(scene);
                if (ja.length() == 0 || !harvestForestEnergy(scene, ja)) {
                    return;
                }
                TimeUtil.sleep(1000);
            }
        } catch (Throwable th) {
            Log.i(TAG, "queryForestEnergy err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private JSONArray produceForestEnergy(String scene) {
        JSONArray energyGeneratedList = new JSONArray();
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.produceForestEnergy(scene));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                // 同 queryForestEnergy：链式裸取改逐层判空，缺字段按「没产生能量」返回空数组
                jo = optDataResponse(jo);
                if (jo == null) {
                    energyGeneratedList = new JSONArray();
                    return energyGeneratedList;
                }
                energyGeneratedList = jo.optJSONArray("energyGeneratedList");
                if (energyGeneratedList == null) {
                    return null;
                }
                if (energyGeneratedList.length() > 0) {
                    String title = scene.equals("FEEDS") ? "绿色医疗" : "电子小票";
                    int cumulativeEnergy = jo.optInt("cumulativeEnergy", 0);
                    Log.forest("医疗健康🚑完成[" + title + "]#产生[" + cumulativeEnergy + "g能量]");
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "produceForestEnergy err:");
            Log.printStackTrace(TAG, th);
        }
        return energyGeneratedList;
    }

    private Boolean harvestForestEnergy(String scene, JSONArray bubbles) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.harvestForestEnergy(scene, bubbles));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return false;
            }
            jo = optDataResponse(jo);
            if (jo == null) {
                return false;
            }
            int collectedEnergy = jo.optInt("collectedEnergy", 0);
            if (collectedEnergy > 0) {
                String title = scene.equals("FEEDS") ? "绿色医疗" : "电子小票";
                Log.forest("医疗健康🚑收取[" + title + "]#获得[" + collectedEnergy + "g能量]");
                totalCollected += collectedEnergy;
                Statistics.addData(Statistics.DataType.COLLECTED, collectedEnergy);
                return true;
            }
        } catch (Throwable th) {
            Log.i(TAG, "harvestForestEnergy err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    /**
     * 检查并处理6秒拼手速逻辑（每天主动执行一次）
     */
    private void whackMole() {
        try {
            if (whackModeName.getValue() == whackModeNames.CLOSE) {
                // 检查今天是否已执行过打地鼠
                if (Status.hasFlagToday("forest::whackMole::executed")) {
                    Log.record("⏭️ 今天已完成过6秒拼手速，跳过执行");
                } else {
                    // 主动执行打地鼠（今日首次）
                    Log.record("🎮 开始执行6秒拼手速（今日首次）");
                    if (!TaskCommon.IS_ENERGY_TIME) {
                    checkAndHandleWhackMole();
                }
                    Status.flagToday("forest::whackMole::executed");
                    Log.record("✅ 6秒拼手速已完成，今天不再执行");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "whackMole err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void checkAndHandleWhackMole() {
        try {
            // 获取当前选择的索引 (0, 1, 或 2)
            int modeIndex = (whackModeName != null) ? whackModeName.getValue() : 0;

            // 如果索引为 0 (关闭)，直接返回
            if (modeIndex == 0) {
                return;
            }

            // 检查执行时间
            int hour = Integer.parseInt(Log.getFormatTime().split(":")[0]);
            if (hour >= earliestwhackMoleTime.getValue()) {
                String whackMoleFlag = "forest::whackMole::executed";
                if (Status.hasFlagToday(whackMoleFlag)) {
                    return;
                }

                // 根据索引匹配模式
                switch (modeIndex) {
                    case 1: // 兼容模式
                        Log.record("触发任务🎮拼手速:兼容模式");
                        WhackMole.setTotalGames(1);
                        int defaultMoleCount = (whackModeCount != null) ? whackModeCount.getValue() : 15;
                        WhackMole.setMoleCount(defaultMoleCount);
                        WhackMole.start(WhackMole.Mode.COMPATIBLE);
                        break;

                    case 2: // 激进模式
                        Log.record("触发任务🎮拼手速:激进模式");
                        int configGames = (whackModeGames != null) ? whackModeGames.getValue() : 5;
                        WhackMole.setTotalGames(configGames);
                        WhackMole.start(WhackMole.Mode.AGGRESSIVE);
                        break;
                }
            }
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    public void initAntForestTaskListMap(boolean AutoAntForestVitalityTaskList, boolean AutoAntForestHuntTaskList, boolean receiveForestTaskAward, boolean ForestHunt) {
        try {

            //初始化AntForestVitalityTaskListMap
            AntForestVitalityTaskListMap.load();
            // 1. 定义黑名单（需要添加的任务）和白名单（需要移除的任务）
            // 预置黑名单集中登记在 TaskBlacklist（游戏/浏览类 2 条已释放）
            Set<String> blackList = TaskBlacklist.presetBlackList("AntForestV2", "AntForestVitalityTaskList");

            // 可继续添加更多黑名单任务

            Set<String> whiteList = new HashSet<>();// 从黑名单中移除该任务
            whiteList.add("逛农场得落叶肥料");
            // 可继续添加更多白名单任务
            for (String task : blackList) {
                AntForestVitalityTaskListMap.add(task, task);
            }

            if (receiveForestTaskAward) {
                JSONObject jo = new JSONObject(AntForestRpcCall.queryTaskList());
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    JSONArray forestTasksNew = jo.optJSONArray("forestTasksNew");
                    if (forestTasksNew != null && forestTasksNew.length() != 0) {
                        for (int i = 0; i < forestTasksNew.length(); i++) {
                            JSONObject forestTask = forestTasksNew.optJSONObject(i);
                            if (forestTask == null) {
                                continue;
                            }
                            JSONArray taskInfoList = forestTask.optJSONArray("taskInfoList");
                            if (taskInfoList != null && taskInfoList.length() != 0) {
                                for (int j = 0; j < taskInfoList.length(); j++) {
                                    JSONObject taskInfo = taskInfoList.optJSONObject(j);
                                    if (taskInfo == null) {
                                        continue;
                                    }
                                    JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                                    if (taskBaseInfo == null) {
                                        continue;
                                    }
                                    JSONObject bizInfo = parseJsonQuietly(taskBaseInfo.optString("bizInfo", ""));
                                    if (bizInfo == null) {
                                        continue;
                                    }
                                    String taskType = taskBaseInfo.optString("taskType", "");
                                    String taskTitle = bizInfo.optString("taskTitle", taskType);
                                    if (!taskTitle.isEmpty()) {
                                        AntForestVitalityTaskListMap.add(taskTitle, taskTitle);
                                    }
                                }
                            }
                        }
                    }
                }

                jo = new JSONObject(AntForestRpcCall.listTaskopengreen());
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    // 添加安全的空值判断
                    if (jo.has("taskInfoList")) {
                        JSONArray taskInfoList = jo.optJSONArray("taskInfoList");
                        if (taskInfoList != null && taskInfoList.length() != 0) {
                            for (int j = 0; j < taskInfoList.length(); j++) {
                                JSONObject taskInfo = taskInfoList.optJSONObject(j);
                                if (taskInfo == null) {
                                    continue;
                                }
                                JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                                if (taskBaseInfo == null) {
                                    continue;
                                }
                                JSONObject bizInfo = parseJsonQuietly(taskBaseInfo.optString("bizInfo", ""));
                                if (bizInfo == null) {
                                    continue;
                                }
                                String taskType = taskBaseInfo.optString("taskType", "");
                                String taskTitle = bizInfo.optString("taskTitle", taskType);
                                if (!taskTitle.isEmpty()) {
                                    AntForestVitalityTaskListMap.add(taskTitle, taskTitle);
                                }
                            }
                        }
                    }
                }


                //保存任务到配置文件
                AntForestVitalityTaskListMap.save();
                Log.record("同步任务🉑森林活力值任务列表");

                //自动按模块初始化设定调整黑名单和白名单
                if (AutoAntForestVitalityTaskList) {
                    // 初始化黑白名单（使用集合统一操作）
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields AntForestV2 = config.getModelFieldsMap().get("AntForestV2");
                    SelectModelField AntForestVitalityTaskList = (SelectModelField) AntForestV2.get("AntForestVitalityTaskList");
                    if (AntForestVitalityTaskList == null) {
                        return;
                    }

                    // 2. 批量添加黑名单任务（确保存在）
                    Set<String> currentValues = AntForestVitalityTaskList.getValue();//该处直接返回列表地址
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                AntForestVitalityTaskList.add(task, 0);
                            }
                        }

                        MessageUtil.registerTaskWhiteList("AntForestVitalityTaskList", whiteList);
                    }
                    // 4. 保存配置
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲森林活力值任务自动设置: " + AntForestVitalityTaskList.getValue());
                    } else {
                        Log.record("森林活力值任务黑白名单设置失败");
                    }
                }
            }

            //初始化AntForestHuntTaskListMap
            AntForestHuntTaskListMap.load();
            // 1. 定义黑名单（需要添加的任务）和白名单（需要移除的任务）
            // 预置黑名单集中登记在 TaskBlacklist（原 2 条游戏/开宝箱类已全部释放）
            blackList = TaskBlacklist.presetBlackList("AntForestV2", "AntForestHuntTaskList");

            whiteList = new HashSet<>();// 从黑名单中移除该任务
            whiteList.add("消耗活力值得机会");
            // 可继续添加更多白名单任务
            for (String task : blackList) {
                AntForestHuntTaskListMap.add(task, task);
            }

            if (ForestHunt) {
                JSONObject resData = new JSONObject(AntForestRpcCall.enterDrawActivityopengreen("", "ANTFOREST_NORMAL_DRAW", "task_entry"));
                if (MessageUtil.checkSuccess(TAG, resData)) {
                    JSONArray drawSceneGroups = resData.optJSONArray("drawSceneGroups");
                    if (drawSceneGroups == null) {
                        return;
                    }
                    for (int i = 0; i < drawSceneGroups.length(); i++) {
                        JSONObject drawScene = drawSceneGroups.optJSONObject(i);
                        if (drawScene == null) {
                            continue;
                        }
                        JSONObject drawActivity = drawScene.optJSONObject("drawActivity");
                        if (drawActivity == null) {
                            continue;
                        }
                        String sceneCode = drawActivity.optString("sceneCode", "");
                        JSONObject listTaskopengreen = new JSONObject(AntForestRpcCall.listTaskopengreen(sceneCode + "_TASK", "task_entry"));
                        if (MessageUtil.checkSuccess(TAG, listTaskopengreen)) {
                            JSONArray taskList = listTaskopengreen.optJSONArray("taskInfoList");
                            if (taskList == null) {
                                continue;
                            }
                            for (int j = 0; j < taskList.length(); j++) {
                                JSONObject taskInfo = taskList.optJSONObject(j);
                                if (taskInfo == null) {
                                    continue;
                                }
                                JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                                if (taskBaseInfo == null) {
                                    continue;
                                }
                                JSONObject bizInfo = parseJsonQuietly(taskBaseInfo.optString("bizInfo", ""));
                                if (bizInfo == null) {
                                    continue;
                                }
                                String taskName = bizInfo.optString("title", "");
                                if (!taskName.isEmpty()) {
                                    AntForestHuntTaskListMap.add(taskName, taskName);
                                }
                            }
                        }
                    }
                }
                AntForestHuntTaskListMap.save();
                Log.record("同步任务🉑森林抽抽乐任务列表");
                //自动按模块初始化设定调整黑名单和白名单
                if (AutoAntForestHuntTaskList) {
                    // 初始化黑白名单（使用集合统一操作）
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields AntForestV2 = config.getModelFieldsMap().get("AntForestV2");
                    SelectModelField AntForestHuntTaskList = (SelectModelField) AntForestV2.get("AntForestHuntTaskList");
                    if (AntForestHuntTaskList == null) {
                        return;
                    }

                    // 2. 批量添加黑名单任务（确保存在）
                    Set<String> currentValues = AntForestHuntTaskList.getValue();//该处直接返回列表地址
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                AntForestHuntTaskList.add(task, 0);
                            }
                        }

                        MessageUtil.registerTaskWhiteList("AntForestHuntTaskList", whiteList);
                    }
                    // 4. 保存配置
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲森林抽抽乐任务自动设置: " + AntForestHuntTaskList.getValue());
                    } else {
                        Log.record("森林抽抽乐任务黑白名单设置失败");
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "initAntForestTaskListMap err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /* 森林集市 */
    private static void greenLife() {
        sendEnergyByAction("GREEN_LIFE");
        //sendEnergyByAction("ANTFOREST");
        retrieveCurrentActivity();
    }

    // 绿色租赁
    private static void greenRent() {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.checkUserSecondSceneChance());
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }
            // 本轮不发能量时再请求生成会被服务端拒（SYSTEM_ERROR）：先看机会字段，直接跳过
            JSONObject chance = jo.optJSONObject("resultObject");
            if (chance != null && !chance.optBoolean("canSendEnergy", true)) {
                Log.i(TAG, "绿色租赁⏭️本轮无可发能量，跳过");
                return;
            }
            // 查机会 = 打开页面，等一段模拟浏览后再生成
            browseDelay();
            jo = new JSONObject(AntForestRpcCall.generateEnergy());
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }

            JSONObject resultObject = jo.optJSONObject("resultObject");
            if (resultObject == null) {
                return;
            }
            JSONObject energyGenerated = resultObject.optJSONObject("energyGenerated");
            if (energyGenerated == null) {
                return;
            }
            int zulinshangpinliulan = energyGenerated.optInt("zulinshangpinliulan", 0);
            Log.forest("绿色租赁🛍️完成[线上逛街]#产生[" + zulinshangpinliulan + "g能量]");
            Toast.show("绿色租赁🛍️完成[线上逛街]#产生[" + zulinshangpinliulan + "g能量]");
            if (zulinshangpinliulan > 0) {
                totalCollected += zulinshangpinliulan;
                Statistics.addData(Statistics.DataType.COLLECTED, zulinshangpinliulan);
            }
        } catch (Throwable t) {
            Log.i(TAG, "greenRent err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void retrieveCurrentActivity() {
        try {
            JSONObject jo = new JSONObject(GreenLifeRpcCall.retrieveCurrentActivity());
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }

            jo = jo.optJSONObject("data");
            if (jo == null) {
                return;
            }
            if (!jo.has("currentActivity")) {
                return;
            }
            JSONObject currentActivity = jo.optJSONObject("currentActivity");
            if (currentActivity == null) {
                return;
            }
            int numberOfDaysCompleted = currentActivity.optInt("numberOfDaysCompleted", 0) + 1;
            JSONObject currentTask = jo.optJSONObject("currentTask");
            if (currentTask == null) {
                return;
            }
            if (currentTask.optBoolean("checkInCompleted", false)) {
                return;
            }
            String taskTemplateId = currentTask.optString("taskTemplateId", "");
            // 走统一策略：完成后按列表核对（checkInCompleted），响应不可信；
            // 定位键用 taskTemplateId（同一活动内稳定且唯一），与 Site 的 bizKey 一致
            TaskAttemptPolicy.handle("forest::greenlife::" + taskTemplateId, "森林集市打卡", null,
                    () -> attemptGreenLifeCheckIn(taskTemplateId, numberOfDaysCompleted), Log::forest,
                    new TaskAttemptPolicy.Site("AntForestVitalityTaskList", "森林集市打卡",
                            taskTemplateId, null, (k) -> probeGreenLifeCheckIn(taskTemplateId))
                            .withScene("ANTFOREST"));
        } catch (Throwable t) {
            Log.i(TAG, "retrieveCurrentActivity err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 森林集市打卡上报：{@code finishCurrentTask}。
     * <p>本模块的 RPC 不带任务场景码，而伪申报兜底（{@code TaskAlternative.hit}）要求场景码非空，
     * 故这里没有 {@link Outcome#UNSUPPORTED} 分支——判据恒不成立，不做无意义的兜底。
     */
    private static Outcome attemptGreenLifeCheckIn(String taskTemplateId, int numberOfDaysCompleted) {
        try {
            JSONObject jo = new JSONObject(GreenLifeRpcCall.finishCurrentTask(taskTemplateId));
            if (MessageUtil.checkSuccess(TAG, jo)) {
                JSONObject data = jo.optJSONObject("data");
                JSONArray ja = data == null ? null : data.optJSONArray("prizes");
                StringBuilder award = new StringBuilder();
                for (int i = 0; ja != null && i < ja.length(); i++) {
                    JSONObject prize = ja.optJSONObject(i);
                    if (prize == null) {
                        continue;
                    }
                    if (award.length() > 0) {
                        award.append(";");
                    }
                    award.append(prize.optString("name"));
                }
                Log.forest("森林集市🛍️打卡[坚持" + numberOfDaysCompleted + "天]"
                        + (award.length() > 0 ? "#获得[" + award + "]" : ""));
                return Outcome.DONE;
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                return Outcome.RETRY;
            }
            return Outcome.UNABLE;
        } catch (Throwable t) {
            Log.i(TAG, "attemptGreenLifeCheckIn err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }

    /** 森林集市打卡探针：重拉活动信息，读 {@code currentTask.checkInCompleted}。 */
    private static TaskAttemptPolicy.ProbeResult probeGreenLifeCheckIn(String taskTemplateId) {
        try {
            JSONObject jo = new JSONObject(GreenLifeRpcCall.retrieveCurrentActivity());
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return TaskAttemptPolicy.ProbeResult.UNKNOWN;
            }
            JSONObject data = jo.optJSONObject("data");
            JSONObject currentTask = data == null ? null : data.optJSONObject("currentTask");
            if (currentTask == null) {
                return TaskAttemptPolicy.ProbeResult.GONE;
            }
            if (!taskTemplateId.equals(currentTask.optString("taskTemplateId"))) {
                return TaskAttemptPolicy.ProbeResult.GONE;
            }
            return currentTask.optBoolean("checkInCompleted", false)
                    ? TaskAttemptPolicy.ProbeResult.RECEIVED : TaskAttemptPolicy.ProbeResult.TODO;
        } catch (Throwable t) {
            Log.i(TAG, "probeGreenLifeCheckIn err:");
            Log.printStackTrace(TAG, t);
            return TaskAttemptPolicy.ProbeResult.UNKNOWN;
        }
    }

    /**
     * 绿色行为在「打开页面」与「生成能量」之间插入一段随机浏览时间。
     *
     * <p>官方这几类绿色行为都要求浏览约 30 秒后才计入完成，而此前实现是查完就立刻
     * 生成（医疗健康 0 秒、绿色租赁 0.2 秒、绿植浏览 1 秒、绿色行动 0 秒），
     * 这是最典型的脚本特征，比请求频率更容易触发风控。
     */
    /**
     * 解析「最小-最大」形式的毫秒范围，返回区间内随机值；填 0 或空返回 0 表示不等待。
     *
     * <p>解析失败时回落到调用方给的默认区间，避免用户写错就完全不等待。
     */
    private static long parseRangeMs(String cfg, int defaultMin, int defaultMax) {
        int min = defaultMin;
        int max = defaultMax;
        if (cfg != null && !cfg.trim().isEmpty()) {
            String[] parts = cfg.trim().split("-");
            try {
                min = Integer.parseInt(parts[0].trim());
                max = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : min;
            } catch (Throwable ignored) {
                min = defaultMin;
                max = defaultMax;
            }
        }
        if (min < 0) {
            min = 0;
        }
        if (max < min) {
            max = min;
        }
        if (max <= 0) {
            return 0;
        }
        return max == min ? min : RandomUtil.nextInt(min, max + 1);
    }

    public static void browseDelay() {
        // 本方法被静态方法（greenRent / sendEnergyByAction）调用，配置字段是实例字段，
        // 这里通过 Model 取回当前实例再读
        AntForestV2 self = Model.getModel(AntForestV2.class);
        if (self == null) {
            return;
        }
        long ms = parseRangeMs(self.greenBehaviorStay.getValue(), 30000, 35000);
        if (ms <= 0) {
            return;
        }
        Log.i(TAG, "绿色行为浏览等待 " + ms + " 毫秒");
        TimeUtil.sleep(ms);
    }

    private static void sendEnergyByAction(String sourceType) {
        try {
            // 线上逛街每天只能完成一次：当天已发出（或额度已用尽）后不再问询，
            // 否则每轮 run 都会白打一次 consult + 最多 MAX_MARKET_ENERGY_ROUNDS 次 send。
            String doneFlag = "forest::greenLifeSendEnergy::" + sourceType;
            if (Status.hasFlagToday(doneFlag)) {
                return;
            }
            JSONObject jo = new JSONObject(GreenLifeRpcCall.consultForSendEnergyByAction(sourceType));
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }
            JSONObject data = jo.optJSONObject("data");
            if (data == null) {
                return;
            }
            if (!data.optBoolean("canSendEnergy", false)) {
                // 服务端说今天不能再发了（额度用尽）：打标记，当天不再问询
                Status.flagToday(doneFlag);
                return;
            }
            // consult = 打开页面，等一段模拟浏览后再发
            browseDelay();
            // 集市逛街能量：服务端一轮只发一份，需循环问到「拿到能量」或「额度已达上限」为止。
            // 原先只问一次——首次 send 返回 0 能量（服务端异步未落状态）时当轮就白跑了。
            // 加轮次上限，防服务端恒回可发但不产生能量时死循环
            for (int round = 0; round < MAX_MARKET_ENERGY_ROUNDS; round++) {
                if (TaskCommon.abortLoop()) {
                    return;
                }
                jo = new JSONObject(GreenLifeRpcCall.sendEnergyByAction(sourceType));
                if (!MessageUtil.checkSuccess(TAG, jo)) {
                    TimeUtil.sleep(1000);
                    continue;
                }
                data = jo.optJSONObject("data");
                if (data == null) {
                    continue;
                }
                int receivedEnergyAmount = data.optInt("receivedEnergyAmount", 0);
                if (receivedEnergyAmount > 0) {
                    Log.forest("森林集市🛍️完成[线上逛街]#产生[" + receivedEnergyAmount + "g能量]");
                    Toast.show("森林集市🛍️完成[线上逛街]#产生[" + receivedEnergyAmount + "g能量]");
                    totalCollected += receivedEnergyAmount;
                    Statistics.addData(Statistics.DataType.COLLECTED, receivedEnergyAmount);
                    Status.flagToday(doneFlag);
                    return;
                }
                TimeUtil.sleep(1000);
            }
        } catch (Throwable t) {
            Log.i(TAG, "sendEnergyByAction err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void popupTask() {
        try {
            JSONObject resData = new JSONObject(AntForestRpcCall.popupTask());
            if (!MessageUtil.checkResultCode(TAG, resData)) {
                return;
            }
            JSONArray forestSignVOList = resData.optJSONArray("forestSignVOList");
            if (forestSignVOList != null) {
                for (int i = 0; i < forestSignVOList.length(); i++) {
                    JSONObject forestSignVO = forestSignVOList.optJSONObject(i);
                    if (forestSignVO == null) {
                        continue;
                    }
                    String signId = forestSignVO.optString("signId", "");
                    String currentSignKey = forestSignVO.optString("currentSignKey", "");
                    JSONArray signRecords = forestSignVO.optJSONArray("signRecords");
                    if (signRecords == null) {
                        continue;
                    }
                    for (int j = 0; j < signRecords.length(); j++) {
                        JSONObject signRecord = signRecords.optJSONObject(j);
                        if (signRecord == null) {
                            continue;
                        }
                        String signKey = signRecord.optString("signKey", "");
                        if (signKey.equals(currentSignKey)) {
                            if (!signRecord.optBoolean("signed", false)) {
                                // antiepSign(entityId, userId, sceneCode)：原实现把 userId 与 sceneCode 传反，
                                // 接口必然失败，过期能量一直签不上
                                JSONObject resData2 = new JSONObject(AntForestRpcCall.antiepSign(signId, UserIdMap.getCurrentUid(), "ANTFOREST_ENERGY_SIGN"));
                                if (MessageUtil.checkSuccess(TAG, resData2)) {
                                    int expiredEnergy = signRecord.optInt("awardCount", 0);
                                    Log.forest("过期能量💊[" + expiredEnergy + "g]");
                                    Statistics.addData(Statistics.DataType.COLLECTED, expiredEnergy);
                                }
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "popupTask err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void waterFriendEnergy() {
        if (isForestRestricted()) {
            logForestRestrictSkip("好友浇水");
            return;
        }
        String taskUid = UserIdMap.getCurrentUid();
        int waterEnergy = WaterFriendType.waterEnergy[waterFriendType.getValue()];
        if (waterEnergy == 0) {
            return;
        }
        Map<String, Integer> friendMap = waterFriendList.getValue();
        for (Map.Entry<String, Integer> friendEntry : friendMap.entrySet()) {
            String uid = friendEntry.getKey();
            if (selfId.equals(uid)) {
                continue;
            }
            Integer waterCount = friendEntry.getValue();
            if (waterCount == null || waterCount <= 0) {
                continue;
            }
            if (waterCount > 3) {
                waterCount = 3;
            }
            if (Status.canWaterFriendToday(uid, waterCount)) {
                try {
                    JSONObject jo = new JSONObject(AntForestRpcCall.queryFriendHomePage(uid));
                    TimeUtil.sleep(100);
                    if (MessageUtil.checkResultCode(TAG, jo)) {
                        String bizNo = jo.optString("bizNo", "");
                        KVNode<Integer, Boolean> waterCountKVNode = returnFriendWater(uid, bizNo, waterCount, waterEnergy);
                        waterCount = waterCountKVNode.getKey();
                        if (waterCount > 0) {
                            Status.waterFriendToday(uid, waterCount, taskUid);
                        }
                        if (!waterCountKVNode.getValue()) {
                            break;
                        }
                    } else {
                        // 查询好友森林页失败也识别账号限制，受限后不再继续浇水
                        checkForestRestrict(jo.optString("resultDesc", ""));
                        if (isForestRestricted()) {
                            break;
                        }
                    }
                } catch (Throwable t) {
                    Log.i(TAG, "waterFriendEnergy err:");
                    Log.printStackTrace(TAG, t);
                }
            }
        }
    }

    private KVNode<Integer, Boolean> returnFriendWater(String userId, String bizNo, int count, int waterEnergy) {
        if (bizNo == null || bizNo.isEmpty()) {
            return new KVNode<>(0, true);
        }
        if (isForestRestricted()) {
            // 账号受限：停止继续浇水，避免连续无效请求
            return new KVNode<>(0, false);
        }
        int wateredTimes = 0;
        boolean isContinue = true;
        try {
            String s;
            JSONObject jo;
            int energyId = getEnergyId(waterEnergy);
            label:
            for (int waterCount = 1; waterCount <= count; waterCount++) {
                s = AntForestRpcCall.transferEnergy(userId, bizNo, energyId, waterFriendEnergySendChat.getValue() ? "Y" : "N");
                TimeUtil.sleep(1500);
                jo = new JSONObject(s);

                String resultCode = jo.optString("resultCode", "");
                switch (resultCode) {
                    case "SUCCESS":
                        //记录浇水次数
                        Status.wateringFriendToday(userId);
                        Statistics.addData(Statistics.DataType.WATERINGCOUNT, 1);
                        // userBaseInfo 缺失只是日志少一个数字，浇水本身已经成功
                        JSONObject waterUserBaseInfo = jo.optJSONObject("userBaseInfo");
                        int currentEnergy = waterUserBaseInfo == null ? 0 : waterUserBaseInfo.optInt("currentEnergy", 0);
                        Log.forest("好友浇水🚿给[" + UserIdMap.getShowName(userId) + "]浇" + waterEnergy + "g#剩余能量[" + currentEnergy + "g]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                        Toast.show("好友浇水🚿给[" + UserIdMap.getShowName(userId) + "]浇" + waterEnergy + "g");
                        wateredTimes++;
                        Statistics.addData(Statistics.DataType.WATERED, waterEnergy);
                        break;
                    case "WATERING_TIMES_LIMIT":
                        Log.record("好友浇水🚿今日给[" + UserIdMap.getMaskName(userId) + "]浇水已达上限");
                        wateredTimes = 3;
                        break label;
                    case "WATERING_USER_LIMIT":
                        Log.record("好友浇水🚿给[" + UserIdMap.getMaskName(userId) + "]浇水，" + jo.optString("resultDesc", ""));
                        wateredTimes = 3;
                        break label;
                    default:
                        Log.record("好友浇水🚿" + jo.optString("resultDesc", ""));
                        Log.i(jo.toString());
                        checkForestRestrict(jo.optString("resultDesc", ""));
                        if (isForestRestricted()) {
                            // 账号被限制（请X天后再试）：本次以及后续好友都不再尝试浇水
                            isContinue = false;
                            break label;
                        }
                        break;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "returnFriendWater err:");
            Log.printStackTrace(TAG, t);
        }
        return new KVNode<>(wateredTimes, isContinue);
    }

    private int getEnergyId(int waterEnergy) {
        if (waterEnergy <= 0) {
            return 0;
        }
        if (waterEnergy >= 66) {
            return 42;
        }
        if (waterEnergy >= 33) {
            return 41;
        }
        if (waterEnergy >= 18) {
            return 40;
        }
        return 39;
    }

    private void doubleWaterFriendEnergy() {
        String taskUid = UserIdMap.getCurrentUid();
        int waterEnergy = WaterFriendType.waterEnergy[waterFriendType.getValue()];
        if (waterEnergy == 0) {
            return;
        }
        boolean reSet = true;
        Map<String, Integer> friendMap = waterFriendList.getValue();
        for (Map.Entry<String, Integer> friendEntry : friendMap.entrySet()) {
            String uid = friendEntry.getKey();
            if (selfId.equals(uid)) {
                continue;
            }
            Integer waterCount = friendEntry.getValue();
            if (waterCount == null || waterCount <= 0) {
                continue;
            }
            if (Status.canWaterFriendToday(uid, 3)) {
                reSet = false;
            }
        }
        if (reSet) {
            for (Map.Entry<String, Integer> friendEntry : friendMap.entrySet()) {
                String uid = friendEntry.getKey();
                if (selfId.equals(uid)) {
                    continue;
                }
                Integer waterCount = friendEntry.getValue();
                if (waterCount == null || waterCount <= 0) {
                    continue;
                }
                //重置浇水次数
                Status.waterFriendToday(uid, 0, taskUid);
            }
            Log.record("好友浇水🚿今日给好友浇水状态已重置！");
            Status.flagToday("Forest::doubleWaterFriendEnergy");
        }
    }

    private void forestExtensions() {
        try {
            ExtensionsHandle.handleAlphaRequest("antForest", "extensions", usingProps);
        } catch (Throwable t) {
            Log.i(TAG, "forestExtensions err:");
            Log.printStackTrace(TAG, t);
        }
    }

    // skuId, sku
    Map<String, JSONObject> skuInfo = new HashMap<>();

    /**
     * 最近一次清单拉取是否完整：有分类请求失败即为 false。
     * 不完整时不能把缺失的 skuId 判为「已下架」，否则一次网络抖动会把配置里的兑换项全部拉黑。
     */
    private boolean skuListComplete = false;

    private void vitalityExchangeBenefit() {
        try {
            getAllSkuInfo();
            Map<String, Integer> exchangeList = vitality_ExchangeBenefitList.getValue();
            for (Map.Entry<String, Integer> entry : exchangeList.entrySet()) {
                String skuId = entry.getKey();
                Integer count = entry.getValue();
                if (count == null || count < 0) {
                    continue;
                }
                // 失效 skuId（权益下架/换号/服务端改 ID）当日已判过就跳过，避免每轮刷屏并拖累后续任务
                if (Status.hasFlagToday("forest::exchangeSkuMissing::" + skuId)) {
                    continue;
                }
                // 每日次数之外再加硬循环上限：即便出现意外也不会空转
                int loopCount = 0;
                while (loopCount++ < count
                        && Status.canVitalityExchangeBenefitToday(skuId, count)
                        && exchangeBenefit(skuId)) {
                    TimeUtil.sleep(3000);
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "vitalityExchangeBenefit err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void vantiepSign() {
        if (Status.hasFlagToday("forest::vantiepSign")) {
            return;
        }
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryTaskList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONArray forestSignVOList = jo.optJSONArray("forestSignVOList");
            if (forestSignVOList == null) {
                return;
            }
            JSONObject forestSignVO = forestSignVOList.optJSONObject(0);
            if (forestSignVO == null) {
                return;
            }
            String currentSignKey = forestSignVO.optString("currentSignKey", ""); // 当前签到的 key
            String signId = forestSignVO.optString("signId", ""); // 签到ID
            String sceneCode = forestSignVO.optString("sceneCode", ""); // 场景代码
            // M 已修：签到记录缺失时不该让整个签到流程崩掉
            JSONArray signRecords = forestSignVO.optJSONArray("signRecords"); // 签到记录
            if (signRecords == null) {
                Log.record("森林签到 跳过#缺少字段 signRecords");
                return;
            }
            for (int i = 0; i < signRecords.length(); i++) { // 遍历签到记录
                JSONObject signRecord = signRecords.optJSONObject(i);
                if (signRecord == null) {
                    continue;
                }
                String signKey = signRecord.optString("signKey", "");
                int awardCount = signRecord.optInt("awardCount", 0);
                if (signKey.equals(currentSignKey) && signRecord.optBoolean("signed", false)) {
                    // 服务端回读：本期 currentSignKey 已签 → 落当日标记
                    Status.flagToday("forest::vantiepSign");
                    break;
                }
                if (signKey.equals(currentSignKey) && !signRecord.optBoolean("signed", false)) {
                    JSONObject joSign = new JSONObject(AntForestRpcCall.antiepSign(signId, UserIdMap.getCurrentUid(), sceneCode));
                    TimeUtil.sleep(300); // 等待300毫秒
                    if (MessageUtil.checkSuccess(TAG + "森林签到失败:", joSign)) {
                        int continuousCount = joSign.optInt("continuousCount", 0);
                        Log.forest("森林签到📆拯救第" + continuousCount + "天#复活[" + awardCount + "g能量]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                        Statistics.addData(Statistics.DataType.COLLECTED, awardCount);
                        // return awardCount;
                    }
                    // 回读确认：重新拉列表，本期 currentSignKey 已签才落当日标记
                    JSONObject verify = new JSONObject(AntForestRpcCall.queryTaskList());
                    if (MessageUtil.checkResultCode(TAG, verify)) {
                        // 回读接口同样可能缺列表/空数组，[0] 裸取会抛异常让标记落不下去
                        JSONArray verifySignList = verify.optJSONArray("forestSignVOList");
                        JSONObject verifySignVO = verifySignList == null ? null : verifySignList.optJSONObject(0);
                        JSONArray verifyRecords = verifySignVO == null ? null : verifySignVO.optJSONArray("signRecords");
                        for (int j = 0; j < verifyRecords.length(); j++) {
                            JSONObject verifyRecord = verifyRecords.optJSONObject(j);
                            if (verifyRecord == null) {
                                continue;
                            }
                            if (currentSignKey.equals(verifyRecord.optString("signKey"))
                                    && verifyRecord.optBoolean("signed")) {
                                Status.flagToday("forest::vantiepSign");
                                break;
                            }
                        }
                    }
                    break;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "vitalitySign err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void queryCommonSign() {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryCommonSign("ANTFOREST_GIFT7TH_SIGN_202506"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (!jo.has("forestSignVO")) {
                if (!Status.hasFlagToday("forest::CommonSign")) {
                    Status.flagToday("forest::CommonSign");
                    Log.forest("森林签到📆尚未检测到[森林7日签到数据]若出现数据立马为大人领取");
                }
                return;
            }
            JSONObject forestSignVO = jo.optJSONObject("forestSignVO");
            if (forestSignVO == null) {
                return;
            }
            String currentSignKey = forestSignVO.optString("currentSignKey", ""); // 当前签到的 key
            String signId = forestSignVO.optString("signId", ""); // 签到ID
            String sceneCode = forestSignVO.optString("sceneCode", ""); // 场景代码
            // M 已修：签到记录缺失时不该让整个签到流程崩掉
            JSONArray signRecords = forestSignVO.optJSONArray("signRecords"); // 签到记录
            if (signRecords == null) {
                Log.record("森林签到 跳过#缺少字段 signRecords");
                return;
            }
            for (int i = 0; i < signRecords.length(); i++) { // 遍历签到记录
                JSONObject signRecord = signRecords.optJSONObject(i);
                if (signRecord == null) {
                    continue;
                }
                String signKey = signRecord.optString("signKey", "");
                int awardCount = signRecord.optInt("awardCount", 0);
                String awardType = signRecord.optString("awardType", "");
                JSONObject extInfo = signRecord.optJSONObject("extInfo");
                if (extInfo == null) {
                    continue;
                }
                String awardName = extInfo.optString("awardName", "");
                if (signKey.equals(currentSignKey) && !signRecord.optBoolean("signed", false)) {
                    JSONObject joSign = new JSONObject(AntForestRpcCall.antiepSign(signId, UserIdMap.getCurrentUid(), sceneCode));
                    TimeUtil.sleep(300); // 等待300毫秒
                    if (MessageUtil.checkSuccess(TAG + "森林7日签到:", joSign)) {
                        int continuousCount = joSign.optInt("continuousCount", 0);
                        Log.forest("森林签到📆第" + continuousCount + "天#7日签到[" + awardName + "*" + awardCount + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                        if (awardType.equals("ENERGY")) {
                            Statistics.addData(Statistics.DataType.COLLECTED, awardCount);
                        }
                        // return awardCount;
                    }
                    break;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "vitalitySign err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void vitalitySign() {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.vitalitySign());
            TimeUtil.sleep(300);
            if (MessageUtil.checkResultCode(TAG, jo)) {
                int continuousCount = jo.optInt("continuousCount", 0);
                int signAwardCount = jo.optInt("signAwardCount", 0);
                Log.forest("森林任务📆签到[" + continuousCount + "天]奖励[" + signAwardCount + "活力值]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "vitalitySign err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 青春特权森林道具路由。
     * <p>firstTaskType 是查询用的分组标识，与要领取的 awardTaskType 不同；
     * source 需与 firstTaskType 配对传入，不可随意替换。
     */
    private static final class YouthForestRoute {
        final String firstTaskType;
        final String source;
        final String awardTaskType;
        final String displayName;

        YouthForestRoute(String firstTaskType, String source, String awardTaskType, String displayName) {
            this.firstTaskType = firstTaskType;
            this.source = source;
            this.awardTaskType = awardTaskType;
            this.displayName = displayName;
        }
    }

    private static final YouthForestRoute[] YOUTH_FOREST_ROUTES = {
            new YouthForestRoute("DNHZ_SL_college", "DNHZ_SL_college", "DAXUESHENG_SJK", "双击卡"),
            new YouthForestRoute("DXS_BHZ", "202212TJBRW", "NENGLIANGZHAO_20230807", "能量罩"),
            new YouthForestRoute("DXS_JSQ", "202212TJBRW", "JIASUQI_20230808", "加速器"),
    };

    private void queryVitalityYouthTaskList() {
        for (YouthForestRoute route : YOUTH_FOREST_ROUTES) {
            queryYouthForestTask(route);
        }
    }

    private void queryTaskList() {
        queryVitalityYouthTaskList();
        try {
            boolean doubleCheck = true;
            // 复核最多 5 轮：上报/领奖后要重取列表（新判定完成的任务要能接着处理），
            // 但服务端若对已处理任务仍回需要继续，这里就会无上限空转刷请求，故与下方循环同样设上限兜底。
            int listPass = 0;
            while (doubleCheck && listPass++ < 5) {
                JSONObject jo = new JSONObject(AntForestRpcCall.queryTaskList());
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    doubleCheck = false;
                    continue;
                }
                // 添加安全的空值判断
                if (!jo.has("forestTasksNew")) {
                    doubleCheck = false;
                    continue;
                }
                JSONArray forestTasksNew = jo.optJSONArray("forestTasksNew");
                if (forestTasksNew == null || forestTasksNew.length() == 0) {
                    doubleCheck = false;
                    continue;
                }
                for (int i = 0; i < forestTasksNew.length(); i++) {
                    JSONObject forestTask = forestTasksNew.optJSONObject(i);
                    if (forestTask == null) {
                        continue;
                    }
                    JSONArray taskInfoList = forestTask.optJSONArray("taskInfoList");
                    if (taskInfoList == null) {
                        continue;
                    }
                    doubleCheck = doForsetTaskList(taskInfoList);
                }
            }
            doubleCheck = true;
            // 复核最多 5 轮：领奖后要重取列表（新判定完成的子任务要能接着领），
            // 但服务端若对已领奖任务仍回 success，这里就会空转刷请求，故设上限兜底。
            int pass = 0;
            while (doubleCheck && pass++ < 5) {
                JSONObject jo = new JSONObject(AntForestRpcCall.listTaskopengreen());
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    return;
                }
                // 添加安全的空值判断
                if (!jo.has("taskInfoList")) {
                    return;
                }
                JSONArray taskInfoList = jo.optJSONArray("taskInfoList");
                if (taskInfoList == null || taskInfoList.length() == 0) {
                    return;
                }
                doubleCheck = doForsetTaskList(taskInfoList);
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryTaskList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean doForsetTaskList(JSONArray taskInfoList) {
        boolean doubleCheck = false;
        try {
            if (taskInfoList == null || taskInfoList.length() == 0) {
                return doubleCheck;
            }
            for (int j = 0; j < taskInfoList.length(); j++) {
                JSONObject taskInfo = taskInfoList.optJSONObject(j);
                if (taskInfo == null) {
                    continue;
                }
                JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                if (taskBaseInfo == null) {
                    continue;
                }
                JSONObject bizInfo = parseJsonQuietly(taskBaseInfo.optString("bizInfo", ""));
                if (bizInfo == null) {
                    continue;
                }
                String taskType = taskBaseInfo.optString("taskType", "");
                String taskTitle = bizInfo.optString("taskTitle", taskType);
                String sceneCode = taskBaseInfo.optString("sceneCode", "");
                String taskStatus = taskBaseInfo.optString("taskStatus", "");
                // 容器型父任务（taskNode=PARENT，如选教卡 ENERGY_XUANJIAO、TEST_LEAF_TASK、DAKA_GROUP）：
                // 行为都在 childTaskTypeList 里，父任务自身只是一个任务组、没有完成接口。它的 taskStatus
                // 常为 RECEIVED（任务组自身的奖已领），不能因此跳过子任务——否则子任务里「已完成但未领奖」
                // 的奖励永远领不到。也不能按 taskType 白名单挑着做：未列举的容器会被静默跳过。
                JSONArray childTaskTypeList = taskInfo.optJSONArray("childTaskTypeList");
                if ("PARENT".equals(taskBaseInfo.optString("taskNode"))
                        && childTaskTypeList != null && childTaskTypeList.length() > 0) {
                    // 先领「已完成但未领奖」的子任务，再按子任务自带的 autoCompleteTask 标记尝试待办项
                    boolean changed = awardFinishedChildren(childTaskTypeList);
                    changed = doChildTask(childTaskTypeList, taskTitle) || changed;
                    // 容器父任务自身的奖励同样要领：子任务可能都已领取，父任务却仍是 FINISHED 待领，
                    // 直接 continue 会把它永远漏掉。纯领奖、无副作用
                    if (TaskStatus.FINISHED.name().equals(taskStatus)) {
                        changed = receiveTaskAward(sceneCode, taskType, taskTitle) || changed;
                    }
                    // 只有真动了才再核一遍：容器型父任务每轮都在列表里，无条件置 true 会让上层 while 空转
                    if (changed) {
                        doubleCheck = true;
                    }
                    continue;
                }
                if (TaskStatus.FINISHED.name().equals(taskStatus)) {
                    if (receiveTaskAward(sceneCode, taskType, taskTitle)) {
                        doubleCheck = true;
                    }
                } else if (TaskStatus.TODO.name().equals(taskStatus)) {
                    //黑名单任务跳过
                    if (AntForestVitalityTaskList.getValue().contains(blackTaskKey(taskTitle))) {
                        // 黑名单里的任务原本直接跳过。这类多为游戏或跳转第三方，
                        // 正常流程做不了，先交给链接/小游戏执行器试一次（每日有次数上限）。
                        try {
                            com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                                    new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask("AntForestVitalityTaskList", taskTitle,
                                            "", "", taskStatus)
                                            .bizKey(taskType)
                                            .taskSceneCode(sceneCode));
                        } catch (Throwable t) {
                            Log.printStackTrace("活力值黑名单任务交执行器失败", t);
                        }
                        continue;
                    }
                    // 周期/持续型任务（如"连续 N 天…"）：由真实行为推进、周期内常驻列表且无 RPC 可完成，
                    // 跳过——不尝试、也不拉黑（见 TaskAttemptPolicy.isCyclicTask）
                    if (TaskAttemptPolicy.isCyclicTask(taskBaseInfo)) {
                        continue;
                    }
                    // 站内行为类任务（浇水/能量雨）：完成条件是**服务端的行为计数**，
                    // 只能真做那个行为；上报与伪申报都推不动它，会白试一次后按"兜底未生效"拉黑
                    TaskAttemptPolicy.Forge forge = forestVitalityForge(sceneCode, taskType, taskTitle);
                    // 做不了的当天只试一次、临时故障留待下一轮（见 TaskAttemptPolicy）
                    Outcome outcome = TaskAttemptPolicy.handle("forest::" + sceneCode + "/" + taskType,
                            taskTitle, null,
                            () -> attemptFinishTask(sceneCode, taskType, taskTitle), Log::forest,
                            new TaskAttemptPolicy.Site("AntForestVitalityTaskList", "森林任务",
                                    taskType, sceneCode, TaskAlternative.DEFAULT_VERSION, forge,
                                    (k) -> probeForestVitalityStatus(sceneCode, taskType))
                                    // 本家值：任务场景 + ANTFOREST（用庄园的 ANTFARM/H5 会被判「场景不合法」）
                                    .withScene(sceneCode).withSource("ANTFOREST"));
                    doubleCheck = outcome == Outcome.DONE || outcome == Outcome.TRIGGERED;
                }
            }
            //可能是触发限时挑战奖励的
            AntForestRpcCall.batchQueryAndTouchopengreen();
        } catch (Throwable t) {
            Log.i(TAG, "doForsetTaskList err:");
            Log.printStackTrace(TAG, t);
        }
        return doubleCheck;
    }


    private void queryYouthForestTask(YouthForestRoute route) {
        if (Status.hasFlagToday("vitalityTask::" + route.firstTaskType)) {
            return;
        }
        try {
            String status = queryYouthForestTaskStatus(route);
            if (status.isEmpty()) {
                Log.forest("青春特权道具[跳过]" + route.displayName + " 未匹配到 taskType=" + route.awardTaskType);
                return;
            }
            boolean isReceived = TaskStatus.RECEIVED.name().equals(status);
            if (!isReceived && TaskStatus.FINISHED.name().equals(status)) {
                String award = AntForestRpcCall.receiveYouthPrivilegeTaskAward(route.source, route.awardTaskType);
                Log.forest("青春特权道具[" + route.displayName + "]领奖请求 " + award);
                TimeUtil.sleep(1000);
                status = queryYouthForestTaskStatus(route);
                isReceived = TaskStatus.RECEIVED.name().equals(status);
            }
            if (isReceived) {
                Status.flagToday("vitalityTask::" + route.firstTaskType);
                Log.forest("青春特权道具[" + route.displayName + "]已领取");
            } else {
                Log.forest("青春特权道具[" + route.displayName + "]未领取 状态=" + status);
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryYouthForestTask err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 查询单个青春特权道具任务状态，返回 taskStatus；查不到返回空串。
     */
    private String queryYouthForestTaskStatus(YouthForestRoute route) throws JSONException {
        JSONObject jo = new JSONObject(AntForestRpcCall.queryYouthPrivilegeTaskList(route.firstTaskType, route.source));
        JSONObject payload = jo.optJSONObject("resData");
        if (payload == null) {
            payload = jo;
        }
        for (JSONObject taskInfo : collectOpenGreenTaskInfos(payload)) {
            JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
            if (taskBaseInfo == null || !Objects.equals(route.awardTaskType, taskBaseInfo.optString("taskType"))) {
                continue;
            }
            return taskBaseInfo.optString("taskStatus");
        }
        return "";
    }

    /**
     * 收集 listTaskopengreen 响应中所有层级的 taskInfo，兼容多种嵌套结构。
     */
    private static List<JSONObject> collectOpenGreenTaskInfos(JSONObject payload) {
        List<JSONObject> taskInfos = new ArrayList<>();
        appendTaskInfoList(taskInfos, payload.optJSONArray("taskInfoList"));
        appendTaskGroups(taskInfos, payload.optJSONArray("taskGroupList"));
        appendTaskGroups(taskInfos, payload.optJSONArray("forestTasksNew"));
        JSONObject result = payload.optJSONObject("result");
        if (result != null) {
            appendTaskInfoList(taskInfos, result.optJSONArray("taskInfoList"));
            appendTaskGroups(taskInfos, result.optJSONArray("taskGroupList"));
        }
        return taskInfos;
    }

    private static void appendTaskInfoList(List<JSONObject> taskInfos, JSONArray taskInfoList) {
        if (taskInfoList == null) {
            return;
        }
        for (int i = 0; i < taskInfoList.length(); i++) {
            JSONObject taskInfo = taskInfoList.optJSONObject(i);
            if (taskInfo != null) {
                taskInfos.add(taskInfo);
            }
        }
    }

    private static void appendTaskGroups(List<JSONObject> taskInfos, JSONArray groups) {
        if (groups == null) {
            return;
        }
        for (int i = 0; i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            if (group != null) {
                appendTaskInfoList(taskInfos, group.optJSONArray("taskInfoList"));
            }
        }
    }

    private Boolean receiveTaskAward(String sceneCode, String taskType, String taskTitle) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.receiveTaskAward(sceneCode, taskType));
            TimeUtil.sleep(500);
            if (MessageUtil.checkSuccess(TAG, jo)) {
                int incAwardCount = jo.optInt("incAwardCount");
                String returnData = jo.optString("returnData").trim();
                // 权益型任务（选教卡子任务、TEST_LEAF_* 等）的响应形如
                // {"incAwardCount":1,"provideRightsSuccess":true,"returnData":"{}"}：只有数量、没有单位。
                // 按"不含 Energy 就当活力值"贴标签会把无量纲的数字记成活力值，故只记权益发放。
                if (returnData.isEmpty() || "{}".equals(returnData)) {
                    Log.forest("森林任务🎖️领取[" + taskTitle + "]#权益已发放[数量" + incAwardCount
                            + "]#响应未给单位");
                } else if (returnData.toUpperCase().contains("ENERGY")) {
                    Log.forest("森林任务🎖️领取[" + taskTitle + "]奖励#获得[" + incAwardCount + "g能量]");
                    Statistics.addData(Statistics.DataType.COLLECTED, incAwardCount);
                } else {
                    Log.forest("森林任务🎖️领取[" + taskTitle + "]奖励#获得[" + incAwardCount + "活力值]");
                }
                return true;
            }
            // 领奖收口：领奖响应不可信（102/限流可能已发放），先按任务列表复核"已领到"。
            // 该调用点不拉黑（拉黑由完成上报路径按规则负责），故 blackList 传 null
            TimeUtil.sleep(800);
            if (TaskAward.confirmReceivedOrBlackList("森林任务🎖️领取",
                    k -> probeForestVitalityStatus(sceneCode, taskType), taskTitle, taskTitle, null,
                    msg -> Log.forest(msg))) {
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "receiveTaskAward err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /**
     * 森林任务完成上报：成败以任务列表为准（见 {@link TaskAttemptPolicy}），响应不可信；
     * 400000040「不支持rpc调用」由策略代为伪申报（返回 {@link Outcome#UNSUPPORTED}），不在此处直接发请求。
     */
    private Outcome attemptFinishTask(String sceneCode, String taskType, String taskTitle) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.finishTask(sceneCode, taskType));
            TimeUtil.sleep(500);
            if (MessageUtil.checkSuccess(TAG, jo)) {
                Log.forest("森林任务🧾️完成[" + taskTitle + "]");
                return Outcome.DONE;
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                return Outcome.RETRY;
            }
            // 400000040「不支持rpc调用」不代表任务做不了：由 TaskAttemptPolicy 代为伪申报（doFarmTask）。
            // 原先裸调 finishTask 会把它直接吞成 false，导致兜底永不触发；此处也不应因此拉黑
            if (TaskAlternative.hit(jo, sceneCode)) {
                return Outcome.UNSUPPORTED;
            }
            //检查并标记黑名单任务
            MessageUtil.checkResultCodeAndMarkTaskBlackList("AntForestVitalityTaskList", blackTaskKey(taskTitle), jo);
            Log.record("完成任务[" + taskTitle + "]失败");
            return Outcome.UNABLE;
        } catch (Throwable t) {
            Log.i(TAG, "attemptFinishTask err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }

    /**
     * 森林任务完成上报（<b>不写黑名单</b>）：容器型父任务下的行为子任务用。
     * <p>这类子任务（无纸化阅读、电子小票等）属真实低碳行为，需用户真实操作后服务端才判定完成；
     * 失败只代表本次未完成，不代表永远做不了。若走 {@link #attemptFinishTask}，
     * 会被 {@code checkResultCodeAndMarkTaskBlackList} 写进「活力值 | 黑名单列表」，
     * 污染用户配置、并与同名顶层任务互相干扰，故此处不做该记账。
     */
    private Outcome attemptFinishTaskNoBlacklist(String sceneCode, String taskType, String taskTitle) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.finishTask(sceneCode, taskType));
            TimeUtil.sleep(500);
            if (MessageUtil.checkSuccess(TAG, jo)) {
                Log.forest("森林任务🧾️完成[" + taskTitle + "]");
                return Outcome.DONE;
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                return Outcome.RETRY;
            }
            // 400000040「不支持rpc调用」不代表任务做不了：由 TaskAttemptPolicy 代为伪申报
            if (TaskAlternative.hit(jo, sceneCode)) {
                return Outcome.UNSUPPORTED;
            }
            Log.record("完成任务[" + taskTitle + "]失败");
            return Outcome.UNABLE;
        } catch (Throwable t) {
            Log.i(TAG, "attemptFinishTaskNoBlacklist err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }

    /**
     * 森林活力值任务的「站内行为」分派：能对上模块已有行为的才返回 forge，其余返回 null。
     * <p>这类任务（浇水/能量雨）的完成条件是**服务端的行为计数**，只能真做那个行为；
     * 上报与伪申报都推不动它，会白试一次后按"兜底未生效"拉黑。
     * <p>判据取任务类型/名称而非 {@code taskCategorization}：后者会把站内浇水这类行为也标成
     * {@code Exchange}，按它判会把这些任务当成交易类放过（既不伪造、又很快被拉黑）。
     * <p>真交易/履约类（缴费/出行/回收）由 {@code TaskAlternative.isTransactionTask} 在策略里先行拦下，
     * 到不了这里，故此处只需认得出"能做的事"。
     * <p><b>与 M 的差异</b>：M 还认「进页面看一眼」类（{@code EFFECTIVE_TASK} / {@code taskJumpUrl}，
     * 行为接口为 {@code takeLookEnd}）；本项目的 {@code AntForestRpcCall} 没有该接口，故不伪造这一类，
     * 交由策略的伪申报兜底处理（与接入前的行为一致）。
     */
    private TaskAttemptPolicy.Forge forestVitalityForge(String sceneCode, String taskType, String taskTitle) {
        // 真需要浇水的才走浇水，且要有可浇的对象：配置为"不浇水"或没选好友时浇不动，
        // 此时不伪造（否则等于谎报做过），留给下一轮
        if (isWaterVitalityTask(taskType, taskTitle) && canWaterFriend()) {
            return () -> {
                waterFriendEnergy();
                return probeVitalityDone(sceneCode, taskType);
            };
        }
        if (isEnergyRainVitalityTask(taskType, taskTitle)) {
            return () -> {
                startEnergyRain();
                return probeVitalityDone(sceneCode, taskType);
            };
        }
        return null;
    }

    /** 是否浇得动水：动作非"不浇水"且选了好友 */
    private boolean canWaterFriend() {
        int type = waterFriendType.getValue();
        if (type < 0 || type >= WaterFriendType.waterEnergy.length
                || WaterFriendType.waterEnergy[type] == 0) {
            return false;
        }
        Map<String, Integer> friendMap = waterFriendList.getValue();
        return friendMap != null && !friendMap.isEmpty();
    }

    /** 浇水类：{@code ONE_CLICK_WATERING_V1}、{@code ZHRW_HUIYUANjiaoshui_202608} 等 */
    private static boolean isWaterVitalityTask(String taskType, String taskTitle) {
        String type = taskType == null ? "" : taskType.toLowerCase();
        return type.contains("jiaoshui") || type.contains("watering")
                || (taskTitle != null && (taskTitle.contains("浇水") || taskTitle.contains("一键浇水")));
    }

    /** 能量雨类 */
    /** 救援队上报后等游戏局额度下发：服务端异步推进，轮询几轮 */
    private static final long ENERGY_RAIN_GRANT_INTERVAL_MS = 3000L;
    private static final int ENERGY_RAIN_GRANT_ROUNDS = 3;

    /** 一轮最多开几局：五个来源各一次，余一局防受赠叠加 */
    private static final int ENERGY_RAIN_MAX_ROUNDS_PER_RUN = 6;

    /** 游戏局结算到的克数，用来判断这一局是不是救援队换来的额度 */
    private static final int ENERGY_RAIN_BY_GAME = 50;

    /**
     * 救援队当日标记：上报（含多次外网直连）只做一次。
     * <p>与 {@code EnergyRain::PlayGame}（已拿到满额一局）语义不同。上报成功即置位：
     * 状态推进是异步的，没确认也必须置位，否则每轮重发外网请求。
     */
    private static final String SLJYD_FLAG = "forest::sljydReported";

    /** 当日已上报但尚在等待游戏局额度下发：未置位说明已完结/无需等待，后续轮次不再空等 */
    private static final String SLJYD_WAIT_FLAG = "forest::sljydWaitQuota";

    /** 任务项已从列表移除：表示已完成，勿当失败重试 */
    private static final String SLJYD_MISSING = "MISSING";

    /** 救援队上报后的状态回读轮询：只作旁证，命中非待办即返回 */
    private static final long SLJYD_PROBE_INTERVAL_MS = 2000L;
    /** 旁证只读回读次数：只查列表不发请求，命中非待办即提前退出 */
    private static final int SLJYD_PROBE_ROUNDS = 2;

    /** 「未取到任务状态」一天只提示一次：重试照旧，但不每轮重复打同一条 */
    private static final String SLJYD_NO_STATUS_FLAG = "forest::sljydNoStatus";

    private static boolean isEnergyRainVitalityTask(String taskType, String taskTitle) {
        String type = taskType == null ? "" : taskType.toLowerCase();
        return type.contains("energyrain")
                || (taskTitle != null && taskTitle.contains("能量雨"));
    }

    /**
     * 行为发出后等列表确认：行为类任务的完成要以任务列表为准，行为生效有延迟。
     * <p>不能无脑返回 true——那样会让策略立刻落当日标记，任务在**行为还没被服务端确认**时就被锁死，
     * 下一轮还会撞上"兜底未生效"的判据被拉黑。
     * <p>返回 false 只表示"本次没等到确认"，不代表行为没发出；日志据此如实措辞。
     */
    private boolean probeVitalityDone(String sceneCode, String taskType) {
        for (int round = 0; round < VITALITY_PROBE_ROUNDS; round++) {
            TimeUtil.sleep(VITALITY_PROBE_INTERVAL_MS);
            if (TaskAttemptPolicy.isDone(probeForestVitalityStatus(sceneCode, taskType))) {
                return true;
            }
        }
        Log.forest("森林任务⏳[" + taskType + "]#行为已发但列表未确认，留待下一轮");
        return false;
    }

    /** 列表状态探针：重拉绿色行动任务列表，按 sceneCode+taskType 匹配该任务当前状态。 */
    private TaskAttemptPolicy.ProbeResult probeForestVitalityStatus(String sceneCode, String taskType) {
        // 状态在 taskBaseInfo 子对象内；statusOf 返回 null 表示该项不匹配
        return TaskAttemptPolicy.probeByList(TAG, AntForestRpcCall::listTaskopengreen, "taskInfoList",
                jo -> MessageUtil.checkResultCode(TAG, jo),
                taskInfo -> {
                    JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                    if (taskBaseInfo == null
                            || !sceneCode.equals(taskBaseInfo.optString("sceneCode"))
                            || !taskType.equals(taskBaseInfo.optString("taskType"))) {
                        return null;
                    }
                    return taskBaseInfo.optString("taskStatus");
                });
    }

    /**
     * 容器型父任务下「已完成但未领奖」的子任务领奖。
     * <p>这类容器的行为子任务被判定完成后不会自动发放，必须逐个 {@code receiveTaskAward}；
     * 原来只处理 TODO 子任务，已完成的那部分奖励就一直挂在列表里领不到（TEST_LEAF_TASK 曾长期如此）。
     * <p>失败不记日志也不拉黑：与顶层 FINISHED 任务的领奖路径保持一致，避免把轮询变成噪声。
     *
     * @return 是否有子任务真领到奖励（供上层决定要不要再核一遍列表）
     */
    private boolean awardFinishedChildren(JSONArray childTaskTypeList) {
        boolean awarded = false;
        try {
            for (int i = 0; i < childTaskTypeList.length(); i++) {
                JSONObject taskInfo = childTaskTypeList.optJSONObject(i);
                if (taskInfo == null) {
                    continue;
                }
                JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                if (taskBaseInfo == null) {
                    continue;
                }
                if (!TaskStatus.FINISHED.name().equals(taskBaseInfo.optString("taskStatus"))) {
                    continue;
                }
                JSONObject bizInfo = parseJsonQuietly(taskBaseInfo.optString("bizInfo", "{}"));
                if (bizInfo == null) {
                    continue;
                }
                String taskType = taskBaseInfo.optString("taskType");
                String taskTitle = bizInfo.optString("taskTitle", taskType);
                String sceneCode = taskBaseInfo.optString("sceneCode");
                if (receiveTaskAward(sceneCode, taskType, taskTitle)) {
                    awarded = true;
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "awardFinishedChildren err:");
            Log.printStackTrace(TAG, th);
        }
        return awarded;
    }

    /** @return 本轮是否真上报了子任务（供上层判断要不要再核一遍列表） */
    private boolean doChildTask(JSONArray childTaskTypeList, String title) {
        boolean changed = false;
        try {
            for (int i = 0; i < childTaskTypeList.length(); i++) {
                JSONObject taskInfo = childTaskTypeList.optJSONObject(i);
                if (taskInfo == null) {
                    continue;
                }
                JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                if (taskBaseInfo == null) {
                    continue;
                }
                JSONObject bizInfo = parseJsonQuietly(taskBaseInfo.optString("bizInfo", ""));
                if (bizInfo == null) {
                    continue;
                }
                String taskType = taskBaseInfo.optString("taskType", "");
                String taskTitle = bizInfo.optString("taskTitle", title);
                String sceneCode = taskBaseInfo.optString("sceneCode", "");
                String taskStatus = taskBaseInfo.optString("taskStatus", "");
                if (TaskStatus.TODO.name().equals(taskStatus)) {
                    if (bizInfo.optBoolean("autoCompleteTask")) {
                        // 走统一策略：400000040 时由 TaskAttemptPolicy 代为 doFarmTask 伪申报，
                        // 裸调 finishTask 会把 UNSUPPORTED 吞成 false，兜底永不触发；同时按当日去重，
                        // 避免每轮重拉都把同一批子任务重复申报一遍。
                        // 容器子任务失败不写黑名单（见 attemptFinishTaskNoBlacklist 的说明）：
                        // Site 的 listField 传 null 即"该调用点自行按规则记账"，策略只做伪申报兜底与当日去重
                        Outcome outcome = TaskAttemptPolicy.handle(
                                "forest::child::" + sceneCode + "/" + taskType, taskTitle, null,
                                () -> attemptFinishTaskNoBlacklist(sceneCode, taskType, taskTitle), Log::forest,
                                new TaskAttemptPolicy.Site(null, "森林任务", taskType, sceneCode,
                                        (k) -> probeForestVitalityStatus(sceneCode, taskType))
                                        .withScene("ANTFOREST"));
                        // 只有真推进了才让上层再核一遍列表：被当日标记挡下（已试过）、临时故障与做不了
                        // 都不该让外层重拉空转（与顶层任务分支一致）
                        if (outcome == Outcome.DONE || outcome == Outcome.TRIGGERED) {
                            changed = true;
                        }
                    }
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "doChildTask err:");
            Log.printStackTrace(TAG, th);
        }
        return changed;
    }

    /**
     * 开一局能量雨并结算。
     *
     * @return 本局结算到的克数；开局或结算失败返回 -1，调用方据此停止继续开局
     *         （额度没消耗掉，再问还是同样结果，继续问只会刷无效请求）
     */
    private int startEnergyRain() {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.startEnergyRain());
            TimeUtil.sleepRandom();
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return -1;
            }
            String token = jo.optString("token", "");
            // difficultyInfo 链式裸取，缺字段会让整局能量雨结算失败
            JSONObject difficultyInfo = jo.optJSONObject("difficultyInfo");
            JSONArray bubbleEnergyList = difficultyInfo == null ? null : difficultyInfo.optJSONArray("bubbleEnergyList");
            if (bubbleEnergyList == null) {
                Log.record("能量雨 跳过#缺少字段 difficultyInfo.bubbleEnergyList");
                return -1;
            }
            int sum = 0;
            for (int i = 0; i < bubbleEnergyList.length(); i++) {
                sum += bubbleEnergyList.getInt(i);
            }
            // 结算参数没有点击轨迹，动画时长是唯一能体现「不是机器」的特征，必须随机
            long rainWait = parseRangeMs(energyRainWait == null ? null : energyRainWait.getValue(), 6000, 20000);
            if (rainWait > 0) {
                Log.i(TAG, "能量雨结算等待 " + rainWait + " 毫秒");
                TimeUtil.sleep(rainWait);
            }
            jo = new JSONObject(AntForestRpcCall.energyRainSettlement(sum, token));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return -1;
            }
            Toast.show("获得了[" + sum + "g]能量[能量雨]");
            Log.forest("收能量雨🌧️[" + sum + "g]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
            totalCollected += sum;
            Statistics.addData(Statistics.DataType.COLLECTED, sum);
            // 游戏局说明救援队额度已换到，这个标记只能在这里置位
            if (sum == ENERGY_RAIN_BY_GAME) {
                Status.flagToday("EnergyRain::PlayGame");
            }
            return sum;
        } catch (Throwable th) {
            Log.i(TAG, "startEnergyRain err:");
            Log.printStackTrace(TAG, th);
        }
        return -1;
    }

    /** 开尽当前能量雨额度：{@code canPlayToday} 为真就开一局，直到服务端说没有 */
    private void drainEnergyRainQuota() {
        for (int round = 0; round < ENERGY_RAIN_MAX_ROUNDS_PER_RUN; round++) {
            // 一局能量雨要等结算 6~20 秒，多局下来可能跨进只收能量时间，每局前实时看一眼
            if (TaskCommon.abortLoop()) {
                return;
            }
            try {
                JSONObject jo = new JSONObject(AntForestRpcCall.queryEnergyRainHome());
                TimeUtil.sleepRandom();
                if (!MessageUtil.checkResultCode(TAG, jo) || !jo.optBoolean("canPlayToday", false)) {
                    return;
                }
                if (startEnergyRain() < 0) {
                    // 开局/结算失败：额度没消耗掉，再问也是同样结果，交给下一轮重试
                    return;
                }
                // 局间留随机间隔：连续开局是最明显的机器节奏
                TimeUtil.sleepRandom();
            } catch (Throwable th) {
                Log.i(TAG, "drainEnergyRainQuota err:");
                Log.printStackTrace(TAG, th);
                return;
            }
        }
    }

    // LIMIT_TIME_ENERGY_DOUBLE_CLICK,CR20230516000363
    // LIMIT_TIME_ENERGY_RAIN_CHANCE,SK20250117005985,VITALITY_ENERGYRAIN_3DAYS，限时3天内使用能量雨次卡
    private void useEnergyRainCard() {
        try {
            // 商店兑换 限时能量雨卡
            exchangeBenefit("SK20250117005985");
            TimeUtil.sleep(2000);
            JSONObject jo;
            int cardRound = 0;
            do {
                TimeUtil.sleep(1000);
                // 背包查找 能量雨卡
                jo = null;
                List<JSONObject> list = getPropGroup(getForestPropVOList(), PropGroup.energyRain.name());
                if (!list.isEmpty()) {
                    jo = list.get(0);
                }
                if (jo == null) {
                    break;
                }
                // 使用能量雨卡（带轮数上限）
            } while (++cardRound < MAX_ENERGY_RAIN_CARD_ROUNDS && consumeProp(jo));
        } catch (Throwable th) {
            Log.i(TAG, "useEnergyRainCard err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /**
     * 收集能量雨：先开尽当前额度，再送好友，最后上报救援队等游戏局额度。
     *
     * <p>受赠局随时会到，所以每轮都要先复查现有额度，不能因为「今天已经开满」就整体跳过。
     */
    private void energyRain() {
        try {
            // 1. 先把当前额度开掉（含受赠局、跨轮才生效的送出局）
            drainEnergyRainQuota();

            // 2. 赠送：送出后自己也会得一次，额度同样看 canPlayToday
            JSONObject joEnergyRainHome = new JSONObject(AntForestRpcCall.queryEnergyRainHome());
            TimeUtil.sleepRandom();
            if (MessageUtil.checkResultCode(TAG, joEnergyRainHome)
                    && joEnergyRainHome.optBoolean("canGrantStatus", false)) {
                Log.record("有送能量雨的机会");
                JSONObject joGrantList = new JSONObject(AntForestRpcCall.queryEnergyRainCanGrantList());
                TimeUtil.sleepRandom();
                JSONArray grantInfos = joGrantList.optJSONArray("grantInfos");
                Set<String> set = giveEnergyRainList.getValue();
                boolean granted = false;
                for (int j = 0; grantInfos != null && j < grantInfos.length(); j++) {
                    JSONObject grantInfo = grantInfos.optJSONObject(j);
                    if (grantInfo == null || !grantInfo.optBoolean("canGrantedStatus", false)) {
                        continue;
                    }
                    String userId = grantInfo.optString("userId", "");
                    // 缺 userId 时送礼接口只会失败，跳过该条
                    if (userId.isEmpty() || !set.contains(userId)) {
                        continue;
                    }
                    JSONObject joChance = new JSONObject(AntForestRpcCall.grantEnergyRainChance(userId));
                    TimeUtil.sleepRandom();
                    granted = true;
                    // 列表里没有可赠送的好友时不赠送
                    if (MessageUtil.checkResultCode(TAG, joChance)) {
                        Log.forest("送能量雨🌧️[" + UserIdMap.getMaskName(userId) + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                        // 送出换来的额度可能延迟生效，能开就开
                        drainEnergyRainQuota();
                    }
                    break;
                }
                if (!granted) {
                    Log.record("没有可以送的用户");
                }
            }

            // 3. 游戏局：今天已换到过就收工
            if (Status.hasFlagToday("EnergyRain::PlayGame")) {
                return;
            }
            // 每日标记只挡重复上报，不挡「把已下发的额度开掉」
            if (!Status.hasFlagToday(SLJYD_FLAG)) {
                if (!checkAndDoEndGameTask()) {
                    // 救援队已完结或无需上报：今日不会再有新的游戏局额度，不再空等也不误报未下发
                    return;
                }
                TimeUtil.sleep(4000);
            } else if (!Status.hasFlagToday(SLJYD_WAIT_FLAG)) {
                // 已完结且不是在等上报后的异步下发：直接收工，避免每轮空等并误报未下发
                return;
            }
            // 额度异步下发，轮询等它出现；没等到也不打标记，下一轮再来
            for (int round = 0; round < ENERGY_RAIN_GRANT_ROUNDS; round++) {
                if (TaskCommon.abortLoop()) {
                    return;
                }
                JSONObject jo = new JSONObject(AntForestRpcCall.queryEnergyRainHome());
                if (MessageUtil.checkResultCode(TAG, jo) && jo.optBoolean("canPlayToday", false)) {
                    drainEnergyRainQuota();
                    return;
                }
                TimeUtil.sleep(ENERGY_RAIN_GRANT_INTERVAL_MS);
            }
            Log.record("能量雨🌧️游戏局额度未下发#下次运行重试");
        } catch (Throwable th) {
            Log.i(TAG, "energyRain err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /**
     * 回读森林救援队（{@code GAME_DONE_SLJYD}）的任务状态。
     *
     * <p>返回 {@link #SLJYD_MISSING} 表示响应里已无此项——整组消失，或任务组还在但任务项被摘掉，
     * 都是服务端完成后移除的结果，属「已完成」的证据，勿当失败重试；
     * {@code null} 表示响应残缺（接口失败、字段缺失），无从判断。
     */
    private static String queryEnergyRainSljydStatus() {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryEnergyRainEndGameList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return null;
            }
            if (!jo.has("energyRainEndGameGroupTask")) {
                // 连任务组都没有：要么今天没有这项，要么就是已经做完被整组摘掉
                return SLJYD_MISSING;
            }
            JSONObject groupTask = jo.optJSONObject("energyRainEndGameGroupTask");
            JSONArray taskInfoList = groupTask != null ? groupTask.optJSONArray("taskInfoList") : null;
            if (taskInfoList == null) {
                return null;
            }
            for (int i = 0; i < taskInfoList.length(); i++) {
                JSONObject task = taskInfoList.optJSONObject(i);
                JSONObject baseInfo = task != null ? task.optJSONObject("taskBaseInfo") : null;
                if (baseInfo == null) {
                    continue;
                }
                if ("GAME_DONE_SLJYD".equals(baseInfo.optString("taskType"))) {
                    return baseInfo.optString("taskStatus");
                }
            }
            // 任务组还在、但列表里已没有这一项：与「整组消失」同理，是完成后被摘掉的证据，不能当残缺重试
            return SLJYD_MISSING;
        } catch (Throwable t) {
            Log.i(TAG, "queryEnergyRainSljydStatus err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

    /**
     * 救援队是否已达成：任务项被移除、或状态不在待办/未触发，都算已完成。
     * <p>{@code null}（响应残缺）不作已完成，留待下次判断。
     */
    private static boolean isSljydDone(String status) {
        return SLJYD_MISSING.equals(status)
                || (status != null && !"TODO".equals(status) && !"NOT_TRIGGER".equals(status));
    }

    /**
     * 检查并上报森林救援队（GAME_DONE_SLJYD）。
     *
     * @return true 表示刚上报或状态未知，游戏局额度可能异步下发，调用方应继续等待；
     *         false 表示已完结/无需上报（今日额度已领或不会再有），调用方不应再空等
     */
    public static boolean checkAndDoEndGameTask() {
        try {
            // 1. 查询游戏任务列表
            String response = AntForestRpcCall.queryEnergyRainEndGameList();
            JSONObject jo = new JSONObject(response);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return false;
            }
            boolean needInit = jo.optBoolean("needInitTask", false);
            if (!jo.has("energyRainEndGameGroupTask") && !needInit) {
                // 无任务组且未要求接入 = 已做完或今天没下发，置位以免每轮重复查
                Status.flagToday(SLJYD_FLAG);
                Log.record("森林救援队🐱无未完结任务组#今日跳过");
                return false;
            }

            // 2. 初始化新任务（需要接入森林救援队）
            if (needInit) {
                Log.record("检测到新任务，准备接入[森林救援队]...");
                String initResStr = AntForestRpcCall.initTask("GAME_DONE_SLJYD");
                JSONObject initRes = new JSONObject(initResStr);
                if (!MessageUtil.checkResultCode(TAG, initRes)) {
                    return false;
                }
            }

            // 3. 状态未完结才上报，避免每轮重复发起外部请求
            String sljydStatus = queryEnergyRainSljydStatus();
            // 刚 initTask 的一轮，「列表里没有」只说明服务端还没落库，不能当已完成
            if (!needInit && SLJYD_MISSING.equals(sljydStatus)) {
                Status.flagToday(SLJYD_FLAG);
                Log.record("森林救援队🐱已完结#任务项已从列表移除");
                return false;
            }

            boolean shouldReport = needInit
                    || "TODO".equals(sljydStatus)
                    || "NOT_TRIGGER".equals(sljydStatus);

            if (shouldReport) {
                // 每发一次就回读一次状态：达成所需次数协议未给出，以真实推进为准、不按固定次数硬发。
                // 必须同步——异步版会让回读抢在请求之前，读到旧状态。
                final String[] after = {sljydStatus};
                int successes = LegacyGameTask.Forest_sljyd.reportSync("森林救援队", 1, null, () -> {
                    TimeUtil.sleep(SLJYD_PROBE_INTERVAL_MS);
                    after[0] = queryEnergyRainSljydStatus();
                    return isSljydDone(after[0]);
                });
                if (successes <= 0) {
                    // 一次都没发出去，不打标记，下一轮可再试
                    Log.record("森林救援队🐱上报失败#下次运行重试");
                    return false;
                }
                // 上报发出即置位：状态推进是异步的，没确认也不能每轮重发外网请求
                Status.flagToday(SLJYD_FLAG);
                // 刚上报：游戏局额度可能异步下发，后续轮次仍需保留等待窗口
                Status.flagToday(SLJYD_WAIT_FLAG);
                if (isSljydDone(after[0])) {
                    Log.record("森林救援队🐱已完成[" + successes + "次上报](状态:" + after[0] + ")");
                } else {
                    // 未推进时只读回读几轮作旁证，不额外发请求
                    for (int round = 0; round < SLJYD_PROBE_ROUNDS; round++) {
                        TimeUtil.sleep(SLJYD_PROBE_INTERVAL_MS);
                        after[0] = queryEnergyRainSljydStatus();
                        if (isSljydDone(after[0])) {
                            break;
                        }
                    }
                    Log.i(TAG, "森林救援队🐱上报已发出[" + successes + "次]，状态暂未推进(" + after[0] + ")");
                }
                return true;
            }
            if (sljydStatus == null) {
                // 响应残缺（接口失败/字段缺失），判断不了状态：不置完成标记，下一轮继续试，但一天只提示一次
                if (!Boolean.TRUE.equals(Status.hasFlagToday(SLJYD_NO_STATUS_FLAG))) {
                    Status.flagToday(SLJYD_NO_STATUS_FLAG);
                    Log.record("森林救援队🐱未取到任务状态#下次运行重试");
                }
                return true;
            }
            Log.record("森林救援队🐱无需上报(状态:" + sljydStatus + ")，今日跳过");
            Status.flagToday(SLJYD_FLAG);
            return false;

        } catch (Throwable th) {
            Log.printStackTrace("执行能量雨后续任务出错:", th);
            return false;
        }
    }

    public void doforestgame() {
        try {
            String response = AntForestRpcCall.queryGameList();
            JSONObject jo = new JSONObject(response);

            // 验证请求是否成功
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                Log.error("queryGameList 失败: " + jo.optString("desc")
                        + " | 响应=" + MessageUtil.briefJson(jo));
                return;
            }

            JSONObject drawRights = jo.optJSONObject("gameCenterDrawRights");
            if (drawRights != null) {
                int perTime = drawRights.optInt("quotaPerTime", 100);

                // 换算实际宝箱次数
                int canUseCount = drawRights.optInt("quotaCanUse") / perTime;
                int limitCount = drawRights.optInt("quotaLimit") / perTime;
                int usedCount = drawRights.optInt("usedQuota") / perTime;

                // 1. 处理待开启奖励 (批量开启)
                if (canUseCount > 0) {
                    Log.record("森林乐园正在一次性开启 " + canUseCount + " 个宝箱...");
                    JSONObject drawJo = new JSONObject(AntForestRpcCall.drawGameCenterAward(canUseCount));
                    if (!MessageUtil.checkResultCode(drawJo)) {
                        return;
                    }
                    JSONArray awardList = drawJo.optJSONArray("gameCenterDrawAwardList");
                    int totalEnergy = 0;
                    List<String> otherAwards = new ArrayList<>();

                    if (awardList != null) {
                        for (int i = 0; i < awardList.length(); i++) {
                            JSONObject award = awardList.optJSONObject(i);
                            if (award == null) {
                                continue;
                            }
                            String type = award.optString("awardType");
                            String name = award.optString("awardName");
                            int count = award.optInt("awardCount");
                            Log.forest("森林乐园🎁开宝箱得[" + name + "*" + count + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                            if ("ENERGY".equals(type)) {
                                totalEnergy += count;
                            } else {
                                otherAwards.add(name + "x" + count);
                            }
                        }
                    }
                    Statistics.addData(Statistics.DataType.COLLECTED, totalEnergy);
                    // 输出统计结果
                    StringBuilder logMsg = new StringBuilder("森林乐园🎁[开宝箱]共计");
                    if (totalEnergy > 0) {
                        logMsg.append("获得能量").append(totalEnergy).append("g");
                    }
                    if (!otherAwards.isEmpty()) {
                        if (totalEnergy > 0) {
                            logMsg.append(", ");
                        }
                        logMsg.append("其他: ").append(String.join("/", otherAwards));
                    }
                    Log.forest(logMsg.toString());
                    Toast.show(logMsg.toString());

                }

                // 2. 判断是否需要刷任务
                int remainToTask = limitCount - usedCount;
                if (remainToTask > 0) {
                    LegacyGameTask.Forest_slxcc.report("森林", remainToTask, Log::forest);
                } else {
                    Log.record("今日森林乐园游戏任务已满额");
                }
            }

        } catch (CancellationException e) {
            throw e;
        } catch (Throwable t) {
            Log.printStackTrace("doforestgame 流程异常", t);
        }
    }

    //乐园限定活动
    private void queryOptionalPlay() {
        try {
            int round = 0;
            // 首轮按实际任务阶段数算定上限（见 optionalPlayRoundLimit），之后不再变。
            // 原实现硬编码 2 轮，导致 6 档的多阶段任务每次运行只能推进 2 档，
            // 必须反复重开 App 才能跑完（用户可见现象：每开一次只能领一两次奖）。
            int roundLimit = 0;
            // 交易/履约类在本方法内的去重：这类任务常驻列表，多轮重拉会把同一批任务反复写盘并刷屏
            Set<String> attempted = new LinkedHashSet<>();
            while (round++ < roundLimit || roundLimit == 0) {
                // 单轮是否有新进展：无进展即跳出，防服务端恒回 TODO 时空转
                boolean progressed = false;
                JSONObject jo = new JSONObject(AntForestRpcCall.queryOptionalPlay());
                if (!MessageUtil.checkSuccess(TAG, jo)) {
                    return;
                }
                if (!jo.has("taskTriggerPlayInfo")) {
                    return;
                }
                // optJSONObject 可能返回 null：原来这里是 getJSONObject，改成 opt 后必须补判空
                JSONObject taskTriggerPlayInfo = jo.optJSONObject("taskTriggerPlayInfo");
                if (taskTriggerPlayInfo == null || !taskTriggerPlayInfo.has("taskList")) {
                    return;
                }
                JSONArray taskList = taskTriggerPlayInfo.optJSONArray("taskList");
                if (taskList == null) {
                    break;
                }
                // 账号当前没有乐园限定任务，直接收工
                if (taskList.length() == 0) {
                    Log.forest("森林乐园🎈当前无限定任务");
                    return;
                }
                if (roundLimit == 0) {
                    roundLimit = optionalPlayRoundLimit(taskList);
                }
                for (int j = 0; j < taskList.length(); j++) {
                    // 用 opt* 取值：服务端列表随时增删字段，缺字段抛异常会被外层 catch 吞掉，
                    // 导致整个 taskList（含其它所有乐园任务）本轮全部不处理。
                    JSONObject task = taskList.optJSONObject(j);
                    if (task == null) {
                        continue;
                    }
                    String taskStatus = task.optString("taskStatus");
                    int alreadyReceiveAwardCount = task.optInt("alreadyReceiveAwardCount");
                    int awardCount = task.optInt("awardCount");
                    int awardCountForReceive = awardCount - alreadyReceiveAwardCount;
                    int rightsTimesLimit = task.optInt("rightsTimesLimit");
                    int rightsTimes = task.optInt("rightsTimes");
                    String awardType = task.optString("awardType", "能量");
                    JSONObject bizInfo = task.optJSONObject("bizInfo");
                    if (bizInfo == null) {
                        continue;                       // 缺 bizInfo 只跳过这条，不拖垮整轮
                    }
                    String title = bizInfo.optString("title");
                    String source = task.optString("source", "ch_appcenter__chsub_9patch");
                    String sceneCode = task.optString("sceneCode", "");
                    String taskType = task.optString("taskType", "");
                    String groupId = task.optString("groupId", "");
                    // 记录任务状态
                    if (taskStatus.equals("FINISHED")) {
                        // 当日已领过的**同一阶段**不再重复请求：服务端对已领的档位会回
                        // 「400000030 任务已完结」，重复领既刷屏又让能量统计虚高。
                        // key 必须带 rightsTimes——不带的话第一档打上的标记会把后面几档全挡死，
                        // 多阶段任务就停在第一档了。
                        String awardKey = "forest::optionalplay::award::" + sceneCode + "/" + taskType
                                + (rightsTimesLimit > 1 ? "#" + rightsTimes : "");
                        if (awardCountForReceive > 0 && !Status.hasFlagToday(awardKey)) {
                            // 领奖也是本轮的进展：不置 true 的话，这一轮会被轮末的
                            // 「!progressed 就 break」判成无进展直接跳出，连再拉一次列表的
                            // 机会都没有——表现为「每开一次 App 只能推进一档」。
                            progressed = true;
                            // 领取奖励
                            JSONObject joReceived = new JSONObject(AntForestRpcCall.receiveTaskAwardopengreen(source, sceneCode, taskType));
                            if (MessageUtil.checkSuccess(TAG, joReceived)) {
                                Status.flagToday(awardKey);
                                int incAwardCount = joReceived.optInt("incAwardCount");
                                JSONObject taskConfigResultVO = joReceived.optJSONObject("taskConfigResultVO");
                                if (taskConfigResultVO != null) {
                                    awardType = taskConfigResultVO.optString("awardType", awardType);
                                }
                                // 能量统计
                                if ("能量".equals(awardType) || "ENERGY".equals(awardType)) {
                                    Log.forest("森林乐园🎖️领取[" + title + "]奖励[" + incAwardCount + "g能量]");
                                    Statistics.addData(Statistics.DataType.COLLECTED, incAwardCount);
                                } else {
                                    Log.forest("森林乐园🎖️领取[" + title + "]奖励[" + awardType + "*" + incAwardCount + "]");
                                }
                            }
                        }
                        // 领奖后本轮不再碰这个任务：否则会立刻落到下面的 TODO 分支，
                        // 用下一档的 label 提前发 finishTask——服务端此时还没切档，必然失败，
                        // 还会把下一档要用的 attempt:: 当日标记打脏，整档当天被「今日已试」挡死。
                        continue;
                    }
                    if (TaskStatus.TODO.name().equals(taskStatus) || rightsTimes < rightsTimesLimit) {
                        //黑名单任务跳过
                        if (AntForestVitalityTaskList.getValue().contains(blackTaskKey(title))) {
                            // 同上：黑名单任务先交给链接/小游戏执行器试一次
                            try {
                                com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                                        new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask("AntForestVitalityTaskList", title,
                                                "", "", taskStatus)
                                                .bizKey(taskType)
                                                .rights(rightsTimes, rightsTimesLimit)
                                                .taskSceneCode(sceneCode));
                            } catch (Throwable t) {
                                Log.printStackTrace("活力值黑名单任务交执行器失败", t);
                            }
                            continue;
                        }
                        // 底线：交易/支付/充值类一律不申报、一次即永久拉黑，绝不伪造。
                        // 必须同时查 groupId：充值类的 taskType 常无关键词，判据在 groupId（cz=充值）
                        if (TaskAlternative.isTransactionTask(taskType)
                                || TaskAlternative.isTransactionTask(groupId)
                                || TaskAlternative.isTransactionTask(sceneCode)) {
                            if (attempted.add(blackTaskKey(title))) {
                                MessageUtil.MarkTaskBlackListPermanent("AntForestV2", "AntForestVitalityTaskList",
                                        "森林乐园限定任务", blackTaskKey(title));
                                Log.forest("森林乐园⏭️交易/履约类[" + title + "]#不申报，已永久拉黑");
                            }
                            continue;
                        }
                        // 开箱类任务（如"开10个乐园宝箱"）的完成条件是服务端累计开箱计数，由 doforestgame()
                        // 统一开箱（本方法之前已跑、用尽当天额度）；这里若再开必然读到 0 箱子、每轮重拉都刷
                        // "暂无可开宝箱"。未达满额时直接交给次日累计与上方 Finished 分支领奖即可。
                        if (isUnwrapAction(bizInfo.optString("actionType", ""))) {
                            continue;
                        }
                        // 标题带档位的（多阶段任务推进到下一档）与纯标题分开：定位键必须带档位，
                        // 否则第一档打上的当日标记会把后续档位全挡下、任务停在第一档。
                        // 单次任务保持原 key，语义不变。
                        String label = TaskStatus.FINISHED.name().equals(taskStatus)
                                ? title + "(" + (rightsTimes + 1) + "/" + rightsTimesLimit + ")" : title;
                        String policyKey = "forest::optionalplay::" + sceneCode + "/" + taskType
                                + (rightsTimesLimit > 1 ? "#" + rightsTimes : "");
                        // 走统一策略：400000040 时由 TaskAttemptPolicy 代为 doFarmTask 伪申报；
                        // 打满判据（rightsTimes 达上限）只打当日标记、不进黑名单（额度每日重置）
                        TaskAttemptPolicy.Site playSite = new TaskAttemptPolicy.Site(
                                "AntForestVitalityTaskList", "森林乐园限定任务",
                                taskType, sceneCode, TaskAlternative.DEFAULT_VERSION, null,
                                (k) -> probeOptionalPlayStatus(sceneCode, taskType),
                                (k) -> probeOptionalPlayExhausted(sceneCode, taskType),
                                false)
                                .withScene("ANTFOREST");
                        if (rightsTimesLimit > 1 && rightsTimes + 1 < rightsTimesLimit) {
                            // 多档里程碑的中间档（这次做完还有余量）：列表要打满才变完成，
                            // 列表复核会把它误判"未完成"，进而挡住后续档位（实测会卡在第一档），
                            // 故中间档以响应为准；末档仍走列表复核
                            playSite = playSite.withTrustResponse();
                        }
                        Outcome outcome = TaskAttemptPolicy.handle(
                                policyKey, label, null,
                                () -> attemptFinishTask(sceneCode, taskType, label), Log::forest,
                                playSite);
                        // 只有真正推进了才算"本轮有新动作"：被当日标记挡下（已试过）、临时故障（RETRY）
                        // 与做不了（UNABLE）都不该让外层重拉列表空转（与庄园一致）
                        if (outcome == Outcome.DONE || outcome == Outcome.TRIGGERED) {
                            progressed = true;
                        }
                    }
                }
                if (!progressed) {
                    break;
                }
                // 服务端状态推进有延迟，留出落态时间再重拉，否则下一轮读到的还是旧状态
                TimeUtil.sleep(1500);
            }
        } catch (Throwable th) {
            Log.i(TAG, "queryOptionalPlay err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /**
     * 乐园限定任务的轮次上限：把所有任务的阶段数累加，再多给 6 轮余量。
     *
     * <p>为什么必须按实际阶段数算：多阶段任务（如「玩一玩我的花园世界」6 档）每轮只推进一档，
     * 上限写死会导致跑不完，用户必须反复重开 App 才能一档一档领完。
     *
     * <p>下限 {@value #OPTIONAL_PLAY_ROUND_MIN} 给足阶段数，上限 {@value #OPTIONAL_PLAY_ROUND_MAX}
     * 防任务列表异常时长时间空转。
     */
    private int optionalPlayRoundLimit(JSONArray taskList) {
        int total = 0;
        for (int i = 0; i < taskList.length(); i++) {
            JSONObject task = taskList.optJSONObject(i);
            if (task == null) {
                continue;
            }
            int limit = task.optInt("rightsTimesLimit", 1);
            total += Math.max(limit, 1);
        }
        return Math.min(Math.max(total + 6, OPTIONAL_PLAY_ROUND_MIN), OPTIONAL_PLAY_ROUND_MAX);
    }

    /**
     * 乐园限定任务状态探针：重拉 {@code queryOptionalPlay} 列表（**该任务的归属列表**），
     * 按 sceneCode+taskType 匹配该任务当前状态。
     * <p>不能借用活力值任务的探针（{@code listTaskopengreen}）——乐园任务不在那个列表里，
     * 会恒匹配不到而被当成 {@code GONE}（已消失=已完成），把"做不了"误判成"已完成"。
     */
    private static TaskAttemptPolicy.ProbeResult probeOptionalPlayStatus(String sceneCode, String taskType) {
        // 任务数组嵌在 taskTriggerPlayInfo 内层
        return TaskAttemptPolicy.probeByNestedList(TAG, AntForestRpcCall::queryOptionalPlay,
                jo -> MessageUtil.checkSuccess(TAG, jo),
                jo -> {
                    JSONObject playInfo = jo.optJSONObject("taskTriggerPlayInfo");
                    return playInfo == null ? null : playInfo.optJSONArray("taskList");
                },
                task -> taskType.equals(task.optString("taskType")) && sceneCode.equals(task.optString("sceneCode"))
                        ? task.optString("taskStatus") : null);
    }

    /** 打满判据：重拉乐园限定任务列表，读该任务的已做次数是否达上限（达上限只打当日标记、不进黑名单）。 */
    private static boolean probeOptionalPlayExhausted(String sceneCode, String taskType) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryOptionalPlay());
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
            Log.i(TAG, "probeOptionalPlayExhausted err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /** 开箱类动作（累计开箱 N 个）：完成条件在服务端的开箱计数上，只能真开箱，申报无效 */
    private static boolean isUnwrapAction(String actionType) {
        return "ACC_UNWRAP".equals(actionType) || "UNWRAP".equals(actionType);
    }

    /**
     * 黑名单键：剥掉标题末尾的 "(n/N)" 次数后缀。
     * <p>多阶段任务在上报时标题会被拼上 "(2/10)"，而运行时的黑名单检查用的是纯标题；
     * 不处理会导致写进黑名单的键永远匹配不上、拉黑失效。
     */
    private static String blackTaskKey(String taskTitle) {
        return taskTitle == null ? null : taskTitle.replaceAll("\\(\\d+/\\d+\\)$", "");
    }

    private void continuousUseCardOptions() {
        //双击卡
        continuousUseAndExchangeCard("doubleClick", "SK20240805004754");
        //收能量倍卡
        continuousUseAndExchangeCard("robExpandCard", "");
        //保护罩
        continuousUseAndExchangeCard("shield", "CR20230516000370");
        //隐身卡
        continuousUseAndExchangeCard("stealthCard", "SK20230521000206");
        //炸弹卡
        //continuousUseAndExchangeCard("energyBombCard", "SK20250219006517");
    }

    private void continuousUseAndExchangeCard(String propGroupType, String exchangeProp) {
        try {
            if (continuousUseCardOptions.getValue().contains(propGroupType)) {
                long continuousUseCardSecond = continuousUseCardCheak(propGroupType);
                // 未使用/已过期（==0）需新开；shield 且在用且剩余<阈值（>0）需续用延长；
                // 其余（-1 充足，或非保护罩在用中）不处理——避免生效中重复消耗多张卡片
                if (continuousUseCardSecond == 0
                        || ("shield".equals(propGroupType) && continuousUseCardSecond > 0)) {
                    TimeUtil.sleep(500);
                    JSONObject rightCard = chooseContinuousLIMITTIMECard(propGroupType);
                    if (rightCard == null) {
                        if (exchangeProp != null) {
                            exchangeBenefit(exchangeProp);
                            TimeUtil.sleep(500);
                        }
                        rightCard = chooseContinuousLIMITTIMECard(propGroupType);
                        if (rightCard == null) {
                            return;
                        }
                    }
                    int holdsNum = rightCard.optInt("holdsNum");
                    if (holdsNum == 0) {
                        return;
                    }
                    int loopCount = 0; // 循环次数计数
                    final int MAX_LOOP = 10; // 最大循环次数，避免死循环
                    do {
                        rightCard = chooseContinuousLIMITTIMECard(propGroupType);
                        if (rightCard == null) {
                            return;
                        }
                        holdsNum = rightCard.optInt("holdsNum");
                        if (holdsNum == 0) {
                            return;
                        }
                        if (!rightCard.has("propIdList")) {
                            return;
                        }
                        JSONArray propIdList = rightCard.optJSONArray("propIdList");
                        if (propIdList.length() == 0) {
                            return;
                        }
                        String propId = propIdList.optString(0);
                        String propType = rightCard.optString("propType");
                        // propConfigVO 缺失只影响道具名
                        JSONObject rightCardConfig = rightCard.optJSONObject("propConfigVO");
                        String propName = rightCardConfig == null ? "" : rightCardConfig.optString("propName", "");
                        JSONObject joResult;
                        switch (propGroupType) {
                            case "doubleClick":
                            case "shield":
                            case "robExpandCard":
                                if (continuousUseCardSecond > 0) {
                                    joResult = new JSONObject(AntForestRpcCall.consumeProp(propGroupType, propId, propType, true));
                                } else {
                                    joResult = new JSONObject(AntForestRpcCall.consumeProp(propGroupType, propId, propType, false));
                                }
                                holdsNum--;
                                TimeUtil.sleep(500);
                                if (MessageUtil.checkResultCode(TAG, joResult)) {
                                    Log.forest("使用道具🎭[" + propName + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                }
                                break;

                            case "stealthCard":
                                joResult = new JSONObject(AntForestRpcCall.consumeProp(propGroupType, propId, propType));
                                holdsNum--;
                                TimeUtil.sleep(1000);
                                if (MessageUtil.checkResultCode(TAG, joResult)) {
                                    Log.forest("使用道具🎭[" + propName + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                }
                                break;
                            /*case "energyBombCard":
                                joResult = new JSONObject(AntForestRpcCall.consumeProp(propGroupType, propId, propType,false));
                                holdsNum--;
                                TimeUtil.sleep(1000);
                                if (MessageUtil.checkResultCode(TAG, joResult)) {
                                    Log.forest("使用道具🎭[" + propName + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                }
                                break;*/
                        }
                        continuousUseCardSecond = continuousUseCardCheak(propGroupType);
                        if (continuousUseCardSecond < 0) {
                            return;
                        }
                        TimeUtil.sleep(500);
                    } while (holdsNum > 0 && ++loopCount < MAX_LOOP);
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "continuousUseAndExchangeCard err:");
            Log.printStackTrace(TAG, th);
        }
    }

    //判断是否可以使用道具卡片
    //返回值-1为不可用，0为可用，大于0为剩余时间
    private long continuousUseCardCheak(String propGroupType) {
        try {
            JSONObject joMiscHomes = new JSONObject(AntForestRpcCall.queryMiscInfo());
            if (!MessageUtil.checkResultCode(TAG, joMiscHomes)) {
                return -1;
            }
            if (!joMiscHomes.has("combineHandlerVOMap")) {
                return -1;
            }
            long now = System.currentTimeMillis();
            // 这两层原来也是 getJSONObject，改成 opt 后必须补判空，否则 NPE
            JSONObject combineHandlerVOMap = joMiscHomes.optJSONObject("combineHandlerVOMap");
            if (combineHandlerVOMap == null || !combineHandlerVOMap.has("usingProp")) {
                // 当前没有任何道具在使用：保护罩要能从头用一张，其余道具维持原行为（不可用）
                return canStartWhenNotInUse(propGroupType) ? shieldFallback(now) : -1;
            }
            JSONObject usingProp = combineHandlerVOMap.optJSONObject("usingProp");
            if (usingProp == null || !usingProp.has("userPropVOS")) {
                return canStartWhenNotInUse(propGroupType) ? shieldFallback(now) : -1;
            }
            JSONArray userPropVOS = usingProp.optJSONArray("userPropVOS");
            if (userPropVOS == null) {
                return canStartWhenNotInUse(propGroupType) ? shieldFallback(now) : 0;
            }
            for (int i = 0; i < userPropVOS.length(); i++) {
                JSONObject userPropVO = userPropVOS.optJSONObject(i);
                if (userPropVO == null) {
                    continue;
                }
                String propGroup = userPropVO.optString("propGroup");
                if (propGroup.equals(propGroupType)) {
                    long endTime = userPropVO.optLong("endTime");
                    long duringTime = endTime - now;
                    if (duringTime < 0) {
                        // 用过的道具已过期（接口里仍留着这条记录）：保护罩应重新启用一张
                        return canStartWhenNotInUse(propGroupType) ? 0 : -1;
                    }
                    switch (propGroupType) {
                        case "doubleClick":
                            if (duringTime / (1000 * 60) < 60 * 24 * 31) {
                                return duringTime;
                            } else {
                                return -1;
                            }
                        case "robExpandCard":
                            if (duringTime / (1000 * 60) < 60 * 24 * 30) {
                                return duringTime;
                            } else {
                                return -1;
                            }
                        case "stealthCard":
                            return -1;
                        case "shield":
                            if (duringTime / (1000 * 60) < 60 * continuousUseShieldHour.getValue()) {
                                return duringTime;
                            } else {
                                return -1;
                            }
                        /*case "energyBombCard":
                            if (duringTime / (1000 * 60) < 3*60 * 24) {
                                Log.forest("duringTime");
                                return duringTime;
                            }
                            else {
                                return -1;
                            }*/

                    }
                }
            }
            // usingProp 列表不含该道具（保护罩不在其中），改按主页真实到期时间判断
            return canStartWhenNotInUse(propGroupType) ? shieldFallback(now) : 0;
        } catch (Throwable th) {
            Log.i(TAG, "useDoubleCard err:");
            Log.printStackTrace(TAG, th);
        }
        return -1;
    }

    /**
     * 该道具类型「当前没在使用（接口没出现/已过期）」时是否应再启用一张新的。
     * <p>只有保护罩需要：过期后必须再动一张，否则等于没保护。其余道具维持原行为
     * （双击卡/倍率卡按阈值接续，改动会额外消耗道具）。
     */
    private static boolean canStartWhenNotInUse(String propGroupType) {
        return "shield".equals(propGroupType);
    }

    /**
     * 保护罩在道具接口里查不到时的兜底：按个人主页的到期时间判断是否续用
     * （返回值同 {@link #continuousUseCardCheak}：-1 不可用 / 0 无保护可用 / >0 剩余毫秒）。
     */
    private long shieldFallback(long now) {
        long duringTime = queryShieldEndTime() - now;
        if (duringTime <= 0) {
            return 0;
        }
        return duringTime / (1000 * 60) < 60 * continuousUseShieldHour.getValue() ? duringTime : -1;
    }

    /**
     * 保护罩的真实到期时间（毫秒），未在保护中返回 0。
     * <p>{@code queryMiscInfo} 的 usingProp 不含 shield，只能从个人主页的在用道具取。
     */
    private long queryShieldEndTime() {
        try {
            JSONObject joHomePage = querySelfHome();
            if (joHomePage == null) {
                return 0;
            }
            JSONArray ja = joHomePage.optJSONArray("loginUserUsingPropNew");
            if (ja == null || ja.length() == 0) {
                ja = joHomePage.optJSONArray("usingUserPropsNew");
            }
            if (ja == null) {
                return 0;
            }
            long endTime = 0;
            for (int i = 0; i < ja.length(); i++) {
                JSONObject prop = ja.optJSONObject(i);
                if (prop != null && "shield".equals(prop.optString("propGroup"))) {
                    endTime = Math.max(endTime, prop.optLong("endTime"));
                }
            }
            return endTime;
        } catch (Throwable th) {
            Log.i(TAG, "queryShieldEndTime err:");
            Log.printStackTrace(TAG, th);
        }
        return 0;
    }

    private String useRobExpandCardFactor() {
        try {
            JSONObject joMiscHomes = new JSONObject(AntForestRpcCall.queryMiscInfo());
            System.out.println(joMiscHomes);
            if (!MessageUtil.checkResultCode(TAG, joMiscHomes)) {
                return null;
            }
            if (!joMiscHomes.has("combineHandlerVOMap")) {
                return null;
            }
            long now = System.currentTimeMillis();
            // 同上：两层 opt 后都要判空
            JSONObject combineHandlerVOMap = joMiscHomes.optJSONObject("combineHandlerVOMap");
            if (combineHandlerVOMap == null || !combineHandlerVOMap.has("usingProp")) {
                return null;
            }
            JSONObject usingProp = combineHandlerVOMap.optJSONObject("usingProp");
            if (usingProp == null || !usingProp.has("userPropVOS")) {
                return null;
            }
            JSONArray userPropVOS = usingProp.optJSONArray("userPropVOS");
            if (userPropVOS == null) {
                return "";
            }
            for (int i = 0; i < userPropVOS.length(); i++) {
                JSONObject userPropVO = userPropVOS.optJSONObject(i);
                if (userPropVO == null) {
                    continue;
                }
                String propGroup = userPropVO.optString("propGroup");
                if (propGroup.equals("robExpandCard")) {
                    if (!userPropVO.has("detail")) {
                        return null;
                    }
                    return userPropVO.optJSONObject("detail").optString("factor");
                }
            }
            return null;
        } catch (Throwable th) {
            Log.i(TAG, "UserobExpandCardFactor err:");
            Log.printStackTrace(TAG, th);
        }
        return null;
    }


    //选出可以使用的限时道具卡片
    private JSONObject chooseContinuousLIMITTIMECard(String propGroupType) {
        try {
            JSONArray forestPropVOList = getForestPropVOList();
            JSONObject rightCard = null;
            String useFactor = useRobExpandCardFactor();
            for (int i = 0; i < forestPropVOList.length(); i++) {
                JSONObject forestBagProp = forestPropVOList.optJSONObject(i);
                if (forestBagProp == null) {
                    continue;
                }
                String propGroup = forestBagProp.optString("propGroup");
                if (forestBagProp.has("recentExpireTime") && propGroup.equals(propGroupType)) {
                    switch (propGroup) {
                        case "stealthCard":
                        case "shield":
                        case "doubleClick":
                            //case "energyBombCard":
                            if (rightCard != null) {
                                long recentExpireTimerightCard = rightCard.optLong("recentExpireTime");
                                long recentExpireTimeforestBagProp = forestBagProp.optLong("recentExpireTime");
                                if (recentExpireTimerightCard > recentExpireTimeforestBagProp) {
                                    rightCard = forestBagProp;
                                }
                            } else {
                                rightCard = forestBagProp;
                            }
                            break;
                        case "robExpandCard":
                            //有在用倍卡，选择同倍率快到期卡
                            if (useFactor != null) {
                                String factorforestBagProp = forestBagProp.optJSONObject("propConfigVO").optJSONObject("detail").optString("factor");
                                if (factorforestBagProp.equals(useFactor)) {
                                    if (rightCard != null) {
                                        String factorrightCard = rightCard.optJSONObject("propConfigVO").optJSONObject("detail").optString("factor");
                                        long recentExpireTimerightCard = rightCard.optLong("recentExpireTime");
                                        long recentExpireTimeforestBagProp = forestBagProp.optLong("recentExpireTime");
                                        if (Float.parseFloat(factorrightCard) == Float.parseFloat(factorforestBagProp)) {
                                            if (recentExpireTimerightCard > recentExpireTimeforestBagProp) {
                                                rightCard = forestBagProp;
                                            }
                                        }
                                    } else {
                                        rightCard = forestBagProp;
                                    }
                                }
                            }
                            //没有在用倍卡，选择最高倍率卡
                            else {
                                if (rightCard != null) {
                                    String factorrightCard = rightCard.optJSONObject("propConfigVO").optJSONObject("detail").optString("factor");
                                    String factorforestBagProp = forestBagProp.optJSONObject("propConfigVO").optJSONObject("detail").optString("factor");
                                    if (Float.parseFloat(factorrightCard) < Float.parseFloat(factorforestBagProp)) {
                                        rightCard = forestBagProp;
                                    }
                                } else {
                                    rightCard = forestBagProp;
                                }
                            }
                            /*

                            String factorrightCard = rightCard.optJSONObject("propConfigVO").optJSONObject("detail").optString("factor");
                            String factorforestBagProp = forestBagProp.optJSONObject("propConfigVO").optJSONObject("detail").optString("factor");
                            long recentExpireTimerightCard = rightCard.optLong("recentExpireTime");
                            long recentExpireTimeforestBagProp = forestBagProp.optLong("recentExpireTime");
                            Log.forest("factorrightCard:"+factorrightCard);
                            Log.forest("factorforestBagProp:"+factorforestBagProp);
                            Log.forest("recentExpireTimerightCard:"+recentExpireTimerightCard);
                            Log.forest("recentExpireTimeforestBagProp:"+recentExpireTimeforestBagProp);
                            //有在用倍卡，选择同倍率快到期卡
                            if (useFactor != null) {
                                if (Float.parseFloat(factorrightCard) == Float.parseFloat(factorforestBagProp)) {
                                    if (recentExpireTimerightCard > recentExpireTimeforestBagProp) {
                                        rightCard = forestBagProp;
                                    }
                                }
                            }
                            //没有在用倍卡，选择最高倍率卡
                            else {
                                if (rightCard != null) {
                                    if (Float.parseFloat(factorrightCard) < Float.parseFloat(factorforestBagProp)) {
                                        rightCard = forestBagProp;
                                    }
                                } else {
                                    rightCard = forestBagProp;
                                }
                            }*/
                    }
                }
            }
            return rightCard;
        } catch (Throwable th) {
            Log.i(TAG, "useDoubleCard err:");
            Log.printStackTrace(TAG, th);
        }
        return null;
    }

    private void usePropBeforeCollectEnergy(String userId) {
        if (Objects.equals(selfId, userId)) {
            return;
        }
        if (needDoubleClick()) {
            synchronized (usePropLockObj) {
                if (needDoubleClick()) {
                    useDoubleCard(getForestPropVOList());
                }
            }
        }
    }

    private Boolean needDoubleClick() {
        if (doubleClickType.getValue() == UsePropType.CLOSE) {
            return false;
        }
        Long doubleClickEndTime = usingProps.get(PropGroup.doubleClick.name());
        if (doubleClickEndTime == null) {
            return true;
        }
        return doubleClickEndTime < System.currentTimeMillis();
    }

    private void useDoubleCard(JSONArray forestPropVOList) {
        try {
            if (hasDoubleCardTime() && Status.canDoubleToday()) {
                // 背包查找 能量双击卡
                JSONObject jo = null;
                List<JSONObject> list = getPropGroup(forestPropVOList, PropGroup.doubleClick.name());
                if (!list.isEmpty()) {
                    jo = list.get(0);
                }
                if (jo == null || !jo.has("recentExpireTime")) {
                    if (doubleCardConstant.getValue()) {
                        // 商店兑换 限时能量双击卡
                        if (exchangeBenefit("SK20240805004754")) {
                            jo = getForestPropVO(getForestPropVOList(), "ENERGY_DOUBLE_CLICK_31DAYS");
                        } else if (exchangeBenefit("CR20230516000363")) {
                            jo = getForestPropVO(getForestPropVOList(), "LIMIT_TIME_ENERGY_DOUBLE_CLICK");
                        }
                    }
                }
                if (jo == null) {
                    return;
                }
                if (!jo.has("recentExpireTime") && doubleClickType.getValue() == UsePropType.ONLY_LIMIT_TIME) {
                    return;
                }
                // 使用能量双击卡
                if (consumeProp(jo)) {
                    // 使用成功但缺 propConfigVO 时按 0 时长记，避免 NPE 打断后续道具
                    JSONObject usedPropConfig = jo.optJSONObject("propConfigVO");
                    Long endTime = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(usedPropConfig == null ? 0L : usedPropConfig.optLong("durationTime", 0L));
                    usingProps.put(PropGroup.doubleClick.name(), endTime);
                    Status.DoubleToday();
                } else {
                    updateUsingPropsEndTime();
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "useDoubleCard err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private boolean hasDoubleCardTime() {
        long currentTimeMillis = System.currentTimeMillis();
        return TimeUtil.checkInTimeRange(currentTimeMillis, doubleCardTime.getValue());
    }

    /* 赠送道具 */
    private void giveProp() {
        Set<String> set = whoYouWantToGiveTo.getValue();
        if (set.isEmpty()) {
            return;
        }
        for (String userId : set) {
            if (UserIdMap.getCurrentUid() == null || Objects.equals(UserIdMap.getCurrentUid(), userId)) {
                continue;
            }
            giveProp(userId);
            break;
        }
    }

    private void giveProp(String targetUserId) {
        try {
            do {
                try {
                    JSONObject jo = new JSONObject(AntForestRpcCall.queryPropList(true));
                    if (!MessageUtil.checkResultCode(TAG, jo)) {
                        return;
                    }
                    JSONArray forestPropVOList = jo.optJSONArray("forestPropVOList");
                    if (forestPropVOList != null && forestPropVOList.length() > 0) {
                        jo = forestPropVOList.optJSONObject(0);
                        if (jo == null) {
                            break;
                        }
                        // 赠送参数三层裸取：缺任一层都会抛异常，被外层 catch 后赠送静默失败
                        JSONObject giveConfigVO = jo.optJSONObject("giveConfigVO");
                        String giveConfigId = giveConfigVO == null ? "" : giveConfigVO.optString("giveConfigId", "");
                        int holdsNum = jo.optInt("holdsNum", 0);
                        JSONObject givePropConfig = jo.optJSONObject("propConfigVO");
                        String propName = givePropConfig == null ? "" : givePropConfig.optString("propName", "");
                        JSONArray givePropIdList = jo.optJSONArray("propIdList");
                        String propId = givePropIdList == null || givePropIdList.length() == 0 ? "" : givePropIdList.optString(0, "");
                        if (giveConfigId.isEmpty() || propId.isEmpty()) {
                            Log.record("赠送道具 跳过[" + UserIdMap.getMaskName(targetUserId) + "]#缺少字段 giveConfigId/propId");
                            break;
                        }
                        jo = new JSONObject(AntForestRpcCall.giveProp(giveConfigId, propId, targetUserId));
                        if (MessageUtil.checkResultCode(TAG, jo)) {
                            Log.forest("赠送道具🎭[" + UserIdMap.getMaskName(targetUserId) + "]#" + propName);
                            if (holdsNum > 1 || forestPropVOList.length() > 1) {
                                continue;
                            }
                        }
                    }
                } finally {
                    TimeUtil.sleep(1500);
                }
                break;
            } while (true);
        } catch (Throwable th) {
            Log.i(TAG, "giveProp err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /**
     * 绿色行动
     */
    private void ecoLife() {
        try {
            JSONObject jo = new JSONObject(EcoLifeRpcCall.queryHomePage());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONObject data = jo.optJSONObject("data");
            if (data == null) {
                return;
            }
            if (!data.optBoolean("openStatus", false)) {
                Log.forest("绿色任务☘未开通");
                jo = new JSONObject(EcoLifeRpcCall.openEcolife());
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    return;
                }
                if (!String.valueOf(true).equals(JsonUtil.getValueByPath(jo, "data.opResult"))) {
                    return;
                }
                Log.forest("绿色任务🍀报告大人，开通成功(～￣▽￣)～可以愉快的玩耍了");
                jo = new JSONObject(EcoLifeRpcCall.queryHomePage());
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    return;
                }
                data = jo.optJSONObject("data");
                if (data == null) {
                    return;
                }
            }
            String dayPoint = data.optString("dayPoint", "");
            JSONArray actionListVO = data.optJSONArray("actionListVO");
            if (actionListVO == null) {
                return;
            }
            if (ecoLifeDish.getValue()) {
                photoGuangPan(dayPoint);
            }
            if (ecoLifeTick.getValue()) {
                ecoLifeTick(actionListVO, dayPoint);
            }
        } catch (Throwable th) {
            Log.i(TAG, "ecoLife err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /* 绿色行动打卡 */

    private void ecoLifeTick(JSONArray actionListVO, String dayPoint) {
        try {
            String source = "source";
            for (int i = 0; i < actionListVO.length(); i++) {
                JSONObject actionVO = actionListVO.optJSONObject(i);
                if (actionVO == null) {
                    continue;
                }
                JSONArray actionItemList = actionVO.optJSONArray("actionItemList");
                if (actionItemList == null) {
                    continue;
                }
                for (int j = 0; j < actionItemList.length(); j++) {
                    JSONObject actionItem = actionItemList.optJSONObject(j);
                    if (actionItem == null) {
                        continue;
                    }
                    if (!actionItem.has("actionId")) {
                        continue;
                    }
                    if (actionItem.optBoolean("actionStatus", false)) {
                        continue;
                    }
                    String actionId = actionItem.optString("actionId", "");
                    String actionName = actionItem.optString("actionName", "");
                    if ("photoguangpan".equals(actionId)) {
                        continue;
                    }
                    // 每次打卡前要浏览 30 多秒，几项下来可能跨进只收能量时间
                    if (TaskCommon.abortLoop()) {
                        return;
                    }
                    // 打卡前先模拟浏览该行为页面
                    browseDelay();
                    JSONObject jo = new JSONObject(EcoLifeRpcCall.tick(actionId, dayPoint, source));
                    if (MessageUtil.checkResultCode(TAG, jo)) {
                        Log.forest("绿色打卡🍀[" + actionName + "]");
                    }
                    TimeUtil.sleep(500);
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "ecoLifeTick err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /**
     * 光盘行动
     */
    private void photoGuangPan(String dayPoint) {
        // if (!TaskCommon.IS_AFTER_6AM) {
        //    return;
        // }
        try {
            String source = "renwuGD";
            // 检查今日任务状态
            JSONObject jo = new JSONObject(EcoLifeRpcCall.queryDish(source, dayPoint));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            // 更新光盘照片
            Map<String, String> dishImage = new HashMap<>();
            JSONObject data = jo.optJSONObject("data");
            if (data != null) {
                String beforeMealsImageUrl = data.optString("beforeMealsImageUrl");
                String afterMealsImageUrl = data.optString("afterMealsImageUrl");
                if (!StringUtil.isEmpty(beforeMealsImageUrl) && !StringUtil.isEmpty(afterMealsImageUrl)) {
                    Pattern pattern = Pattern.compile("img/(.*)/original");
                    Matcher beforeMatcher = pattern.matcher(beforeMealsImageUrl);
                    if (beforeMatcher.find()) {
                        dishImage.put("BEFORE_MEALS", beforeMatcher.group(1));
                    }
                    Matcher afterMatcher = pattern.matcher(afterMealsImageUrl);
                    if (afterMatcher.find()) {
                        dishImage.put("AFTER_MEALS", afterMatcher.group(1));
                    }
                    TokenConfig.saveDishImage(dishImage);
                }
            }
            // data 链式裸取：缺字段直接 NPE，被 catch 后当日打卡静默失败
            JSONObject guangPanData = jo.optJSONObject("data");
            if (guangPanData != null && Objects.equals("SUCCESS", guangPanData.optString("status", ""))) {
                // Log.forest("光盘行动💿今日打卡已完成");
                return;
            }

            dishImage = TokenConfig.getRandomDishImage();
            if (dishImage == null) {
                Log.forest("光盘行动💿请先完成一次光盘打卡");
                return;
            }
            // 上传餐前照片
            jo = new JSONObject(EcoLifeRpcCall.uploadBeforeMealsDishImage(dishImage.get("BEFORE_MEALS"), dayPoint));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            // 上传餐后照片
            jo = new JSONObject(EcoLifeRpcCall.uploadAfterMealsDishImage(dishImage.get("AFTER_MEALS"), dayPoint));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            // 提交
            jo = new JSONObject(EcoLifeRpcCall.tick("photoguangpan", dayPoint, source));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONObject tickData = jo.optJSONObject("data");
            String toastMsg = tickData == null ? "" : tickData.optString("toastMsg", "");
            Toast.show("光盘行动💿打卡完成#" + toastMsg);
            Log.forest("光盘行动💿打卡完成#" + toastMsg + "[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
        } catch (Throwable t) {
            Log.i(TAG, "photoGuangPan err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private int forFriendCollectEnergy(String targetUserId, long bubbleId) {
        int helped = 0;
        try {
            String s = AntForestRpcCall.forFriendCollectEnergy(targetUserId, bubbleId);
            JSONObject jo = new JSONObject(s);
            if ("SUCCESS".equals(jo.optString("resultCode", ""))) {
                JSONArray jaBubbles = jo.optJSONArray("bubbles");
                if (jaBubbles == null) {
                    return 0;
                }
                for (int i = 0; i < jaBubbles.length(); i++) {
                    jo = jaBubbles.optJSONObject(i);
                    if (jo == null) {
                        continue;
                    }
                    helped += jo.optInt("collectedEnergy", 0);
                }
                if (helped > 0) {
                    Log.forest("帮收能量🧺[" + UserIdMap.getMaskName(targetUserId) + "]#" + helped + "g");
                    totalHelpCollected += helped;
                    Statistics.addData(Statistics.DataType.HELPED, helped);
                } else {
                    Log.record("帮[" + UserIdMap.getMaskName(targetUserId) + "]收取失败");
                    Log.i("，UserID：" + targetUserId + "，BubbleId" + bubbleId);
                }
            } else {
                Log.record("[" + UserIdMap.getMaskName(targetUserId) + "]" + jo.optString("resultDesc", ""));
                Log.i(s);
            }
        } catch (Throwable t) {
            Log.i(TAG, "forFriendCollectEnergy err:");
            Log.printStackTrace(TAG, t);
        }
        return helped;
    }

    public static JSONArray getForestPropVOList() {
        JSONArray forestPropVOList = new JSONArray();
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryPropList(false));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                forestPropVOList = jo.optJSONArray("forestPropVOList");
                if (forestPropVOList == null) {
                    return null;
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "getForestPropVOList err:");
            Log.printStackTrace(TAG, th);
        }
        return forestPropVOList;
    }

    /**
     * 取响应包裹层 {@code data.response}，两层任缺一层都返回 null。
     * <p>原先各调用点写的是 {@code jo.getJSONObject("data").getJSONObject("response")}，
     * 服务端少给一层就抛 JSONException，被外层 catch 吞掉后表现为「整轮能量查询/收取静默不做」。
     * 调用方拿到 null 时直接结束本次解析即可。
     */
    /**
     * 把字符串字段当 JSON 解析：空串/非法 JSON 返回 null。
     * <p>原来直接 {@code new JSONObject(taskBaseInfo.getString("bizInfo"))}，
     * 字段缺失时抛 JSONException，会把整个任务列表的遍历打断（M 的改法是逐条跳过）。
     */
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

    private static JSONObject optDataResponse(JSONObject jo) {
        JSONObject data = jo.optJSONObject("data");
        return data == null ? null : data.optJSONObject("response");
    }

    // 获取道具组全部道具
    public static List<JSONObject> getPropGroup(JSONArray forestPropVOList, String propGroup) {
        List<JSONObject> list = new ArrayList<>();
        try {
            for (int i = 0; i < forestPropVOList.length(); i++) {
                JSONObject forestPropVO = forestPropVOList.optJSONObject(i);
                if (forestPropVO == null) {
                    continue;
                }
                if (forestPropVO.optString("propGroup", "").equals(propGroup)) {
                    list.add(forestPropVO);
                }
            }
            Collections.sort(list, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject jsonObject1, JSONObject jsonObject2) {
                        // 比较器里抛异常会让 Collections.sort 直接失败（整轮道具使用中断）
                        JSONObject sortConfig1 = jsonObject1.optJSONObject("propConfigVO");
                        JSONObject sortConfig2 = jsonObject2.optJSONObject("propConfigVO");
                        int durationTime1 = sortConfig1 == null ? 0 : sortConfig1.optInt("durationTime", 0);
                        int durationTime2 = sortConfig2 == null ? 0 : sortConfig2.optInt("durationTime", 0);
                        boolean hasExpireTime1 = jsonObject1.has("recentExpireTime");
                        boolean hasExpireTime2 = jsonObject2.has("recentExpireTime");
                        if (hasExpireTime1 && hasExpireTime2) {
                            long endTime = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(durationTime1);
                            long recentExpireTime = jsonObject2.optLong("recentExpireTime", 0L);
                            if (endTime < recentExpireTime) {
                                return -1;
                            } else {
                                return durationTime2 - durationTime1;
                            }
                        } else if (!hasExpireTime1 && !hasExpireTime2) {
                            return durationTime1 - durationTime2;
                        } else {
                            return hasExpireTime1 ? -1 : 1;
                        }
                }
            });
        } catch (Throwable th) {
            Log.i(TAG, "getPropGroup err:");
            Log.printStackTrace(TAG, th);
        }
        return list;
    }

    /*
     * 查找背包道具
     * prop
     * propGroup, propType, holdsNum, propIdList[], propConfigVO[propName]
     */
    private JSONObject getForestPropVO(JSONArray forestPropVOList, String propType) {
        try {
            for (int i = 0; i < forestPropVOList.length(); i++) {
                JSONObject forestPropVO = forestPropVOList.optJSONObject(i);
                if (forestPropVO == null) {
                    continue;
                }
                if (forestPropVO.optString("propType", "").equals(propType)) {
                    return forestPropVO;
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "getForestPropVO err:");
            Log.printStackTrace(TAG, th);
        }
        return null;
    }

    /*
     * 使用背包道具
     * prop
     * propGroup, propType, holdsNum, propIdList[], propConfigVO[propName]
     */
    public static Boolean consumeProp(JSONObject prop) {
        try {
            // 使用道具
            // propIdList 为空/缺失时 [0] 抛异常，整个「使用道具」直接失败
            JSONArray propIdList = prop.optJSONArray("propIdList");
            String propId = propIdList == null || propIdList.length() == 0 ? "" : propIdList.optString(0, "");
            String propType = prop.optString("propType", "");
            String propGroup = prop.optString("propGroup", "");
            JSONObject propConfigVO = prop.optJSONObject("propConfigVO");
            String propName = propConfigVO == null ? "" : propConfigVO.optString("propName", "");
            if (propId.isEmpty()) {
                Log.record("使用道具 跳过#缺少字段 propIdList");
                return false;
            }
            return consumeProp(propGroup, propId, propType, propName);
        } catch (Throwable th) {
            Log.i(TAG, "consumeProp err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    private static Boolean consumeProp(String propGroup, String propId, String propType, String propName) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.consumeProp(propGroup, propId, propType));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                Log.forest("使用道具🎭[" + propName + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                return true;
            }
        } catch (Throwable th) {
            Log.i(TAG, "consumeProp err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    /** 活力值商店的分类：官方按这 5 个 labelType 分别拉取，少查一个列表就不全 */
    private static final String[] VITALITY_LABEL_TYPES = {"", "SC_ASSETS", "SKIN", "JEWELRY", "OTHER"};

    /** 单分类翻页上限：hasMore 异常一直为真时兜底 */
    private static final int VITALITY_ITEM_MAX_PAGES = 10;

    /** 活力值商店列表拉取失败的当日重试上限：服务端持续失败时避免每轮都重拉（单轮最多 5 分类 × 10 页） */
    private static final int VITALITY_SKU_RETRY_MAX = 3;

    /** 活力值商店列表拉取失败次数的当日计数 key */
    private static final String FLAG_VITALITY_SKU_RETRY = "forest::vitalitySkuListRetry";

    /**
     * 获取活力值商店所有商品信息。
     * <p>原先只查 SC_ASSETS 的第一页 ⇒ 权益列表只有一小部分，想兑换的权益选不到，
     * 兑换时报「活力兑换🎐找不到要兑换的权益！」；改为按官方实测的 5 个 labelType
     * 分别拉取，并用响应里的 hasMore 翻页。
     * <p>当日标记的判断放在方法内部：除了 {@link #vitalityExchangeBenefit()}，
     * 兑换道具等路径也会直接调用它，那些路径同样需要「当日只拉一次」——
     * 否则单轮最多 5 分类 × 10 页的请求会被反复发出。
     *
     * @return 是否真的取到 SKU（取不到时留给下一轮重试）
     */
    private boolean getAllSkuInfo() {
        try {
            // 当日标记只管「今天拉过」；本进程内存里的清单为空（如进程重启）时必须重拉，
            // 否则调用方会把配置里的每个 skuId 都当成失效，整天拉黑
            if (Status.hasFlagToday("forest::vitalitySkuList") && !skuInfo.isEmpty()) {
                // 当日标记只在完整拉取后才落盘，命中即代表清单完整
                skuListComplete = true;
                return true;
            }
            // 失败重试上限：服务端持续失败时避免每轮都重拉（单轮最多 5 分类 × 10 页）
            int retries = Status.getIntFlagToday(FLAG_VITALITY_SKU_RETRY);
            if (retries >= VITALITY_SKU_RETRY_MAX) {
                return false;
            }
            boolean complete = true;
            int got = 0;
            for (String labelType : VITALITY_LABEL_TYPES) {
                int cnt = 0;
                for (int page = 0; page < VITALITY_ITEM_MAX_PAGES; page++) {
                    JSONObject jo = new JSONObject(AntForestRpcCall.itemList(labelType, page * AntForestRpcCall.VITALITY_ITEM_PAGE_SIZE));
                    if (!MessageUtil.checkSuccess(TAG, jo)) {
                        complete = false;
                        break;
                    }
                    JSONArray itemInfoVOList = optItemInfoVOList(jo);
                    if (itemInfoVOList == null || itemInfoVOList.length() == 0) {
                        break;
                    }
                    for (int i = 0; i < itemInfoVOList.length(); i++) {
                        JSONObject spuItem = itemInfoVOList.optJSONObject(i);
                        if (spuItem == null) {
                            continue;
                        }
                        // 只统计真正入表的条数：解析失败不该被当成「拉到了」
                        if (getSkuInfoByItemInfoVO(spuItem)) {
                            cnt++;
                        }
                    }
                    if (!hasMore(jo)) {
                        break;
                    }
                }
                got += cnt;
                Log.i(TAG, "活力值商店列表：[" + (labelType.isEmpty() ? "全部" : labelType) + "]取到" + cnt + "条");
            }
            VitalityBenefitIdMap.save(UserIdMap.getCurrentUid());
            Log.i(TAG, "活力值商店列表：共取" + got + "条，清单共" + VitalityBenefitIdMap.getMap().size() + "条");
            skuListComplete = got > 0 && complete;
            if (got > 0) {
                if (complete) {
                    // 完整拉到才打当日标记：部分分类失败时打标会把残缺清单固化一整天
                    Status.flagToday("forest::vitalitySkuList");
                } else {
                    // 清单残缺：清掉可能残留的旧当日标记，否则下一轮早退分支会把这份残缺清单当成
                    // 「完整」并把缺失的 skuId 整天拉黑
                    Status.clearFlag("forest::vitalitySkuList");
                    // 计入重试次数留待下一轮；达到上限后本方法返回 false，调用方据此不判 skuId 失效
                    accountVitalitySkuRetry();
                }
                return true;
            }
            accountVitalitySkuRetry();
            return false;
        } catch (Throwable th) {
            Log.i(TAG, "getAllSkuInfo err:");
            Log.printStackTrace(TAG, th);
            skuListComplete = false;
            accountVitalitySkuRetry();
            return false;
        }
    }

    /** 活力值商店列表拉取失败计数：达上限后当日不再重拉，避免每轮都重试 */
    private static void accountVitalitySkuRetry() {
        int tries = Status.getIntFlagToday(FLAG_VITALITY_SKU_RETRY) + 1;
        Status.setIntFlagToday(FLAG_VITALITY_SKU_RETRY, tries);
        if (tries >= VITALITY_SKU_RETRY_MAX) {
            Log.i(TAG, "活力值商店列表：连续" + tries + "次未取到，今日不再重试");
        }
    }

    /** 商品列表可能在顶层、也可能在 resData 下（抓包两层都出现过），两层都取 */
    private static JSONArray optItemInfoVOList(JSONObject jo) {
        JSONArray list = jo.optJSONArray("itemInfoVOList");
        if (list == null) {
            JSONObject resData = jo.optJSONObject("resData");
            if (resData != null) {
                list = resData.optJSONArray("itemInfoVOList");
            }
        }
        return list;
    }

    /** hasMore 表示还有下一页，同样两层都取 */
    private static boolean hasMore(JSONObject jo) {
        if (jo.has("hasMore")) {
            return jo.optBoolean("hasMore", false);
        }
        JSONObject resData = jo.optJSONObject("resData");
        return resData != null && resData.optBoolean("hasMore", false);
    }

    private void getSkuInfoBySpuId(String spuId) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.itemDetail(spuId));
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }
            JSONObject spuItemInfoVo = jo.optJSONObject("spuItemInfoVO");
            if (spuItemInfoVo == null) {
                return;
            }
            getSkuInfoByItemInfoVO(spuItemInfoVo);
            VitalityBenefitIdMap.save(UserIdMap.getCurrentUid());
        } catch (Throwable th) {
            Log.i(TAG, "getSkuInfoBySpuId err:");
            Log.printStackTrace(TAG, th);
        }
    }

    /**
     * 单个 SPU 的 SKU 入表；落盘由调用方整批结束后统一 save，避免逐条写文件。
     *
     * @return 是否至少入表一个 SKU——调用方据「成功条数」判是否拉到了清单，
     * 否则解析全失败也会被当成成功、打上当日标记
     */
    private boolean getSkuInfoByItemInfoVO(JSONObject spuItem) {
        try {
            String spuId = spuItem.optString("spuId");
            if (spuId.isEmpty()) {
                return false;
            }
            JSONArray skuModelList = spuItem.optJSONArray("skuModelList");
            if (skuModelList == null || skuModelList.length() == 0) {
                return false;
            }
            int added = 0;
            for (int i = 0; i < skuModelList.length(); i++) {
                JSONObject skuModel = skuModelList.optJSONObject(i);
                if (skuModel == null) {
                    continue;
                }
                String skuId = skuModel.optString("skuId");
                String skuName = skuModel.optString("skuName");
                if (skuId.isEmpty()) {
                    continue;
                }
                if (!skuModel.has("spuId")) {
                    skuModel.put("spuId", spuId);
                }
                skuInfo.put(skuId, skuModel);
                VitalityBenefitIdMap.add(skuId, skuName);
                added++;
            }
            return added > 0;
        } catch (Throwable th) {
            Log.i(TAG, "getSkuInfoByItemInfoVO err:");
            Log.printStackTrace(TAG, th);
            return false;
        }
    }

    /** 清单不可用时的过程日志：每天只提示一次，避免每轮刷屏（不计动作数，也不判 skuId 失效） */
    private static void warnSkuListUnavailableOnce() {
        if (!Status.hasFlagToday("forest::vitalitySkuListWarn")) {
            Log.i(TAG, "活力兑换⏭️商品清单未取到或未取全，本轮跳过（不判定 skuId 失效）");
            Status.flagToday("forest::vitalitySkuListWarn");
        }
    }

    /*
     * 兑换活力值商品
     * sku
     * spuId, skuId, skuName, exchangedCount, price[amount]
     * exchangedCount == 0......
     */
    private Boolean exchangeBenefit(String skuId) {
        // 清单为空、或上次只拉到一部分，都要重拉：残缺清单会漏掉配置里的 skuId
        if (skuInfo.isEmpty() || !skuListComplete) {
            getAllSkuInfo();
        }
        JSONObject sku = skuInfo.get(skuId);
        if (sku == null) {
            // 清单没取到或没取全：无法判定 skuId 是否失效，不能拉黑，
            // 否则配置里的每一项都会被当天判死，整天只刷「找不到要兑换的权益」
            if (skuInfo.isEmpty() || !skuListComplete) {
                warnSkuListUnavailableOnce();
                return false;
            }
            // 清单完整且不含该 skuId：失效 skuId（权益下架/换号/服务端改 ID），
            // 打当日标记当天不再重试；否则每轮都会遍历到它并刷一条日志，既刷屏又拖累后续任务
            if (!Status.hasFlagToday("forest::exchangeSkuMissing::" + skuId)) {
                Log.record("活力兑换🎐找不到要兑换的权益！" + skuId + "#今日不再尝试");
                Status.flagToday("forest::exchangeSkuMissing::" + skuId);
            }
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
                if (ItemStatus.REACH_LIMIT.name().equals(itemStatus) || ItemStatus.NO_ENOUGH_POINT.name().equals(itemStatus) || ItemStatus.NO_ENOUGH_STOCK.name().equals(itemStatus)) {
                    Log.record("活力兑换🎐[" + skuName + "]停止:" + ItemStatus.valueOf(itemStatus).nickName());
                    if (ItemStatus.REACH_LIMIT.name().equals(itemStatus)) {
                        Status.flagToday("forest::exchangeLimit::" + skuId);
                    }
                    return false;
                }
            }
            String spuId = sku.optString("spuId", "");
            if (exchangeBenefit(spuId, skuId, skuName)) {
                return true;
            }
            getSkuInfoBySpuId(spuId);
        } catch (Throwable th) {
            Log.i(TAG, "exchangeBenefit err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    public static Boolean exchangeBenefit(String spuId, String skuId, String skuName) {
        try {
            if (exchangeBenefit(spuId, skuId)) {
                Status.vitalityExchangeBenefitToday(skuId);
                int exchangedCount = Status.getVitalityExchangeBenefitCountToday(skuId);
                Log.forest("活力兑换🎐[" + skuName + "]#第" + exchangedCount + "次");
                return true;
            }
        } catch (Throwable th) {
            Log.i(TAG, "exchangeBenefit err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    private static Boolean exchangeBenefit(String spuId, String skuId) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.exchangeBenefit(spuId, skuId));
            if (jo.has("errorMessage")) {
                String errorMessage = jo.optString("errorMessage");
                //如果出错今天停止兑换
                if (errorMessage.equals("系统繁忙，请稍后再试。")) {
                    Status.flagToday("forest::exchangeLimit::" + skuId);
                }
            }
            return MessageUtil.checkResultCode(TAG, jo);
        } catch (Throwable th) {
            Log.i(TAG, "exchangeBenefit err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    private void teamCooperateWater() {
        // 本次是否由本方法切到组队模式，是则结束前必须切回个人模式
        boolean switchedToTeam = false;
        try {

            int userDailyTarget = Math.min(Math.max(partnerteamWaterNum.getValue(), 10), 5000);
            int todayUsed = Status.getforestHuntHelpToday("FLAG_TEAM_WATER_DAILY_COUNT");
            int userRemainingQuota = userDailyTarget - todayUsed;

            if (userRemainingQuota < 10) {
                Log.record("组队合种今日已达标 (已浇" + todayUsed + "g / 目标" + userDailyTarget + "g)，跳过");
                return;
            }

            // 获取组队合种基础信息
            String homeStr = AntForestRpcCall.queryHomePage();
            JSONObject homeJo = new JSONObject(homeStr);
            if (!MessageUtil.checkResultCode(TAG, homeJo)) {
                Log.record("queryHomePage 返回异常");
                return;
            }

            // 以 teamHomeResult.mainMember 判定当前版本：只有组队主页才把个人数据嵌进合种树页面。
            // teamHomeResult 本身个人版也有（小队挑战配置），teamBaseInfo 在个人版同样会出现
            // （已退出/受邀队伍的残留，teamWater 会以 PARAM_ILLEGAL 拒绝），nextAction 也不可靠
            // （线上部分账号缺失/取值异常），故都不能作为版本判据。
            if (!isTeam(homeJo)) {
                // 连主页基础字段都没有说明是异常响应，此时不要贸然修改账户设置
                if (!homeJo.has("userBaseInfo") && !homeJo.has("nextAction") && !homeJo.has("now")) {
                    Log.record("首页响应异常(无主页字段)，跳过组队合种浇水");
                    return;
                }
                Log.record("当前为个人版，切换至组队版进行组队合种浇水");
                if (!updateUserConfiginTeam(true)) {
                    Log.record("切换到组队模式失败，跳过组队合种浇水");
                    return;
                }
                switchedToTeam = true;
                // 个人版主页既没有 mainMember 也取不到 teamId，必须切到组队版后重新查询
                homeJo = new JSONObject(AntForestRpcCall.queryHomePage());
                if (!isTeam(homeJo)) {
                    Log.record("切换后仍未进入组队版(可能未加入队伍)，跳过组队合种浇水");
                    return;
                }
            }

            JSONObject teamHomeResult = homeJo.optJSONObject("teamHomeResult");
            JSONObject teamBaseInfo = teamHomeResult == null ? null : teamHomeResult.optJSONObject("teamBaseInfo");
            String teamId = teamBaseInfo == null ? "" : teamBaseInfo.optString("teamId", "");
            if (teamId.isEmpty()) {
                Log.record("未获取到组队合种 TeamID");
                return;
            }

            JSONObject userBaseInfo = homeJo.optJSONObject("userBaseInfo");
            int currentEnergy = userBaseInfo == null ? 0 : userBaseInfo.optInt("currentEnergy", 0);
            if (currentEnergy < 10) {
                Log.record("当前能量不足10g(" + currentEnergy + "g)，无法浇水");
                return;
            }

            // 获取服务端限制
            String miscStr = AntForestRpcCall.queryMiscInfo("teamCanWaterCount", teamId);
            JSONObject miscJo = new JSONObject(miscStr);
            if (!MessageUtil.checkResultCode(TAG, miscJo)) {
                Log.record("queryMiscInfo 查询失败");
                return;
            }

            int serverRemaining = miscJo.optJSONObject("combineHandlerVOMap").optJSONObject("teamCanWaterCount").optInt("waterCount", 0);
            Log.record("组队状态检查:目标剩余" + userRemainingQuota + "g|官方剩余" + serverRemaining + "g|背包能量" + currentEnergy + "g");

            if (serverRemaining < 10) {
                Log.record("官方限制今日无可浇水额度，跳过");
                return;
            }

            // 计算最终浇水量
            int finalWaterAmount = Math.min(userRemainingQuota, Math.min(serverRemaining, currentEnergy));
            if (finalWaterAmount < 10) {
                Log.record("计算后浇水量(" + finalWaterAmount + "g)低于最小限制10g，不执行");
                return;
            }

            // 执行浇水。记账原则与真爱合种一致：只有「确定没发出去」才不计当日额度，
            // 其余（响应判定不成、超时、解析异常）一律按已浇记账——否则每次自动运行都会重发一次。
            JSONObject waterJo = null;
            Throwable waterErr = null;
            try {
                waterJo = new JSONObject(AntForestRpcCall.teamWater(teamId, finalWaterAmount));
            } catch (Throwable t) {
                waterErr = t;
            }
            boolean accountWater = true;
            if (waterErr != null) {
                if (ApplicationHook.isOffline()) {
                    // 确定没发出去：不记账，下一轮再试
                    accountWater = false;
                    Log.record("组队合种浇水未发出(离线)，下次运行再试");
                } else {
                    // 超时 / 响应解析异常：请求可能已经到服务端，按已浇记账避免重复
                    Log.i(TAG, "teamWater err:");
                    Log.printStackTrace(TAG, waterErr);
                    Log.record("组队合种浇水结果不明(超时/解析异常)，按已浇记账避免重复");
                }
            } else if (MessageUtil.checkResultCode(TAG, waterJo) || MessageUtil.checkSuccess(TAG, waterJo)) {
                Log.forest("组队合种🚿给合种浇水" + finalWaterAmount + "g#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                Toast.show("组队合种🚿给合种浇水" + finalWaterAmount + "g");
            } else {
                // 判定不成（结构不符 / 今日已浇过 / 额度用尽）：按已浇记账，保留响应原文便于排查
                Log.record("组队合种浇水未确认成功，按已浇记账避免重复：" + waterJo);
            }
            if (accountWater) {
                Status.forestHuntHelpToday("FLAG_TEAM_WATER_DAILY_COUNT", todayUsed + finalWaterAmount, UserIdMap.getCurrentUid());
                Log.record("组队合种今日浇水累计: " + (todayUsed + finalWaterAmount) + "g / " + userDailyTarget + "g");
            }
        } catch (Throwable t) {
            Log.printStackTrace("teamCooperateWater 异常:", t);
        } finally {
            // 任何分支（含异常和提前 return）都要切回个人模式，否则账号会一直停在组队模式影响其它功能
            if (switchedToTeam) {
                if (updateUserConfiginTeam(false)) {
                    Log.record("已返回个人模式");
                } else {
                    Log.record("组队合种浇水后切回个人模式失败，下次运行重试");
                }
            }
        }
    }

    //needReturn:false切回个人模式，true切到组队模式
    private static boolean updateUserConfiginTeam(Boolean needReturn) {
        try {
            String updateStr = AntForestRpcCall.updateUserConfiginTeam(needReturn);
            JSONObject updateJo = new JSONObject(updateStr);
            if (!MessageUtil.checkResultCode(TAG, updateJo)) {
                Log.record("updateUserConfig 返回异常");
                return false;
            } else {
                Log.record("合种浇水切换成功：" + (needReturn ? "切到组队模式" : "切到个人模式"));
                return true;
            }
        } catch (Throwable th) {
            Log.i(TAG, "updateUserConfig err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    /**
     * 是否处于组队版：只有组队主页的 teamHomeResult 下才带 mainMember（个人数据被嵌进合种树页面）。
     * <p>teamHomeResult 本身个人版也有（小队挑战配置），nextAction 同样不可靠（线上部分账号缺失/
     * 取值异常），故二者都不参与判定。
     */
    private static boolean isTeam(JSONObject homeObj) {
        if (homeObj == null) {
            return false;
        }
        JSONObject teamHomeResult = homeObj.optJSONObject("teamHomeResult");
        return teamHomeResult != null && teamHomeResult.optJSONObject("mainMember") != null;
    }

    private static void loveteam(int loveteamWater) {
        if (!Status.hasFlagToday("Forest::loveteamWater")) {
            try {
                JSONObject jo = new JSONObject(AntForestRpcCall.loveteamHome());
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    return;
                }
                if (jo.has("userInfo")) {
                    JSONObject userInfo = jo.optJSONObject("userInfo");
                    if (userInfo == null) {
                        return;
                    }
                    if (userInfo.has("teamId")) {
                        String teamId = userInfo.optString("teamId", "");
                        loveteamWater(teamId, loveteamWater);
                    }
                }
            } catch (Throwable th) {
                Log.i(TAG, "loveteam err:");
                Log.printStackTrace(TAG, th);
            }
        }
    }

    private static void loveteamWater(String loveteamWater, int loveteamWaterNum) {
        // 当日标记「先落再发请求」：这个动作一天只该做一次，不能把标记挂在响应判定上——
        // 响应一旦不被判定为成功（结构不符、或服务端提示今日已浇/额度用尽），标记就落不下去，
        // 每次自动运行都会重发一次浇水请求，表现为"反复浇水"。
        Status.flagToday("Forest::loveteamWater");
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.loveteamWater(loveteamWater, loveteamWaterNum));
            if (MessageUtil.checkSuccess(TAG, jo)) {
                Log.forest("真爱浇水🚿给[" + loveteamWater + "]合种浇水" + loveteamWaterNum + "g#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                Toast.show("真爱浇水🚿给[" + loveteamWater + "]合种浇水" + loveteamWaterNum + "g");
                return;
            }
            // 判定不成（结构不符 / 今日已浇过 / 额度用尽）当日不再重发，保留响应原文便于排查
            Log.record("真爱合种浇水未确认成功，今日不再尝试：" + jo);
        } catch (Throwable th) {
            if (ApplicationHook.isOffline()) {
                // 确定没发出去：撤销标记，下一轮再试
                Status.clearFlag("Forest::loveteamWater");
                Log.record("真爱合种浇水未发出(离线)，下次运行再试");
            } else {
                // 可能已经发出去（超时 / 响应解析异常）：保留标记，避免每轮重浇
                Log.i(TAG, "loveteamWater err:");
                Log.printStackTrace(TAG, th);
            }
        }
    }

    private static boolean updateUserConfigEnergyPvp() {
        try {
            String Str = AntForestRpcCall.queryUserTag();
            JSONObject Jo = new JSONObject(Str);
            if (!MessageUtil.checkResultCode(TAG, Jo)) {
                Log.record("queryUserTag 查询1V1状态返回异常");
                return false;
            }
            if (Jo.has("tagMap")) {
                JSONObject tagMap = Jo.optJSONObject("tagMap");
                if (tagMap == null) {
                    return false;
                }
                if (!tagMap.has("energyPvp")) {
                    Log.record("查询1V1无状态返回[无法参加]若出现标识立马为大人开启");
                    return false;
                }
                String energyPvp = tagMap.optString("energyPvp", "");
                if (energyPvp.equals("Y")) {
                    return true;
                }
            }
            //自动开启挑战
            String updateStr = AntForestRpcCall.updateUserConfigEnergyPvp(true);
            JSONObject updateJo = new JSONObject(updateStr);
            if (!MessageUtil.checkResultCode(TAG, updateJo)) {
                Log.record("updateUserConfigEnergyPvp 返回异常");
            } else {
                //Log.record("1V1能量挑战切换成功：" + (needReturn ? "开启" : "关闭"));
                Log.forest("比赛情况🆚1V1能量挑战成功开启");
                return true;
            }
            return false;
        } catch (Throwable th) {
            Log.i(TAG, "updateUserConfigEnergyPvp err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    private static void queryPvpHomeInfo(boolean recycleQuizEnabled) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryPvpHomeInfo());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (recycleQuizEnabled) {
                answerRecycleQuiz(jo.optJSONObject("quizAdSlotInfo"));
            }
            if (jo.has("currentEnergyPvpBattleRecord")) {
                JSONObject currentEnergyPvpBattleRecord = jo.optJSONObject("currentEnergyPvpBattleRecord");
                if (currentEnergyPvpBattleRecord == null) {
                    return;
                }
                //获取1v1比赛情况
                String attackerDisplayName = currentEnergyPvpBattleRecord.optString("attackerDisplayName");
                int attackerEnergy = currentEnergyPvpBattleRecord.optInt("attackerEnergy");
                int attackerWinCount = currentEnergyPvpBattleRecord.optInt("attackerWinCount");
                String battleType = currentEnergyPvpBattleRecord.optString("battleType");
                String defenderDisplayName = currentEnergyPvpBattleRecord.optString("defenderDisplayName");
                int defenderEnergy = currentEnergyPvpBattleRecord.optInt("defenderEnergy");
                int defenderWinCount = currentEnergyPvpBattleRecord.optInt("defenderWinCount");
                String battleStatus = currentEnergyPvpBattleRecord.optString("battleStatus");
                Log.record("比赛情况🆚" + battleType + "赛" + battleStatus + "[" + attackerDisplayName + "]" + attackerWinCount + "胜(" + attackerEnergy + "g)VS[" + defenderDisplayName + "]" + attackerWinCount + "胜(" + defenderEnergy + "g)");
                //领取奖励
                if (currentEnergyPvpBattleRecord.optBoolean("hasReward")) {
                    jo = new JSONObject(AntForestRpcCall.receivePvpRewards());
                    if (!MessageUtil.checkResultCode(TAG, jo)) {
                        return;
                    }
                    if (jo.has("receivedRewards")) {
                        JSONArray receivedRewards = jo.optJSONArray("receivedRewards");
                        if (receivedRewards == null) {
                            return;
                        }
                        for (int i = 0; i < receivedRewards.length(); i++) {
                            JSONObject reward = receivedRewards.optJSONObject(i);
                            if (reward == null) {
                                continue;
                            }
                            String rewardName = reward.optString("rewardName", "");
                            String rewardType = reward.optString("rewardType", "");
                            if ("energy".equals(rewardType)) {
                                int energy = reward.optInt("energy", 0);
                                Log.forest("领取奖励🎖️1V1[" + rewardName + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                Statistics.addData(Statistics.DataType.COLLECTED, energy);
                            } else {
                                Log.forest("领取奖励🎖️1V1[" + rewardName + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                            }
                        }
                    }

                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "queryPvpHomeInfo err:");
            Log.printStackTrace(TAG, th);
        }

    }

    /** 到最晚不敌时间后，若我方能量仍少于对手且持有换对手卡，则自动换一次对手。 */
    private static void changeDefenderIfNeeded(int latestChangeHour) {
        try {
            if (Calendar.getInstance().get(Calendar.HOUR_OF_DAY) < latestChangeHour) {
                return;
            }
            if (Status.hasFlagToday("Forest::pvpChangeDefender")) {
                return;
            }
            JSONObject home = new JSONObject(AntForestRpcCall.queryPvpHomeInfo());
            if (!MessageUtil.checkResultCode(TAG, home)) {
                return;
            }
            if (!home.optBoolean("hasSwitchDefenderEntry", false)) {
                return;
            }
            JSONObject battleRecord = home.optJSONObject("currentEnergyPvpBattleRecord");
            if (battleRecord == null) {
                return;
            }
            if (!"PROGRESSING".equals(battleRecord.optString("battleStatus", ""))) {
                return;
            }
            String defenderId = battleRecord.optString("defenderId", "");
            int attackerEnergy = battleRecord.optInt("attackerEnergy", 0);
            int defenderEnergy = battleRecord.optInt("defenderEnergy", 0);
            if (defenderId.isEmpty() || attackerEnergy >= defenderEnergy) {
                return;
            }

            String propId = findChangeDefenderPropId();
            if (propId.isEmpty()) {
                return;
            }
            JSONObject consumeJo = new JSONObject(
                    AntForestRpcCall.consumePvpChangeDefenderProp(propId));
            if (!MessageUtil.checkResultCode(TAG, consumeJo)) {
                return;
            }
            Status.flagToday("Forest::pvpChangeDefender");
            Log.forest("1V1换对手🔄我方[" + attackerEnergy + "g]少于对手[" + defenderEnergy
                    + "g]，已使用换对手卡");

            TimeUtil.sleep(3000);
            JSONObject afterHome = new JSONObject(AntForestRpcCall.queryPvpHomeInfo());
            if (!MessageUtil.checkResultCode(TAG, afterHome)) {
                return;
            }
            JSONObject afterBattle = afterHome.optJSONObject("currentEnergyPvpBattleRecord");
            if (afterBattle == null) {
                return;
            }
            String newDefenderId = afterBattle.optString("defenderId", "");
            if (!newDefenderId.isEmpty()) {
                Log.forest("1V1换对手🔄新对手[" + afterBattle.optString("defenderDisplayName", "")
                        + "]" + afterBattle.optInt("defenderEnergy", 0) + "g");
            }
        } catch (Throwable th) {
            Log.i(TAG, "changeDefenderIfNeeded err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private static String findChangeDefenderPropId() {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryPvpChangeDefenderPropList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return "";
            }
            JSONArray propList = jo.optJSONArray("forestPropVOList");
            if (propList == null) {
                return "";
            }
            for (int i = 0; i < propList.length(); i++) {
                JSONObject prop = propList.optJSONObject(i);
                if (prop == null) {
                    continue;
                }
                if (!"pvpChangeDefenderCard".equals(prop.optString("propGroup", ""))) {
                    continue;
                }
                if (prop.optInt("holdsNum", 0) <= 0) {
                    continue;
                }
                JSONArray propIdList = prop.optJSONArray("propIdList");
                if (propIdList == null || propIdList.length() == 0) {
                    continue;
                }
                String propId = propIdList.optString(0, "");
                if (!propId.isEmpty()) {
                    return propId;
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "findChangeDefenderPropId err:");
            Log.printStackTrace(TAG, th);
        }
        return "";
    }

    /** 回收竞猜：仅在有 AI 答题时提交，并记录立即发放的抽奖结果。 */
    private static void answerRecycleQuiz(JSONObject quizAdSlotInfo) {
        if (quizAdSlotInfo == null) {
            return;
        }
        if (!AnswerAI.isAvailable()) {
            Log.i(TAG, "1V1竞猜未配置AI，跳过回收竞猜");
            return;
        }
        try {
            String adSlotId = quizAdSlotInfo.optString("adSlotId", "");
            String adId = quizAdSlotInfo.optString("defaultAdId", "");
            if (adId.isEmpty()) {
                JSONArray adIdList = quizAdSlotInfo.optJSONArray("adIdList");
                if (adIdList != null && adIdList.length() > 0) {
                    adId = adIdList.optString(0, "");
                }
            }
            if (adSlotId.isEmpty() || adId.isEmpty()) {
                return;
            }

            String answeredFlag = "Forest::pvpRecycleQuiz::" + adId;
            if (Status.hasFlagToday(answeredFlag)) {
                return;
            }

            JSONObject jo = new JSONObject(AntForestRpcCall.queryPvpQuizContent(adId, adSlotId));
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }
            JSONObject content = jo.optJSONObject("content");
            if (content == null) {
                return;
            }
            if (content.optBoolean("answered")) {
                Log.record("1V1竞猜今日已作答[" + adId + "]");
                Status.flagToday(answeredFlag);
                return;
            }

            String questionId = content.optString("questionId", "");
            JSONArray answers = content.optJSONArray("answers");
            if (questionId.isEmpty() || answers == null || answers.length() == 0) {
                Log.record("1V1竞猜缺少题目或选项，跳过");
                return;
            }

            List<String> answerIds = new ArrayList<>();
            List<String> answerTexts = new ArrayList<>();
            for (int i = 0; i < answers.length(); i++) {
                JSONObject answer = answers.optJSONObject(i);
                if (answer == null) {
                    continue;
                }
                String answerId = answer.optString("answerId", "");
                if (answerId.isEmpty()) {
                    continue;
                }
                String answerText = answer.optString("text", "");
                if (answerText.isEmpty()) {
                    answerText = answerId;
                }
                answerIds.add(answerId);
                answerTexts.add(answerText);
            }
            if (answerIds.isEmpty()) {
                return;
            }

            int selectedIndex = chooseAnswerIndex(content.optString("questionText", ""), answerTexts);
            if (selectedIndex < 0) {
                Log.i(TAG, "1V1竞猜未配置AI或未匹配到选项，跳过提交");
                return;
            }
            String userAnswer = answerIds.get(selectedIndex);
            String userAnswerText = answerTexts.get(selectedIndex);
            String submitAdId = content.optString("adId", adId);

            TimeUtil.sleep(500);
            JSONObject submitJo = new JSONObject(AntForestRpcCall.submitPvpQuizAnswer(
                    submitAdId, questionId, userAnswer));
            if (!MessageUtil.checkSuccess(TAG, submitJo)) {
                return;
            }
            Status.flagToday(answeredFlag);

            if (submitJo.optBoolean("correct")) {
                Log.forest("1V1竞猜📝回答正确[" + userAnswerText + "]");
            } else {
                JSONObject correctAnswer = submitJo.optJSONObject("correctAnswer");
                String correctText = correctAnswer == null ? "" : correctAnswer.optString("text", "");
                Log.forest("1V1竞猜📝回答错误[" + userAnswerText + "]"
                        + (correctText.isEmpty() ? "" : "，正确答案[" + correctText + "]"));
            }

            String outBizNo = submitJo.optString("outBizNo", "");
            if (!outBizNo.isEmpty()) {
                TimeUtil.sleep(500);
                recordQuizReward(outBizNo);
            }
        } catch (Throwable th) {
            Log.i(TAG, "answerRecycleQuiz err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private static int chooseAnswerIndex(String questionText, List<String> answerTexts) {
        if (!AnswerAI.isAvailable()) {
            return -1;
        }
        String aiAnswer = AnswerAI.getAnswer(questionText, answerTexts);
        return answerTexts.indexOf(aiAnswer);
    }

    /** 竞猜提交后服务端会直接生成抽奖结果，这里查询并记录能量和道具。 */
    private static void recordQuizReward(String outBizNo) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryPvpQuizLotteryResult(outBizNo));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONObject combineHandler = jo.optJSONObject("combineHandlerVOMap");
            JSONObject lotteryResult = combineHandler == null
                    ? null : combineHandler.optJSONObject("queryWelfareLotteryResult");
            JSONArray drawInfoList = lotteryResult == null
                    ? null : lotteryResult.optJSONArray("drawInfoList");
            if (drawInfoList == null) {
                return;
            }
            for (int i = 0; i < drawInfoList.length(); i++) {
                JSONObject prize = drawInfoList.optJSONObject(i);
                if (prize == null) {
                    continue;
                }
                String prizeName = prize.optString("prizeName", "");
                String prizeType = prize.optString("prizeType", "");
                int prizeNum = prize.optInt("prizeNum", 0);
                if (prizeName.isEmpty() || prizeNum <= 0 || "NONE".equals(prizeType)) {
                    continue;
                }
                Log.forest("1V1竞猜🎁领取[" + prizeName + "*" + prizeNum + "]");
                Matcher matcher = Pattern.compile("(\\d+)g能量").matcher(prizeName);
                if (matcher.find()) {
                    Statistics.addData(Statistics.DataType.COLLECTED,
                            Integer.parseInt(matcher.group(1)) * prizeNum);
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "recordQuizReward err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private static void receivePvpRewards() {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.checkRewardqueryMiscInfo());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (jo.has("combineHandlerVOMap")) {
                JSONObject combineHandlerVOMap = jo.optJSONObject("combineHandlerVOMap");
                if (combineHandlerVOMap == null) {
                    return;
                }
                if (combineHandlerVOMap.has("energyPvpInfo")) {
                    JSONObject energyPvpInfo = combineHandlerVOMap.optJSONObject("energyPvpInfo");
                    if (energyPvpInfo == null) {
                        return;
                    }
                    //领取奖励
                    if (energyPvpInfo.optBoolean("hasReward")) {
                        jo = new JSONObject(AntForestRpcCall.receivePvpRewards());
                        if (!MessageUtil.checkResultCode(TAG, jo)) {
                            return;
                        }
                        if (jo.has("receivedRewards")) {
                            JSONArray receivedRewards = jo.optJSONArray("receivedRewards");
                            if (receivedRewards == null) {
                                return;
                            }
                            for (int i = 0; i < receivedRewards.length(); i++) {
                                JSONObject reward = receivedRewards.optJSONObject(i);
                                if (reward == null) {
                                    continue;
                                }
                                String rewardName = reward.optString("rewardName", "");
                                String rewardType = reward.optString("rewardType", "");
                                if ("energy".equals(rewardType)) {
                                    int energy = reward.optInt("energy", 0);
                                    Log.forest("领取奖励🎖️1V1[" + rewardName + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                    Statistics.addData(Statistics.DataType.COLLECTED, energy);
                                } else {
                                    Log.forest("领取奖励🎖️1V1[" + rewardName + "]#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable th) {
            Log.i(TAG, "receivePvpRewards err:");
            Log.printStackTrace(TAG, th);
        }
    }


    private void dress() {
        String dressDetail = dressDetailList.getValue();
        if (dressDetail.isEmpty()) {
            setDressDetail(getDressDetail().toString());
        } else {
            checkDressDetail(dressDetail);
        }
    }

    private JSONObject getDressDetail() {
        JSONObject dressDetail = new JSONObject();
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryHomePage());
            // M 已修：indexDressVO.dressDetailList 链式裸取，缺字段整轮装扮同步失败
            JSONObject indexDressVO = jo.optJSONObject("indexDressVO");
            JSONArray ja = indexDressVO == null ? null : indexDressVO.optJSONArray("dressDetailList");
            for (int i = 0; i < ja.length(); i++) {
                jo = ja.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                String position = jo.optString("position", "");
                String batchType = jo.optString("batchType", "");
                dressDetail.put(position, batchType);
            }
        } catch (Throwable th) {
            Log.i(TAG, "getDressDetail err:");
            Log.printStackTrace(TAG, th);
        }
        return dressDetail;
    }

    private void setDressDetail(String dressDetail) {
        dressDetailList.setValue(dressDetail);
        if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
            Log.forest("装扮保护🔐皮肤保存,Sesame-Wu 将为你持续保护!");
        }
    }

    private void removeDressDetail(String position) {
        JSONObject jo = getDressDetail();
        jo.remove(position);
        setDressDetail(jo.toString());
    }

    private void checkDressDetail(String dressDetail) {
        String[] positions = {"tree__main", "bg__sky_0", "bg__sky_cloud", "bg__ground_a", "bg__ground_b", "bg__ground_c"};
        try {
            boolean isDressExchanged = false;
            JSONObject jo = new JSONObject(dressDetail);
            for (String position : positions) {
                String batchType = "";
                if (jo.has(position)) {
                    batchType = jo.getString(position);
                }
                if (queryUserDressForBackpack(dressMap.get(position), batchType)) {
                    isDressExchanged = true;
                }
            }
            if (isDressExchanged) {
                Log.forest("装扮保护🔐皮肤修改,Sesame-Wu 已为你自动恢复!");
            }
        } catch (Throwable th) {
            Log.i(TAG, "checkDressDetail err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private Boolean queryUserDressForBackpack(String positionType, String batchType) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.listUserDressForBackpack(positionType));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return false;
            }
            JSONArray userHoldDressVOList = jo.optJSONArray("userHoldDressVOList");
            if (userHoldDressVOList == null) {
                return false;
            }
            boolean isTakeOff = false;
            for (int i = 0; i < userHoldDressVOList.length(); i++) {
                jo = userHoldDressVOList.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                if (jo.optInt("remainNum", 1) == 0) {
                    if (batchType.equals(jo.optString("batchType", ""))) {
                        return false;
                    }
                    // posList 缺失/为空时 [0] 抛异常；取不到位置就没法脱，按跳过处理
                    JSONArray posList = jo.optJSONArray("posList");
                    String position = posList == null || posList.length() == 0 ? "" : posList.optString(0, "");
                    isTakeOff = takeOffDress(jo.optString("dressType", ""), position);
                } else if (batchType.equals(jo.optString("batchType", ""))) {
                    return wearDress(jo.optString("dressType", ""));
                }
            }

            if (!batchType.isEmpty()) {
                removeDressDetail(dressMap.get(positionType));
                Log.forest("装扮保护🔐皮肤过期,Sesame-Wu 已为你恢复默认!");
            }
            return isTakeOff;
        } catch (Throwable th) {
            Log.i(TAG, "queryUserDressForBackpack err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    private Boolean wearDress(String dressType) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.wearDress(dressType));
            return MessageUtil.checkResultCode(TAG, jo);
        } catch (Throwable th) {
            Log.i(TAG, "wearDress err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    private Boolean takeOffDress(String dressType, String position) {
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.takeOffDress(dressType, position));
            return MessageUtil.checkResultCode(TAG, jo);
        } catch (Throwable th) {
            Log.i(TAG, "takeOffDress err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    /* ========================= 无纸阅读 ========================= */

    /**
     * 无纸阅读每日完成标记（Status 里的当日标记，跨天自动清空）。
     */
    private static final String FLAG_FOREST_READ_DONE = "Forest::readForest";

    /**
     * 每日换装完成标记（Status 里的当日标记，跨天自动清空）。
     */
    private static final String FLAG_FOREST_DAILY_DRESS = "Forest::dailyDress";

    /** 无纸阅读小程序 appId：授权登录、Referer、x-mass-tappid 都绑定它 */
    private static final String FOREST_READ_APP_ID = "2021003114652763";

    /** 无纸阅读小程序前端版本号：参与拼 Referer 页面地址 */
    private static final String FOREST_READ_VERSION = "0.2.2410251510.53";

    /** 无纸阅读是小程序自有网关，不走支付宝 RPC，只能直连该域名 */
    private static final String FOREST_READ_HOST = "https://m.zhangwenwh.com/api";

    /** 单轮最多连读章节数：只防服务端一直不回满额时把森林线程拖住 */
    private static final int FOREST_READ_MAX_CHAPTERS = 60;

    /** 单章耗时上限：正常一章 1~3 秒，超过说明服务端在拖，继续读只是把模块时间耗在慢请求上 */
    private static final long FOREST_READ_CHAPTER_BUDGET_MS = 15 * 1000L;
    /** 连续多少次慢事件才判定本轮过慢：单次抖动不中断，避免误伤正常轮次 */
    private static final int FOREST_READ_SLOW_EVENT_LIMIT = 5;
    /** 本轮总预算兜底：零散慢请求累积也不至于把一次调度拖成十几分钟 */
    private static final long FOREST_READ_ROUND_BUDGET_MS = 15 * 60 * 1000L;

    /** 单轮最多尝试书籍数：一本书读不出能量时换下一本，避免无限换书 */
    private static final int FOREST_READ_MAX_BOOKS = 3;

    /** 每章上报的阅读秒数区间（秒）：服务端按上报秒数折算绿色能量 */
    private static final int FOREST_READ_REPORT_MIN_SECONDS = 333;

    private static final int FOREST_READ_REPORT_MAX_SECONDS = 1000;

    /** 阅读能量进度查询失败时的兜底总量：仅用于判定"是否已满"，真实值以服务端为准 */
    private static final int FOREST_READ_TOTAL_FALLBACK = 150;

    /** 无纸阅读状态按账号隔离：token 复用，避免每次进入都重新授权 */
    private static final Map<String, ForestReadState> forestReadStateMap = new ConcurrentHashMap<>();

    /**
     * 无纸阅读的进程内状态。token 当日复用；已读书目用于自动换书时跳过。
     */
    private static final class ForestReadState {

        /** 授权登录拿到的 Bearer token */
        private String token = "";

        /** 本次执行累计获得的能量（结束时向森林日志汇总一条） */
        private int totalEnergy = 0;

        /** 单轮已读章节数（用于封顶，防长时间占用线程） */
        private int chapterRounds = 0;

        /** 本轮开始的时刻：用于总预算兜底 */
        long roundStartMs;

        /** 连续慢事件计数（跨书累计，连续多次慢就判定本轮无望，主动让出等下一轮） */
        int consecutiveSlow;

        /** 本轮因响应过慢主动让出：收尾时据此改写文案，也不打今日完成标记 */
        boolean slowYielded;

        /** 本轮已尝试过的书：读不出能量时换下一本 */
        private final Set<String> triedBooks = new HashSet<>();

        /** 历史上已读完的书：换书时跳过，避免重复从头读 */
        private final Set<String> finishedBooks = new HashSet<>();
    }

    /**
     * 无纸阅读：一种绿色行为任务。
     * <p>在"无纸阅读"小程序里读免费电子书，把阅读时长上报给服务端，按秒折算成
     * 森林绿色能量球——收益就是森林里的阅读能量（当日有上限，满额即停）。
     * <p>登录态复用：先用授权码走 /authorization 换 token，token 缓存到进程内，
     * 下次执行先校验再复用，失效才重新授权，避免反复弹授权/加重风控。
     * <p>流程与 AG 的 ForestRead / Sesame-M 的 ReadForestTask 一致：书城选免费书 →
     * 逐章上报阅读时长 + 同步最近阅读 → 回查 /user/forestPro 确认能量是否增加。
     */
    private void runForestRead() {
        ForestReadState state = forestReadState(UserIdMap.getCurrentUid());
        synchronized (state) {
            state.totalEnergy = 0;
            state.chapterRounds = 0;
            state.roundStartMs = System.currentTimeMillis();
            state.consecutiveSlow = 0;
            state.slowYielded = false;
            try {
                if (Status.hasFlagToday(FLAG_FOREST_READ_DONE)) {
                    Log.i(TAG, "无纸阅读今日已完成，跳过");
                    return;
                }
                Log.record("无纸阅读📖开始执行自动阅读任务");
                String token = forestReadLogin(state);
                if (token == null) {
                    forestReadSummary(state, "登录失败");
                    return;
                }
                for (int i = 0; i < FOREST_READ_MAX_BOOKS; i++) {
                    JSONObject book = forestReadSelectFreeBook(token, state);
                    if (book == null) {
                        forestReadSummary(state, "暂无更多未读免费书籍");
                        return;
                    }
                    String bookId = book.optString("book_id");
                    if (StringUtil.isEmpty(bookId)) {
                        forestReadSummary(state, "书目信息异常");
                        return;
                    }
                    String bookName = book.optString("name", bookId);
                    Boolean energyFull = forestReadBook(token, state, bookId, bookName);
                    if (Boolean.TRUE.equals(energyFull)) {
                        // 当日阅读能量已满：落当日标记，今天不再进阅读流程
                        Status.flagToday(FLAG_FOREST_READ_DONE, UserIdMap.getCurrentUid());
                        Log.forest("无纸阅读📖今日能量已满，本次共获得" + state.totalEnergy + "g");
                        return;
                    }
                    if (Boolean.FALSE.equals(energyFull)) {
                        // 区分"真拿不到能量"和"本轮章节封顶"，日志便于排查
                        if (state.slowYielded) {
                            forestReadSummary(state, "服务端响应偏慢，本轮先收工");
                        } else if (state.chapterRounds >= FOREST_READ_MAX_CHAPTERS) {
                            forestReadSummary(state, "本轮已达章节上限，下轮继续");
                        } else {
                            forestReadSummary(state, "当前无法继续获得阅读能量");
                        }
                        return;
                    }
                }
                forestReadSummary(state, "已达单轮换书上限");
            } catch (Throwable t) {
                Log.i(TAG, "runForestRead err:");
                Log.printStackTrace(TAG, t);
                // 异常中断也向森林日志输出本轮累计能量，避免异常轮次森林日志没有记录
                forestReadSummary(state, "异常中断");
            }
        }
    }

    /**
     * 取当前账号的阅读状态（进程内复用 token 与已读书目）。
     */
    private static ForestReadState forestReadState(String userId) {
        String key = StringUtil.isEmpty(userId) ? "default" : userId;
        ForestReadState state = forestReadStateMap.get(key);
        if (state == null) {
            state = new ForestReadState();
            ForestReadState old = forestReadStateMap.putIfAbsent(key, state);
            if (old != null) {
                state = old;
            }
        }
        return state;
    }

    /**
     * 取阅读 token：优先复用缓存（先校验），失效再用授权码重新登录。
     *
     * @return 可用 token；失败返回 null
     */
    private String forestReadLogin(ForestReadState state) {
        try {
            if (!StringUtil.isEmpty(state.token) && forestReadTokenValid(state.token)) {
                Log.record("无纸阅读📖复用登录凭证");
                return state.token;
            }
            // authCode 由支付宝 Oauth2 授权服务签发，失败通常是没在该小程序里授权过
            String authCode = AuthCodeHelper.getAuthCode(FOREST_READ_APP_ID);
            if (StringUtil.isEmpty(authCode)) {
                Log.error("无纸阅读📖授权码为空，请先在支付宝里手动打开一次无纸阅读小程序");
                return null;
            }
            JSONObject body = new JSONObject();
            body.put("auth_code", authCode);
            body.put("app_id", FOREST_READ_APP_ID);
            body.put("cid", "7001");
            String raw = forestReadRequest("POST", "/authorization", body, null,
                    forestReadReferer(null, null));
            JSONObject jo = StringUtil.isEmpty(raw) ? null : new JSONObject(raw);
            if (jo == null || jo.optInt("code") != 2000) {
                Log.error("无纸阅读📖登录失败[" + (jo == null ? "空响应" : jo.optString("msg"))
                        + "]#响应=" + MessageUtil.briefResponse(raw));
                return null;
            }
            JSONObject data = jo.optJSONObject("data");
            String token = data == null ? "" : data.optString("token");
            if (StringUtil.isEmpty(token)) {
                Log.error("无纸阅读📖登录失败，响应缺少 token#响应=" + MessageUtil.briefJson(jo));
                return null;
            }
            state.token = token;
            Log.record("无纸阅读📖授权登录成功");
            return token;
        } catch (Throwable t) {
            Log.i(TAG, "forestReadLogin err:");
            Log.printStackTrace(TAG, t);
            return null;
        }
    }

    /**
     * 校验缓存的 token 是否仍有效：带 token 请求 /authorization，code==2000 视为有效。
     */
    private boolean forestReadTokenValid(String token) {
        try {
            String raw = forestReadRequest("POST", "/authorization", new JSONObject(), token,
                    forestReadReferer(null, null));
            JSONObject jo = StringUtil.isEmpty(raw) ? null : new JSONObject(raw);
            return jo != null && jo.optInt("code") == 2000;
        } catch (Throwable t) {
            Log.i(TAG, "forestReadTokenValid err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    /**
     * 从书城首页 block_resource 里挑一本免费的、没读过也没在本轮试过的书。
     *
     * @return 书对象（含 book_id / name）；没有可读的返回 null
     */
    private JSONObject forestReadSelectFreeBook(String token, ForestReadState state) {
        try {
            String raw = forestReadRequest("GET", "/index/index?type=1", null, token,
                    forestReadReferer(null, null));
            JSONObject jo = StringUtil.isEmpty(raw) ? null : new JSONObject(raw);
            JSONArray dataList = jo == null ? null : jo.optJSONArray("data");
            if (dataList == null) {
                return null;
            }
            for (int i = 0; i < dataList.length(); i++) {
                JSONObject block = dataList.optJSONObject(i);
                JSONArray books = block == null ? null : block.optJSONArray("block_resource");
                if (books == null) {
                    continue;
                }
                for (int j = 0; j < books.length(); j++) {
                    JSONObject book = books.optJSONObject(j);
                    if (book == null) {
                        continue;
                    }
                    String bookId = book.optString("book_id");
                    if (StringUtil.isEmpty(bookId) || !forestReadIsFree(book)) {
                        continue;
                    }
                    if (state.triedBooks.contains(bookId) || state.finishedBooks.contains(bookId)) {
                        continue;
                    }
                    return book;
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "forestReadSelectFreeBook err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }

    /**
     * 免费书判定：价格解析后为 0（服务端用 "0.00" 表示免费）。
     */
    private static boolean forestReadIsFree(JSONObject book) {
        try {
            String price = book.optString("price", "");
            if (StringUtil.isEmpty(price)) {
                return false;
            }
            return new BigDecimal(price.trim()).signum() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 逐章阅读一本书。
     *
     * @return {@link Boolean#TRUE} 当日能量已满；{@link Boolean#FALSE} 继续读也拿不到能量；
     *         null 本书正常读完，可以换下一本
     */
    private Boolean forestReadBook(String token, ForestReadState state, String bookId, String bookName)
            throws Exception {
        JSONObject chapter = forestReadChapterData(token, bookId, "");
        if (chapter == null) {
            state.triedBooks.add(bookId);
            Log.record("无纸阅读📖[" + bookName + "]章节获取失败，换下一本");
            return Boolean.FALSE;
        }
        // 记住上一章的进度值：本章上报后再查一次，差值就是本章产出的能量
        int lastEnergy = -1;
        int noGainCount = 0;
        int noDataCount = 0;
        while (chapter != null) {
            if (System.currentTimeMillis() - state.roundStartMs > FOREST_READ_ROUND_BUDGET_MS) {
                state.slowYielded = true;
                Log.record("无纸阅读📖本轮已超过" + (FOREST_READ_ROUND_BUDGET_MS / 60000) + "分钟，先让出");
                return Boolean.FALSE;
            }
            long chapterStart = System.currentTimeMillis();
            if (state.chapterRounds >= FOREST_READ_MAX_CHAPTERS) {
                Log.record("无纸阅读📖本轮已达章节上限" + FOREST_READ_MAX_CHAPTERS + "，下轮继续");
                return Boolean.FALSE;
            }
            state.chapterRounds++;
            String chapterId = chapter.optString("id");
            String chapterName = chapter.optString("name", "未知");
            String nextId = chapter.optString("next_id");
            if (StringUtil.isEmpty(chapterId)) {
                state.triedBooks.add(bookId);
                return Boolean.FALSE;
            }
            if (lastEnergy < 0) {
                int[] firstProgress = forestReadEnergy(token, bookId, chapterId);
                if (firstProgress == null) {
                    // 初始进度都查不到，无法判定增量，跳过此书
                    state.triedBooks.add(bookId);
                    Log.record("无纸阅读📖[" + bookName + "]初始进度查询失败，跳过此书");
                    return Boolean.FALSE;
                }
                if (firstProgress[0] >= firstProgress[1]) {
                    // 当日阅读能量已经满了，直接收工
                    return Boolean.TRUE;
                }
                lastEnergy = firstProgress[0];
                Log.record("无纸阅读📖[" + bookName + "]当前进度" + firstProgress[0] + "/" + firstProgress[1] + "g");
            }
            // 上报本章阅读时长（秒）：服务端按秒折算绿色能量
            JSONObject reportBody = new JSONObject();
            reportBody.put("book_id", bookId);
            forestReadPutChapterId(reportBody, chapterId);
            reportBody.put("time", RandomUtil.nextInt(FOREST_READ_REPORT_MIN_SECONDS,
                    FOREST_READ_REPORT_MAX_SECONDS));
            String reportRaw = forestReadRequest("POST", "/user/updateWel", reportBody, token,
                    forestReadReferer(bookId, chapterId));
            JSONObject reportJo = StringUtil.isEmpty(reportRaw) ? null : new JSONObject(reportRaw);
            if (reportJo == null || reportJo.optInt("code") != 2000) {
                // 上报被拒时仍继续回查进度：真拿不到能量会由下面的无收益判定收尾
                Log.record("无纸阅读📖[" + bookName + "]本章时长上报未成功，继续回查进度");
            }
            TimeUtil.sleep(500L);
            // 同步"最近阅读"，与真实小程序行为保持一致
            JSONObject recentBody = new JSONObject();
            recentBody.put("book_id", bookId);
            forestReadPutChapterId(recentBody, chapterId);
            recentBody.put("chapter_name", chapterName);
            forestReadRequest("POST", "/book/set_read_recently", recentBody, token,
                    forestReadReferer(bookId, chapterId));
            TimeUtil.sleep(800L);
            int[] chapterProgress = forestReadEnergy(token, bookId, chapterId);
            if (chapterProgress != null) {
                noDataCount = 0;
                int gain = chapterProgress[0] - lastEnergy;
                if (gain > 0) {
                    state.totalEnergy += gain;
                    noGainCount = 0;
                    Log.record("无纸阅读📖[" + bookName + "]" + chapterName + "获得" + gain
                            + "g，进度" + chapterProgress[0] + "/" + chapterProgress[1]);
                } else {
                    noGainCount++;
                    Log.record("无纸阅读📖[" + bookName + "]进度同步" + chapterProgress[0] + "/"
                            + chapterProgress[1] + "，本章无能量增加");
                }
                lastEnergy = chapterProgress[0];
                if (chapterProgress[0] >= chapterProgress[1]) {
                    return Boolean.TRUE;
                }
                if (noGainCount >= 5) {
                    state.triedBooks.add(bookId);
                    Log.record("无纸阅读📖[" + bookName + "]连续5章无能量增加，可能已达上限，换下一本");
                    return Boolean.FALSE;
                }
            } else {
                // 进度查询失败（网络抖动）：保持 lastEnergy 不变、不计无能量次数，继续下一章，
                // 下次查询成功时 gain 会把这章的能量补记回来，避免漏记
                noDataCount++;
                Log.record("无纸阅读📖[" + bookName + "]进度查询失败，继续下一章（能量累计到下次记录）");
                if (noDataCount >= 5) {
                    state.triedBooks.add(bookId);
                    Log.record("无纸阅读📖[" + bookName + "]连续5章进度查询失败，网络异常，换下一本");
                    return Boolean.FALSE;
                }
            }
            if (StringUtil.isEmpty(nextId) || "null".equals(nextId) || "0".equals(nextId)) {
                // 全书读完：记入已读书目，后续换书跳过
                state.finishedBooks.add(bookId);
                Log.record("无纸阅读📖[" + bookName + "]已读完");
                return null;
            }
            chapter = forestReadChapterData(token, bookId, nextId);
            if (chapter == null) {
                state.triedBooks.add(bookId);
                return Boolean.FALSE;
            }
            // 单章耗时正常 1~3 秒；服务端高延迟时会涨到十几秒，连续偏慢就主动让出本轮
            long chapterCost = System.currentTimeMillis() - chapterStart;
            if (chapterCost > FOREST_READ_CHAPTER_BUDGET_MS) {
                state.consecutiveSlow++;
                Log.record("无纸阅读📖[" + bookName + "]单章耗时" + (chapterCost / 1000) + "s，偏慢");
                if (state.consecutiveSlow >= FOREST_READ_SLOW_EVENT_LIMIT) {
                    state.slowYielded = true;
                    Log.record("无纸阅读📖服务端响应过慢（连续" + state.consecutiveSlow + "次），本轮先让出");
                    return Boolean.FALSE;
                }
            } else {
                state.consecutiveSlow = 0;
            }
            TimeUtil.sleep(RandomUtil.nextInt(300, 800));
        }
        return Boolean.FALSE;
    }

    /**
     * 查询阅读能量进度。
     *
     * @return {current, total}；查询失败返回 null（调用方据此保持原进度，不误判为无收益）
     */
    private int[] forestReadEnergy(String token, String bookId, String chapterId) {
        // 进度接口偶发超时：本地重试一次消化抖动，仍失败则交给调用方兜底
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                String raw = forestReadRequest("GET", "/user/forestPro", null, token,
                        forestReadReferer(bookId, chapterId));
                JSONObject jo = StringUtil.isEmpty(raw) ? null : new JSONObject(raw);
                JSONObject data = jo == null ? null : jo.optJSONObject("data");
                if (data == null) {
                    return null;
                }
                int total = data.optInt("total", FOREST_READ_TOTAL_FALLBACK);
                if (total <= 0) {
                    total = FOREST_READ_TOTAL_FALLBACK;
                }
                return new int[]{data.optInt("current"), total};
            } catch (SocketTimeoutException e) {
                TimeUtil.sleep(1000L);
            } catch (Throwable t) {
                Log.i(TAG, "forestReadEnergy err:");
                Log.printStackTrace(TAG, t);
                return null;
            }
        }
        return null;
    }

    /**
     * 取章节详情：chapterId 为空取第一章，否则按 chapter_id 取下一章。
     * <p>小程序翻页用 chapter_id，chapter_num 恒为空，与抓包一致。
     */
    private JSONObject forestReadChapterData(String token, String bookId, String chapterId) {
        try {
            String path = "/book/chapter?book_id=" + forestReadEncode(bookId);
            if (!StringUtil.isEmpty(chapterId)) {
                path = path + "&chapter_id=" + forestReadEncode(chapterId) + "&chapter_num=&source=";
            }
            String raw = forestReadRequest("GET", path, null, token, forestReadReferer(bookId, chapterId));
            if (StringUtil.isEmpty(raw)) {
                return null;
            }
            JSONObject jo = new JSONObject(raw);
            if (jo.optInt("code") != 2000) {
                return null;
            }
            return jo.optJSONObject("data");
        } catch (Throwable t) {
            Log.i(TAG, "forestReadChapterData err:");
            Log.printStackTrace(TAG, t);
            return null;
        }
    }

    /**
     * 章节号能转数字就按数字上报，转不动就按字符串，与小程序行为一致。
     */
    private static void forestReadPutChapterId(JSONObject body, String chapterId) throws JSONException {
        try {
            body.put("chapter_id", Long.parseLong(chapterId));
        } catch (Throwable t) {
            body.put("chapter_id", chapterId);
        }
    }

    /**
     * 拼 Referer：模拟小程序页面路径，章节页带 bid/cid，与真实抓包一致。
     */
    private static String forestReadReferer(String bookId, String chapterId) {
        String base = "https://" + FOREST_READ_APP_ID + ".hybrid.alipay-eco.com/"
                + FOREST_READ_APP_ID + "/" + FOREST_READ_VERSION + "/index.html";
        if (!StringUtil.isEmpty(bookId) && !StringUtil.isEmpty(chapterId)) {
            return base + "#moduleA/pages/chapter/index?__appxPageId=" + RandomUtil.nextInt(1, 21)
                    + "&bid=" + bookId + "&cid=" + chapterId;
        }
        if (!StringUtil.isEmpty(bookId)) {
            return base + "#moduleA/pages/chapter/index?__appxPageId=" + RandomUtil.nextInt(1, 21)
                    + "&bid=" + bookId;
        }
        return base + "#pages/index/index";
    }

    /**
     * 按无纸阅读小程序的真实抓包校准 User-Agent：
     * 设备/系统/Chrome 部分取自系统 http.agent，支付宝版本取自运行环境，
     * 其余（MYWeb/UWS/UCBS、网络类型、屏幕规格）按真实格式补齐，不再用整串硬编码的机型 UA。
     */
    private static String forestReadUserAgent() {
        String systemUa = System.getProperty("http.agent");
        if (StringUtil.isEmpty(systemUa)) {
            systemUa = "Mozilla/5.0 (Linux; Android 11)";
        }
        // 真实 UA 里 Mobile Safari/537.36 位于 UCBS 之后，系统 UA 末尾自带的那份要先去掉
        String base = systemUa.replace(" Mobile Safari/537.36", "").trim();
        String alipayVersion = ApplicationHook.getAlipayVersion().getVersionString();
        return base
                + " MYWeb/1.11.126.260911211123 UWS/3.22.2.9999 UCBS/3.22.2.9999_220000000000"
                + " Mobile Safari/537.36 NebulaSDK/1.8.100112 Nebula"
                + " AlipayDefined(nt:" + forestReadNetworkType() + ",ws:" + forestReadScreenSpec() + ")"
                + " AliApp(AP/" + alipayVersion + ") AlipayClient/" + alipayVersion
                + " Language/zh-Hans isConcaveScreen/true"
                + " Region/CNAriver/" + alipayVersion + " DTN/2.0";
    }

    /**
     * 当前网络类型（WIFI/5G/4G），取不到按 WIFI。
     */
    private static String forestReadNetworkType() {
        try {
            Context context = ApplicationHook.getContext();
            if (context != null) {
                ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkCapabilities caps = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
                if (caps != null) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        return "WIFI";
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
                            if (tm != null && tm.getDataNetworkType() == TelephonyManager.NETWORK_TYPE_NR) {
                                return "5G";
                            }
                        }
                        return "4G";
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "WIFI";
    }

    /**
     * 屏幕规格（宽|0|密度），取不到用 393|0|2.75。
     */
    private static String forestReadScreenSpec() {
        try {
            Context context = ApplicationHook.getContext();
            if (context != null) {
                DisplayMetrics dm = context.getResources().getDisplayMetrics();
                int width = Math.round(dm.widthPixels / dm.density);
                float density = Math.round(dm.density * 100) / 100f;
                return width + "|0|" + density;
            }
        } catch (Throwable ignored) {
        }
        return "393|0|2.75";
    }

    /**
     * 无纸阅读直连请求：小程序自有网关不走支付宝 RPC，请求头需自己按抓包拼。
     *
     * @param method GET/POST
     * @param path   以 / 开头的接口路径
     * @param body   POST 请求体，GET 传 null
     * @param token  Bearer token，可为空
     * @return 原始响应文本；无响应体返回空串
     */
    private static String forestReadRequest(String method, String path, JSONObject body, String token,
                                            String referer) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(FOREST_READ_HOST + path).openConnection();
        // 是否已把响应体完整读完：决定这条连接能不能回池复用
        boolean completed = false;
        try {
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setRequestMethod(method);
            conn.setUseCaches(false);
            conn.setRequestProperty("content-type", "application/json;charset=UTF-8");
            conn.setRequestProperty("referer", referer == null ? "" : referer);
            conn.setRequestProperty("user-agent", forestReadUserAgent());
            conn.setRequestProperty("x-requested-with", "com.eg.android.AlipayGphone");
            conn.setRequestProperty("x-mass-tappid", FOREST_READ_APP_ID);
            conn.setRequestProperty("accept-language", "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7");
            conn.setRequestProperty("x-release-type", "ONLINE");
            if (!StringUtil.isEmpty(token)) {
                conn.setRequestProperty("authorization", "Bearer " + token);
            }
            if ("POST".equals(method)) {
                byte[] bytes = (body == null ? "{}" : body.toString()).getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            InputStream is = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (is == null) {
                completed = true;
                return "";
            }
            try (InputStream input = is) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int len;
                while ((len = input.read(buffer)) != -1) {
                    baos.write(buffer, 0, len);
                }
                String text = baos.toString("UTF-8");
                // 响应体已完整读完并关闭流：连接可以回 keep-alive 池给下一条请求复用
                completed = true;
                return text;
            }
        } finally {
            // 正常读完不断开：连接回到池中供相邻请求复用，省掉每请求一次 TLS 握手（整轮有几十次请求）。
            // 只有异常中断的连接不可复用，此时必须断开，否则一直占着句柄。
            if (!completed) {
                conn.disconnect();
            }
        }
    }

    /**
     * URL 查询参数编码：书号/章节号按 UTF-8 编码，避免特殊字符截断请求。
     */
    private static String forestReadEncode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (Throwable t) {
            return value == null ? "" : value;
        }
    }

    /**
     * 结束时向森林日志输出一条汇总；逐章进度只走运行记录，避免刷屏。
     */
    private static void forestReadSummary(ForestReadState state, String reason) {
        if (state.totalEnergy > 0) {
            Log.forest("无纸阅读📖" + reason + "，本次共获得能量" + state.totalEnergy + "g");
        } else {
            Log.record("无纸阅读📖" + reason);
        }
    }

    /* ========================= 每日换装 ========================= */

    /**
     * 每日换装：每天从背包里按装扮槽位随机挑一件已拥有且未过期的装扮穿上，
     * 再回查主页 indexDressVO.dressDetailList 确认真的穿上了才落当日标记。
     * <p>收益说明：装扮只影响森林外观，不产出能量；它属于"每日换装"玩法，
     * 注意与「装扮保护」互斥——保护会把换上的装扮还原，所以保护开启时本轮跳过。
     */
    private void runForestDailyDress() {
        try {
            if (Status.hasFlagToday(FLAG_FOREST_DAILY_DRESS)) {
                return;
            }
            if (!TaskCommon.IS_ENERGY_TIME && dress.getValue()) {
                Log.record("每日换装👗装扮保护已开启，两者会互相覆盖，本轮跳过换装");
                return;
            }
            // positionType -> position：与装扮保护共用同一份映射（dressMap 双向都存了）
            String[] positionTypes = {"treeMain", "bgSkyCloud", "bgSky0", "bgGroundA", "bgGroundB", "bgGroundC"};
            long now = System.currentTimeMillis();
            Map<String, String[]> selected = new LinkedHashMap<>(); // position -> [batchType, dressType]
            for (String positionType : positionTypes) {
                String position = dressMap.get(positionType);
                if (position == null) {
                    continue;
                }
                List<JSONObject> candidates = forestDressCandidates(positionType, position, now);
                if (candidates.isEmpty()) {
                    continue;
                }
                JSONObject pick = candidates.get(RandomUtil.nextInt(0, candidates.size()));
                String dressType = pick.optString("dressType");
                if (StringUtil.isEmpty(dressType)) {
                    continue;
                }
                selected.put(position, new String[]{pick.optString("batchType"), dressType});
            }
            if (selected.isEmpty()) {
                Log.record("每日换装👗背包里没有可用装扮，本轮跳过");
                return;
            }
            for (Map.Entry<String, String[]> entry : selected.entrySet()) {
                JSONObject jo = new JSONObject(AntForestRpcCall.wearDress(entry.getValue()[1]));
                if (!MessageUtil.checkResultCode("每日换装👗[" + entry.getKey() + "]", jo)) {
                    Log.record("每日换装👗槽位" + entry.getKey() + "穿戴请求未成功");
                }
                TimeUtil.sleep(500L);
            }
            // 回查主页：以主页实际穿戴为准，服务端受理不代表已生效
            Map<String, String[]> worn = forestQueryWornDress();
            int matched = 0;
            boolean allMatched = true;
            for (Map.Entry<String, String[]> entry : selected.entrySet()) {
                String[] wornDetail = worn.get(entry.getKey());
                String[] want = entry.getValue();
                boolean hit = wornDetail != null
                        && ((!StringUtil.isEmpty(want[0]) && want[0].equals(wornDetail[0]))
                        || (!StringUtil.isEmpty(want[1]) && want[1].equals(wornDetail[1])));
                if (hit) {
                    matched++;
                } else {
                    allMatched = false;
                }
            }
            if (allMatched) {
                Status.flagToday(FLAG_FOREST_DAILY_DRESS, UserIdMap.getCurrentUid());
                Log.forest("每日换装👗已换上" + matched + "个槽位的随机装扮");
            } else {
                Log.record("每日换装👗穿戴已提交，" + matched + "/" + selected.size()
                        + "个槽位回查生效，剩余槽位留待下次确认");
            }
        } catch (Throwable t) {
            Log.i(TAG, "runForestDailyDress err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 查某槽位背包里的可用装扮：有剩余次数（remainNum>0）、未过期、posList 含该槽位。
     */
    private List<JSONObject> forestDressCandidates(String positionType, String position, long now) {
        List<JSONObject> candidates = new ArrayList<>();
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.listUserDressForBackpack(positionType));
            if (!MessageUtil.checkResultCode("每日换装👗", jo)) {
                return candidates;
            }
            // 部分版本把库存包在 resData 里，两种结构都兼容
            JSONObject resData = jo.optJSONObject("resData");
            JSONObject data = resData != null ? resData : jo;
            JSONArray list = data.optJSONArray("userHoldDressVOList");
            if (list == null) {
                return candidates;
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                // remainNum 为 0 表示已无剩余次数（装扮保护里也按过期处理）
                if (item.optInt("remainNum", 1) <= 0) {
                    continue;
                }
                long expireTime = item.optLong("expireTime", 0L);
                if (expireTime > 0 && expireTime <= now) {
                    continue;
                }
                if (StringUtil.isEmpty(item.optString("dressType"))) {
                    continue;
                }
                if (!forestDressFitsPosition(item, position)) {
                    continue;
                }
                candidates.add(item);
            }
        } catch (Throwable t) {
            Log.i(TAG, "forestDressCandidates err:");
            Log.printStackTrace(TAG, t);
            return candidates;
        }
        return candidates;
    }

    /**
     * 库存项是否适配该槽位：posList 里包含该 position。
     */
    private static boolean forestDressFitsPosition(JSONObject item, String position) {
        JSONArray posList = item.optJSONArray("posList");
        if (posList == null) {
            return false;
        }
        for (int i = 0; i < posList.length(); i++) {
            if (position.equals(posList.optString(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 回查主页当前穿戴：position -> [batchType, dressType]。
     */
    private Map<String, String[]> forestQueryWornDress() {
        Map<String, String[]> worn = new HashMap<>();
        try {
            JSONObject jo = new JSONObject(AntForestRpcCall.queryHomePage());
            if (!MessageUtil.checkResultCode("每日换装👗", jo)) {
                return worn;
            }
            JSONObject indexDressVO = jo.optJSONObject("indexDressVO");
            JSONArray list = indexDressVO == null ? null : indexDressVO.optJSONArray("dressDetailList");
            if (list == null) {
                return worn;
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                worn.put(item.optString("position"),
                        new String[]{item.optString("batchType"), item.optString("dressType")});
            }
        } catch (Throwable t) {
            Log.i(TAG, "forestQueryWornDress err:");
            Log.printStackTrace(TAG, t);
        }
        return worn;
    }

    /**
     * The enum Collect status.
     */
    public enum CollectStatus {
        /**
         * Available collect status.
         */
        AVAILABLE,
        /**
         * Waiting collect status.
         */
        WAITING,
        /**
         * Insufficient collect status.
         */
        INSUFFICIENT,
        /**
         * Robbed collect status.
         */
        ROBBED
    }

    /**
     * The type Bubble timer task.
     */
    private class BubbleTimerTask extends ChildModelTask {

        /**
         * The User id.
         */
        private final String userId;

        /**
         * The Bubble id.
         */
        private final long bubbleId;

        /**
         * The ProduceTime.
         */
        private final long produceTime;
        private final String userName;

        /**
         * Instantiates a new Bubble timer task.
         */
        BubbleTimerTask(String ui, long bi, long pt, String un) {
            // 蹲点收能量正是「只收能量时间」该做的事，不能被窗口拦掉
            super(AntForestV2.getBubbleTimerTid(ui, bi), pt - advanceTimeInt, true);
            userId = ui;
            bubbleId = bi;
            produceTime = pt;
            userName = un;
        }

        @Override
        public Runnable setRunnable() {
            return () -> {
                if (isForestRestricted() && !Objects.equals(userId, selfId)) {
                    logForestRestrictSkip("蹲点收取[" + userName + "]");
                    return;
                }
                //String userName = UserIdMap.getMaskName(userId);
                int averageInteger = offsetTimeMath.getAverageInteger();
                long readyTime = produceTime - advanceTimeInt + averageInteger - delayTimeMath.getAverageInteger() - System.currentTimeMillis() + 70;
                if (readyTime > 0) {
                    try {
                        Thread.sleep(readyTime);
                    } catch (InterruptedException e) {
                        Log.i("终止[" + userName + "]蹲点收取任务, 任务ID[" + getId() + "]");
                        return;
                    }
                }
                Log.record("执行蹲点收取[" + userName + "]" + "时差[" + averageInteger + "]ms" + "提前[" + advanceTimeInt + "]ms");
                collectEnergy(new CollectEnergyEntity(userId, null, AntForestRpcCall.getCollectEnergyRpcEntity(null, userId, bubbleId)), userName);
            };
        }
    }

    public static String getBubbleTimerTid(String ui, long bi) {
        return "BT|" + ui + "|" + bi;
    }

    public enum ItemStatus {
        NO_ENOUGH_POINT, NO_ENOUGH_STOCK, REACH_LIMIT, SECKILL_NOT_BEGIN, SECKILL_HAS_END, HAS_NEVER_EXPIRE_DRESS;

        public static final String[] nickNames = {"活力值不足", "库存量不足", "兑换达上限", "秒杀未开始", "秒杀已结束", "不限时皮肤"};

        public String nickName() {
            return nickNames[ordinal()];
        }
    }

    public enum PropGroup {
        shield, boost, doubleClick, energyRain, vitalitySignDouble, stealthCard, robExpandCard;

        public static final String[] nickNames = {"能量保护罩", "时光加速器", "能量双击卡", "能量雨卡", "活力翻倍卡", "隐身卡", "能量翻倍卡"};

        public String nickName() {
            return nickNames[ordinal()];
        }
    }

    public interface WaterFriendType {

        int WATER_00 = 0;
        int WATER_10 = 1;
        int WATER_18 = 2;
        int WATER_33 = 3;
        int WATER_66 = 4;

        String[] nickNames = {"不浇水", "浇水10克", "浇水18克", "浇水33克", "浇水66克"};
        int[] waterEnergy = {0, 10, 18, 33, 66};
    }

    public interface HelpFriendCollectType {

        int NONE = 0;
        int HELP = 1;
        int NOT_HELP = 2;

        String[] nickNames = {"不复活能量", "复活已选好友", "复活未选好友"};
    }

    public interface UsePropType {

        int CLOSE = 0;
        int ALL = 1;
        int ONLY_LIMIT_TIME = 2;

        String[] nickNames = {"关闭", "所有道具", "限时道具"};
    }

    public interface CollectSelfType {
        int ALL = 0;
        int OVER_THRESHOLD = 1;
        int BELOW_THRESHOLD = 2;

        String[] nickNames = {"所有", "大于阈值", "小于阈值"};
    }

    public interface whackModeNames {
        int CLOSE = 0;
        int WHACK_MODE_COMPATIBLE = 1;
        int WHACK_MODE_AGGRESSIVE = 2;
        String[] nickNames = {"关闭", "兼容模式", "激进模式"};
    }
}
