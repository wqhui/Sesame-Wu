package com.sesame.wu.model.task.antMember;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.sesame.wu.data.ConfigV2;
import com.sesame.wu.data.ModelFields;

import com.sesame.wu.data.ModelGroup;
import com.sesame.wu.data.modelFieldExt.BooleanModelField;
import com.sesame.wu.data.modelFieldExt.SelectModelField;
import com.sesame.wu.data.task.ModelTask;
import com.sesame.wu.data.task.TaskAttemptPolicy;
import com.sesame.wu.data.task.TaskAward;
import com.sesame.wu.data.task.TaskAttemptPolicy.Outcome;
import com.sesame.wu.entity.AlipayAntMemberAdTaskList;
import com.sesame.wu.entity.AlipayAntMemberTaskList;
import com.sesame.wu.entity.AlipayWelfareFundTaskList;
import com.sesame.wu.entity.AlipayMemberCreditSesameTaskList;
import com.sesame.wu.entity.MemberBenefit;
import com.sesame.wu.hook.ApplicationHook;
import com.sesame.wu.model.base.TaskCommon;
import com.sesame.wu.model.base.TaskAlternative;
import com.sesame.wu.model.extensions.ExtensionsHandle;
import com.sesame.wu.model.task.antGame.GameCenterPlayRpcCall;
import com.sesame.wu.model.task.antOrchard.AntOrchardRpcCall;
import com.sesame.wu.util.*;
import com.sesame.wu.util.idMap.AlchemyAutoBlacklistMap;
import com.sesame.wu.util.idMap.AntFarmDoFarmTaskListMap;
import com.sesame.wu.util.idMap.AntMemberAdTaskListMap;
import com.sesame.wu.util.idMap.AntMemberTaskListMap;
import com.sesame.wu.util.idMap.MemberBenefitIdMap;
import com.sesame.wu.util.idMap.MemberCreditSesameTaskListMap;
import com.sesame.wu.util.idMap.PromiseSimpleTemplateIdMap;
import com.sesame.wu.util.idMap.UserIdMap;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class AntMember extends ModelTask {

    /** 日志里的模块名：check() 与 run() 入口共用，避免两处叫法不一致 */
    private static final String MODULE_NAME = "蚂蚁会员";
    private static final String TAG = AntMember.class.getSimpleName();

    // Sesame-AG 风格：芝麻炼金攒粒任务默认黑名单
    // 这些模板/任务需要真实游戏内事件或其他条件才能完成，通过 RPC 调用必然返回 ILLEGAL_ARGUMENT / PROMISE_TEMPLATE_NOT_EXIST
    private static final Set<String> ALCHENY_BLACKLIST_TEMPLATE_IDS = new HashSet<>(java.util.Arrays.asList(
            "alchemy_check_in_subscribe_task", // joinActivity 返回 PROMISE_TEMPLATE_NOT_EXIST（生活记录模板不存在）
            "hjwf_xiangjiangshikaipao_renwu",   // 游戏事件不能由 pushActivity 完成
            "hjwf_zcylt_chongzhi",              // 真实充值不能由 pushActivity 完成
            "hjwf_langmancanting_renwu",        // 完成订单游戏事件，pushActivity 返回 ILLEGAL_ARGUMENT
            "hjwf_zcylt_zhuanhua",
            "hjwf_eduka_renwu",
            "hjwf_tbqd_qiandao_sanfang",
            "hjwf_tbbbnc_shifei_sanfang",
            "zml_check_in_subscribe_task",      // joinActivity 返回 PROMISE_TEMPLATE_NOT_EXIST
            "zml_set_home_task"                 // joinActivity 返回 PROMISE_TEMPLATE_NOT_EXIST
    ));
    private static final Set<String> ALCHENY_BLACKLIST_TITLES = new HashSet<>(java.util.Arrays.asList(
            "玩游戏赢最高8888元红包", // 动态 taskId，需游戏内事件，ILLEGAL_ARGUMENT promiseActivityExtCheck
            "订阅炼金签到提醒"        // joinActivity 返回 PROMISE_TEMPLATE_NOT_EXIST
    ));

    /** 游戏中心宝箱每日上限（首页 {@code taskModule.dailyTaskCertCntUpperLimit} 的兜底值）。 */
    private static final int GAME_CENTER_CERT_LIMIT = 30;

    /** 会员签到页任务最多翻多少页：只防服务端 pageNo 不生效时死循环。 */
    private static final int MAX_SIGN_PAGE = 8;
    /** 游戏中心证书列表翻页上限：服务端恒回 hasNextPage=true 时原实现会无限翻页 */
    private static final int MAX_POINT_CERT_PAGE = 30;

    /**
     * 当日任务列表「连续」取不到到上限：置当日标记，后续轮次不再请求，避免反复触发加重风控。
     * <p>原先单次失败就置位，一次网络抖动或服务端繁忙(102)就让会员任务整天停摆；
     * 改为累计到 {@link #MAX_FETCH_FAILURES} 次才停手，既给临时失败留重试机会，也不至于一直撞风控。
     */
    private static final String FLAG_SIGN_PAGE_TASK_FAILED = "AntMember::signPageTaskListFailed";

    /** 当日取数失败计数：连续失败到上限才落上面的标记，一次抖动不再废掉整天 */
    private static final String INT_FLAG_SIGN_PAGE_FETCH_FAIL = "AntMember::signPageTaskListFetchFail";
    private static final int MAX_FETCH_FAILURES = 3;

    /**
     * 可领任务列表独自的限流标记：与签到页列表分开。
     * <p>两个接口各自限流，「可领任务」列表是浏览任务的另一来源，
     * 不能因为签到页列表被限流就整体跳过（原先两者共用一个标记，一个挂两个都停）。
     */
    private static final String FLAG_QUERY_ALL_TASK_FAILED = "AntMember::queryAllStatusTaskListFailed";

    /** 列表重拉上限：任务上报成功但服务端状态不前进时，最多再拉几遍，防止无界重拉刷风控 */
    private static final int MAX_RECHECK_ROUNDS = 3;

    /**
     * 会员权益导航分类码，取值与顺序对齐 Sesame-AG 49dd3818 的
     * {@code listOf("", "14", "1", "11", "12")}：上新 / 特色 / 出行 / 美食 / 日用。
     * <p>原先只查公益道具一个 deliveryId，权益目录里几乎选不到东西，故按分类补齐。
     */
    private static final String[] MEMBER_BENEFIT_NAVI_CODES = {"", "14", "1", "11", "12"};

    /** 权益导航每页条数：对齐 Sesame-AG 49dd3818 的 pageSize。 */
    private static final int MEMBER_BENEFIT_NAVI_PAGE_SIZE = 18;

    /** 单个权益导航分类最多翻多少页：只防服务端 nextPageNum 不前进时死循环。 */
    private static final int MAX_MEMBER_BENEFIT_NAVI_PAGE = 10;
    
    @Override
    public String getName() {
        return "会员";
    }
    
    @Override
    public ModelGroup getGroup() {
        return ModelGroup.MEMBER;
    }
    
    private BooleanModelField AntMemberTask;
    private BooleanModelField AutoAntMemberTaskList;
    private SelectModelField AntMemberTaskList;
    private BooleanModelField enableAdTask;
    private SelectModelField AntMemberAdTaskList;
    private BooleanModelField memberSign;
    private BooleanModelField memberSignPageTask;              // 会员积分 | 签到页任务
    private BooleanModelField memberPointExchangeBenefit;
    private SelectModelField memberPointExchangeBenefitList;
    
    private BooleanModelField collectSesame;
    private BooleanModelField AutoMemberCreditSesameTaskList;
    private SelectModelField MemberCreditSesameTaskList;
    private BooleanModelField SesameGrowthBehavior;
    private BooleanModelField promise;
    private SelectModelField promiseList;
    private BooleanModelField KuaiDiFuLiJia;
    private BooleanModelField antInsurance;
    private SelectModelField antInsuranceOptions;
    private BooleanModelField signinCalendar;
    private BooleanModelField enableGoldTicket;
    /** 网商银行福利金：签到与任务（报名→完成领奖） */
    private BooleanModelField welfareFund;
    private BooleanModelField welfareFundSign;
    private BooleanModelField welfareFundTask;
    private BooleanModelField AutoWelfareFundTaskList;
    private SelectModelField WelfareFundTaskList;
    private BooleanModelField enableGameCenter;
    private BooleanModelField memberGameParadise;  // 游戏中心 | 会员乐园浏览奖励
    private BooleanModelField merchantSignIn;
    private BooleanModelField merchantKMDK;
    private BooleanModelField enableSesameAlchemy;

    /** 备用接口同轮待核对（见 TaskAlternative.verify） */
    private static final Map<String, String> pendingVerifyTasks = new LinkedHashMap<>();

    /**
     * 本轮已经尝试过的广告任务名。
     *
     * <p>广告任务有两个来源（签到页任务列表、「可领任务列表」），同一轮里两条链会给出同一批任务。
     * 不去重就会对同一个广告任务重复「申请 → 干等浏览时长 → 完成」，白等一次 15 秒。
     * 每轮 run() 开头清空：跨轮不共享，失败了下一轮该重试还是重试。
     */
    private final Set<String> adTaskTriedThisRun = new HashSet<>();

    /** 同轮核对配置（见 TaskAlternative.verify） */
    private static final TaskAlternative.VerifyConfig VERIFY_CFG = new TaskAlternative.VerifyConfig(
            "AntMember", "AntMemberTaskList", "会员任务", "游戏中心", "🎮完成", true,
            msg -> Log.member(msg));

    /** 芝麻粒乐游记(alisports sesamedog 活动) */
    private final SesameLeYouJi sesameLeYouJi = new SesameLeYouJi();
    /** 赚工分(职业权益中心 job-right-center) */
    private final ZhuanGongFen zhuanGongFen = new ZhuanGongFen();

    @Override
    public ModelFields getFields() {
        ModelFields modelFields = new ModelFields();
        modelFields.addField(AntMemberTask = new BooleanModelField("AntMemberTask", "会员任务", false));
        modelFields.addField(AutoAntMemberTaskList = new BooleanModelField("AutoAntMemberTaskList", "会员任务 | 自动黑白名单", true));
        modelFields.addField(AntMemberTaskList = new SelectModelField("AntMemberTaskList", "会员任务 | 黑名单列表", new LinkedHashSet<>(), AlipayAntMemberTaskList::getList));
        // 会员广告任务：独立开关 + 独立黑名单，与会员任务互不干扰（共用取数、各自过滤）。
        // 广告任务每个至少浏览 15 秒、收益只是积分，M 那边也是默认关闭。
        modelFields.addField(enableAdTask = new BooleanModelField("AntMemberAdTask", "会员广告任务", false));
        // 广告任务的候选来自独立映射表：与会员任务共用一份时，
        // 无论哪一方先保存都会把另一方的候选整份覆盖，广告下拉框里选不到真正的广告任务
        modelFields.addField(AntMemberAdTaskList = new SelectModelField("AntMemberAdTaskList", "会员广告任务 | 黑名单列表", new LinkedHashSet<>(), AlipayAntMemberAdTaskList::getList));
        modelFields.addField(memberSign = new BooleanModelField("memberSign", "会员签到", false));
        // 签到页任务：默认开，对齐 Sesame-M 的既有行为（M 一直是启用状态）；
        // 独立成开关是为了万一它触发风控时能单独关掉，不影响「会员任务」的其它分支
        modelFields.addField(memberSignPageTask = new BooleanModelField("memberSignPageTask", "会员积分 | 签到页任务", true));
        modelFields.addField(memberPointExchangeBenefit = new BooleanModelField("memberPointExchangeBenefit", "会员积分 | 兑换权益", false));
        modelFields.addField(memberPointExchangeBenefitList = new SelectModelField("memberPointExchangeBenefitList", "会员积分 | 权益列表", new LinkedHashSet<>(), MemberBenefit::getList));
        modelFields.addField(collectSesame = new BooleanModelField("collectSesame", "芝麻粒 | 领取", false));
        modelFields.addField(AutoMemberCreditSesameTaskList = new BooleanModelField("AutoMemberCreditSesameTaskList", "芝麻粒任务 | 自动黑白名单", true));
        modelFields.addField(MemberCreditSesameTaskList = new SelectModelField("MemberCreditSesameTaskList", "芝麻粒任务 | 黑名单列表", new LinkedHashSet<>(), AlipayMemberCreditSesameTaskList::getList));
        modelFields.addField(enableSesameAlchemy = new BooleanModelField("enableSesameAlchemy", "芝麻炼金 | 开启", false));
        modelFields.addField(SesameGrowthBehavior = new BooleanModelField("SesameGrowthBehavior", "攒芝麻分进度", false));
        modelFields.addField(enableGameCenter = new BooleanModelField("enableGameCenter", "游戏中心 | 得乐园豆", false));
        modelFields.addField(memberGameParadise = new BooleanModelField("memberGameParadise", "游戏中心 | 会员乐园浏览奖励", false));
        //modelFields.addField(promise = new BooleanModelField("promise", "生活记录 | 坚持做", false));
        //modelFields.addField(promiseList = new SelectModelField("promiseList", "生活记录 | 坚持做列表", new LinkedHashSet<>(), PromiseSimpleTemplate::getList));
        modelFields.addField(KuaiDiFuLiJia = new BooleanModelField("KuaiDiFuLiJia", "我的快递 | 福利加", false));
        //modelFields.addField(antInsurance = new BooleanModelField("antInsurance", "蚂蚁保 | 开启", false));
        //modelFields.addField(antInsuranceOptions = new SelectModelField("antInsuranceOptions", "蚂蚁保 | 选项", new LinkedHashSet<>(), CustomOption::getAntInsuranceOptions));
        modelFields.addField(signinCalendar = new BooleanModelField("signinCalendar", "消费金 | 签到", false));
        modelFields.addField(enableGoldTicket = new BooleanModelField("enableGoldTicket", "黄金票 | 签到", false));
        modelFields.addField(welfareFund = new BooleanModelField("welfareFund", "福利金 | 开启", false));
        modelFields.addField(welfareFundSign = new BooleanModelField("welfareFundSign", "福利金 | 签到", true));
        modelFields.addField(welfareFundTask = new BooleanModelField("welfareFundTask", "福利金 | 任务", true));
        modelFields.addField(AutoWelfareFundTaskList = new BooleanModelField("AutoWelfareFundTaskList", "福利金任务 | 自动黑白名单", true));
        modelFields.addField(WelfareFundTaskList = new SelectModelField("WelfareFundTaskList", "福利金任务 | 黑名单列表", new LinkedHashSet<>(), AlipayWelfareFundTaskList::getList));
        modelFields.addField(merchantSignIn = new BooleanModelField("merchantSignIn", "商家服务 | 签到", false));
        modelFields.addField(merchantKMDK = new BooleanModelField("merchantKMDK", "商家服务 | 开门打卡", false));
        sesameLeYouJi.addFields(modelFields);
        zhuanGongFen.addFields(modelFields);
        modelFields.bindParent("sesameLeYouJi", "sesameLeYouJiSwitchCity",
                "sesameLeYouJiDoTask", "sesameLeYouJiMaxForward");
        modelFields.bindParent("zhuanGongFen", "zhuanGongFenSignIn", "zhuanGongFenInterval");
        return modelFields;
    }
    
    @Override
    public Boolean check() {
        String pause = TaskCommon.pauseReason(MODULE_NAME, null);
        if (pause != null) {
            Log.member(pause);
            return false;
        }
        return true;
    }
    
    @Override
    public void run() {
        // 保底：check() 只挡 startTask，执行中再挡一次，避免暂停日志之后流程还继续
        if (TaskCommon.skipModuleThisRound(MODULE_NAME, null)) {
            return;
        }
        try {
            // 新一轮开始：清掉「本轮已试」去重表。它只在同一轮内有效，
            // 不清就会让上一轮试过的广告任务在这一轮被当成已试而跳过，等于永久不再重试。
            adTaskTriedThisRun.clear();
            //初始任务列表
            if (!Status.hasFlagToday("BlackList::initMember")) {
                initMemberTaskListMap(AutoAntMemberTaskList.getValue(), AutoMemberCreditSesameTaskList.getValue(), AntMemberTask.getValue(), collectSesame.getValue());
                Status.flagToday("BlackList::initMember");
            }
            else if (AntMemberTaskListMap.getMap().isEmpty() && !Status.hasFlagToday("BlackList::initMemberRecover")) {
                // 当天已初始化过、映射却为空：多半是初始化时取数失败。补拉一次，
                // 否则配置页的会员任务候选一整天都是空的（用户看不到、也加不进黑名单）。
                Status.flagToday("BlackList::initMemberRecover");
                initMemberTaskListMap(AutoAntMemberTaskList.getValue(), AutoMemberCreditSesameTaskList.getValue(), AntMemberTask.getValue(), collectSesame.getValue());
            }
            
            if (memberSign.getValue()) {
                memberSign();
            }

            // 广告任务是在「会员任务」分支内部通过签到页/可领任务列表取到的：
            // 只开「会员广告任务」不会执行任何东西。这条每天提示一次，让「为什么没跑」能自查
            if (enableAdTask.getValue() && !AntMemberTask.getValue()) {
                logSkipOnce("antmember::adWithoutMemberTask",
                        labelFor(true) + "⏭️跳过#「会员任务」未开启，广告任务不会被查询执行");
            }

            if (AntMemberTask.getValue()) {
                queryPointCert(1, 8);
                // 签到页任务（原先是注释状态，对齐 Sesame-M 重新启用）
                // 两个列表各自限流、互不门控：「可领任务」列表是浏览任务的另一来源，
                // 不能因为签到页列表取不到（风控/1009/空列表）就整体跳过，两个接口的
                // 失败标记也已分开，各自停各自的。
                if (memberSignPageTask.getValue()) {
                    signPageTaskList();
                }
                // 签到广告任务（sourceBusiness=signInAd）
                queryAllStatusTaskList();
                // 会员任务阶段奖励：任务推进到阶段后单独可领，和上面的「领积分」是两条路
                collectMemberTaskProcessAwards();
            }
            
            if (memberPointExchangeBenefit.getValue()) {
                memberPointExchangeBenefit();
            }
            if (collectSesame.getValue()) {
                CheckInTaskRpcManager();
                collectSesame();
            }
            if (enableSesameAlchemy.getValue()) {
                doSesameAlchemy();
            }
            
            //芝麻积攒进度
            if (SesameGrowthBehavior.getValue()) {
                // if (!Status.hasFlagToday("AntMember::SesameGrowthBehavior")) {
                //完成攒进度任务
                handleGrowthGuideTasks();
                //领取进度球
                queryAndCollect();
                //    Status.flagToday("AntMember::SesameGrowthBehavior");
                //}
                
            }
            // 生活记录
            //if (promise.getValue()) {
            //    promise();
            //}
            // 我的快递任务
            if (KuaiDiFuLiJia.getValue()) {
                RecommendTask();
                OrdinaryTask();
            }
            if (enableGoldTicket.getValue()) {
                goldTicket();
            }
            //if (antInsurance.getValue()) {
            //    AntInsurance.executeTask(antInsuranceOptions.getValue());
            //}
            // 消费金签到
            if (signinCalendar.getValue()) {
                signinCalendar();
            }

            // 会员游戏乐园浏览奖励（独立闭环，不走任务流引擎）
            if (memberGameParadise.getValue()) {
                memberGameParadiseBrowseReward();
            }
            if (enableGameCenter.getValue()) {
                //检查并执行签到
                checkAndDoSignIn();
                //查询并处理任务列表
                queryAndProcessTaskList();
                //游戏中心任务奖励（整场景一键领取；游戏类任务需真实游玩才能推进，不做完成尝试）
                gameCenterTaskPrize();

                //查询玩乐豆小球列表，有则领取
                queryPointBallList();
                
            }
            if (merchantSignIn.getValue() || merchantKMDK.getValue()) {
                if (MerchantService.transcodeCheck()) {
                    if (merchantSignIn.getValue()) {
                        MerchantService.taskListQueryV2();
                    }
                    if (merchantKMDK.getValue()) {
                        MerchantService.merchantKMDK();
                    }
                }
            }
            // 网商银行福利金：签到 + 任务（报名 → 完成领奖）
            if (welfareFund.getValue()) {
                WelfareFund.run(welfareFundSign.getValue(), welfareFundTask.getValue(),
                        AutoWelfareFundTaskList.getValue(), WelfareFundTaskList.getValue());
            }
            // 芝麻粒乐游记、赚工分放在最后：长耗时任务不拖住前面的会员功能
            if (sesameLeYouJi.getEnabledField().getValue()) {
                sesameLeYouJi.run();
            }
            if (zhuanGongFen.getEnabledField().getValue()) {
                zhuanGongFen.run();
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }
    
    public static void initMemberTaskListMap(boolean AutoAntMemberTaskList, boolean AutoMemberCreditSesameTaskList, boolean AntMemberTask, boolean collectSesame) {
        try {
            //初始化AntMemberTaskListMap
            AntMemberTaskListMap.load();
            // 广告任务的候选是另一份映射，这里一并载入，避免两个下拉框共用/互相覆盖
            AntMemberAdTaskListMap.load();
            Set<String> blackList = new HashSet<>();
            //blackList.add("去淘金币逛一逛");
            // 可继续添加更多黑名单任务
            
            Set<String> whiteList = new HashSet<>();// 从黑名单中移除该任务
            //whiteList.add("逛一逛芝麻树");
            // 可继续添加更多白名单任务
            for (String task : blackList) {
                AntMemberTaskListMap.add(task, task);
            }
            
            JSONObject jo;
            if (AntMemberTask) {
                boolean hasNextPage = true;
                int page = 1;
                // 加页数上限：旧实现只信服务端的 hasNextPage，恒为 true 时会一直查下去
                do {
                    jo = new JSONObject(AntMemberRpcCall.queryPointCert(page, 8));
                    TimeUtil.sleep(500);
                    if (!MessageUtil.checkResultCode(TAG, jo)) {
                        break;
                    }
                    hasNextPage = jo.optBoolean("hasNextPage", false);
                    page++;
                    JSONArray jaCertList = jo.optJSONArray("certList");
                    if (jaCertList == null) {
                        break;
                    }
                    for (int i = 0; i < jaCertList.length(); i++) {
                        jo = jaCertList.optJSONObject(i);
                        if (jo == null) {
                            continue;
                        }
                        String bizTitle = jo.optString("bizTitle", "");
                        if (!bizTitle.isEmpty()) {
                            AntMemberTaskListMap.add(bizTitle, bizTitle);
                        }
                    }
                }
                while (hasNextPage && page <= MAX_POINT_CERT_PAGE);
                
                jo = new JSONObject(AntMemberRpcCall.queryAllStatusTaskList());
                // 该接口成功时没有 success/resultCode，只有 availableTaskList，
                // 用通用 checkResultCode 会一律判失败，候选就永远登记不上（与运行期是同一个坑）
                if (jo.has("availableTaskList")) {
                    // 两个数组彼此独立：availableTaskList 缺失时不能让 taskHistoryList 也一起跳过（M 同款写法）
                    JSONArray availableTaskList = jo.optJSONArray("availableTaskList");
                    for (int i = 0; availableTaskList != null && i < availableTaskList.length(); i++) {
                        JSONObject task = availableTaskList.optJSONObject(i);
                        // 新结构改用 simpleTaskConfig(title)，旧结构是 taskConfigInfo(name)；
                        // 用 getJSONObject/getString 取值时缺字段会抛异常，整个候选列表都建不出来
                        JSONObject cfg = task == null ? null : task.optJSONObject("taskConfigInfo");
                        if (cfg == null && task != null) {
                            cfg = task.optJSONObject("simpleTaskConfig");
                        }
                        if (cfg == null) {
                            continue;
                        }
                        String name = cfg.optString("name", "");
                        if (name.isEmpty()) {
                            name = cfg.optString("title", "");
                        }
                        if (!name.isEmpty()) {
                            AntMemberTaskListMap.add(name, name);
                        }
                    }
                    JSONArray taskHistoryList = jo.optJSONArray("taskHistoryList");
                    for (int i = 0; taskHistoryList != null && i < taskHistoryList.length(); i++) {
                        JSONObject task = taskHistoryList.optJSONObject(i);
                        JSONObject cfg = task == null ? null : task.optJSONObject("taskConfigInfo");
                        if (cfg == null && task != null) {
                            cfg = task.optJSONObject("simpleTaskConfig");
                        }
                        if (cfg == null) {
                            continue;
                        }
                        String name = cfg.optString("name", "");
                        if (name.isEmpty()) {
                            name = cfg.optString("title", "");
                        }
                        if (!name.isEmpty()) {
                            AntMemberTaskListMap.add(name, name);
                        }
                    }
                }
                
                // 这里原先遍历「游戏中心 feeds」登记黑名单候选，但 feeds 条目的标题并不是会员任务名：
                // 既永远对不上任务、选不中，又把真正能做的会员任务挤出候选列表，还白打一轮 RPC。
                // 会员任务名（含广告任务）改由 signPageTaskList 登记，见该方法内的 AntMemberTaskListMap.add。

                //保存任务到配置文件。
                // 空映射不落盘：这份文件是「已知任务名」的累积，映射为空只说明本次没取到列表
                // （风控/网络失败），落盘会把磁盘上已有的任务名整份覆盖掉，配置页候选随之清空。
                if (!AntMemberTaskListMap.getMap().isEmpty()) {
                    AntMemberTaskListMap.save();
                    Log.record("同步任务🉑会员任务列表");
                }
                if (!AntMemberAdTaskListMap.getMap().isEmpty()) {
                    AntMemberAdTaskListMap.save();
                }
                
                //自动按模块初始化设定调整黑名单和白名单
                if (AutoAntMemberTaskList) {
                    // 初始化黑白名单（使用集合统一操作）
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields antMember = config.getModelFieldsMap().get("AntMember");
                    SelectModelField AntMemberTaskList = (SelectModelField) antMember.get("AntMemberTaskList");
                    if (AntMemberTaskList == null) {
                        return;
                    }
                    
                    Set<String> currentValues = AntMemberTaskList.getValue();//该处直接返回列表地址
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                AntMemberTaskList.add(task, 0);
                            }
                        }
                        
                        MessageUtil.registerTaskWhiteList("AntMemberTaskList", whiteList);
                    }
                    // 4. 保存配置
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲会员任务自动设置: " + AntMemberTaskList.getValue());
                    }
                    else {
                        Log.record("会员任务黑白名单设置失败");
                    }
                }
            }
            //初始化MemberCreditSesameTaskListMap
            MemberCreditSesameTaskListMap.load();
            // 芝麻粒任务改走 taskFeedback 后，服务端**不校验是否真的参与过**，
            // 未报名的「去玩xx」一次即 success ⇒ 游戏/浏览/签到/组件/施肥类不再预置拉黑，
            // 全部交给任务循环自动完成。仍预置拉黑的只剩**真实交易/履约类**
            // （下单/租赁/订酒店/回收/雇佣/付钱/查车），这类没真做就申报"完成"属虚假履约，有风控风险
            // 预置清单集中登记在 TaskBlacklist
            blackList = TaskBlacklist.presetBlackList("AntMember", "MemberCreditSesameTaskList");
            
            whiteList = new HashSet<>();// 从黑名单中移除该任务
            whiteList.add("逛一逛芝麻树");
            whiteList.add("浏览15秒视频广告");
            whiteList.add("逛15秒商品橱窗");
            whiteList.add("逛一逛集汗滴找现金");
            whiteList.add("去体验先用后付");
            whiteList.add("去抛竿钓鱼");
            whiteList.add("去参与花呗活动");
            whiteList.add("坚持攒保障金");
            whiteList.add("去领支付宝积分");
            whiteList.add("去浏览租赁大促会场");
            // 可继续添加更多白名单任务
            for (String task : blackList) {
                MemberCreditSesameTaskListMap.add(task, task);
            }
            
            if (collectSesame) {
                jo = new JSONObject(AntMemberRpcCall.queryHome());
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    JSONObject entrance = jo.optJSONObject("entrance");
                    if (entrance == null) {
                        return;
                    }
                    if (entrance.optBoolean("openApp")) {
                        jo = new JSONObject(AntMemberRpcCall.CreditAccumulateStrategyRpcManager());
                        TimeUtil.sleep(300);
                        if (MessageUtil.checkResultCode(TAG, jo)) {
                            if (jo.has("data")) {
                                JSONObject data = jo.optJSONObject("data");
                                if (data == null) {
                                    return;
                                }
                                if (data.has("completeVOS")) {
                                    JSONArray completeVOS = data.optJSONArray("completeVOS");
                                    if (completeVOS == null) {
                                        return;
                                    }
                                    for (int i = 0; i < completeVOS.length(); i++) {
                                        JSONObject toCompleteVO = completeVOS.optJSONObject(i);
                                        if (toCompleteVO == null) {
                                            continue;
                                        }
                                        String title = toCompleteVO.optString("title");
                                        if (title.isEmpty()) {
                                            continue;
                                        }
                                        MemberCreditSesameTaskListMap.add(title, title);
                                    }
                                }
                                if (data.has("toCompleteVOS")) {
                                    JSONArray toCompleteVOS = data.optJSONArray("toCompleteVOS");
                                    if (toCompleteVOS == null) {
                                        return;
                                    }
                                    for (int i = 0; i < toCompleteVOS.length(); i++) {
                                        JSONObject toCompleteVO = toCompleteVOS.optJSONObject(i);
                                        if (toCompleteVO == null) {
                                            continue;
                                        }
                                        String title = toCompleteVO.optString("title");
                                        if (title.isEmpty()) {
                                            continue;
                                        }
                                        MemberCreditSesameTaskListMap.add(title, title);
                                        // 已在黑名单里的任务，原本永远不会被处理。这类多为游戏或
                                        // 跳转第三方，正常流程做不了，交给链接/小游戏执行器试一次
                                        // （执行器按每日次数上限控制）。中间加一段随机等待，
                                        // 避免连续触发像脚本。
                                        ModelFields memberFields = ConfigV2.getAllModelFields().get("AntMember");
                                        SelectModelField blacklistField = memberFields == null ? null
                                                : (SelectModelField) memberFields.get("MemberCreditSesameTaskList");
                                        if (blacklistField != null
                                                && blacklistField.getValue() != null
                                                && blacklistField.getValue().contains(title)) {
                                            TimeUtil.sleep(RandomUtil.nextInt(800, 2001));
                                            try {
                                                com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                                                        new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask("MemberCreditSesameTaskList", title,
                                                                toCompleteVO.optString("desc", ""),
                                                                toCompleteVO.optString("targetUrl", ""),
                                                                toCompleteVO.optBoolean("finishFlag", false)
                                                                        ? "FINISHED" : "TODO")
                                                                .bizKey(toCompleteVO.optString("templateId"))
                                                                .taskPlayType(toCompleteVO.optString("taskPlayType",
                                                                        toCompleteVO.optString("taskProdPlayType")))
                                                                .taskMode(toCompleteVO.optString("taskMode"))
                                                                .taskSceneCode("zml")
                                                                .scene("zml", "seasameList"));
                                            } catch (Throwable t) {
                                                Log.printStackTrace("会员黑名单任务交执行器失败", t);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                //保存任务到配置文件
                MemberCreditSesameTaskListMap.save();
                Log.record("同步任务🉑会员芝麻信用任务芝麻粒列表");
                
                //自动按模块初始化设定调整黑名单和白名单
                if (AutoMemberCreditSesameTaskList) {
                    // 初始化黑白名单（使用集合统一操作）
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields antMember = config.getModelFieldsMap().get("AntMember");
                    SelectModelField MemberCreditSesameTaskList = (SelectModelField) antMember.get("MemberCreditSesameTaskList");
                    if (MemberCreditSesameTaskList == null) {
                        return;
                    }
                    
                    Set<String> currentValues = MemberCreditSesameTaskList.getValue();//该处直接返回列表地址
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                MemberCreditSesameTaskList.add(task, 0);
                            }
                        }
                        
                        MessageUtil.registerTaskWhiteList("MemberCreditSesameTaskList", whiteList);
                    }
                    // 4. 保存配置
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲会员芝麻信用任务芝麻粒自动设置: " + MemberCreditSesameTaskList.getValue());
                    }
                    else {
                        Log.record("会员芝麻信用任务芝麻粒黑白名单设置失败");
                    }
                }
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "initMemberTaskListMap err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    private void memberSign() {
        try {
            if (!Status.hasFlagToday("member::sign")) {
                JSONObject jo = new JSONObject(AntMemberRpcCall.queryMemberSigninCalendar());
                TimeUtil.sleep(500);
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    if (jo.optBoolean("autoSignInSuccess", false)) {
                        Log.member("会员任务📅签到[坚持" + jo.optString("signinSumDay", "") + "天]#获得[" + jo.optString("signinPoint", "") + "积分]");
                    }
                    Status.flagToday("member::sign");
                }
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "memberSign err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    /**
     * 列表状态探针：重拉积分凭证列表（该列表是"待领"清单），按 id 逐页匹配——
     * 仍在列表＝确实没领到；消失了＝已领到。一次都没拉到则返回 UNKNOWN（不据此判"已领到"）。
     */
    private static TaskAttemptPolicy.ProbeResult probePointCertStatus(int page, int pageSize, String certId) {
        try {
            boolean anyFetched = false;
            for (int p = 1; p <= page; p++) {
                JSONObject jo = new JSONObject(AntMemberRpcCall.queryPointCert(p, pageSize));
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    continue;
                }
                anyFetched = true;
                JSONArray certList = jo.optJSONArray("certList");
                if (certList == null) {
                    continue;
                }
                for (int i = 0; i < certList.length(); i++) {
                    JSONObject cert = certList.optJSONObject(i);
                    if (cert != null && certId.equals(cert.optString("id"))) {
                        return TaskAttemptPolicy.ProbeResult.TODO;
                    }
                }
            }
            // 凭证已不在待领清单里：视为已领到；但一次都没拉到列表时不可据此判定
            return anyFetched ? TaskAttemptPolicy.ProbeResult.RECEIVED : TaskAttemptPolicy.ProbeResult.UNKNOWN;
        }
        catch (Throwable t) {
            Log.error(TAG + " probePointCertStatus err:");
            Log.printStackTrace(TAG, t);
            return TaskAttemptPolicy.ProbeResult.UNKNOWN;
        }
    }

    private void queryPointCert(int page, int pageSize) {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryPointCert(page, pageSize));
            TimeUtil.sleep(500);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            boolean hasNextPage = jo.optBoolean("hasNextPage", false);
            JSONArray jaCertList = jo.optJSONArray("certList");
            if (jaCertList == null) {
                return;
            }
            for (int i = 0; i < jaCertList.length(); i++) {
                jo = jaCertList.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                String bizTitle = jo.optString("bizTitle", "");
                //黑名单任务跳过
                if (AntMemberTaskList.getValue().contains(bizTitle)) {
                    continue;
                }
                String id = jo.optString("id", "");
                int pointAmount = jo.optInt("pointAmount", 0);
                jo = new JSONObject(AntMemberRpcCall.receivePointByUser(id));
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    Log.member("会员任务🎖️领取[" + bizTitle + "]奖励#获得[" + pointAmount + "积分]");
                } else {
                    // 领奖收口：先按积分凭证列表复核"已领到"，未确认才交自动拉黑（顺序由 TaskAward 固定）
                    // 失败响应另存 final：jo 在循环里会被反复赋值，不能直接被 lambda 捕获
                    final JSONObject failJo = jo;
                    TaskAward.confirmReceivedOrBlackList("会员任务🎖️领取",
                            k -> probePointCertStatus(page, pageSize, id), id, bizTitle,
                            () -> MessageUtil.checkResultCodeAndMarkTaskBlackList("AntMemberTaskList", bizTitle, failJo),
                            msg -> Log.member(msg));
                }
            }
            if (hasNextPage) {
                queryPointCert(page + 1, pageSize);
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "queryPointCert err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    /**
     * 签到页任务（会员积分）：拉取签到页任务列表并逐类推进。
     * <p>BROWSE 类走 {@link #doBrowseTask(JSONArray)}，其余类型交给
     * {@link ExtensionsHandle#handleAlphaRequest} 的 doMoreTask 分支；
     * 只要这一轮有推进就重新拉一次，直到没有可做的为止。
     * <p>RPC 之间用 {@link #randomSleep(int, int)} 拉开随机间隔，模拟人工节奏、降低风控。
     *
     * @return 是否成功取到任务列表；取不到（风控/1009/无列表）返回 false
     */
    private boolean signPageTaskList() {
        boolean obtained = false;
        try {
            // 当日已确认连续取不到列表(风控/1009)：本轮及后续轮次都不再请求，避免反复触发加重风控
            if (Status.hasFlagToday(FLAG_SIGN_PAGE_TASK_FAILED)) {
                Log.i(TAG, "今日任务列表获取失败(风控)，跳过");
                return false;
            }
            // 分页拉取签到页任务。原先无 pageNo，签到页任务多于 1 页时只会处理第一页。
            // 服务端若忽略 pageNo（恒返回第一页），下面的 id 去重会在第二页立刻结束，
            // 行为与原先「只查一次」完全一致，故本改动是安全的。
            String session = java.util.UUID.randomUUID().toString();
            Set<Long> seenTaskIds = new HashSet<>();
            for (int page = 1; page <= MAX_SIGN_PAGE; page++) {
                boolean hasNextPage = false;
                // 本页重查次数：任务有推进才重查，但必须有上限——
                // 服务端「上报成功但状态不前进」时会一直置 doubleCheck，无界重查既刷不出结果又加重风控
                int recheck = 0;
                while (true) {
                    JSONObject jo = new JSONObject(AntMemberRpcCall.signPageTaskList(page, session));
                    randomSleep(1200, 2200);
                    boolean doubleCheck = false;
                    if (!MessageUtil.checkResultCode(TAG + " signPageTaskList", jo)) {
                        if (!obtained) {
                            // 1009 是服务端限流：命中后通常持续数小时，重试只会延长风控窗口，当日直接停手；
                            // 其它失败按「连续 N 次」记账，一次抖动不再废掉整天
                            if (isRiskControl(jo)) {
                                Status.flagToday(FLAG_SIGN_PAGE_TASK_FAILED);
                                Log.record("会员任务⏭️任务列表被限流(1009)，今日不再重试");
                            } else {
                                handleFetchFailure("接口返回失败");
                            }
                        }
                        return false;
                    }
                    if (!jo.has("categoryTaskList")) {
                        Log.i(TAG, "signPageTaskList 无 categoryTaskList 字段");
                        if (!obtained) {
                            handleFetchFailure("无 categoryTaskList 字段");
                        }
                        return false;
                    }
                    JSONArray categoryTaskList = jo.optJSONArray("categoryTaskList");
                    if (categoryTaskList == null) {
                        break;
                    }
                    // 首页就没有任务列表：说明今日取不到任务(风控/1009 时也表现为空)，按失败记账。
                    // 后续页为空只是分页到底，不能据此记账（否则会连带跳过本日的其它任务接口）。
                    if (categoryTaskList.length() == 0) {
                        if (page == 1) {
                            Log.i(TAG, "signPageTaskList 任务列表为空");
                            if (!obtained) {
                                handleFetchFailure("任务列表为空");
                            }
                            return false;
                        }
                        break;
                    }
                    // 真正拿到任务才清失败计数：只有「连续」失败才按风控处理，零星失败不该累积。
                    // 放在空列表判断之后，否则「每次都是空列表」会一直把计数清零、永远到不了上限。
                    if (Status.getIntFlagToday(INT_FLAG_SIGN_PAGE_FETCH_FAIL) > 0) {
                        Status.setIntFlagToday(INT_FLAG_SIGN_PAGE_FETCH_FAIL, 0);
                    }
                    obtained = true;
                    // 本页是否出现了没见过的任务 id：一个都没有说明分页到底了
                    boolean anyNewTask = false;
                    for (int i = 0; i < categoryTaskList.length(); i++) {
                        JSONObject category = categoryTaskList.optJSONObject(i);
                        if (category == null) {
                            continue;
                        }
                        // 先判断该分类有没有任务列表：无列表说明没有可做的任务，不做 doMoreTask 上报
                        JSONArray taskList = category.optJSONArray("taskList");
                        if (taskList == null || taskList.length() == 0) {
                            continue;
                        }
                        for (int k = 0; k < taskList.length(); k++) {
                            JSONObject task = taskList.optJSONObject(k);
                            JSONObject cfg = task == null ? null : task.optJSONObject("taskConfigInfo");
                            if (cfg == null && task != null) {
                                cfg = task.optJSONObject("simpleTaskConfig");
                            }
                            if (cfg == null) {
                                continue;
                            }
                            // 登记任务名到黑名单候选项：signPageTaskList 的任务(含广告任务)不在其它列表里，否则设置页搜不到。
                            // 广告任务与会员任务分开登记：两个下拉框各显示自己的候选，不能互相覆盖。
                            String taskName = cfg.optString("name", "");
                            if (taskName.isEmpty()) {
                                taskName = cfg.optString("title", "");
                            }
                            if (!taskName.isEmpty()) {
                                if (isAdTask(task)) {
                                    AntMemberAdTaskListMap.add(taskName, taskName);
                                } else {
                                    AntMemberTaskListMap.add(taskName, taskName);
                                }
                            }
                            // 分页去重键：旧结构 id，新结构 configId
                            if (cfg.has("id")) {
                                if (seenTaskIds.add(cfg.optLong("id", 0L))) {
                                    anyNewTask = true;
                                }
                            }
                            else if (cfg.has("configId") && seenTaskIds.add(cfg.optLong("configId"))) {
                                anyNewTask = true;
                            }
                        }
                        String type = category.optString("type");
                        // 组类型不可靠：type 不是 BROWSE 的组里也可能混着浏览类任务，
                        // 例如「做任务赚积分」组（type=OTHERS）里的「逛一逛淘宝斗地主」，
                        // 其 targetBusiness 是 BROWSE#UNLIMITED#xxx。只按组类型过滤会把这类整组丢掉。
                        // 所以这里一律按任务自身的 targetBusiness 挑出浏览类来处理。
                        JSONArray browseOnly = pickBrowseTask(taskList);
                        if (browseOnly.length() > 0) {
                            // 必须用 |= ：写成 doubleCheck = doBrowseTask(...) || doubleCheck 时，
                            // 前一个分类推进成功后右侧被短路，本分类的任务就不再执行了
                            doubleCheck |= doBrowseTask(browseOnly);
                        }
                        // 广告任务必须单独挑：pickBrowseTask 按「targetBusiness 首段是 BROWSE」筛选，
                        // 而广告任务按定义（adTask=true 且无 targetBusiness）根本不可能命中它，
                        // 所以只走 pickBrowseTask 时签到页里的广告任务被整批漏掉，
                        // doAdTask / markAdTaskBlackList 永远不执行——表现为「广告任务没跑、黑名单一直空」。
                        // pickBrowseTask 的判定保持原样，这里用同一份 isAdTask 判据另取一份，
                        // 交给同一个 doBrowseTask 处理（开关、黑名单、浏览时长都在里面，不重复实现）。
                        JSONArray adOnly = pickAdTask(taskList);
                        if (adOnly.length() > 0) {
                            doubleCheck |= doBrowseTask(adOnly, true);
                        }
                        if (!Objects.equals("BROWSE", type)) {
                            ExtensionsHandle.handleAlphaRequest("antMember", "doMoreTask", category);
                            randomSleep(1500, 3000);
                        }
                    }
                    // 空映射不落盘，否则会把磁盘上已有的任务名整份覆盖掉
                    if (!AntMemberTaskListMap.getMap().isEmpty()) {
                        AntMemberTaskListMap.save();
                    }
                    if (!AntMemberAdTaskListMap.getMap().isEmpty()) {
                        AntMemberAdTaskListMap.save();
                    }
                    if (doubleCheck) {
                        // 本页仍有任务被推进：重查本页，但最多几遍，防止无界重查
                        if (++recheck > MAX_RECHECK_ROUNDS) {
                            Log.i(TAG, "会员任务列表重拉达到上限，本轮停止");
                            hasNextPage = anyNewTask;
                            break;
                        }
                        continue;
                    }
                    hasNextPage = anyNewTask;
                    break;
                }
                if (!hasNextPage) {
                    break;
                }
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "signPageTaskList err:");
            Log.printStackTrace(TAG, t);
            if (!obtained) {
                handleFetchFailure("请求异常");
            }
        }
        return obtained;
    }

    /**
     * 取数失败的处置。
     * <p>原实现「取不到列表就置当日标记」，一次网络抖动或服务端繁忙(102)就让会员任务
     * 整天停摆；改为累计到 {@link #MAX_FETCH_FAILURES} 次才停手，
     * 既给临时失败留重试机会，也避免一天之内反复撞风控。
     */
    private void handleFetchFailure(String reason) {
        int failures = Status.getIntFlagToday(INT_FLAG_SIGN_PAGE_FETCH_FAIL) + 1;
        Status.setIntFlagToday(INT_FLAG_SIGN_PAGE_FETCH_FAIL, failures);
        if (failures >= MAX_FETCH_FAILURES) {
            Status.flagToday(FLAG_SIGN_PAGE_TASK_FAILED);
            Log.record("会员任务⏭️任务列表连续" + failures + "次获取失败(" + reason + ")，今日不再重试");
        } else {
            Log.i(TAG, "任务列表获取失败(" + reason + ")，第" + failures + "/" + MAX_FETCH_FAILURES + "次，稍后重试");
        }
    }

    /**
     * 服务端限流(1009「人气太旺」)判定：字段名各接口不统一，逐个兜一遍。
     * <p>限流不是「今日没任务」，但重试只会延长风控窗口，命中即当日停手。
     */
    private static boolean isRiskControl(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        String[] fields = {"error", "errorTip", "code", "resultCode"};
        for (String field : fields) {
            if ("1009".equals(jo.optString(field, ""))) {
                return true;
            }
        }
        String msg = jo.optString("errorMessage", "");
        return msg.contains("人气太旺");
    }

    /**
     * 日志标签：广告任务用「会员广告任务」，其余用「会员任务」。
     *
     * <p>为什么需要：两类任务共用同一条执行/跳过代码，日志前缀写死成「会员任务」时，
     * 广告任务的申请失败、完成失败在日志里全都冒充「会员任务」，用户看到「会员任务跳过」
     * 却不知道到底是普通会员任务还是广告任务没做成，排查时无从下手。
     * 广告路径固定传 true，会员路径传 false。
     */
    private static String labelFor(boolean adOnly) {
        return adOnly ? "会员广告任务" : "会员任务";
    }

    /**
     * 广告任务判定：adTask=true 且无 targetBusiness。
     * <p>运行期过滤（{@link #doBrowseTask(JSONObject, int, int, boolean)}）与候选项登记共用同一判据，
     * 避免两处判据漂移：一处改了另一处没跟上，任务就会既登记错列表又跑错分支。
     */
    private static boolean isAdTask(JSONObject task) {
        if (task == null || !task.optBoolean("adTask")) {
            return false;
        }
        JSONObject cfg = task.optJSONObject("taskConfigInfo");
        if (cfg == null) {
            cfg = task.optJSONObject("simpleTaskConfig");
        }
        JSONArray tb = cfg == null ? null : cfg.optJSONArray("targetBusiness");
        if (tb == null || tb.length() == 0) {
            tb = task.optJSONArray("targetBusiness");
        }
        if (tb != null && tb.length() > 0) {
            return false;
        }
        return task.optString("targetBusiness", "").isEmpty();
    }
    
    /**
     * 会员任务阶段奖励领取。
     * <p>会员任务推进到某个阶段后，服务端会在 {@code availableTaskProcessList} 下发独立的
     * 阶段奖励条目（{@code stageProcessList[].stageStatus == "COMPLETE"}），
     * 这些奖励<b>不会</b>被 {@code queryPointCert} 的「一键领积分」覆盖，需要单独调 award 接口。
     * <p>同一 ({@code taskProcessId}, {@code awardRelatedOutBizNo}) 只领一次（服务端在
     * {@code retryable=false} 时会拒绝重复请求，去重能省掉这些噪音）。
     * <p>每领一项之间随机等待，模拟人工节奏。
     */
    private void collectMemberTaskProcessAwards() {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryMemberTaskProcessList());
            randomSleep(800, 1800);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONArray taskProcessList = jo.optJSONArray("availableTaskProcessList");
            if (taskProcessList == null || taskProcessList.length() == 0) {
                return;
            }
            Set<String> seen = new HashSet<>();
            int claimedCount = 0;
            for (int i = 0; i < taskProcessList.length(); i++) {
                JSONObject taskProcess = taskProcessList.optJSONObject(i);
                if (taskProcess == null) {
                    continue;
                }
                String taskProcessId = taskProcess.optString("taskProcessId", "");
                if (taskProcessId.isEmpty()) {
                    continue;
                }
                JSONObject taskConfig = taskProcess.optJSONObject("taskConfig");
                String title = taskConfig != null ? taskConfig.optString("title", "") : "";
                if (title.isEmpty()) {
                    title = taskProcess.optString("title", "会员任务");
                }
                JSONArray stageProcessList = taskProcess.optJSONArray("stageProcessList");
                if (stageProcessList == null) {
                    continue;
                }
                for (int k = 0; k < stageProcessList.length(); k++) {
                    JSONObject stage = stageProcessList.optJSONObject(k);
                    if (stage == null) {
                        continue;
                    }
                    if (!"COMPLETE".equalsIgnoreCase(stage.optString("stageStatus", ""))) {
                        continue;
                    }
                    String awardOutBizNo = stage.optString("awardRelatedOutBizNo", "");
                    if (awardOutBizNo.isEmpty()) {
                        continue;
                    }
                    if (!seen.add(taskProcessId + "#" + awardOutBizNo)) {
                        continue;
                    }
                    int stageIndex = stage.optInt("stageIndex", k + 1);
                    int awardPoint = stage.optInt("awardPoint", 0);
                    JSONObject awardJo = new JSONObject(
                            AntMemberRpcCall.awardMemberTaskProcess(awardOutBizNo, taskProcessId));
                    randomSleep(800, 1800);
                    if (!MessageUtil.checkResultCode(TAG, awardJo)) {
                        Log.record("会员任务[" + title + "]#阶段奖励领取失败");
                        continue;
                    }
                    claimedCount++;
                    String stageSuffix = stageIndex > 0 ? "-阶段" + stageIndex : "";
                    if (awardPoint > 0) {
                        Log.member("会员任务🎖️[" + title + stageSuffix + "]#获得[" + awardPoint + "积分]");
                    } else {
                        Log.member("会员任务🎖️[" + title + stageSuffix + "]#领取阶段奖励");
                    }
                }
            }
            if (claimedCount > 0) {
                Log.record("会员任务[阶段奖励]#本次领取" + claimedCount + "项");
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "collectMemberTaskProcessAwards err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 查询所有状态任务列表（签到广告任务，sourceBusiness=signInAd）
     */
    private void queryAllStatusTaskList() {
        queryAllStatusTaskList(0);
    }

    /**
     * 查询所有状态任务列表（签到广告任务，sourceBusiness=signInAd）。
     *
     * <p>原实现「有推进就整段递归再查一次」，服务端上报成功但状态不前进时是无界递归，
     * 会把限流窗口一直拉长；改为带重拉上限的递归（{@link #MAX_RECHECK_ROUNDS}）。
     *
     * @param recheck 已经重拉过的次数
     */
    private void queryAllStatusTaskList(int recheck) {
        try {
            // 该列表被限流(1009)时当日不再请求。注意这里用的是**它自己**的标记：
            // 原先与签到页列表共用一个标记，签到页被限流会连带把这条列表也停掉
            if (Status.hasFlagToday(FLAG_QUERY_ALL_TASK_FAILED)) {
                Log.i(TAG, "今日可领任务列表被限流，跳过");
                return;
            }
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryAllStatusTaskList());
            randomSleep(1200, 2200);
            // 该接口成功时只返回 ariverRpcTraceId + availableTaskList，没有 success 也没有 resultCode，
            // 用通用的 checkResultCode 会一律判失败（原先就是这样，可做列表永远取不到）。
            // 故以业务字段为准：有 availableTaskList 即成功，否则再走通用判定。
            if (!jo.has("availableTaskList") && !MessageUtil.checkResultCode(TAG, jo)) {
                if (isRiskControl(jo)) {
                    Status.flagToday(FLAG_QUERY_ALL_TASK_FAILED);
                    Log.record("会员任务⏭️可领任务列表被限流(1009)，今日不再重试");
                } else {
                    Log.i(TAG, "queryAllStatusTaskList 接口返回失败: " + truncate(jo.toString(), 160));
                }
                return;
            }
            JSONArray availableTaskList = jo.optJSONArray("availableTaskList");
            // 风控(如 1009)时列表可能缺失或为空，此时不做任何任务处理，避免加重风控
            if (availableTaskList == null || availableTaskList.length() == 0) {
                Log.i(TAG, "queryAllStatusTaskList 无可做任务列表");
                return;
            }
            if (doBrowseTask(availableTaskList)) {
                // 有推进才重查；重拉上限防止「上报成功但状态不前进」时无界递归
                if (recheck + 1 > MAX_RECHECK_ROUNDS) {
                    Log.i(TAG, "可领任务列表重拉达到上限，本轮停止");
                    return;
                }
                queryAllStatusTaskList(recheck + 1);
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "queryAllStatusTaskList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /** 日志用的截断：失败响应可能整段回显请求参数，原样打印会把日志刷爆 */
    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    /**
     * 跳过原因每日只记一次。
     * <p>会员任务每轮都会扫一遍列表，同一任务的跳过原因若每轮都打印，
     * 一天下来会把其它日志全冲掉；记一次足够用来排查「有任务却没做」。
     */
    private static void logSkipOnce(String flag, String message) {
        if (Status.hasFlagToday(flag)) {
            return;
        }
        Status.flagToday(flag);
        Log.i(TAG, message);
    }
    
    // 生活记录
    private void promise() {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.promiseQueryHome());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            jo = jo.optJSONObject("data");
            if (jo == null) {
                return;
            }
            JSONArray promiseSimpleTemplates = jo.optJSONArray("promiseSimpleTemplates");
            if (promiseSimpleTemplates == null) {
                return;
            }
            for (int i = 0; i < promiseSimpleTemplates.length(); i++) {
                jo = promiseSimpleTemplates.optJSONObject(i);
                if (jo == null) {
                    continue;
                }
                String templateId = jo.optString("templateId", "");
                String promiseName = jo.optString("promiseName", "");
                String status = jo.optString("status", "");
                if ("un_join".equals(status) && promiseList.getValue().contains(templateId)) {
                    promiseJoin(querySingleTemplate(templateId));
                }
                PromiseSimpleTemplateIdMap.add(templateId, promiseName);
            }
            PromiseSimpleTemplateIdMap.save(UserIdMap.getCurrentUid());
        }
        catch (Throwable t) {
            Log.i(TAG, "promise err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    private JSONObject querySingleTemplate(String templateId) {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.querySingleTemplate(templateId));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return null;
            }
            jo = jo.optJSONObject("data");
            if (jo == null) {
                return null;
            }
            JSONObject result = new JSONObject();
            
            result.put("joinFromOuter", false);
            result.put("templateId", jo.optString("templateId", ""));
            result.put("autoRenewStatus", Boolean.valueOf(jo.optString("autoRenewStatus", "")));
            
            JSONObject joinGuarantyRule = jo.optJSONObject("joinGuarantyRule");
            if (joinGuarantyRule == null) {
                return null;
            }
            // canSelectValues 是字符串数组，直接 [0] 在缺失/空数组时抛 JSONException，
            // 整个模板构造都返回 null；这里判空后返回 null，语义与其它必填字段一致
            JSONArray joinGuarantyValues = joinGuarantyRule.optJSONArray("canSelectValues");
            if (joinGuarantyValues == null || joinGuarantyValues.length() == 0) {
                Log.record("会员模板 跳过[" + jo.optString("templateId", "") + "]#缺少字段 joinGuarantyRule.canSelectValues");
                return null;
            }
            joinGuarantyRule.put("selectValue", joinGuarantyValues.getString(0));
            joinGuarantyRule.remove("canSelectValues");
            result.put("joinGuarantyRule", joinGuarantyRule);
            
            JSONObject joinRule = jo.optJSONObject("joinRule");
            if (joinRule == null) {
                return null;
            }
            JSONArray joinRuleValues = joinRule.optJSONArray("canSelectValues");
            if (joinRuleValues == null || joinRuleValues.length() == 0) {
                Log.record("会员模板 跳过[" + jo.optString("templateId", "") + "]#缺少字段 joinRule.canSelectValues");
                return null;
            }
            joinRule.put("selectValue", joinRuleValues.getString(0));
            joinRule.remove("joinRule");
            result.put("joinRule", joinRule);
            
            JSONObject periodTargetRule = jo.optJSONObject("periodTargetRule");
            if (periodTargetRule == null) {
                return null;
            }
            JSONArray periodTargetValues = periodTargetRule.optJSONArray("canSelectValues");
            if (periodTargetValues == null || periodTargetValues.length() == 0) {
                Log.record("会员模板 跳过[" + jo.optString("templateId", "") + "]#缺少字段 periodTargetRule.canSelectValues");
                return null;
            }
            periodTargetRule.put("selectValue", periodTargetValues.getString(0));
            periodTargetRule.remove("canSelectValues");
            result.put("periodTargetRule", periodTargetRule);
            
            JSONObject dataSourceRule = jo.optJSONObject("dataSourceRule");
            if (dataSourceRule == null) {
                return null;
            }
            JSONArray dataSourceValues = dataSourceRule.optJSONArray("canSelectValues");
            JSONObject firstDataSource = dataSourceValues == null ? null : dataSourceValues.optJSONObject(0);
            if (firstDataSource == null) {
                Log.record("会员模板 跳过[" + jo.optString("templateId", "") + "]#缺少字段 dataSourceRule.canSelectValues");
                return null;
            }
            dataSourceRule.put("selectValue", firstDataSource.optString("merchantId", ""));
            dataSourceRule.remove("canSelectValues");
            result.put("dataSourceRule", dataSourceRule);
            return result;
        }
        catch (Throwable t) {
            Log.i(TAG, "querySingleTemplate err:");
            Log.printStackTrace(TAG, t);
        }
        return null;
    }
    
    private void promiseJoin(JSONObject data) {
        if (data == null) {
            return;
        }
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.promiseJoin(data));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            jo = jo.optJSONObject("data");
            if (jo == null) {
                return;
            }
            String promiseName = jo.optString("promiseName", "");
            Log.member("生活记录📝加入[" + promiseName + "]");
        }
        catch (Throwable t) {
            Log.i(TAG, "promiseJoin err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    // 查询持续做明细任务
    private JSONObject promiseQueryDetail(String recordId) throws JSONException {
        JSONObject jo = new JSONObject(AntMemberRpcCall.promiseQueryDetail(recordId));
        if (!jo.optBoolean("success")) {
            return null;
        }
        return jo;
    }
    
    // 蚂蚁积分-做浏览任务
    /**
     * 从任意分类里挑出 targetBusiness 首段为 BROWSE 的任务。
     *
     * <p>分类自带的 type 字段并不可靠——非 BROWSE 组里也可能夹着浏览类任务，
     * 按组过滤会把它们整组丢掉，所以按任务自身判断。
     */
    private static JSONArray pickBrowseTask(JSONArray taskList) {
        JSONArray picked = new JSONArray();
        if (taskList == null) {
            return picked;
        }
        for (int i = 0; i < taskList.length(); i++) {
            JSONObject task = taskList.optJSONObject(i);
            if (task == null) {
                continue;
            }
            // 与 doBrowseTask 保持一致的取法：
            // 旧结构在 taskConfigInfo、新结构在 simpleTaskConfig，部分版本提到 task 顶层
            JSONObject taskConfigInfo = task.optJSONObject("taskConfigInfo");
            JSONObject simpleTaskConfig = task.optJSONObject("simpleTaskConfig");
            JSONObject config = taskConfigInfo != null ? taskConfigInfo : simpleTaskConfig;

            JSONArray targetBusinessArr = null;
            if (config != null) {
                targetBusinessArr = config.optJSONArray("targetBusiness");
            }
            if (targetBusinessArr == null || targetBusinessArr.length() == 0) {
                targetBusinessArr = task.optJSONArray("targetBusiness");
            }
            String targetBusiness = "";
            if (targetBusinessArr != null && targetBusinessArr.length() > 0) {
                targetBusiness = targetBusinessArr.optString(0, "");
            }
            if (targetBusiness.isEmpty()) {
                if (config != null) {
                    targetBusiness = config.optString("targetBusiness", "");
                }
                if (targetBusiness.isEmpty()) {
                    targetBusiness = task.optString("targetBusiness", "");
                }
            }
            if (targetBusiness.startsWith("BROWSE")) {
                picked.put(task);
            }
        }
        return picked;
    }

    /**
     * 从任意分类里挑出**广告任务**（{@code adTask=true} 且没有 targetBusiness）。
     *
     * <p>为什么不复用 {@link #pickBrowseTask}：它要求 targetBusiness 首段是 BROWSE，
     * 而广告任务按定义就没有 targetBusiness（见 {@link #isAdTask}），两者互斥，
     * 所以广告任务永远不会出现在 pickBrowseTask 的结果里。原先只有「可领任务列表」
     * 这一条链能把广告任务送进 {@link #doBrowseTask}，签到页里的广告任务被整批漏掉。
     *
     * <p>判定统一调 {@link #isAdTask}，与运行期过滤、候选项登记同一判据，避免三处漂移。
     */
    private static JSONArray pickAdTask(JSONArray taskList) {
        JSONArray picked = new JSONArray();
        if (taskList == null) {
            return picked;
        }
        for (int i = 0; i < taskList.length(); i++) {
            JSONObject task = taskList.optJSONObject(i);
            if (isAdTask(task)) {
                picked.put(task);
            }
        }
        return picked;
    }

    private Boolean doBrowseTask(JSONArray taskList) {
        return doBrowseTask(taskList, false);
    }

    /**
     * @param adOnly 本批是否只装了广告任务（{@code pickAdTask} 挑出来的那批）。
     *               仅用于日志前缀：混合列表里还得按任务自身判据 {@link #isAdTask} 逐个修正。
     */
    private Boolean doBrowseTask(JSONArray taskList, boolean adOnly) {
        boolean doubleCheck = false;
        try {
            for (int i = 0; i < taskList.length(); i++) {
                JSONObject task = taskList.optJSONObject(i);
                if (task == null) {
                    continue;
                }
                if (task.optBoolean("hybrid", false)) {
                    // extInfo 缺失时链式裸取抛异常；即使存在，Integer.parseInt("") 也会抛 NumberFormatException，
                    // 直接改用 optInt，缺字段按 0 计
                    JSONObject extInfo = task.optJSONObject("extInfo");
                    if (extInfo == null) {
                        Log.record(labelFor(adOnly) + "⏭️跳过[" + task.optString("title", "") + "]#缺少字段 extInfo");
                        continue;
                    }
                    int periodCurrentCount = extInfo.optInt("PERIOD_CURRENT_COUNT", 0);
                    int periodTargetCount = extInfo.optInt("PERIOD_TARGET_COUNT", 0);
                    int count = periodTargetCount > periodCurrentCount ? periodTargetCount - periodCurrentCount : 0;
                    if (count > 0) {
                        // 必须用 |= ：写成 doubleCheck = doubleCheck || doBrowseTask(...) 时，
                        // 前一个任务成功后右侧被短路，列表里后续任务不再执行
                        doubleCheck |= doBrowseTask(task, periodTargetCount, periodTargetCount, adOnly);
                    }
                }
                else {
                    doubleCheck |= doBrowseTask(task, 1, 1, adOnly);
                }
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "doBrowseTask err:");
            Log.printStackTrace(TAG, t);
        }
        return doubleCheck;
    }

    /**
     * @param adOnly 调用方是否明确只处理广告任务（{@code pickAdTask} 挑出来的那批）；
     *               混合列表传 false，靠 {@link #isAdTask} 逐个修正标签
     */
    private Boolean doBrowseTask(JSONObject task, int left, int right, boolean adOnly) {
        boolean doubleCheck = false;
        // 广告任务打「会员广告任务」前缀，会员任务打「会员任务」前缀。
        // 为什么不能只按入口参数区分：「可领任务列表」那条链里两类任务是混着发下来的，
        // 只按 adOnly 打标签，广告任务的失败/完成就会显示成「会员任务」，排查时根本分不出是谁。
        String label = labelFor(adOnly);
        try {
            // 旧结构用 taskConfigInfo(name/id/awardParam/targetBusiness)，新结构改用 simpleTaskConfig(title/configId/stageVOList)，
            // 且 targetBusiness 提到 task 顶层；两种结构都要兼容，缺配置时跳过而不是抛异常
            JSONObject taskConfigInfo = task.optJSONObject("taskConfigInfo");
            JSONObject simpleTaskConfig = task.optJSONObject("simpleTaskConfig");
            JSONObject config = taskConfigInfo != null ? taskConfigInfo : simpleTaskConfig;
            if (config == null) {
                Log.record(label + "⏭️跳过#缺少任务配置");
                return false;
            }
            String name = config.optString("name", "");
            if (name.isEmpty()) {
                name = config.optString("title", "");
            }
            // 拿到任务名后再按任务自身判据修正一次标签：广告任务无论从哪条链进来都算「会员广告任务」
            if (isAdTask(task)) {
                label = labelFor(true);
            }
            //黑名单任务跳过
            if (AntMemberTaskList.getValue().contains(name)) {
                // 每日只记一次：排查「列表里有任务却没做」时够用，又不至于每轮刷屏
                logSkipOnce("antmember::skipBlack::" + name, label + "⏭️跳过[" + name + "]#在黑名单");
                return false;
            }
            Long id = config.has("id") ? config.optLong("id") : config.optLong("configId");
            String awardParamPoint = taskAwardPoint(config);
            JSONArray targetBusinessArr = config.optJSONArray("targetBusiness");
            if (targetBusinessArr == null || targetBusinessArr.length() == 0) {
                targetBusinessArr = task.optJSONArray("targetBusiness");
            }
            if (targetBusinessArr == null || targetBusinessArr.length() == 0) {
                String tb = task.optString("targetBusiness", "");
                if (!tb.isEmpty()) {
                    targetBusinessArr = new JSONArray().put(tb);
                }
            }
            if (targetBusinessArr == null || targetBusinessArr.length() == 0) {
                // 广告任务(adTask=true)没有 targetBusiness，走广告任务申请->等待->完成流程。
                // 判定统一走 isAdTask，与候选项登记用同一判据，避免两处漂移
                if (isAdTask(task)) {
                    // 独立开关：默认关闭（每个广告至少 15 秒，收益只有积分）
                    if (!enableAdTask.getValue()) {
                        logSkipOnce("antmember::skipAdOff::" + name, label + "⏭️跳过[" + name + "]#广告任务开关未开");
                        return false;
                    }
                    // 独立黑名单：做不了的广告任务可以在这里排除
                    if (AntMemberAdTaskList.getValue().contains(name)) {
                        logSkipOnce("antmember::skipAdBlack::" + name, label + "⏭️跳过[" + name + "]#在黑名单中");
                        return false;
                    }
                    return doAdTask(task, config, name, awardParamPoint);
                }
                Log.record(label + "⏭️跳过[" + name + "]#无 targetBusiness 配置");
                return false;
            }
            String targetBusiness = targetBusinessArr.getString(0);
            // targetBusiness 格式为 bizType#bizSubType#bizParam，第 1 段是 bizType。
            // 仅处理 BROWSE 类任务：其它类型（如 CALL_APP）与 executeTask 固定的 bizType=BROWSE
            // 组合不被服务端支持，跳过并打当日标记，避免每轮 applyTask/executeTask 反复失败刷屏
            String[] targetBusinessArray = targetBusiness.split("#");
            if (targetBusinessArray.length < 2 || !"BROWSE".equals(targetBusinessArray[0])) {
                String bizType = targetBusinessArray.length > 0 ? targetBusinessArray[0] : "";
                if (!Status.hasFlagToday("antmember::skipBizType::" + name)) {
                    Log.record(label + "⏭️跳过[" + name + "]#非浏览类任务(" + bizType + ")");
                    Status.flagToday("antmember::skipBizType::" + name);
                }
                return false;
            }
            for (int i = left; i <= right; i++) {
                JSONObject jo = new JSONObject(AntMemberRpcCall.applyTask(name, id));
                sleepWithJitter(300);
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    // 失败原因原先完全被吞掉：只看到「列表里有任务却没收益」，无法判断是风控还是任务本身
                    logSkipOnce("antmember::applyFail::" + name,
                            label + "⏭️跳过[" + name + "]#申请失败: " + truncate(jo.toString(), 160));
                    continue;
                }
                String bizType;
                String bizParam;
                String bizSubType;
                if (targetBusinessArray.length > 2) {
                    bizType = targetBusinessArray[0];
                    bizSubType = targetBusinessArray[1];
                    bizParam = targetBusinessArray[2];
                }
                else {
                    bizType = "BROWSE";
                    bizSubType = targetBusinessArray[0];
                    bizParam = targetBusinessArray[1];
                }
                jo = new JSONObject(AntMemberRpcCall.executeTask(bizParam, bizSubType, bizType));
                sleepWithJitter(300);
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    logSkipOnce("antmember::execFail::" + name,
                            label + "⏭️跳过[" + name + "]#上报失败: " + truncate(jo.toString(), 160));
                    continue;
                }
                String ex = left == right && left == 1 ? "" : "(" + (i + 1) + "/" + right + ")";
                Log.member(label + "🎖️完成[" + name + ex + "]#获得[" + awardParamPoint + "积分]");
                doubleCheck = true;
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "doBrowseTask err:");
            Log.printStackTrace(TAG, t);
        }
        return doubleCheck;
    }

    // 广告任务: 申请(applyAdTask) -> 等待浏览时长 -> 完成(taskFinish)
    private Boolean doAdTask(JSONObject task, JSONObject config, String name, String awardParamPoint) {
        // 广告任务路径的日志统一用「会员广告任务」前缀，别让它在日志里冒充「会员任务」
        String label = labelFor(true);
        try {
            // 同一轮里签到页与「可领任务列表」会给出同一批广告任务，重复执行只会白等一次浏览时长。
            // 只做同轮去重：失败了下一轮仍然会重试，不影响重试策略。
            if (!adTaskTriedThisRun.add(name)) {
                return false;
            }
            JSONObject extMap = task.optJSONObject("lightsAdExtMap");
            if (extMap == null) {
                // 结构缺参数重试也不会变，每轮刷一条没有信息量：每天记一次即可
                logSkipOnce("antmember::adNoExt::" + name, label + "⏭️跳过[" + name + "]#广告任务缺少扩展参数");
                return false;
            }
            String bizId = extMap.optString("bizId", "");
            String adId = extMap.optString("adId", "");
            if (bizId.isEmpty() || adId.isEmpty()) {
                logSkipOnce("antmember::adNoId::" + name, label + "⏭️跳过[" + name + "]#广告任务缺少bizId/adId");
                return false;
            }
            int awardNum = 0;
            try {
                awardNum = Integer.parseInt(awardParamPoint);
            }
            catch (Throwable ignored) {
            }
            JSONObject applyJo = new JSONObject(AntMemberRpcCall.applyAdTask(bizId, adId, awardNum, extMap));
            if (!isAdTaskOk(applyJo)) {
                Log.record(label + "⏭️跳过[" + name + "]#广告任务申请失败");
                markAdTaskBlackList(applyJo, name, "申请");
                return false;
            }
            // 广告任务需浏览一段时间后才能完成，抓包约 15 秒
            int browseSeconds = config.optInt("browseSeconds", 15);
            TimeUtil.sleep(Math.max(browseSeconds, 15) * 1000L);
            JSONObject finishJo = new JSONObject(AntMemberRpcCall.taskFinish(bizId));
            if (!isAdTaskOk(finishJo)) {
                Log.record(label + "⏭️跳过[" + name + "]#广告任务完成失败");
                markAdTaskBlackList(finishJo, name, "完成");
                return false;
            }
            Log.member(label + "🎖️完成[" + name + "]#获得[" + awardNum + "积分]");
            return true;
        }
        catch (Throwable t) {
            Log.i(TAG, "doAdTask err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private boolean isAdTaskOk(JSONObject jo) {
        return jo.optBoolean("success") || "SUCCESS".equals(jo.optString("resultCode"));
    }

    /**
     * 广告任务**明确不可完成**时加入「会员广告任务 | 黑名单列表」；可重试 / 风控 / 未知一律不拉黑。
     *
     * <p>为什么需要：广告任务的申请、完成失败原先只打一行日志，做不了的任务（任务已下线、
     * 参数不被支持、广告流量风控）每轮都会被重新申请一遍——每次还要白等 15 秒浏览时长，
     * 并把日志刷满，真正有收益的任务反而被挤到后面。
     *
     * <p>为什么只有 {@link TaskBlacklist.Kind#PERMANENT} 才允许拉黑：这是项目既有约定
     * （见 {@code MessageUtil.checkResultCodeAndMarkTaskBlackList} 的守卫）。RETRYABLE（限流 /
     * 远端异常 / 网络抖动）、BUSY（102 服务端开小差）、HARD_BLOCK（1009 风控）都是**账号级、
     * 临时**状态，拉黑单个任务既解决不了问题，又会把它永久停掉；UNKNOWN 无法判断，留给下轮。
     *
     * <p>写两处，各有用途：
     * <ul>
     *   <li>{@link MessageUtil#MarkTaskBlackList}：写 {@code AntMemberAdTaskList} 字段值并落盘，
     *       这是运行期 {@code doBrowseTask} 判定黑名单的**唯一来源**（当前进程立刻生效，无需重启）；</li>
     *   <li>{@link AntMemberAdTaskListMap}：登记任务名到广告任务的**候选池**，任务下架后
     *       配置页的下拉框仍能列出它，用户看得见也删得掉。</li>
     * </ul>
     *
     * @param jo    服务端失败响应，用于分类
     * @param title 任务名（与黑名单字段里存的值同源，均取自 config 的 name/title）
     * @param stage 失败阶段（申请 / 完成），只用于日志区分
     */
    private void markAdTaskBlackList(JSONObject jo, String title, String stage) {
        // 任务名是黑名单的键，空名加进去只会得到一条永远匹配不上的脏数据
        if (title == null || title.trim().isEmpty()) {
            return;
        }
        if (TaskBlacklist.classify(jo) != TaskBlacklist.Kind.PERMANENT) {
            return;
        }
        try {
            // 复用共享入口：字段值 + 落盘（内含 ConfigV2.save），不另造一套持久化
            MessageUtil.MarkTaskBlackList("AntMember", "AntMemberAdTaskList", "会员广告任务", title);
            AntMemberAdTaskListMap.add(title, title);
            AntMemberAdTaskListMap.save();
            Log.record("会员广告任务⏭️[" + title + "]#" + stage + "失败("
                    + TaskBlacklist.permanentReason(jo) + ")，已加入广告黑名单");
        }
        catch (Throwable t) {
            // 拉黑失败不能连累任务主流程（外层还有 try，但这里失败要能看出是拉黑环节）
            Log.error("会员广告任务⏭️[" + title + "]#加入广告黑名单失败#" + stage);
            Log.printStackTrace(TAG, t);
        }
    }

    // 任务积分：旧结构 awardParam.awardParamPoint，新结构 stageVOList[0].awardParam.awardParamPoint
    private String taskAwardPoint(JSONObject config) {
        JSONObject awardParam = config.optJSONObject("awardParam");
        if (awardParam != null) {
            return awardParam.optString("awardParamPoint", "");
        }
        JSONArray stageVOList = config.optJSONArray("stageVOList");
        if (stageVOList != null && stageVOList.length() > 0) {
            JSONObject stage = stageVOList.optJSONObject(0);
            if (stage != null) {
                JSONObject stageAwardParam = stage.optJSONObject("awardParam");
                if (stageAwardParam != null) {
                    return stageAwardParam.optString("awardParamPoint", "");
                }
            }
        }
        return "";
    }
    
    private void goldTicket() {
        try {
            // 签到
            //已失效
            //goldBillCollect("\"campId\":\"CP1417744\",\"directModeDisableCollect\":true,\"from\":\"antfarm\",");
            // 收取其他
            //goldBillCollect("");
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }
    
    /**
     * 芝麻分任务处理（每日问答、公益任务、芭芭农场施肥等）
     */
    private void handleGrowthGuideTasks() {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryHome());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONObject root = new JSONObject(AntMemberRpcCall.queryGrowthBehaviorToDoList());
            if (!MessageUtil.checkResultCode(TAG, root)) {
                return;
            }
            
            // 待处理任务列表
            JSONArray toDoList = root.optJSONArray("toDoList");
            int toDoCount = toDoList == null ? 0 : toDoList.length();
            if (toDoList == null || toDoCount == 0) {
                return;
            }
            
            for (int i = 0; i < toDoList.length(); i++) {
                JSONObject task = toDoList.optJSONObject(i);
                if (task == null) {
                    continue;
                }
                
                String behaviorId = task.optString("behaviorId", "");
                String title = task.optString("title", "");
                String status = task.optString("status", "");
                String subTitle = task.optString("subTitle", "");
                
                // 公益类任务（待领取）
                if ("wait_receive".equals(status)) {
                    String openResp = AntMemberRpcCall.openBehaviorCollect(behaviorId);
                    JSONObject openJo = new JSONObject(openResp);
                    if (MessageUtil.checkResultCode(TAG, openJo)) {
                        Log.member("攒芝麻分🧾任务领取：" + title);
                    }
                    continue;
                }
                
                // 每日问答
                if ("meiriwenda".equals(behaviorId) && "wait_doing".equals(status)) {
                    if (subTitle.contains("今日已参与")) {
                        Log.member("攒芝麻分🧾[每日问答] " + subTitle + "（跳过答题）");
                        continue;
                    }
                    
                    // 查询题目
                    JSONObject quizJo = new JSONObject(AntMemberRpcCall.queryDailyQuiz(behaviorId));
                    if (!MessageUtil.checkSuccess(TAG, quizJo)) {
                        continue;
                    }
                    JSONObject data = quizJo.optJSONObject("data");
                    if (data == null) {
                        continue;
                    }
                    
                    JSONObject qVo = data.optJSONObject("questionVo");
                    if (qVo == null) {
                        continue;
                    }
                    
                    JSONObject rightAnswer = qVo.optJSONObject("rightAnswer");
                    if (rightAnswer == null) {
                        continue;
                    }
                    
                    long bizDate = data.optLong("bizDate", 0L);
                    String questionId = qVo.optString("questionId", "");
                    String questionContent = qVo.optString("questionContent", "");
                    String answerId = rightAnswer.optString("answerId", "");
                    String answerContent = rightAnswer.optString("answerContent", "");
                    
                    if (bizDate <= 0 || questionId.isEmpty() || answerId.isEmpty()) {
                        continue;
                    }
                    
                    // 提交答案
                    JSONObject pushJo = new JSONObject(AntMemberRpcCall.pushDailyQuizAnswer(behaviorId, bizDate, answerId, questionId, "RIGHT"));
                    if (MessageUtil.checkResultCode(TAG, pushJo)) {
                        Log.member("攒芝麻分🎖️[每日答题成功] " + questionContent + " | 答案=" + answerContent + "(" + answerId + ")" + (subTitle.isEmpty() ? "" : " | " + subTitle));
                    }
                }
                
                // 视频问答
                if ("shipingwenda".equals(behaviorId) && "wait_doing".equals(status)) {
                    long bizDate = System.currentTimeMillis();
                    String questionId = "question3";
                    String answerId = "A";
                    String answerType = "RIGHT";
                    
                    jo = new JSONObject(AntMemberRpcCall.pushDailyQuizAnswer(behaviorId, bizDate, answerId, questionId, answerType));
                    
                    if (MessageUtil.checkResultCode(TAG, jo)) {
                        Log.member("攒芝麻分🎖️[视频问答提交成功]");
                    }
                }
                
                // 芭芭农场施肥
                if ("babanongchang_7d".equals(behaviorId) && "wait_doing".equals(status)) {
                    
                    // 获取WUA
                    String wua = getWuaByReflection();
                    String source = "DNHZ_NC_zhimajingnangSF";
                    
                    JSONObject spreadManureData = new JSONObject(AntOrchardRpcCall.orchardSpreadManure("main", false, wua));
                    
                    if (!"100".equals(spreadManureData.optString("resultCode"))) {
                        continue;
                    }
                    
                    String taobaoDataStr = spreadManureData.optString("taobaoData", "");
                    if (taobaoDataStr.isEmpty()) {
                        continue;
                    }
                    
                    JSONObject spreadTaobaoData = new JSONObject(taobaoDataStr);
                    
                    JSONObject currentStage = spreadTaobaoData.optJSONObject("currentStage");
                    if (currentStage == null) {
                        Log.error(TAG + "GrowthGuideTasks" + "芭芭农场[缺少currentStage]");
                        continue;
                    }
                    
                    String stageText = currentStage.optString("stageText", "");
                    JSONObject statistics = spreadTaobaoData.optJSONObject("statistics");
                    int dailyAppWateringCount = statistics == null ? 0 : statistics.optInt("dailyAppWateringCount", 0);
                    
                    Log.farm("芭芭农场🌳施肥" + dailyAppWateringCount + "次[" + stageText + "]");
                    Log.member("攒芝麻分🎖️芭芭农场施肥[" + title + "]已施肥" + dailyAppWateringCount + "次");
                    
                }
            }
        }
        catch (Throwable e) {
            Log.printStackTrace(TAG + ".handleGrowthGuideTasks", e);
        }
    }
    
    // 在antMember任意类中添加反射调用方法
    private String getWuaByReflection() {
        try {
            // 1. 获取AntOrchard类
            Class<?> antOrchardClass = Class.forName("com.sesame.wu.model.task.antOrchard.AntOrchard");
            // 2. 实例化类（若方法是静态的，无需实例化）
            Object antOrchardInstance = antOrchardClass.newInstance();
            // 3. 获取私有方法getWua()
            java.lang.reflect.Method getWuaMethod = antOrchardClass.getDeclaredMethod("getWua");
            // 4. 取消访问检查
            getWuaMethod.setAccessible(true);
            // 5. 调用方法并返回结果
            return (String) getWuaMethod.invoke(antOrchardInstance);
        }
        catch (ClassNotFoundException e) {
            Log.error("未找到AntOrchard类" + e);
        }
        catch (NoSuchMethodException e) {
            Log.error("未找到getWua方法" + e);
        }
        catch (IllegalAccessException | InstantiationException | java.lang.reflect.InvocationTargetException e) {
            Log.error("调用getWua方法失败" + e);
        }
        return "";
    }
    
    public static void queryAndCollect() {
        try {
            // 1. 查询进度球状态
            String queryResp = AntMemberRpcCall.queryScoreProgress();
            if (queryResp == null || queryResp.isEmpty()) {
                return;
            }
            
            JSONObject json = new JSONObject(queryResp);
            
            // 检查 success
            if (!MessageUtil.checkSuccess(TAG, json)) {
                return;
            }
            
            JSONObject totalWait = json.optJSONObject("totalWaitProcessVO");
            if (totalWait == null) {
                return;
            }
            
            JSONArray idList = totalWait.optJSONArray("totalProgressIdList");
            if (idList == null || idList.length() == 0) {
                return;
            }
            
            // 直接传 JSONArray
            String collectResp = AntMemberRpcCall.collectProgressBall(idList);
            if (collectResp == null) {
                return;
            }
            
            JSONObject collectJson = new JSONObject(collectResp);
            int collectedAccelerateProgress = collectJson.optInt("collectedAccelerateProgress", -1);
            int currentAccelerateValue = collectJson.optInt("currentAccelerateValue", 0);
            int totalAccelerateProgress = collectJson.optInt("totalAccelerateProgress", 0);
            Log.member("攒芝麻分🎁领取#本次加速进度:" + collectedAccelerateProgress + "(总" + totalAccelerateProgress + "%)加速倍率:" + currentAccelerateValue);
        }
        catch (JSONException e) {
            Log.printStackTrace(TAG + "queryAndCollect JSON err", e);
        }
        catch (Exception e) {
            Log.printStackTrace(TAG + "queryAndCollect err", e);
        }
    }
    
    /**
     * 收取黄金票
     */
    private void goldBillCollect(String signInfo) {
        try {
            String str = AntMemberRpcCall.goldBillCollect(signInfo);
            JSONObject jsonObject = new JSONObject(str);
            if (!jsonObject.optBoolean("success")) {
                Log.i(TAG + ".goldBillCollect.goldBillCollect", jsonObject.optString("resultDesc"));
                return;
            }
            JSONObject object = jsonObject.optJSONObject("result");
            if (object == null) {
                return;
            }
            JSONArray jsonArray = object.optJSONArray("collectedList");
            if (jsonArray == null) {
                return;
            }
            int length = jsonArray.length();
            if (length == 0) {
                return;
            }
            for (int i = 0; i < length; i++) {
                Log.member("黄金票🙈[" + jsonArray.getString(i) + "]");
            }
            Log.member("黄金票🏦本次总共获得[" + JsonUtil.getValueByPath(object, "collectedCamp.amount") + "]");
        }
        catch (Throwable th) {
            Log.i(TAG, "signIn err:");
            Log.printStackTrace(TAG, th);
        }
    }
    //游戏中心任务
    
    /**
     * 批量领取玩乐豆
     */
    public static void batchReceivePointBall() {
        try {
            JSONObject jsonObject = new JSONObject(AntMemberRpcCall.batchReceivePointBall());
            if (MessageUtil.checkSuccess(TAG, jsonObject)) {
                JSONObject dataObj = jsonObject.optJSONObject("data");
                if (dataObj == null) {
                    return;
                }
                String totalAmount = dataObj.optString("totalAmount", "");
                Log.member("游戏中心🎮批量领取#获得[" + totalAmount + "玩乐豆]");
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "batchReceivePointBall err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    /**
     * 每日签到
     *
     * @return 签到是否成功
     */
    public static boolean dailySignIn() {
        try {
            JSONObject jsonObject = new JSONObject(AntMemberRpcCall.continueSignIn());
            if (MessageUtil.checkSuccess(TAG, jsonObject)) {
                // 签到成功但缺 data/autoSignInToastModule 时只影响日志文案，不能因此把签到判成失败
                JSONObject signData = jsonObject.optJSONObject("data");
                JSONObject toastModule = signData == null ? null : signData.optJSONObject("autoSignInToastModule");
                String desc = toastModule == null ? "" : toastModule.optString("desc", "");
                String beanNum = desc.substring(desc.indexOf("玩乐豆+") + 4);
                Log.member("游戏中心🎮每日签到#获得[" + beanNum + "玩乐豆]");
                return true;
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "continueSignIn err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }
    
    /**
     * 处理单个任务
     *
     * @param taskObj 任务JSON对象
     */
    public void processTask(JSONObject taskObj) {
        try {
            // 本项目仍只处理 actionType=VIEW：Sesame-M 在接入前已把这里放开成"各类都尝试一次"，
            // 那属于行为放开而非框架接入，本次不跟着改，避免把真实请求面放大
            if (!"VIEW".equals(taskObj.optString("actionType", ""))) {
                return;
            }
            
            String taskId = taskObj.optString("taskId", "");
            String subTitle = taskObj.optString("subTitle", "");
            String taskStatus = taskObj.optString("taskStatus", "");
            String actionType = taskObj.optString("actionType");
            int prizeAmount = taskObj.optInt("prizeAmount", 0);
            
            // 黑名单任务跳过：自动拉黑写的就是本列表，不认它黑名单就形同虚设
            if (AntMemberTaskList.getValue().contains(subTitle)) {
                return;
            }
            // 底线：交易/支付类任务一律不申报、一次即**永久**拉黑（不进"满 N 天解禁重试"生命周期）。
            // 本调用点的 TaskAttemptPolicy.Site 未带 bizKey/listField，handle 顶部那条通用判定到不了这里，
            // 故在此显式拦；bizKey 取值与 attemptDoTask 伪申报时一致。
            String txBizKey = taskObj.optString("bizKey", "").trim();
            if (txBizKey.isEmpty()) {
                txBizKey = taskId;
            }
            if (TaskAlternative.isTransactionTask(txBizKey)) {
                MessageUtil.MarkTaskBlackListPermanent("AntMember", "AntMemberTaskList", "会员任务", subTitle);
                Log.member("游戏中心⏭️交易/履约类[" + subTitle + "]#不申报，已永久拉黑");
                return;
            }
            // 任务未完成且需要报名（needSignUp 可能缺字段，用 optBoolean 避免整条任务被异常打断）
            if ("NOT_DONE".equals(taskStatus) && taskObj.optBoolean("needSignUp", false)) {
                JSONObject jsonObject = new JSONObject(AntMemberRpcCall.doTaskSignup(taskId));
                if (!MessageUtil.checkSuccess(TAG, jsonObject)) {
                    // 检查并标记黑名单任务
                    MessageUtil.checkResultCodeAndMarkTaskBlackList("AntMemberTaskList", subTitle, jsonObject);
                    return;
                }
            }
            
            // 执行任务：做不了的当天只试一次（见 TaskAttemptPolicy）
            // 完成与否一律以任务列表为准（探针 probeMemberStatus 复核），响应不可信；
            // 兜底后的核对交给本模块的 verifyPendingTasks，故 listField 传 null（黑名单由 verify 管）
            String sceneCode = taskObj.optString("sceneCode", "").trim();
            TaskAttemptPolicy.handle("member::game::" + taskId, subTitle, null,
                    () -> attemptDoTask(taskObj, taskId, subTitle, actionType, prizeAmount), Log::member,
                    new TaskAttemptPolicy.Site(null, "游戏中心", null, sceneCode,
                            (k) -> probeMemberStatus(taskId))
                            // 场景码取任务自带（会员各入口不同），不能用庄园的
                            .withScene(sceneCode));
        }
        catch (Throwable t) {
            Log.i(TAG, "doTask err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    /**
     * 游戏中心任务上报：doTaskSend 常被 400000040 拒绝，改用兜底方案；做不了的不写任务黑名单。
     * <p>结论按 {@link Outcome} 分类，交由 {@link TaskAttemptPolicy} 决定当天是否再试。
     */
    private static Outcome attemptDoTask(JSONObject taskObj, String taskId, String subTitle,
                                         String actionType, int prizeAmount) {
        try {
            JSONObject doTaskjo = new JSONObject(AntMemberRpcCall.doTaskSend(taskId));
            if (MessageUtil.checkSuccess(TAG, doTaskjo)) {
                Log.member("游戏中心🎮完成任务[" + subTitle + "]#待领[" + prizeAmount + "玩乐豆]");
                return Outcome.DONE;
            }
            if (MessageUtil.isRetryable(doTaskjo) || MessageUtil.isServerBusy(doTaskjo)) {
                return Outcome.RETRY;
            }
            // 另一种实现方案（见 TaskAlternative）；version 传本模块原值。
            // bizKey 优先取任务自带的：游戏中心任务流的 bizKey/gameId 与 v3 的 taskId 不是一回事
            String sceneCode = taskObj.optString("sceneCode", "").trim();
            // 本模块自行伪申报并登记同轮核对（verifyPendingTasks），故返回 FORGED 而不是交给通用类
            if (TaskAlternative.hit(doTaskjo, sceneCode)) {
                String bizKey = taskObj.optString("bizKey", "").trim();
                if (bizKey.isEmpty()) {
                    bizKey = taskId;
                }
                TaskAlternative.trigger(pendingVerifyTasks, taskId, subTitle, bizKey, sceneCode,
                        AntMemberRpcCall.DO_FARM_TASK_VERSION, sceneCode,
                        "游戏中心", msg -> Log.member(msg));
                return Outcome.FORGED;
            }
            Log.member("游戏中心⚠️未完成[" + subTitle + "]#actionType=" + actionType);
            // 检查并标记黑名单任务
            MessageUtil.checkResultCodeAndMarkTaskBlackList("AntMemberTaskList", subTitle, doTaskjo);
            return Outcome.UNABLE;
        }
        catch (Throwable t) {
            Log.error(TAG + " doTaskSend err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }
    
    /**
     * 列表状态探针：重拉游戏中心任务列表，按 taskId 匹配；仅 NOT_DONE 视为未完成（消失即已完成）。
     */
    private static TaskAttemptPolicy.ProbeResult probeMemberStatus(String taskId) {
        // 结构为 data.taskModuleList[].taskList[]；用模块数组作"列表"，statusOf 里再向下找任务
        return TaskAttemptPolicy.probeByNestedList(TAG, AntMemberRpcCall::queryModularTaskList,
                jo -> true,
                jo -> {
                    JSONObject data = jo.optJSONObject("data");
                    return data == null ? null : data.optJSONArray("taskModuleList");
                },
                module -> {
                    JSONArray tasks = module.optJSONArray("taskList");
                    if (tasks == null) {
                        return null;
                    }
                    for (int j = 0; j < tasks.length(); j++) {
                        JSONObject task = tasks.optJSONObject(j);
                        if (task == null || !taskId.equals(task.optString("taskId", "").trim())) {
                            continue;
                        }
                        String status = task.optString("taskStatus", "").trim();
                        // 状态词与通用映射不同，这里显式给出
                        if ("NOT_DONE".equals(status)) {
                            return "TODO";
                        }
                        if ("RECEIVED".equals(status)) {
                            return "RECEIVED";
                        }
                        return "FINISHED";
                    }
                    return null;
                });
    }
    
    /**
     * 查询并处理任务列表
     */
    public void queryAndProcessTaskList() {
        try {
            JSONObject jsonObject = new JSONObject(AntMemberRpcCall.queryModularTaskList());
            if (!MessageUtil.checkSuccess(TAG, jsonObject)) {
                return;
            }
            if (!jsonObject.has("data")) {
                return;
            }
            // data/taskModuleList 链式裸取，缺任一层整轮任务都不做
            JSONObject modularData = jsonObject.optJSONObject("data");
            JSONArray taskModuleList = modularData == null ? null : modularData.optJSONArray("taskModuleList");
            if (taskModuleList == null) {
                Log.record("会员任务 跳过#缺少字段 data.taskModuleList");
                return;
            }
            for (int i = 0; i < taskModuleList.length(); i++) {
                JSONObject moduleObj = taskModuleList.optJSONObject(i);
                if (moduleObj == null) {
                    continue;
                }
                JSONArray taskList = moduleObj.optJSONArray("taskList");
                if (taskList == null) {
                    continue;
                }
                for (int j = 0; j < taskList.length(); j++) {
                    JSONObject moduleTask = taskList.optJSONObject(j);
                    if (moduleTask == null) {
                        continue;
                    }
                    processTask(moduleTask);
                }
            }
            verifyPendingTasks();
        }
        catch (Throwable t) {
            Log.i(TAG, "queryModularTaskList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 核对「已触发但响应不可信」的游戏中心任务：等几秒后重拉任务列表，
     * 仍为 NOT_DONE 的才计入自动拉黑。
     */
    private static void verifyPendingTasks() {
        TaskAlternative.verify(pendingVerifyTasks, VERIFY_CFG, () -> {
            Set<String> notDone = new LinkedHashSet<>();
            collectNotDoneIds(AntMemberRpcCall.queryModularTaskList(), notDone);
            return notDone;
        });
    }

    private static void collectNotDoneIds(String response, Set<String> out) {
        try {
            JSONObject data = new JSONObject(response).optJSONObject("data");
            if (data == null) return;
            JSONArray modules = data.optJSONArray("taskModuleList");
            if (modules != null) {
                for (int i = 0; i < modules.length(); i++) {
                    JSONObject moduleObj = modules.optJSONObject(i);
                    if (moduleObj == null) continue;
                    JSONArray taskList = moduleObj.optJSONArray("taskList");
                    if (taskList == null) continue;
                    for (int j = 0; j < taskList.length(); j++) {
                        JSONObject task = taskList.optJSONObject(j);
                        if (task == null) continue;
                        if ("NOT_DONE".equals(task.optString("taskStatus"))) {
                            String id = task.optString("taskId");
                            if (id != null && !id.isEmpty()) out.add(id);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.record(TAG + " collectNotDoneIds err: " + t.getMessage());
        }
    }    
    /**
     * 会员游戏乐园浏览奖励（独立闭环）。
     * <p>
     * 流程：查询入口信息 → 解析 sceneId/source → 访问外部游戏中心首页 → 读取浏览任务
     * → 按服务端下发时长分段等待并上报游戏时长 → 提交浏览奖励 → 回查任务与积分。
     * 任一步骤缺少必要参数或失败时直接返回，不影响其他模块。
     */
    private void memberGameParadiseBrowseReward() {
        try {
            JSONObject entrance = new JSONObject(AntMemberRpcCall.queryGameEntranceInfo());
            if (!GameCenterPlayRpcCall.isAcceptedJson(entrance)) {
                Log.i(TAG, "会员游戏乐园入口查询失败:" + entrance);
                return;
            }
            String actionUrl = entrance.optString("actionUrl");
            if (actionUrl.isEmpty()) {
                Log.i(TAG, "会员游戏乐园入口缺少actionUrl:" + entrance);
                return;
            }
            // actionUrl 内可能再嵌套一层 url 参数，真正的页面在里层
            String innerUrl = StringUtil.getUrlQueryParam(actionUrl, "url");
            String pageUrl = innerUrl == null || innerUrl.isEmpty() ? actionUrl : innerUrl;
            String scene = StringUtil.getUrlQueryParam(pageUrl, "sceneId");
            String source = StringUtil.getUrlQueryParam(actionUrl, "chInfo");
            if (scene == null || scene.isEmpty() || source == null || source.isEmpty()) {
                Log.i(TAG, "会员游戏乐园入口缺少sceneId/source:" + entrance);
                return;
            }

            String homeRes = GameCenterPlayRpcCall.queryExternalGameCenter(scene, "", "", source, "");
            JSONObject home = new JSONObject(homeRes);
            if (!GameCenterPlayRpcCall.isAcceptedJson(home)) {
                Log.i(TAG, "会员游戏乐园访问失败:" + homeRes);
                return;
            }
            JSONObject homeData = home.optJSONObject("data");
            if (homeData == null) {
                Log.i(TAG, "会员游戏乐园首页缺少data:" + homeRes);
                return;
            }
            String memberSignTaskId = homeData.optString("memberSignTaskId");
            int memberSignAmount = homeData.optInt("memberSignAmount", 0);

            JSONObject browse = homeData.optJSONObject("browseTaskVO");
            if (browse == null) {
                Log.i(TAG, "会员游戏乐园暂无浏览任务");
                return;
            }
            String taskId = browse.optString("taskId");
            String taskTitle = browse.optString("taskTitle", "游戏浏览奖励");
            String sceneExtInfo = browse.optString("sceneExtInfo");
            String appId = browse.optString("appId");
            String gameJumpUrl = browse.optString("gameJumpUrl");
            String gameSource = gameJumpUrl.isEmpty() ? null : StringUtil.getUrlQueryParam(gameJumpUrl, "chInfo");
            JSONObject floatingBall = browse.optJSONObject("floatingBallVO");
            int timeSeconds = floatingBall == null ? 0 : floatingBall.optInt("timeSeconds", 0);

            if (taskId.isEmpty() || sceneExtInfo.isEmpty() || appId.isEmpty()
                    || gameSource == null || gameSource.isEmpty() || timeSeconds <= 0) {
                Log.i(TAG, "会员游戏乐园浏览任务缺少任务标识、场景签名或游戏时长参数:" + browse);
                return;
            }

            // 分段等待并上报游戏时长（服务端要求时长 +1 秒，避免边界判定不足）
            if (!GameCenterPlayRpcCall.reportPlayDurationInChunks(appId, timeSeconds + 1, gameSource)) {
                Log.i(TAG, "会员游戏乐园浏览时长上报失败，保留待续:" + taskId);
                return;
            }

            String completeRes = GameCenterPlayRpcCall.completeExternalBrowseTask(scene, sceneExtInfo);
            if (!GameCenterPlayRpcCall.isAccepted(completeRes)) {
                Log.i(TAG, "会员游戏乐园浏览奖励提交失败:" + completeRes);
                return;
            }
            Log.member("会员游戏乐园🎮[" + taskTitle + "]已提交，刷新任务和积分");

            // 回查任务与积分
            GameCenterPlayRpcCall.isAccepted(
                    GameCenterPlayRpcCall.queryExternalGameCenter(scene, "", "", source, ""));
            if (!memberSignTaskId.isEmpty() && memberSignAmount > 0) {
                JSONObject points = new JSONObject(AntMemberRpcCall.queryPointCert(1, 20));
                Log.member("会员游戏乐园🎮[入账" + memberSignAmount + "积分] taskId=" + memberSignTaskId
                        + " 余额=" + JsonUtil.getValueByPath(points, "data.pointBalance"));
            }
        } catch (Throwable t) {
            Log.i(TAG, "memberGameParadiseBrowseReward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 游戏中心（会员场景 xlyy_WJCNJT）宝箱领取。
     * <p>任务流 {@code queryGameFeeds} 里的条目都是「玩游戏得1个宝箱」（只有
     * gameId/cardId/appId + taskDesc，没有 taskId/taskStatus）；官方客户端在该场景同样只查不写
     * （query* + batchReceiveTaskPrize），宝箱由游戏侧上报才 +1——实测 doFarmTask 的
     * bizKey/taskSceneCode 七种组合全回 307「任务不存在」，所以这里不对任务流发完成请求，
     * 只在首页报有待领时把宝箱领掉；任务名仍进「会员任务」黑名单候选，供手动剔除。
     * <p>待领判据取官方字段：{@code taskModule.needReceive} / {@code needReceiveTaskCertCnt}，
     * 上限 {@code reachTaskCertLimit}（{@code dailyTaskCertCntUpperLimit}，30/天）。
     */
    public static void gameCenterTaskPrize() {
        try {
            JSONObject homeJo = new JSONObject(AntMemberRpcCall.gameCenterHomePage());
            if (!MessageUtil.checkSuccess(TAG, homeJo)) {
                Log.record("游戏中心首页异常：" + homeJo);
                return;
            }
            JSONObject homeData = homeJo.optJSONObject("data");
            JSONObject taskModule = homeData == null ? null : homeData.optJSONObject("taskModule");
            if (taskModule == null) {
                return;
            }
            if (taskModule.optBoolean("reachTaskCertLimit", false)) {
                Log.record("游戏中心宝箱已达今日上限（"
                        + taskModule.optString("taskProgressDesc", GAME_CENTER_CERT_LIMIT + "/天") + "）");
                return;
            }
            boolean needReceive = homeData.has("taskPrizePopup") || taskModule.optBoolean("needReceive", false)
                    || taskModule.optInt("needReceiveTaskCertCnt", 0) > 0;
            if (!needReceive) {
                return;
            }

            JSONObject receiveJo = new JSONObject(AntMemberRpcCall.batchReceiveTaskPrize());
            if (!MessageUtil.checkSuccess(TAG, receiveJo)) {
                Log.record("游戏中心宝箱领取失败：" + receiveJo);
                return;
            }
            JSONObject receiveData = receiveJo.optJSONObject("data");
            JSONObject prizePopup = receiveData == null ? null : receiveData.optJSONObject("prizePopup");
            String tip = prizePopup == null ? "" : prizePopup.optString("subTitle", "").trim();
            if (tip.isEmpty() && prizePopup != null) {
                tip = prizePopup.optString("actionText", "").trim();
            }
            String desc = taskModule.optString("taskProgressDesc", "").trim();
            Log.member("游戏中心🎁领取宝箱" + (tip.isEmpty() ? "" : "#" + tip) + (desc.isEmpty() ? "" : "#" + desc));
        }
        catch (Throwable t) {
            Log.i(TAG, "gameCenterTaskPrize err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 查询玩乐豆小球列表，有则领取
     */
    public static void queryPointBallList() {
        try {
            String response = ApplicationHook.requestString("com.alipay.gamecenteruprod.biz.rpc.v3.queryPointBallList", "[{}]");
            JSONObject jsonObject = new JSONObject(response);
            if (MessageUtil.checkSuccess(TAG, jsonObject)) {
                // M 已修：data/pointBallList 逐层判空，缺字段按「今天没有小球」处理
                JSONObject ballData = jsonObject.optJSONObject("data");
                JSONArray pointBallList = ballData == null ? null : ballData.optJSONArray("pointBallList");
                if (pointBallList != null && pointBallList.length() > 0) {
                    batchReceivePointBall();
                }
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "queryPointBallList err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    /**
     * 检查并执行签到
     */
    public static void checkAndDoSignIn() {
        if (Status.hasFlagToday("gameCenterSignIn")) {
            return;
        }
        
        try {
            JSONObject jsonObject = new JSONObject(AntMemberRpcCall.queryPointBallList());
            if (MessageUtil.checkSuccess(TAG, jsonObject)) {
                JSONObject dataObj = jsonObject.optJSONObject("data");
                if (dataObj == null) {
                    return;
                }
                if (dataObj.has("signInBallModule")) {
                    JSONObject signInModule = dataObj.optJSONObject("signInBallModule");
                    if (signInModule == null) {
                        return;
                    }
                    if (!signInModule.optBoolean("signInStatus", false)) {
                        if (dailySignIn()) {
                            Status.flagToday("gameCenterSignIn");
                        }
                    }
                }
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "querySignInBall err:");
            Log.printStackTrace(TAG, t);
        }
    }
    
    /*
    private void enableGameCenter() {
        try {
            try {
                String str = AntMemberRpcCall.querySignInBall();
                JSONObject jsonObject = new JSONObject(str);
                if (!jsonObject.optBoolean("success")) {
                    Log.i(TAG + ".signIn.querySignInBall", jsonObject.optString("resultDesc"));
                    return;
                }
                str = JsonUtil.getValueByPath(jsonObject, "data.signInBallModule.signInStatus");
                if (String.valueOf(true).equals(str)) {
                    return;
                }
                str = AntMemberRpcCall.continueSignIn();
                TimeUtil.sleep(300);
                jsonObject = new JSONObject(str);
                if (!jsonObject.optBoolean("success")) {
                    Log.i(TAG + ".signIn.continueSignIn", jsonObject.optString("resultDesc"));
                    return;
                }
                Log.record("游戏中心🎮签到成功");
            }
            catch (Throwable th) {
                Log.i(TAG, "signIn err:");
                Log.printStackTrace(TAG, th);
            }
            try {
                String str = AntMemberRpcCall.queryPointBallList();
                JSONObject jsonObject = new JSONObject(str);
                if (!jsonObject.optBoolean("success")) {
                    Log.i(TAG + ".batchReceive.queryPointBallList", jsonObject.optString("resultDesc"));
                    return;
                }
                JSONArray jsonArray = (JSONArray) JsonUtil.getValueByPathObject(jsonObject, "data.pointBallList");
                if (jsonArray == null || jsonArray.length() == 0) {
                    return;
                }
                str = AntMemberRpcCall.batchReceivePointBall();
                TimeUtil.sleep(300);
                jsonObject = new JSONObject(str);
                if (jsonObject.optBoolean("success")) {
                    Log.member("游戏中心🎮全部领取成功[" + JsonUtil.getValueByPath(jsonObject, "data.totalAmount") + "]乐豆");
                }
                else {
                    Log.i(TAG + ".batchReceive.batchReceivePointBall", jsonObject.optString("resultDesc"));
                }
            }
            catch (Throwable th) {
                Log.i(TAG, "batchReceive err:");
                Log.printStackTrace(TAG, th);
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }
    */
    // 会员积分兑换
    private void memberPointExchangeBenefit() {
        try {
            String userId = UserIdMap.getCurrentUid();
            // 公益道具专区：保留原有入口
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryDeliveryZoneDetail(userId, "94000SR2024011106752003"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (!jo.has("entityInfoList")) {
                Log.record("会员积分[未实名账号无可兑换权益]");
                return;
            }
            // has() 只证明 key 存在，值为 null 时裸取会抛异常中断整个权益流程
            JSONArray entityInfoList = jo.optJSONArray("entityInfoList");
            if (entityInfoList != null) {
                collectMemberPointExchangeBenefit(entityInfoList);
            }
            // 权益导航分类：对齐 Sesame-AG 49dd3818，按分类码分页补齐完整目录。
            // 原先只登记公益道具一个 deliveryId 的权益，导致「权益列表」几乎选不到东西。
            for (String naviCode : MEMBER_BENEFIT_NAVI_CODES) {
                queryMemberPointExchangeBenefitByNavi(userId, naviCode);
            }
            MemberBenefitIdMap.save(userId);
        }
        catch (Throwable t) {
            Log.error("memberPointExchangeBenefit err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 拉取一个权益导航分类下的全部页，并登记/兑换其中的权益。
     *
     * <p>分页规则对齐 Sesame-AG 49dd3818：首屏自己拼 {@code uniqueId}，
     * 之后每页都用服务端回传的 {@code uniqueId}，并以 {@code nextPageNum} 是否前进判断是否到底。
     *
     * @param userId   userId
     * @param naviCode 导航分类码，见 {@link #MEMBER_BENEFIT_NAVI_CODES}
     */
    private void queryMemberPointExchangeBenefitByNavi(String userId, String naviCode) {
        try {
            // 首屏 uniqueId 的拼法对齐 Sesame-AG：时间戳 + 分类码 + 积分区间 + 排序策略 + userId
            String uniqueId = System.currentTimeMillis() + naviCode + "0and99999999INTELLIGENT_SORT" + userId;
            int pageNum = 1;
            while (pageNum > 0 && pageNum <= MAX_MEMBER_BENEFIT_NAVI_PAGE) {
                JSONObject jo = new JSONObject(AntMemberRpcCall.queryIndexNaviBenefitFlowV2(naviCode, pageNum, MEMBER_BENEFIT_NAVI_PAGE_SIZE, uniqueId));
                randomSleep(800, 1800);
                if (!MessageUtil.checkResultCode(TAG + " queryIndexNaviBenefitFlowV2", jo)) {
                    return;
                }
                JSONArray entityInfoList = jo.optJSONArray("entityInfoList");
                if (entityInfoList == null || entityInfoList.length() == 0) {
                    return;
                }
                collectMemberPointExchangeBenefit(entityInfoList);
                // 下一页要用服务端回传的 uniqueId；服务端没回传就沿用本次的
                String nextUniqueId = jo.optString("uniqueId", "");
                if (!nextUniqueId.isEmpty()) {
                    uniqueId = nextUniqueId;
                }
                int nextPageNum = jo.optInt("nextPageNum", 0);
                if (nextPageNum <= pageNum) {
                    // 没有下一页（或页码不前进）即认为该分类到底
                    return;
                }
                pageNum = nextPageNum;
            }
        }
        catch (Throwable t) {
            Log.error("queryMemberPointExchangeBenefitByNavi[" + naviCode + "] err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 把一页权益登记进权益目录，并兑换其中已勾选、今日未处理过的项。
     *
     * <p>公益道具专区与权益导航分类的 {@code entityInfoList} 结构一致，故共用同一段处理逻辑。
     * 只登记 {@code strategyType=POINT_PAY} 的权益：非积分支付项本流程无法兑换。
     *
     * @param entityInfoList 权益列表
     */
    private void collectMemberPointExchangeBenefit(JSONArray entityInfoList) {
        if (entityInfoList == null) {
            return;
        }
        for (int i = 0; i < entityInfoList.length(); i++) {
            JSONObject entityInfo = entityInfoList.optJSONObject(i);
            JSONObject benefitInfo = entityInfo == null ? null : entityInfo.optJSONObject("benefitInfo");
            if (benefitInfo == null) {
                continue;
            }
            JSONObject pricePresentation = benefitInfo.optJSONObject("pricePresentation");
            if (pricePresentation == null || !"POINT_PAY".equals(pricePresentation.optString("strategyType"))) {
                continue;
            }
            String benefitId = benefitInfo.optString("benefitId", "");
            if (benefitId.isEmpty()) {
                continue;
            }
            String name = benefitInfo.optString("name", benefitId);
            MemberBenefitIdMap.add(benefitId, name);
            if (!Status.canMemberPointExchangeBenefitToday(benefitId) || !memberPointExchangeBenefitList.getValue().contains(benefitId)) {
                continue;
            }
            String itemId = benefitInfo.optString("itemId", "");
            if (itemId.isEmpty()) {
                continue;
            }
            if (exchangeBenefit(benefitId, itemId)) {
                Log.member("会员积分🎐兑换[" + name + "]#花费[" + pricePresentation.optString("point", "0") + "积分]");
            }
        }
    }
    
    private Boolean exchangeBenefit(String benefitId, String itemId) {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.exchangeBenefit(benefitId, itemId));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                Status.memberPointExchangeBenefitToday(benefitId);
                return true;
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "exchangeBenefit err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }
    
    private void collectSesame() {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryHome());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONObject entrance = jo.optJSONObject("entrance");
            if (entrance == null) {
                return;
            }
            if (!entrance.optBoolean("openApp")) {
                Log.member("芝麻信用💌未开通");
                return;
            }
            
            jo = new JSONObject(AntMemberRpcCall.CreditAccumulateStrategyRpcManager());
            TimeUtil.sleep(300);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (!jo.has("data")) {
                return;
            }
            JSONObject data = jo.optJSONObject("data");
            if (data == null) {
                return;
            }
            if (!data.has("toCompleteVOS")) {
                return;
            }
            JSONArray toCompleteVOS = data.optJSONArray("toCompleteVOS");
            if (toCompleteVOS == null) {
                return;
            }
            // 本轮已上报的任务（templateId → 标题）及上报前完成度，用于回读校验
            LinkedHashMap<String, String> reported = new LinkedHashMap<>();
            LinkedHashMap<String, Integer> beforeComplete = new LinkedHashMap<>();
            for (int i = 0; i < toCompleteVOS.length(); i++) {
                JSONObject toCompleteVO = toCompleteVOS.optJSONObject(i);
                if (toCompleteVO == null) {
                    continue;
                }
                String taskTitle = toCompleteVO.has("title") ? toCompleteVO.optString("title", "") : "未知任务";
                //黑名单任务跳过
                if (MemberCreditSesameTaskList.getValue().contains(taskTitle)) {
                    continue;
                }
                
                boolean finishFlag = toCompleteVO.optBoolean("finishFlag", false);
                String actionText = toCompleteVO.optString("actionText", "");
                
                // 检查任务是否已完成
                if (finishFlag || "已完成".equals(actionText)) {
                    continue;
                }
                
                if (!toCompleteVO.has("templateId")) {
                    continue;
                }
                
                String taskTemplateId = toCompleteVO.optString("templateId", "");
                int needCompleteNum = toCompleteVO.has("needCompleteNum") ? toCompleteVO.optInt("needCompleteNum", 0) : 1;
                int completedNum = toCompleteVO.optInt("completedNum", 0);
                String s = null;
                String recordId = null;
                JSONObject responseObj = null;

                // 官方链路为三段：PromiseRpcManager.joinActivity（拿 data.recordId）
                // → CreditAccumulateStrategyRpcManager.taskFeedback → PromiseRpcManager.pushActivity（带 recordId）
                // 注意：只发中间的 taskFeedback 时接口照样返回 success（data:true），但任务状态不推进，
                // 会表现为「日志报完成、实际未完成、每轮都报」，故 join/push 都必须发。
                // 进行中记录优先从任务列表直接读：join 被「存在进行中的生活记录」
                // （PROMISE_HAS_PROCESSING_TEMPLATE）拒绝时，必须用原记录的 recordId 才能推完它，
                // 否则该任务当天再也进不来
                recordId = activeSesameRecordId(data, taskTemplateId);
                if (recordId == null) {
                    // 列表数据可疑（同一任务多条不一致记录）：跳过，等下轮刷新
                    continue;
                }
                if (!recordId.isEmpty()) {
                    Log.member("芝麻信用💳[" + taskTitle + "]沿用进行中的记录#recordId=" + recordId);
                } else if (toCompleteVO.has("todayFinish")) {
                    // 无可推的记录
                    Log.error(TAG + "芝麻信用💳任务[" + taskTitle + "未获取到]recordId#响应=" + MessageUtil.briefJson(toCompleteVO));
                    continue;
                } else {
                    // 领取任务
                    s = AntMemberRpcCall.joinSesameTask(taskTemplateId);
                    responseObj = new JSONObject(s);
                    //检查并标记黑名单任务
                    MessageUtil.checkResultCodeAndMarkTaskBlackList("MemberCreditSesameTaskList", taskTitle, responseObj);
                    TimeUtil.sleep(200);
                    if (MessageUtil.checkResultCode(TAG, responseObj)) {
                        // 领取成功但缺 data 时 recordId 保持空，后续按「无记录」处理
                        JSONObject recordData = responseObj.optJSONObject("data");
                        recordId = recordData == null ? "" : recordData.optString("recordId", "");
                    } else {
                        // join 被「存在进行中的生活记录」拒绝：刷新列表取本任务那条继续推完
                        if ("PROMISE_HAS_PROCESSING_TEMPLATE".equals(responseObj.optString("resultCode"))) {
                            JSONObject fresh = new JSONObject(AntMemberRpcCall.queryAvailableSesameTask());
                            TimeUtil.sleep(300);
                            JSONObject freshData = fresh.optJSONObject("data");
                            String freshRecordId = freshData == null ? null
                                    : activeSesameRecordId(freshData, taskTemplateId);
                            if (freshRecordId != null && !freshRecordId.isEmpty()) {
                                recordId = freshRecordId;
                                Log.member("芝麻信用💳[" + taskTitle + "]沿用进行中的记录#recordId=" + recordId);
                            }
                        }
                        if (recordId == null || recordId.isEmpty()) {
                            Log.error(TAG + "芝麻信用💳领取任务[" + taskTitle + "]失败#响应=" + MessageUtil.briefResponse(s));
                            continue;
                        }
                    }
                }

                // 今日已上报且回读确认状态没推进：不再重复上报（次日再试），避免每轮刷同一批
                if (Status.hasFlagToday("AntMember::sesame::" + taskTitle)) {
                    continue;
                }

                // 完成任务：三段链路 join → taskFeedback → push 须依次全部发送。
                // 只发中间的 taskFeedback 时接口照样返回 success（data:true），但任务状态不推进，
                // 会表现为「日志报完成、实际未完成、每轮都报」。
                // 官方「每日最多可以完成 1 次」，故每轮每任务只上报一次，不再把剩余天数一次发完
                s = AntMemberRpcCall.feedBackSesameTaskNew(taskTemplateId);
                TimeUtil.sleep(2000);
                responseObj = new JSONObject(s);
                //检查并标记黑名单任务
                MessageUtil.checkResultCodeAndMarkTaskBlackList("MemberCreditSesameTaskList", taskTitle, responseObj);

                if (!MessageUtil.checkResultCode(TAG, responseObj)) {
                    Log.error("芝麻信用💳完成任务[" + taskTitle + "]taskFeedback未受理#响应=" + MessageUtil.briefResponse(s));
                    continue;
                }

                // push：带 recordId 收尾，任务状态才真正推进
                JSONObject pushJo = new JSONObject(AntMemberRpcCall.finishSesameTask(recordId));
                TimeUtil.sleep(500);
                if ("ILLEGAL_ARGUMENT".equals(pushJo.optString("resultCode"))) {
                    // 真实跳转类任务不可能自动完成，服务端固定拒 push：一次即拉黑，该错误不再打印
                    MessageUtil.MarkTaskBlackList("AntMember", "MemberCreditSesameTaskList", "芝麻粒任务", taskTitle);
                    Log.member("芝麻信用💳[" + taskTitle + "]#真实跳转类，无法自动完成，已加入黑名单");
                    continue;
                }
                if (!MessageUtil.checkResultCode(TAG, pushJo)) {
                    // push 被 promiseActivityExtCheck 校验拒不算中止，完成与否一律由回读判定
                    Log.member("芝麻信用💳[" + taskTitle + "]push被拒#不影响完成判定");
                }
                // 上报被受理 ≠ 任务完成：登记回读，真实状态一律以回读为准
                reported.put(taskTemplateId, taskTitle);
                beforeComplete.put(taskTemplateId, completedNum);
                
                jo = new JSONObject(AntMemberRpcCall.queryCreditFeedback());
                TimeUtil.sleep(300);
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    return;
                }
                JSONArray ja = jo.optJSONArray("creditFeedbackVOS");
                if (ja == null) {
                    continue;
                }
                for (int j = 0; j < ja.length(); j++) {
                    jo = ja.optJSONObject(j);
                    if (jo == null) {
                        continue;
                    }
                    if (!"UNCLAIMED".equals(jo.optString("status", ""))) {
                        continue;
                    }
                    //String title = jo.getString("title");
                    String creditFeedbackId = jo.optString("creditFeedbackId", "");
                    String potentialSize = jo.optString("potentialSize", "");
                    jo = new JSONObject(AntMemberRpcCall.collectCreditFeedback(creditFeedbackId));
                    TimeUtil.sleep(300);
                    if (MessageUtil.checkResultCode(TAG, jo)) {
                        Log.member("收芝麻粒🙇🏻‍♂️领取[" + taskTitle + "]奖励[芝麻粒*" + potentialSize + "]");
                    }
                }
            }
            // 回读校验：上报被受理不等于任务完成，按服务端最新完成度判定，日志只写真实结果
            if (!reported.isEmpty()) {
                TimeUtil.sleep(500);
                JSONObject freshJo = new JSONObject(AntMemberRpcCall.CreditAccumulateStrategyRpcManager());
                LinkedHashMap<String, String> freshProgress = new LinkedHashMap<>();
                boolean freshOk = false;
                if (MessageUtil.checkResultCode(TAG, freshJo) && freshJo.has("data")) {
                    JSONObject freshData = freshJo.optJSONObject("data");
                    JSONArray freshList = freshData == null ? null : freshData.optJSONArray("toCompleteVOS");
                    freshOk = true;
                    if (freshList != null) {
                        for (int k = 0; k < freshList.length(); k++) {
                            JSONObject vo = freshList.optJSONObject(k);
                            if (vo == null) {
                                continue;
                            }
                            String tid = vo.optString("templateId", "");
                            if (tid.isEmpty()) {
                                continue;
                            }
                            int need = vo.has("needCompleteNum") ? vo.optInt("needCompleteNum", 0) : 1;
                            if (vo.optBoolean("finishFlag", false) || "已完成".equals(vo.optString("actionText", ""))) {
                                freshProgress.put(tid, "DONE");
                            } else {
                                freshProgress.put(tid, vo.optInt("completedNum", 0) + "/" + need);
                            }
                        }
                    }
                }
                for (Map.Entry<String, String> entry : reported.entrySet()) {
                    String tid = entry.getKey();
                    String title = entry.getValue();
                    Integer before = beforeComplete.get(tid);
                    int beforeNum = before == null ? 0 : before;
                    if (!freshOk) {
                        Log.member("芝麻信用💳[" + title + "]已上报，回读校验未执行");
                        continue;
                    }
                    String progress = freshProgress.get(tid);
                    if (progress == null) {
                        Log.member("芝麻信用💳完成任务[" + title + "]#已不在待完成列表");
                        continue;
                    }
                    if ("DONE".equals(progress)) {
                        Log.member("芝麻信用💳完成任务[" + title + "]#已标记完成");
                        continue;
                    }
                    int slash = progress.indexOf('/');
                    int nowNum = slash <= 0 ? 0 : Integer.parseInt(progress.substring(0, slash));
                    int needNum = slash <= 0 ? 1 : Integer.parseInt(progress.substring(slash + 1));
                    if (nowNum <= beforeNum) {
                        // 未推进：今日不再重试，避免每轮刷同一批。
                        // 不自动拉黑——这类任务服务端要求真实参与，但状态可能异步未落，
                        // 一次未推进不足以判定"做不了"，留给用户手动勾选黑名单
                        Log.member("芝麻信用💳[" + title + "]上报未生效#仍为(" + progress + "天)，今日不再重试");
                        Status.flagToday("AntMember::sesame::" + title);
                    } else if (nowNum >= needNum) {
                        Log.member("芝麻信用💳完成任务[" + title + "]#(" + progress + "天)");
                    } else {
                        // 多天任务：今天只推进一份，剩下的留给次日
                        Log.member("芝麻信用💳完成任务[" + title + "]#(" + progress + "天)，剩余次日继续");
                        Status.flagToday("AntMember::sesame::" + title);
                    }
                }
            }
            jo = new JSONObject(AntMemberRpcCall.queryCreditFeedback());
            TimeUtil.sleep(300);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONArray creditFeedbackVOS = jo.optJSONArray("creditFeedbackVOS");
            if (creditFeedbackVOS == null) {
                return;
            }
            if (creditFeedbackVOS.length() != 0) {
                jo = new JSONObject(AntMemberRpcCall.collectAllCreditFeedback());
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    String resultCode = jo.optString("resultCode");
                    Log.member("收芝麻粒🙇🏻‍♂️[一键收取]" + resultCode);
                }
            }
            
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }
    
    /**
     * 从任务列表取本任务进行中的记录：recordId 须为字符串且仍在进行中，
     * 同一任务出现多条不一致记录时返回 null（视为列表数据可疑，调用方应跳过本轮）。
     *
     * @return 进行中的 recordId；空串表示列表无本任务记录，null 表示列表数据可疑
     */
    private String activeSesameRecordId(JSONObject data, String taskTemplateId) {
        if (data == null) {
            return "";
        }
        JSONObject daily = data.optJSONObject("dailyTaskListVO");
        JSONArray[] lists = {data.optJSONArray("toCompleteVOS"),
                daily == null ? null : daily.optJSONArray("waitCompleteTaskVOS"),
                daily == null ? null : daily.optJSONArray("waitJoinTaskVOS")};
        String recordId = "";
        for (JSONArray list : lists) {
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject task = list.optJSONObject(i);
                if (task == null || !taskTemplateId.equals(task.optString("templateId", ""))) {
                    continue;
                }
                Object value = task.opt("recordId");
                if (value == null || JSONObject.NULL.equals(value) || "".equals(value)) {
                    continue;
                }
                boolean valid = value instanceof String && !((String) value).trim().isEmpty()
                        && Boolean.FALSE.equals(task.opt("finishFlag"))
                        && task.optInt("completedNum", 0) < task.optInt("needCompleteNum", 1)
                        && (recordId.isEmpty() || recordId.equals(value));
                if (!valid) {
                    Log.member("芝麻信用💳记录校验未通过#[" + taskTemplateId + "]跳过");
                    return null;
                }
                recordId = (String) value;
            }
        }
        return recordId;
    }

    private void CheckInTaskRpcManager() {
        if (Status.hasFlagToday("AntMember::zmlCheckIn")) {
            return;
        }
        try {
            
            String checkInRes = AntMemberRpcCall.alchemyQueryCheckIn("zml");
            JSONObject checkInJo = new JSONObject(checkInRes);
            if (MessageUtil.checkResultCode(TAG, checkInJo)) {
                JSONObject data = checkInJo.optJSONObject("data");
                if (data != null) {
                    JSONObject currentDay = data.optJSONObject("currentDateCheckInTaskVO");
                    if (currentDay != null) {
                        String status = currentDay.optString("status");
                        String checkInDate = currentDay.optString("checkInDate");
                        if ("CAN_COMPLETE".equals(status) && !checkInDate.isEmpty()) {
                            String completeRes = AntMemberRpcCall.zmCheckInCompleteTask(checkInDate, "zml");
                            try {
                                JSONObject completeJo = new JSONObject(completeRes);
                                if (MessageUtil.checkResultCode(TAG, completeJo)) {
                                    JSONObject prize = completeJo.optJSONObject("data");
                                    int num = 0;
                                    if (prize != null) {
                                        num = prize.optInt("zmlNum", prize.optJSONObject("prize") != null ? prize.optJSONObject("prize").optInt("num", 0) : 0);
                                    }
                                    Log.member("收芝麻粒🙇🏻‍♂️领取[每日签到成功]#获得" + num + "粒");
                                }
                                else {
                                    Log.error(".doSesameAlchemy#" + "签到失败 | 响应=" + MessageUtil.briefResponse(completeRes));
                                }
                            }
                            catch (Throwable e) {
                                Log.printStackTrace(TAG + ".doSesameAlchemy.alchemyCheckInComplete", e);
                            }
                        }
                    }
                }
            }
            Status.flagToday("AntMember::zmlCheckIn");
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG + ".doSesameZmlCheckIn", t);
        }
    }

    // 随机毫秒延迟：模拟人工、降低风控。区间 [min, max)
    private static void randomSleep(int minMillis, int maxMillis) {
        TimeUtil.sleep(RandomUtil.nextInt(minMillis, maxMillis));
    }

    // 固定延迟基础上叠加 0~60ms 随机抖动，避免触发时间过于规整
    private static void sleepWithJitter(int baseMillis) {
        TimeUtil.sleep(baseMillis + RandomUtil.nextInt(0, 61));
    }

    /**
     * 炼金专用成功判断：对齐 Sesame-AG 的 ResChecker，比全局 checkResultCode 更宽松。
     * 仅炼金流程使用，避免影响其它已有模块。
     */
    private static boolean checkAlchemyRes(JSONObject jo) {
        try {
            if (jo == null) {
                return false;
            }
            if (jo.optBoolean("success") || jo.optBoolean("isSuccess")) {
                return true;
            }
            Object resCode = jo.opt("resultCode");
            if (resCode instanceof Integer && (Integer) resCode == 200) {
                return true;
            }
            if (resCode instanceof String) {
                String s = (String) resCode;
                if ("SUCCESS".equalsIgnoreCase(s) || "100".equals(s)) {
                    return true;
                }
            }
            return "SUCCESS".equalsIgnoreCase(jo.optString("memo", ""));
        }
        catch (Throwable t) {
            return false;
        }
    }

    /**
     * 按服务端错误码判定炼金任务是否「确定做不了」，是则写入动态黑名单并落盘。
     *
     * <p>参照 Sesame-AG 的 {@code TaskBlacklist.autoAddToBlacklist}：只认少数**确定性**错误码，
     * 未知码一律不拉黑——偶发失败/服务端抖动不该被当成永久失败误杀。按 templateId 存而非标题
     * （标题是「玩寻道大千」式动态文案，会随活动改版失效）。
     *
     * @return 是否已判定为「做不了」并落盘（true 时调用方按提示级别记日志，不打 ERROR）
     */
    private static boolean autoBlacklistAlchemyTask(String templateId, String title, JSONObject jo) {
        if (templateId == null || templateId.trim().isEmpty()) {
            return false;
        }
        String errorCode = jo.optString("resultCode", "").trim();
        if (errorCode.isEmpty()) {
            errorCode = jo.optString("errorCode", "").trim();
        }
        String resultView = jo.optString("resultView", "");
        String reason;
        switch (errorCode) {
            case "400000040":
                reason = "不支持rpc调用";
                break;
            case "20020012":
                reason = "任务ID为空或无效";
                break;
            case "ILLEGAL_ARGUMENT":
                // 仅当服务端明确指认 promiseActivityExtCheck 时才算「需真实参与」；
                // 其它参数错误可能只是本次请求有问题，不拉黑
                if (!resultView.contains("promiseActivityExtCheck")) {
                    return false;
                }
                reason = "需真实参与(promiseActivityExtCheck)";
                break;
            case "TASK_ID_INVALID":
                reason = "任务ID非法";
                break;
            case "PROMISE_TEMPLATE_NOT_EXIST":
                reason = "生活记录模板不存在";
                break;
            case "FAKE_SUCCESS":
                reason = "检测到伪成功";
                break;
            case "AD_TRAFFIC_RISK":
            case "217":
            case "61002":
                reason = "广告流量风控";
                break;
            default:
                // 未知错误码：可能是偶发/服务端抖动，不拉黑，留给下轮重试
                return false;
        }
        if (AlchemyAutoBlacklistMap.contains(templateId)) {
            return true;
        }
        AlchemyAutoBlacklistMap.add(templateId, title);
        AlchemyAutoBlacklistMap.save();
        Log.member("芝麻炼金⚗[" + title + "]#" + reason + "，无法自动完成，已加入跳过列表");
        return true;
    }

    private void doSesameAlchemy() {
        // 限时任务（早/午/晚饭）每次 run 都尝试，饭点窗口内即可完成，不占每日总 flag
        doSesameAlchemyLimitedTasks();

        // 次日奖励每天都要领（独立 flag）
        doSesameAlchemyNextDayAward();

        // 主流程每天一轮
        if (Status.hasFlagToday("AntMember::sesameAlchemy")) return;
        try {
            // 1. 自动炼金（消耗芝麻粒升级）
            doSesameAlchemyExecute();

            // 2. 每日签到
            doSesameAlchemyCheckIn();

            // 3. 攒粒任务：join + feedback + finish 三连（Sesame-AG 实战路径）
            doSesameAlchemyDailyTasks();

            // 4. 一键收取芝麻粒
            doSesameAlchemyCollectFeedback();

            Status.flagToday("AntMember::sesameAlchemy");
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * Step 1: 自动炼金（消耗芝麻粒升级，直到余额不足或满级）
     */
    private void doSesameAlchemyExecute() {
        try {
            randomSleep(1200, 2200);
            JSONObject home = new JSONObject(AntMemberRpcCall.alchemyQueryHome());
            if (!checkAlchemyRes(home)) {
                Log.record("芝麻炼金⚗主页未开通或接口变化#" + home);
                return;
            }
            JSONObject data = home.optJSONObject("data");
            if (data == null) {
                Log.error("芝麻炼金⚗主页[data 缺失]#响应=" + MessageUtil.briefJson(home));
                return;
            }
            int zmlBalance = data.optInt("zmlBalance", 0);
            int cost = data.optInt("alchemyCostZml", 5);
            boolean capReached = data.optBoolean("capReached", false);
            int currentLevel = data.optInt("currentLevel", 0);

            if (cost <= 0) {
                Log.error("芝麻炼金⚗炼金[消耗为0，跳过]#响应=" + MessageUtil.briefJson(home));
                return;
            }

            // 循环炼金，最多 50 次兜底，防止接口异常导致死循环
            int maxLoop = 50;
            while (zmlBalance >= cost && !capReached && maxLoop-- > 0) {
                randomSleep(1500, 3500); // 炼金执行延迟
                String alchemyRes = AntMemberRpcCall.doAlchemy();
                JSONObject alchemyJo = new JSONObject(alchemyRes);
                if (!checkAlchemyRes(alchemyJo)) {
                    String resultView = alchemyJo.optString("resultView", alchemyRes);
                    if (resultView.contains("盖帽")) {
                        // 服务端「盖帽值」（每日炼金上限）拦截：属正常终止条件，不是错误
                        Log.record("芝麻炼金⚗已达每日上限#" + resultView);
                    } else {
                        // 原始响应才是判断依据：resultView 有时只有一句「系统错误」
                        Log.error("芝麻炼金⚗炼金失败#resultCode=" + alchemyJo.optString("resultCode")
                                + " resultView=" + resultView + " | 响应=" + MessageUtil.briefJson(alchemyJo));
                    }
                    break;
                }
                JSONObject alData = alchemyJo.optJSONObject("data");
                if (alData == null) {
                    break;
                }
                boolean levelUp = alData.optBoolean("levelUp", false);
                boolean levelFull = alData.optBoolean("levelFull", false);
                int goldNum = alData.optInt("goldNum", 0);
                if (levelUp) {
                    currentLevel++;
                }
                if (levelFull) {
                    capReached = true;
                }
                Log.member("芝麻炼金⚗[炼金成功]#消耗" + cost + "粒 | 获得" + goldNum + "金 | 当前等级Lv." + currentLevel
                        + (levelUp ? "（升级🎉）" : "") + (levelFull ? "（满级🏆）" : ""));
                zmlBalance -= cost;
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * Step 2: 每日签到（scene=alchemy）
     */
    private void doSesameAlchemyCheckIn() {
        try {
            randomSleep(1200, 2200);
            JSONObject jo = new JSONObject(AntMemberRpcCall.alchemyQueryCheckInTasks());
            if (!checkAlchemyRes(jo)) {
                Log.error("芝麻炼金⚗签到查询异常#响应=" + MessageUtil.briefJson(jo));
                return;
            }
            JSONObject data = jo.optJSONObject("data");
            if (data == null) {
                Log.error("芝麻炼金⚗签到[data 缺失]#响应=" + MessageUtil.briefJson(jo));
                return;
            }
            JSONObject currentDay = data.optJSONObject("currentDateCheckInTaskVO");
            if (currentDay == null) {
                Log.error("芝麻炼金⚗签到[currentDateCheckInTaskVO 缺失]#响应=" + MessageUtil.briefJson(jo));
                return;
            }
            String status = currentDay.optString("status");
            String checkInDate = currentDay.optString("checkInDate");
            if ("CAN_COMPLETE".equals(status) && !checkInDate.isEmpty()) {
                randomSleep(800, 1800); // 任务执行延迟
                String completeRes = AntMemberRpcCall.completeAlchemyCheckIn(checkInDate);
                JSONObject completeJo = new JSONObject(completeRes);
                if (checkAlchemyRes(completeJo)) {
                    JSONObject prize = completeJo.optJSONObject("data");
                    int num = 0;
                    if (prize != null) {
                        num = prize.optInt("zmlNum", prize.optJSONObject("prize") != null
                                ? prize.optJSONObject("prize").optInt("num", 0) : 0);
                    }
                    Log.member("芝麻炼金⚗[每日签到成功]#获得" + num + "粒");
                }
                else {
                    Log.error("芝麻炼金⚗签到失败#resultCode=" + completeJo.optString("resultCode")
                            + " | 响应=" + MessageUtil.briefJson(completeJo));
                }
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * Step 3: 攒粒任务（join → feedback → finish 三连；广告任务走 bizId 上报）
     */
    private void doSesameAlchemyDailyTasks() {
        try {
            randomSleep(1200, 2200);
            JSONObject jo = new JSONObject(AntMemberRpcCall.alchemyQueryTasks());
            if (!checkAlchemyRes(jo)) {
                Log.error("芝麻炼金⚗攒粒任务查询异常#响应=" + MessageUtil.briefJson(jo));
                return;
            }
            JSONObject data = jo.optJSONObject("data");
            if (data == null) {
                Log.error("芝麻炼金⚗攒粒任务[data 缺失]#响应=" + MessageUtil.briefJson(jo));
                return;
            }
            processAlchemyTasks(data.optJSONArray("toCompleteVOS"));

            JSONObject daily = data.optJSONObject("dailyTaskListVO");
            if (daily != null) {
                processAlchemyTasks(daily.optJSONArray("waitJoinTaskVOS"));
                processAlchemyTasks(daily.optJSONArray("waitCompleteTaskVOS"));
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    private void processAlchemyTasks(JSONArray taskList) {
        if (taskList == null || taskList.length() == 0) {
            return;
        }
        try {
            for (int i = 0; i < taskList.length(); i++) {
                JSONObject task = taskList.optJSONObject(i);
                if (task == null || task.optBoolean("finishFlag", false)) {
                    continue;
                }
                String title = task.optString("title", "未知任务");
                String templateId = task.optString("templateId");
                String bizType = task.optString("bizType", "");

                // 广告任务：无 templateId，用 logExtMap.bizId 走 adtask.finish 上报
                if ("AD_TASK".equals(bizType)) {
                    JSONObject logExtMap = task.optJSONObject("logExtMap");
                    String bizId = logExtMap == null ? "" : logExtMap.optString("bizId", "");
                    if (bizId.isEmpty()) {
                        Log.error("芝麻炼金⚗广告任务缺少 bizId，跳过: " + title);
                        continue;
                    }
                    randomSleep(1500, 3000);
                    TimeUtil.sleep(8000); // 浏览类任务等一段时间再上报
                    String adRes = AntMemberRpcCall.taskFinish(bizId);
                    JSONObject adJo = new JSONObject(adRes);
                    if (checkAlchemyRes(adJo) || "0".equals(adJo.optString("errCode"))) {
                        Log.member("芝麻炼金⚗[广告任务完成] " + title + "#获得" + task.optInt("rewardAmount", 0) + "粒");
                    }
                    else {
                        Log.error("芝麻炼金⚗广告任务上报失败: " + title + " - resultCode=" + adJo.optString("resultCode")
                                + " | 响应=" + MessageUtil.briefJson(adJo));
                    }
                    continue;
                }

                // 需外部 App 或特定模板，仅靠 hook 无法完成
                if (templateId.contains("invite") || templateId.contains("upload")
                        || templateId.contains("auth") || templateId.contains("banli")) {
                    continue;
                }
                String actionUrl = task.optString("actionUrl", "");
                if (actionUrl.startsWith("alipays://") && !actionUrl.contains("chInfo")) {
                    continue;
                }

                // 默认黑名单：这些模板/标题通过 RPC 必然返回 ILLEGAL_ARGUMENT / PROMISE_TEMPLATE_NOT_EXIST
                // 动态黑名单：运行时按服务端错误码判定后落盘（见 autoBlacklistAlchemyTask），跨启动生效
                if (ALCHENY_BLACKLIST_TEMPLATE_IDS.contains(templateId)
                        || ALCHENY_BLACKLIST_TITLES.contains(title)
                        || AlchemyAutoBlacklistMap.contains(templateId)) {
                    Log.record("芝麻炼金⚗[黑名单跳过] " + title);
                    continue;
                }

                randomSleep(800, 1800);
                String recordId = task.optString("recordId", "");
                if (recordId.isEmpty()) {
                    if (templateId.trim().isEmpty()) {
                        Log.error("芝麻炼金⚗攒粒任务[templateId 缺失]#任务=" + MessageUtil.briefJson(task));
                        continue;
                    }
                    String joinRes = AntMemberRpcCall.joinSesameTask(templateId);
                    JSONObject joinJo = new JSONObject(joinRes);
                    if (!checkAlchemyRes(joinJo)) {
                        if (autoBlacklistAlchemyTask(templateId, title, joinJo)) {
                            // 服务端按错误码明确判定做不了：已落盘跳过，不打 ERROR
                        } else {
                            // 注意：PROMISE_HAS_PROCESSING_TEMPLATE（上轮留下的进行中记录）属可恢复状态，
                            // 不在错误码白名单内，不会拉黑，下轮会重试
                            Log.error("芝麻炼金⚗攒粒任务 join 失败: " + title + " - resultCode=" + joinJo.optString("resultCode")
                                    + " resultView=" + joinJo.optString("resultView")
                                    + " | 响应=" + MessageUtil.briefJson(joinJo));
                        }
                        continue;
                    }
                    JSONObject joinData = joinJo.optJSONObject("data");
                    recordId = joinData == null ? "" : joinData.optString("recordId");
                    randomSleep(800, 1800);
                }

                // feedback（无 sceneCode 的老 taskFeedback）
                AntMemberRpcCall.feedBackSesameTask(templateId);

                // 浏览/逛类任务多等一会
                TimeUtil.sleep(title.contains("浏览") || title.contains("逛") ? 15000 : 3000);

                if (!recordId.isEmpty()) {
                    String finishRes = AntMemberRpcCall.finishSesameTask(recordId);
                    JSONObject finishJo = new JSONObject(finishRes);
                    if (checkAlchemyRes(finishJo)) {
                        Log.member("芝麻炼金⚗[任务完成] " + title + "#获得" + task.optInt("rewardAmount", 0) + "粒");
                    }
                    else if (autoBlacklistAlchemyTask(templateId, title, finishJo)) {
                        // 服务端按错误码明确判定做不了：已落盘跳过，日志按提示级别记而非 ERROR
                    }
                    else {
                        Log.error("芝麻炼金⚗攒粒任务 finish 失败: " + title + " - resultCode=" + finishJo.optString("resultCode")
                                + " resultView=" + finishJo.optString("resultView")
                                + " | 响应=" + MessageUtil.briefJson(finishJo));
                    }
                }
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * Step 4: 一键收取芝麻粒
     */
    private void doSesameAlchemyCollectFeedback() {
        try {
            randomSleep(1500, 2500);
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryCreditFeedback());
            if (!checkAlchemyRes(jo)) {
                return;
            }
            JSONArray feedbackList = jo.optJSONArray("creditFeedbackVOS");
            if (feedbackList != null && feedbackList.length() > 0) {
                Log.record("芝麻炼金⚗[发现" + feedbackList.length() + "个待收取项，执行一键收取]");
                JSONObject collectJo = new JSONObject(AntMemberRpcCall.collectAllCreditFeedback());
                if (checkAlchemyRes(collectJo)) {
                    Log.member("芝麻炼金⚗[一键收取成功]#收割完毕");
                }
                else {
                    // 只打 resultView 时只看到「系统错误，稍后再试」，分不清限流 / 风控 / 接口变更，
                    // 故把错误码、原因文案和原始响应一起打出来（响应截断，避免刷爆日志）
                    Log.error("芝麻炼金⚗[一键收取失败]#resultCode=" + collectJo.optString("resultCode")
                            + " resultView=" + collectJo.optString("resultView")
                            + " | 响应=" + MessageUtil.briefJson(collectJo));
                }
            }
            else {
                Log.record("芝麻炼金⚗[当前无待收取芝麻粒]");
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 次日奖励：每天领一次，独立 flag（成功/失败都打标记，避免重复调用）
     */
    private void doSesameAlchemyNextDayAward() {
        if (Status.hasFlagToday("AntMember::sesameAlchemyNextDayAward")) return;
        try {
            randomSleep(1200, 2200);
            String awardRes = AntMemberRpcCall.alchemyClaimAward();
            JSONObject jo = new JSONObject(awardRes);
            if (!checkAlchemyRes(jo)) {
                Log.error("芝麻炼金⚗[次日奖励失败]#resultCode=" + jo.optString("resultCode")
                        + " | 响应=" + MessageUtil.briefJson(jo));
                Status.flagToday("AntMember::sesameAlchemyNextDayAward");
                return;
            }
            int gotNum = 0;
            JSONObject data = jo.optJSONObject("data");
            if (data != null) {
                JSONArray arr = data.optJSONArray("alchemyAwardSendResultVOS");
                if (arr != null && arr.length() > 0) {
                    JSONObject item = arr.optJSONObject(0);
                    if (item != null) {
                        gotNum = item.optInt("pointNum", 0);
                    }
                }
            }
            if (gotNum > 0) {
                Log.member("芝麻炼金⚗[次日奖励领取成功]#获得" + gotNum + "粒");
            }
            else {
                Log.record("芝麻炼金⚗[次日奖励无奖励] 已领取或无可领奖励");
            }
            Status.flagToday("AntMember::sesameAlchemyNextDayAward");
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            Status.flagToday("AntMember::sesameAlchemyNextDayAward");
        }
    }

    /**
     * 限时任务（早/午/晚饭时段奖励）：每次 run 都查询，饭点窗口内可领取
     */
    private void doSesameAlchemyLimitedTasks() {
        try {
            randomSleep(800, 1800);
            JSONObject jo = new JSONObject(AntMemberRpcCall.alchemyQueryTimeLimitedTask());
            if (!checkAlchemyRes(jo)) {
                return;
            }
            JSONObject data = jo.optJSONObject("data");
            if (data == null) {
                Log.error("芝麻炼金⚗限时任务[data 缺失]#响应=" + MessageUtil.briefJson(jo));
                return;
            }
            JSONObject vo = data.optJSONObject("timeLimitedTaskVO");
            if (vo == null) {
                Log.record("芝麻炼金⚗[当前没有时段奖励任务]");
                return;
            }
            String taskName = vo.optString("longTitle", "未知任务");
            String templateId = vo.optString("templateId");
            int state = vo.optInt("state", 0); // 1=可领取 2=未到时间
            boolean tomorrow = vo.optBoolean("tomorrow", false);
            if (templateId.isEmpty()) {
                Log.error("芝麻炼金⚗限时任务[templateId 缺失]#任务=" + MessageUtil.briefJson(vo));
                return;
            }
            if (tomorrow) {
                Log.record("芝麻炼金⚗[任务跳过] " + taskName + " 是明天的奖励");
                return;
            }
            if (state == 1) {
                randomSleep(800, 1800);
                String res = AntMemberRpcCall.alchemyCompleteTimeLimitedTask(templateId);
                JSONObject resJo = new JSONObject(res);
                if (checkAlchemyRes(resJo) && resJo.optJSONObject("data") != null) {
                    JSONObject d = resJo.optJSONObject("data");
                    if (d == null) {
                        return;
                    }
                    Log.member("芝麻炼金⚗[领取成功] " + taskName + "#获得" + d.optInt("zmlNum", 0) + "粒");
                }
                else {
                    Log.error("芝麻炼金⚗限时任务完成失败#resultCode=" + resJo.optString("resultCode")
                            + " | 响应=" + MessageUtil.briefJson(resJo));
                }
            }
            else {
                Log.record("芝麻炼金⚗[当前不可领取] " + taskName);
            }
        }
        catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    // 我的快递任务
    private void RecommendTask() {
        try {
            // 调用 AntMemberRpcCall.queryRecommendTask() 获取 JSON 数据
            String response = AntMemberRpcCall.queryRecommendTask();
            JSONObject jsonResponse = new JSONObject(response);
            // 获取 taskDetailList 数组
            JSONArray taskDetailList = jsonResponse.optJSONArray("taskDetailList");
            if (taskDetailList == null) {
                return;
            }
            // 遍历 taskDetailList
            for (int i = 0; i < taskDetailList.length(); i++) {
                JSONObject taskDetail = taskDetailList.optJSONObject(i);
                if (taskDetail == null) {
                    continue;
                }
                // 检查 "canAccess" 的值是否为 true
                boolean canAccess = taskDetail.optBoolean("canAccess", false);
                if (!canAccess) {
                    // 如果 "canAccess" 不为 true，跳过
                    continue;
                }
                // 获取 taskMaterial 对象
                JSONObject taskMaterial = taskDetail.optJSONObject("taskMaterial");
                // 获取 taskBaseInfo 对象
                JSONObject taskBaseInfo = taskDetail.optJSONObject("taskBaseInfo");
                // 获取 taskCode
                String taskCode = taskMaterial.optString("taskCode", "");
                // 根据 taskCode 执行不同的操作
                if ("WELFARE_PLUS_ANT_FOREST".equals(taskCode) || "WELFARE_PLUS_ANT_OCEAN".equals(taskCode)) {
                    boolean isForest = "WELFARE_PLUS_ANT_FOREST".equals(taskCode);
                    String appletName = taskBaseInfo != null
                            ? taskBaseInfo.optString("appletName", "Unknown Applet") : "Unknown Applet";
                    // 原先这两个响应都被丢弃（赋值给局部变量后不看），失败也照打「完成」日志、
                    // 奖励实际没领到。现在两步都看结果：领到才记完成，失败按既有规则拉黑
                    JSONObject listJo = new JSONObject(
                            isForest ? AntMemberRpcCall.forestTask() : AntMemberRpcCall.oceanTask());
                    if (!MessageUtil.checkResultCode(TAG + " 快递活力值任务列表", listJo)) {
                        Log.i(TAG, "快递活力值任务列表查询失败: " + listJo);
                    }
                    TimeUtil.sleep(500);
                    String awardRes = isForest ? AntMemberRpcCall.forestreceiveTaskAward()
                            : AntMemberRpcCall.oceanreceiveTaskAward();
                    JSONObject awardJo = new JSONObject(awardRes);
                    if (MessageUtil.checkResultCode(TAG + " 快递活力值领奖", awardJo)) {
                        Log.member("我的快递💌完成[" + appletName + "]#活力值奖励已领取");
                    } else {
                        MessageUtil.checkResultCodeAndMarkTaskBlackList("AntMemberTaskList", appletName, awardJo);
                        Log.member("我的快递💌[" + appletName + "]#活力值奖励未领取#"
                                + awardJo.optString("resultView", awardRes));
                    }
                }
                if (taskMaterial == null || !taskMaterial.has("taskId")) {
                    // 如果 taskMaterial 为 null 或者不包含 taskId，跳过
                    continue;
                }
                // 获取 taskId
                String taskId = taskMaterial.optString("taskId", "");
                // 调用 trigger 方法
                String triggerResponse = AntMemberRpcCall.trigger(taskId);
                JSONObject triggerResult = new JSONObject(triggerResponse);
                // 检查 success 字段
                boolean success = triggerResult.optBoolean("success", false);
                if (success) {
                    // 从 triggerResponse 中获取 prizeSendInfo 数组
                    JSONArray prizeSendInfo = triggerResult.optJSONArray("prizeSendInfo");
                    if (prizeSendInfo == null) {
                        continue;
                    }
                    if (prizeSendInfo.length() > 0) {
                        JSONObject prizeInfo = prizeSendInfo.optJSONObject(0);
                        if (prizeInfo == null) {
                            continue;
                        }
                        JSONObject extInfo = prizeInfo.optJSONObject("extInfo");
                        if (extInfo == null) {
                            continue;
                        }
                        // 获取 promoCampName
                        String promoCampName = extInfo.optString("promoCampName", "Unknown Promo Campaign");
                        // 输出日志信息
                        Log.member("我的快递💌完成[" + promoCampName + "]");
                    }
                }
            }
        }
        catch (Throwable th) {
            Log.i(TAG, "RecommendTask err:");
            Log.printStackTrace(TAG, th);
        }
    }
    
    private void OrdinaryTask() {
        try {
            // 调用 AntMemberRpcCall.queryOrdinaryTask() 获取 JSON 数据
            String response = AntMemberRpcCall.queryOrdinaryTask();
            JSONObject jsonResponse = new JSONObject(response);
            // 检查是否请求成功
            if (jsonResponse.optBoolean("success", false)) {
                // 获取任务详细列表
                JSONArray taskDetailList = jsonResponse.optJSONArray("taskDetailList");
                if (taskDetailList == null) {
                    return;
                }
                // 遍历任务详细列表
                for (int i = 0; i < taskDetailList.length(); i++) {
                    // 获取当前任务对象
                    JSONObject task = taskDetailList.optJSONObject(i);
                    if (task == null) {
                        continue;
                    }
                    // 提取任务 ID、处理状态和触发类型
                    String taskId = task.optString("taskId");
                    String taskProcessStatus = task.optString("taskProcessStatus");
                    String sendCampTriggerType = task.optString("sendCampTriggerType");
                    // 检查任务状态和触发类型，执行触发操作
                    if (!"RECEIVE_SUCCESS".equals(taskProcessStatus) && !"EVENT_TRIGGER".equals(sendCampTriggerType)) {
                        // 调用 signuptrigger 方法
                        String signuptriggerResponse = AntMemberRpcCall.signuptrigger(taskId);
                        // 调用 sendtrigger 方法
                        String sendtriggerResponse = AntMemberRpcCall.sendtrigger(taskId);
                        // 解析 sendtriggerResponse
                        JSONObject sendTriggerJson = new JSONObject(sendtriggerResponse);
                        // 判断任务是否成功
                        if (sendTriggerJson.optBoolean("success", false)) {
                            // 从 sendtriggerResponse 中获取 prizeSendInfo 数组
                            JSONArray prizeSendInfo = sendTriggerJson.optJSONArray("prizeSendInfo");
                            if (prizeSendInfo == null) {
                                continue;
                            }
                            // 获取 prizeName
                            // 数组为空时 [0] 会抛异常，缺奖励名只影响日志
                            JSONObject firstPrize = prizeSendInfo.optJSONObject(0);
                            String prizeName = firstPrize == null ? "" : firstPrize.optString("prizeName", "");
                            Log.member("我的快递💌完成[" + prizeName + "]");
                        }
                        else {
                            Log.i(TAG, "sendtrigger failed for taskId: " + taskId);
                        }
                        TimeUtil.sleep(1000);
                    }
                }
            }
        }
        catch (Throwable th) {
            Log.i(TAG, "OrdinaryTask err:");
            Log.printStackTrace(TAG, th);
        }
    }
    
    // 消费金签到
    private void signinCalendar() {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.signinCalendar());
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return;
            }
            boolean signed = jo.optBoolean("isSignInToday");
            if (!signed) {
                jo = new JSONObject(AntMemberRpcCall.openBoxAward());
                if (MessageUtil.checkSuccess(TAG, jo)) {
                    int amount = jo.optInt("amount", 0);
                    int consecutiveSignInDays = jo.optInt("consecutiveSignInDays", 0);
                    Log.member("攒消费金💰签到[坚持" + consecutiveSignInDays + "天]#获得[" + amount + "消费金]");
                }
            }
        }
        catch (Throwable t) {
            Log.i(TAG, "signinCalendar err:");
            Log.printStackTrace(TAG, t);
        }
    }
}
