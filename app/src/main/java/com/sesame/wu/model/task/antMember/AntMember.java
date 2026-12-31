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
import com.sesame.wu.entity.AlipayGoldTicketTaskList;
import com.sesame.wu.entity.AlipayAntMemberTaskList;
import com.sesame.wu.entity.AlipayWelfareFundTaskList;
import com.sesame.wu.entity.AlipayMemberCreditSesameTaskList;
import com.sesame.wu.entity.MemberBenefit;
import com.sesame.wu.hook.ApplicationHook;
import com.sesame.wu.model.base.TaskCommon;
import com.sesame.wu.model.base.TaskAlternative;
import com.sesame.wu.model.extensions.ExtensionsHandle;
import com.sesame.wu.model.task.antGame.GameCenterPlayRpcCall;
import com.sesame.wu.model.task.antGame.GameTask;
import com.sesame.wu.model.task.antOrchard.AntOrchardRpcCall;
import com.sesame.wu.util.*;
import com.sesame.wu.util.idMap.AlchemyAutoBlacklistMap;
import com.sesame.wu.util.idMap.AntFarmDoFarmTaskListMap;
import com.sesame.wu.util.idMap.AntMemberAdTaskListMap;
import com.sesame.wu.util.idMap.AntMemberTaskListMap;
import com.sesame.wu.util.idMap.GoldTicketTaskListMap;
import com.sesame.wu.util.idMap.MemberBenefitIdMap;
import com.sesame.wu.util.idMap.MemberCreditSesameTaskListMap;
import com.sesame.wu.util.idMap.PromiseSimpleTemplateIdMap;
import com.sesame.wu.util.idMap.UserIdMap;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class AntMember extends BaseAntMember {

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

    /** 游戏中心证书列表翻页上限：服务端恒回 hasNextPage=true 时原实现会无限翻页 */
    private static final int MAX_POINT_CERT_PAGE = 30;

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
    private BooleanModelField AutoAntMemberAdTaskList;
    private SelectModelField AntMemberAdTaskList;
    private BooleanModelField memberSign;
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
    private BooleanModelField enableGoldTicketSign;
    private BooleanModelField enableGoldTicketConsume;
    private BooleanModelField enableGoldTicketBrowse;
    private BooleanModelField AutoGoldTicketTaskList;
    private SelectModelField GoldTicketTaskList;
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
        modelFields.addField(AntMemberTask = new BooleanModelField("AntMemberTask", "会员任务（新版）", false));
        modelFields.addField(AutoAntMemberTaskList = new BooleanModelField("AutoAntMemberTaskList", "会员任务（新版） | 自动黑白名单", true));
        modelFields.addField(AntMemberTaskList = new SelectModelField("AntMemberTaskList", "会员任务（新版） | 黑名单列表", new LinkedHashSet<>(), AlipayAntMemberTaskList::getList));
        modelFields.addField(enableAdTask = new BooleanModelField("AntMemberAdTask", "会员任务（旧版）", false));
        modelFields.addField(AutoAntMemberAdTaskList = new BooleanModelField("AutoAntMemberAdTaskList", "会员任务（旧版） | 自动黑白名单", true));
        modelFields.addField(AntMemberAdTaskList = new SelectModelField("AntMemberAdTaskList", "会员任务（旧版） | 黑名单列表", new LinkedHashSet<>(), AlipayAntMemberAdTaskList::getList));
        modelFields.addField(memberSign = new BooleanModelField("memberSign", "会员签到", false));
        modelFields.addField(memberPointExchangeBenefit = new BooleanModelField("memberPointExchangeBenefit", "会员积分 | 兑换权益", false));
        modelFields.addField(memberPointExchangeBenefitList = new SelectModelField("memberPointExchangeBenefitList", "会员积分 | 权益列表", new LinkedHashSet<>(), MemberBenefit::getList));
        modelFields.addField(collectSesame = new BooleanModelField("collectSesame", "芝麻粒 | 领取", false));
        modelFields.addField(AutoMemberCreditSesameTaskList = new BooleanModelField("AutoMemberCreditSesameTaskList", "芝麻粒任务 | 自动黑白名单", true));
        modelFields.addField(MemberCreditSesameTaskList = new SelectModelField("MemberCreditSesameTaskList", "芝麻粒任务 | 黑名单列表", new LinkedHashSet<>(), AlipayMemberCreditSesameTaskList::getList));
        modelFields.addField(enableSesameAlchemy = new BooleanModelField("enableSesameAlchemy", "芝麻炼金 | 开启", false));
        modelFields.addField(SesameGrowthBehavior = new BooleanModelField("SesameGrowthBehavior", "攒芝麻分进度", false));
        modelFields.addField(enableGameCenter = new BooleanModelField("enableGameCenter", "游戏中心", false));
        modelFields.addField(memberGameParadise = new BooleanModelField("memberGameParadise", "游戏中心 | 会员乐园浏览奖励", false));
        //modelFields.addField(promise = new BooleanModelField("promise", "生活记录 | 坚持做", false));
        //modelFields.addField(promiseList = new SelectModelField("promiseList", "生活记录 | 坚持做列表", new LinkedHashSet<>(), PromiseSimpleTemplate::getList));
        modelFields.addField(KuaiDiFuLiJia = new BooleanModelField("KuaiDiFuLiJia", "我的快递 | 福利加", false));
        //modelFields.addField(antInsurance = new BooleanModelField("antInsurance", "蚂蚁保 | 开启", false));
        //modelFields.addField(antInsuranceOptions = new SelectModelField("antInsuranceOptions", "蚂蚁保 | 选项", new LinkedHashSet<>(), CustomOption::getAntInsuranceOptions));
        modelFields.addField(signinCalendar = new BooleanModelField("signinCalendar", "消费金 | 签到", false));
        modelFields.addField(enableGoldTicket = new BooleanModelField("enableGoldTicket", "黄金票 | 开启", false));
        modelFields.addField(enableGoldTicketSign = new BooleanModelField("enableGoldTicketSign", "黄金票 | 签到", false));
        modelFields.addField(enableGoldTicketConsume = new BooleanModelField("enableGoldTicketConsume", "黄金票 | 提取", false));
        modelFields.addField(enableGoldTicketBrowse = new BooleanModelField("enableGoldTicketBrowse", "黄金票 | 任务", false));
        modelFields.addField(AutoGoldTicketTaskList = new BooleanModelField("AutoGoldTicketTaskList", "黄金票任务 | 自动黑名单", true));
        modelFields.addField(GoldTicketTaskList = new SelectModelField("GoldTicketTaskList", "黄金票任务 | 黑名单列表", new LinkedHashSet<>(), AlipayGoldTicketTaskList::getList));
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
            // 映射是进程内存态，重启后为空，每轮先按账号载入（当天不会重复拉列表）
            AntMemberTaskListMap.load();
            AntMemberAdTaskListMap.load();
            //初始任务列表
            if (!Status.hasFlagToday("BlackList::initMember")) {
                initMemberTaskListMap(AutoAntMemberTaskList.getValue(), AutoMemberCreditSesameTaskList.getValue(),
                        AntMemberTask.getValue() || enableAdTask.getValue(), collectSesame.getValue());
                Status.flagToday("BlackList::initMember");
            }
            else if (AntMemberTaskListMap.getMap().isEmpty() && !Status.hasFlagToday("BlackList::initMemberRecover")) {
                // 当天已初始化过、映射却为空：多半是初始化时取数失败。补拉一次，
                // 否则配置页的会员任务候选一整天都是空的（用户看不到、也加不进黑名单）。
                Status.flagToday("BlackList::initMemberRecover");
                initMemberTaskListMap(AutoAntMemberTaskList.getValue(), AutoMemberCreditSesameTaskList.getValue(),
                        AntMemberTask.getValue() || enableAdTask.getValue(), collectSesame.getValue());
            }
            
            if (memberSign.getValue()) {
                memberSign();
            }

            if (AntMemberTask.getValue()) {
                if (!Status.hasFlagToday("MemberTask::queryPointCertDone")) {
                    if (queryPointCert(1, 8)) {
                        Status.flagToday("MemberTask::queryPointCertDone");
                    }
                }
                // 新版会员任务：统一任务列表（含浏览、游戏、广告任务），旧版黑名单条目一并生效
                Set<String> memberBlacklist = new LinkedHashSet<>();
                if (AntMemberTaskList.getValue() != null) {
                    memberBlacklist.addAll(AntMemberTaskList.getValue());
                }
                if (AntMemberAdTaskList.getValue() != null) {
                    memberBlacklist.addAll(AntMemberAdTaskList.getValue());
                }
                runMemberTaskList(memberBlacklist);
            }
            if (enableAdTask.getValue()) {
                if (AutoAntMemberAdTaskList.getValue()) {
                    syncLegacyAdTaskBlackList();
                }
                // 旧版会员任务：恢复重构前的限时福利与赚积分任务取数/上报流程
                if (!Status.hasFlagToday("MemberTask::queryPointCertDone")) {
                    if (queryPointCert(1, 8)) {
                        Status.flagToday("MemberTask::queryPointCertDone");
                    }
                }
                Set<String> legacyBlacklist = AntMemberAdTaskList.getValue() == null
                        ? new LinkedHashSet<>() : AntMemberAdTaskList.getValue();
                LegacyMemberTaskRunner.runSignPageTaskList(false, legacyBlacklist);
                LegacyMemberTaskRunner.runQueryAllStatusTaskList(false, legacyBlacklist);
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
                //游戏中心试玩得积分任务（浮球时长，极速结项并以首页回读确认）
                handleGameCenterBrowseTask();
                //先开已有待开宝箱（满30上限也需开启，防当日失效）
                gameCenterTaskPrize();
                //推进战令玩法任务赚宝箱（仅 GAME_ACTION，厂商动作码上报，回读进度确认）
                handleGameCenterWarOrderTasks();
                //再开本轮新赚到的宝箱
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
            Set<String> blackList = TaskBlacklist.presetBlackList("AntMember", "AntMemberTaskList");
            // 广告任务的预置黑名单（当前为空）
            for (String task : TaskBlacklist.presetBlackList("AntMember", "AntMemberAdTaskList")) {
                AntMemberAdTaskListMap.add(task, task);
            }
            // 可继续添加更多黑名单任务
            Set<String> whiteList = new HashSet<>();
            for (String task : blackList) {
                AntMemberTaskListMap.add(task, task);
            }

            JSONObject jo;
            if (AntMemberTask) {
                boolean hasNextPage = true;
                int page = 1;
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
                        JSONObject cert = jaCertList.optJSONObject(i);
                        if (cert == null) {
                            continue;
                        }
                        String bizTitle = cert.optString("bizTitle", "");
                        if (!bizTitle.isEmpty()) {
                            AntMemberTaskListMap.add(bizTitle, bizTitle);
                        }
                    }
                }
                while (hasNextPage && page <= MAX_POINT_CERT_PAGE);

                // 新接口为主、旧接口兼容兜底；只补候选，不改已选黑名单
                Set<String> normalNames = new LinkedHashSet<>();
                Set<String> adNames = new LinkedHashSet<>();
                JSONObject taskListJo = null;
                try {
                    taskListJo = new JSONObject(AntMemberRpcCall.signPageTaskListV2());
                } catch (Throwable ignored) {
                }
                if (BaseAntMember.isSuccess(taskListJo)) {
                    BaseAntMember.collectCandidateNames(taskListJo, normalNames, adNames);
                }
                taskListJo = null;
                try {
                    taskListJo = new JSONObject(AntMemberRpcCall.queryAllStatusTaskListV2());
                } catch (Throwable ignored) {
                }
                if (!BaseAntMember.isSuccess(taskListJo)) {
                    try {
                        taskListJo = new JSONObject(AntMemberRpcCall.queryAllStatusTaskList());
                    } catch (Throwable ignored) {
                    }
                }
                if (BaseAntMember.isSuccess(taskListJo)) {
                    BaseAntMember.collectCandidateNames(taskListJo, normalNames, adNames);
                }
                for (String name : normalNames) {
                    AntMemberTaskListMap.add(name, name);
                    AntMemberAdTaskListMap.add(name, name);
                }
                for (String name : adNames) {
                    AntMemberTaskListMap.add(name, name);
                    AntMemberAdTaskListMap.add(name, name);
                }

                // 保存任务到配置文件（空映射不落盘：避免一次取数失败清空已有候选）
                if (!AntMemberTaskListMap.getMap().isEmpty()) {
                    AntMemberTaskListMap.save();
                    Log.record("同步任务🉑会员任务列表");
                }
                if (!AntMemberAdTaskListMap.getMap().isEmpty()) {
                    AntMemberAdTaskListMap.save();
                }

                // 自动按模块初始化设定调整黑名单和白名单
                if (AutoAntMemberTaskList) {
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields antMember = config.getModelFieldsMap().get("AntMember");
                    SelectModelField AntMemberTaskList = (SelectModelField) antMember.get("AntMemberTaskList");
                    if (AntMemberTaskList == null) {
                        return;
                    }
                    Set<String> currentValues = AntMemberTaskList.getValue();
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                AntMemberTaskList.add(task, 0);
                            }
                        }
                        MessageUtil.registerTaskWhiteList("AntMemberTaskList", whiteList);
                    }
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲会员任务自动设置: " + AntMemberTaskList.getValue());
                    } else {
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
    
    /** 旧版会员任务黑名单：按预置项写入配置（不改用户已选条目），只在自动黑白名单开启时调用 */
    private void syncLegacyAdTaskBlackList() {
        try {
            Set<String> blackList = TaskBlacklist.presetBlackList("AntMember", "AntMemberAdTaskList");
            // 系统项白名单：旧版主链路/福利金/积分等入口任务不被自动拉黑误伤
            Set<String> whiteList = new LinkedHashSet<>();
            whiteList.add("会员签到");
            whiteList.add("会员积分");
            whiteList.add("游戏中心");
            whiteList.add("黄金票");
            whiteList.add("福利金");
            whiteList.add("网商银行");
            whiteList.add("蚂蚁积分");
            whiteList.add("攒积分");
            ConfigV2 config = ConfigV2.INSTANCE;
            ModelFields antMember = config.getModelFieldsMap().get("AntMember");
            SelectModelField field = (SelectModelField) antMember.get("AntMemberAdTaskList");
            if (field == null) {
                return;
            }
            MessageUtil.syncTaskBlackList("会员任务（旧版）", "AntMemberAdTaskList",
                    blackList, whiteList, field);
        } catch (Throwable t) {
            Log.i(TAG, "syncLegacyAdTaskBlackList err:");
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

    /** 领取会员积分凭证；返回是否成功取到列表（true 才允许落「当天领过」标记） */
    private boolean queryPointCert(int page, int pageSize) {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryPointCert(page, pageSize));
            TimeUtil.sleep(500);
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return false;
            }
            boolean hasNextPage = jo.optBoolean("hasNextPage", false);
            JSONArray jaCertList = jo.optJSONArray("certList");
            if (jaCertList == null) {
                return false;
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
            return true;
        }
        catch (Throwable t) {
            Log.i(TAG, "queryPointCert err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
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
    
    private void goldTicket() {
        try {
            boolean doSignIn = enableGoldTicketSign.getValue();
            boolean doTask = enableGoldTicketBrowse.getValue();
            boolean doConsume = enableGoldTicketConsume.getValue();
            if (!doSignIn && !doTask && !doConsume) {
                return;
            }
            // 收取随签到：待收的票是签到等行为攒下的，归在「签到」这一路
            boolean needCollect = doSignIn && !Status.hasFlagToday("goldTicket::collect");
            boolean needSignIn = doSignIn && !Status.hasFlagToday("goldTicket::sign");
            boolean needHomeCheck = doTask && !Status.hasFlagToday("goldTicket::home");
            boolean needWelfare = doTask && !Status.hasFlagToday("goldTicket::welfare");
            boolean needConsume = doConsume && !Status.hasFlagToday("goldTicket::consume");
            if (!needCollect && !needSignIn && !needHomeCheck && !needWelfare && !needConsume) {
                Log.i("黄金票🎫[今日已处理，跳过]");
                return;
            }
            Log.i("黄金票🎫[开始执行]");
            // 先把预置黑名单落进字段值：任务处理是在循环里读该字段的，晚一步就会先发请求再拉黑
            syncGoldTicketCandidates(null);
            JSONObject home = null;
            if (needCollect || needSignIn || needHomeCheck) {
                home = queryGoldTicketHome();
            }
            if (needCollect || needSignIn) {
                if (home == null) {
                    Log.error("黄金票🎫[首页查询失败]跳过签到与收取");
                } else {
                    if (needCollect) {
                        doGoldTicketCollect(home);
                        Status.flagToday("goldTicket::collect");
                    }
                    if (needSignIn && doGoldTicketSignIn(home)) {
                        Status.flagToday("goldTicket::sign");
                    }
                }
            }
            // 首页与福利中心的任务列表有重叠，本轮已提交过的任务名记在这里，避免重复提交
            Set<String> handledTitles = new HashSet<>();
            if (needHomeCheck) {
                if (home == null) {
                    Log.error("黄金票🎫[首页查询失败]跳过任务扫描");
                } else if (handleGoldTicketHomeTasks(home, handledTitles)) {
                    Status.flagToday("goldTicket::home");
                }
            }
            if (needWelfare) {
                if (handleGoldTicketWelfareTasks(handledTitles)) {
                    Status.flagToday("goldTicket::welfare");
                }
            }
            if (needConsume) {
                doGoldTicketConsume();
            }
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 黄金票系接口只返回 success:true（无 desc / resultCode），而 checkResultCode 要求 desc="处理成功"，
     * 会把这些响应全部误判为失败；故这里以 success/isSuccess 为准，再回退通用判定。
     */
    private static boolean goldTicketOk(String tag, JSONObject jo) {
        if (jo == null) {
            return false;
        }
        if (jo.optBoolean("success") || jo.optBoolean("isSuccess")) {
            return true;
        }
        return MessageUtil.checkResultCode(tag, jo);
    }

    private JSONObject queryGoldTicketHome() {
        try {
            String res = AntMemberRpcCall.queryGoldTicketHome();
            if (res == null || res.isEmpty()) {
                return null;
            }
            JSONObject jo = new JSONObject(res);
            if (!goldTicketOk(TAG, jo)) {
                return null;
            }
            return jo;
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            return null;
        }
    }

    private JSONObject getGoldTicketAssetInfo(JSONObject home) {
        if (home == null) {
            return null;
        }
        // 首页响应在 result.upsertData.assetInfo 下，旧的 result.assetInfo 作兜底
        JSONObject asset = home.optJSONObject("assetInfo");
        if (asset == null) {
            JSONObject result = home.optJSONObject("result");
            if (result != null) {
                JSONObject upsertData = result.optJSONObject("upsertData");
                if (upsertData != null) {
                    asset = upsertData.optJSONObject("assetInfo");
                }
                if (asset == null) {
                    asset = result.optJSONObject("assetInfo");
                }
            }
        }
        return asset;
    }

    private boolean doGoldTicketSignIn(JSONObject home) {
        try {
            JSONObject assetInfo = getGoldTicketAssetInfo(home);
            boolean canSign = assetInfo != null && assetInfo.optBoolean("canSign", false);
            if (!canSign) {
                Log.i("黄金票🎫[今日已签到]");
                return true;
            }
            Log.i("黄金票🎫[准备签到]");
            boolean signSuccess = false;
            int collectCount = doGoldTicketIndexCollect("签到尝试");
            JSONObject refreshed = queryGoldTicketHome();
            if (refreshed != null) {
                JSONObject ra = getGoldTicketAssetInfo(refreshed);
                boolean stillCanSign = ra != null && ra.optBoolean("canSign", false);
                if (!stillCanSign) {
                    refreshGoldTicketWelfareCenter("首页收取签到");
                    Log.other(collectCount > 0 ? "黄金票🎫[签到成功]#通过首页收取完成签到" : "黄金票🎫[签到成功]");
                    signSuccess = true;
                }
            }
            if (!signSuccess) {
                String signRes = AntMemberRpcCall.welfareCenterTrigger("SIGN");
                if (signRes != null && !signRes.isEmpty()) {
                    JSONObject signJson = new JSONObject(signRes);
                    if (goldTicketOk(TAG, signJson)) {
                        JSONObject signResult = signJson.optJSONObject("result");
                        String amount = "";
                        if (signResult != null) {
                            JSONObject prize = signResult.optJSONObject("prize");
                            if (prize != null) {
                                amount = prize.optString("amount");
                            }
                        }
                        refreshGoldTicketWelfareCenter("签到");
                        JSONObject refreshed2 = queryGoldTicketHome();
                        JSONObject ra2 = refreshed2 != null ? getGoldTicketAssetInfo(refreshed2) : null;
                        signSuccess = refreshed2 != null && (ra2 == null || !ra2.optBoolean("canSign", false));
                        if (signSuccess || (amount != null && !amount.isEmpty())) {
                            Log.other(amount != null && !amount.isEmpty()
                                    ? "黄金票🎫[签到成功]#获得[" + amount + "]" : "黄金票🎫[签到成功]");
                            signSuccess = true;
                        }
                    }
                }
            }
            if (!signSuccess) {
                Log.error("黄金票🎫[签到失败]未找到可用签到返回");
            }
            return signSuccess;
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    private int doGoldTicketIndexCollect(String source) {
        String needleResponse = AntMemberRpcCall.goldTicketIndexCollect();
        if (needleResponse != null && !needleResponse.isEmpty()) {
            return logGoldTicketCollectResponse(needleResponse, source);
        }
        return logGoldTicketCollectResponse(AntMemberRpcCall.goldBillCollect(), source + "-旧版兼容");
    }

    private boolean refreshGoldTicketWelfareCenter(String source) {
        try {
            String updateResponse = AntMemberRpcCall.welfareCenterUpdate(9);
            if (updateResponse == null || updateResponse.isEmpty()) {
                Log.error("黄金票🎫[" + source + "]福利中心刷新无返回");
                return false;
            }
            JSONObject updateJson = new JSONObject(updateResponse);
            if (!goldTicketOk(TAG, updateJson)) {
                Log.error("黄金票🎫[" + source + "]福利中心刷新失败："
                        + updateJson.optString("resultDesc", updateJson.optString("memo")));
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    private int logGoldTicketCollectResponse(String response, String source) {
        if (response == null || response.isEmpty()) {
            return 0;
        }
        try {
            JSONObject collectJson = new JSONObject(response);
            if (!goldTicketOk(TAG, collectJson)) {
                String message = collectJson.optString("resultDesc", collectJson.optString("memo"));
                if (message != null && !message.isEmpty()) {
                    Log.other("黄金票🎫[" + source + "]" + message);
                }
                return 0;
            }
            JSONObject result = collectJson.optJSONObject("result");
            if (result == null) {
                return 0;
            }
            JSONArray collectedList = result.optJSONArray("collectedList");
            if (collectedList == null) {
                return 0;
            }
            int count = 0;
            for (int i = 0; i < collectedList.length(); i++) {
                String item = collectedList.optString(i);
                if (item == null || item.isEmpty()) {
                    continue;
                }
                count++;
                Log.other("黄金票🎫[" + source + "]#" + item);
            }
            if (count > 0) {
                JSONObject collectedCamp = result.optJSONObject("collectedCamp");
                String totalAmount = collectedCamp != null ? collectedCamp.optString("amount") : "";
                if (totalAmount != null && !totalAmount.isEmpty()) {
                    Log.other("黄金票🎫[" + source + "]#本次共得[" + totalAmount + "]份");
                }
            }
            return count;
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            return 0;
        }
    }

    private void doGoldTicketCollect(JSONObject home) {
        try {
            JSONObject assetInfo = getGoldTicketAssetInfo(home);
            JSONObject toBeCollectInfo = assetInfo != null ? assetInfo.optJSONObject("toBeCollectInfo") : null;
            int totalProfitValue = toBeCollectInfo != null ? toBeCollectInfo.optInt("totalProfitValue", 0) : 0;
            if (totalProfitValue <= 0) {
                return;
            }
            int collectCount = doGoldTicketIndexCollect("场景收取");
            if (collectCount == 0) {
                Log.i("黄金票🎫[场景收取]暂无可领取奖励");
            }
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        }
    }

    private boolean isGoldTicketRewardReady(String status) {
        return "TO_RECEIVE".equals(status) || "WAIT_RECEIVE".equals(status)
                || "FINISHED".equals(status) || "COMPLETE".equals(status);
    }

    private boolean isGoldTicketSignupRequired(String status) {
        return "NONE_SIGNUP".equals(status) || "SIGNUP_EXPIRED".equals(status);
    }

    /**
     * 任务候选同步为黑名单选项。原先是写死 6 个 taskId 的白名单，活动一换任务就全部跳过；
     * 改为随每次列表请求刷新候选，准入交给状态与黑名单生命周期。
     */
    private void syncGoldTicketCandidates(JSONArray list) {
        try {
            GoldTicketTaskListMap.load();
            // 预置黑名单登记在 MessageUtil（单一真相，配置页据此标注"默认"）
            Set<String> preset = MessageUtil.presetBlackList("AntMember", "GoldTicketTaskList");
            int count = 0;
            for (String title : preset) {
                if (GoldTicketTaskListMap.get(title) == null) {
                    GoldTicketTaskListMap.add(title, title);
                    count++;
                }
            }
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject task = list.optJSONObject(i);
                    if (task == null) {
                        continue;
                    }
                    String title = task.optString("title");
                    if (title.isEmpty() || GoldTicketTaskListMap.get(title) != null) {
                        continue;
                    }
                    GoldTicketTaskListMap.add(title, title);
                    count++;
                }
            }
            if (count > 0) {
                GoldTicketTaskListMap.save();
                AlipayGoldTicketTaskList.clear();
                Log.record("同步任务🉑黄金票任务列表[新增" + count + "]");
            }
            // 让预置项出现在配置页勾选列表里（注入进程写盘、配置页独立进程另读）
            MessageUtil.syncTaskBlackList("黄金票任务", "GoldTicketTaskList",
                    preset, new HashSet<>(), GoldTicketTaskList);
        } catch (Throwable t) {
            Log.err(TAG, "syncGoldTicketCandidates err:", t);
        }
    }

    private JSONArray extractGoldTicketHomeTodoTasks(JSONObject home) {
        // 首页响应在 result.upsertData.task 下，旧的 result.task 作兜底
        JSONObject task = home.optJSONObject("task");
        if (task == null) {
            JSONObject result = home.optJSONObject("result");
            if (result != null) {
                JSONObject upsertData = result.optJSONObject("upsertData");
                if (upsertData != null) {
                    task = upsertData.optJSONObject("task");
                }
                if (task == null) {
                    task = result.optJSONObject("task");
                }
            }
        }
        if (task == null) {
            return new JSONArray();
        }
        JSONObject tasks = task.optJSONObject("tasks");
        if (tasks == null) {
            return new JSONArray();
        }
        JSONArray todo = tasks.optJSONArray("todo");
        return todo != null ? todo : new JSONArray();
    }

    private JSONArray queryGoldTicketWelfareTodoTasks() {
        try {
            String welfareResponse = AntMemberRpcCall.queryWelfareHome();
            if (welfareResponse == null || welfareResponse.isEmpty()) {
                return null;
            }
            JSONObject welfareJson = new JSONObject(welfareResponse);
            if (!goldTicketOk(TAG, welfareJson)) {
                return null;
            }
            JSONObject result = welfareJson.optJSONObject("result");
            if (result == null) {
                return null;
            }
            JSONObject goldbillTasks = result.optJSONObject("goldbillTasks");
            if (goldbillTasks == null) {
                return new JSONArray();
            }
            JSONArray todo = goldbillTasks.optJSONArray("todo");
            return todo != null ? todo : new JSONArray();
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            return null;
        }
    }

    /**
     * 推送任务。返回 null 表示未完成，且响应体已放进 {@link #goldTicketPushLastResponse}
     * 供拉黑判定使用（拉黑逻辑读的是响应里的错误文案，丢了响应就无法计数）。
     */
    private JSONObject pushGoldTicketTask(String taskId) {
        goldTicketPushLastResponse = null;
        try {
            String response = AntMemberRpcCall.taskQueryPush(taskId);
            if (response == null || response.isEmpty()) {
                return null;
            }
            JSONObject result = new JSONObject(response);
            goldTicketPushLastResponse = result;
            if (!goldTicketOk(TAG, result)) {
                return null;
            }
            JSONObject r = result.optJSONObject("result");
            JSONObject pushResult = r != null ? r.optJSONObject("pushResult") : null;
            boolean done = pushResult != null ? pushResult.optBoolean("done", true) : true;
            return done ? result : null;
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            return null;
        }
    }

    /** 最近一次推送的响应体，仅用于拉黑判定 */
    private JSONObject goldTicketPushLastResponse;

    /**
     * 未完成项计数；列表自身可能含同名重复项，按任务名去重后再数。
     * 本轮已提交过的与黑名单内的都不计入：前者推送后不会立即置 RECEIVE_SUCCESS，
     * 后者是主动不做；两者若计入会永远残留、当日完成标记永不置位，导致每轮重扫重发。
     */
    private int countGoldTicketPendingAutoTasks(JSONArray todo, Set<String> handledTitles, Set<String> blackList) {
        if (todo == null || todo.length() == 0) {
            return 0;
        }
        Set<String> titles = new HashSet<>();
        for (int i = 0; i < todo.length(); i++) {
            JSONObject task = todo.optJSONObject(i);
            if (task == null) {
                continue;
            }
            if (!"RECEIVE_SUCCESS".equalsIgnoreCase(task.optString("taskProcessStatus"))) {
                String title = task.optString("title", task.optString("taskId"));
                if (handledTitles != null && handledTitles.contains(title)) {
                    continue;
                }
                if (blackList != null && blackList.contains(title)) {
                    continue;
                }
                titles.add(title);
            }
        }
        return titles.size();
    }

    /**
     * 处理黄金票任务列表（首页 / 福利中心共用）。
     * 准入按状态而不按 taskId：未完成就尝试报名+完成，失败交自动黑名单，
     * 由它按「连续 3 次命中」的周期决定何时停手。
     */
    private int processGoldTicketTasks(JSONArray todo, String source, Set<String> blackList) {
        return processGoldTicketTasks(todo, source, blackList, null);
    }

    private int processGoldTicketTasks(JSONArray todo, String source, Set<String> blackList, Set<String> handledTitles) {
        if (todo == null || todo.length() == 0) {
            return 0;
        }
        syncGoldTicketCandidates(todo);
        int pending = 0;
        for (int i = 0; i < todo.length(); i++) {
            JSONObject task = todo.optJSONObject(i);
            if (task == null) {
                continue;
            }
            String taskId = task.optString("taskId");
            String title = task.optString("title", taskId);
            String status = task.optString("taskProcessStatus");
            if (taskId.isEmpty() || title.isEmpty()) {
                continue;
            }
            if ("RECEIVE_SUCCESS".equalsIgnoreCase(status)) {
                continue;
            }
            // 黑名单跳过静默：条目由用户在配置页维护，内容恒定，不打日志
            if (blackList != null && blackList.contains(title)) {
                continue;
            }
            // 两处列表重叠时只提交一次
            if (handledTitles != null && !handledTitles.add(title)) {
                continue;
            }
            String amount = task.optString("amount");
            if (isGoldTicketSignupRequired(status)) {
                String triggerRes = AntMemberRpcCall.goldBillTaskTrigger(taskId);
                JSONObject triggerJson = parseGoldTicket(triggerRes);
                if (!goldTicketOk(TAG, triggerJson)) {
                    markGoldTicketBlackList(source, title, triggerJson);
                    pending++;
                    continue;
                }
                Log.i("黄金票🎫[" + source + "任务报名成功]#" + title);
                TimeUtil.sleep(500);
            }
            // 推送响应只有 success，没有回执也没有金额：这里只能记「已提交」，
            // 是否真完成交给随后的复查（复查未完成即进黑名单）
            if (pushGoldTicketTask(taskId) != null) {
                Log.other("黄金票🎫[" + source + "任务已提交]#" + title
                        + (amount.isEmpty() ? "" : "#可得[" + amount + "份]"));
            } else {
                markGoldTicketBlackList(source, title, goldTicketPushLastResponse);
                pending++;
            }
        }
        return pending;
    }

    /**
     * 任务未完成时交自动黑名单计数。响应体为空（连报文都没拿到）时无法判定原因，
     * 只记日志不计数，避免网络抖动被当成"任务不可做"而误拉黑。
     */
    private void markGoldTicketBlackList(String source, String title, JSONObject jo) {
        Log.record("黄金票📋[" + source + "任务未完成]#" + title);
        if (jo == null) {
            return;
        }
        MessageUtil.checkResultCodeAndMarkTaskBlackList("GoldTicketTaskList", title, jo);
    }

    /** requestString 在请求体非法/宿主解析失败时返回 null，统一兜底 */
    private JSONObject parseGoldTicket(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return new JSONObject(raw);
        } catch (Throwable t) {
            Log.err(TAG, "黄金票响应解析失败:" + StringUtil.truncate(raw, 200), t);
            return null;
        }
    }

    private boolean handleGoldTicketHomeTasks(JSONObject home, Set<String> handledTitles) {
        try {
            JSONArray todo = extractGoldTicketHomeTodoTasks(home);
            processGoldTicketTasks(todo, "首页", GoldTicketTaskList.getValue(), handledTitles);
            JSONObject refreshed = queryGoldTicketHome();
            if (refreshed == null) {
                Log.other("黄金票🎫[首页任务复查失败]暂不写入今日完成");
                return false;
            }
            int pending = countGoldTicketPendingAutoTasks(extractGoldTicketHomeTodoTasks(refreshed), handledTitles, GoldTicketTaskList.getValue());
            if (pending > 0) {
                Log.i("黄金票🎫[首页任务]#保留" + pending + "项待重试");
            }
            return pending == 0;
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    /**
     * 福利中心与首页的任务列表有重叠（同一条任务两处都在列），
     * 上一路已提交过的不再重复提交一遍，否则同一条会被打两次且多挨一次风控。
     */
    private boolean handleGoldTicketWelfareTasks(Set<String> handledTitles) {
        try {
            JSONArray todo = queryGoldTicketWelfareTodoTasks();
            if (todo == null) {
                Log.error("黄金票🎫[福利中心任务查询失败]");
                return false;
            }
            processGoldTicketTasks(todo, "福利中心", GoldTicketTaskList.getValue(), handledTitles);
            JSONArray refreshed = queryGoldTicketWelfareTodoTasks();
            if (refreshed == null) {
                Log.other("黄金票🎫[福利中心任务复查失败]暂不写入今日完成");
                return false;
            }
            int pendingRetry = countGoldTicketPendingAutoTasks(refreshed, handledTitles, GoldTicketTaskList.getValue());
            if (pendingRetry > 0) {
                Log.i("黄金票🎫[福利中心任务]#保留" + pendingRetry + "项待重试");
            }
            return pendingRetry == 0;
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    private void doGoldTicketConsume() {
        boolean consumeDone = false;
        try {
            Log.i("黄金票🎫[准备检查余额及提取]");
            String queryRes = AntMemberRpcCall.queryConsumeHome();
            if (queryRes == null || queryRes.isEmpty()) {
                return;
            }
            JSONObject queryJson = new JSONObject(queryRes);
            if (!goldTicketOk(TAG, queryJson)) {
                return;
            }
            JSONObject result = queryJson.optJSONObject("result");
            if (result == null) {
                return;
            }
            JSONObject assetInfo = result.optJSONObject("assetInfo");
            if (assetInfo == null) {
                return;
            }
            int availableAmount = assetInfo.optInt("availableAmount", 0);
            int minExchangeAmount = assetInfo.optInt("minExchangeAmount", 100);
            int exchangeAmountUnit = assetInfo.optInt("exchangeAmountUnit", minExchangeAmount);
            if (exchangeAmountUnit < 1) {
                exchangeAmountUnit = 1;
            }
            int extractAmount = (availableAmount / exchangeAmountUnit) * exchangeAmountUnit;
            if (extractAmount < minExchangeAmount) {
                Log.other("黄金票🎫[余额不足]#当前[" + availableAmount + "]最低需[" + minExchangeAmount + "]");
                consumeDone = true;
                return;
            }
            String productId = "";
            JSONObject product = result.optJSONObject("product");
            if (product != null) {
                productId = product.optString("productId");
            } else if (result.has("productList")) {
                JSONArray productList = result.optJSONArray("productList");
                if (productList != null && productList.length() > 0) {
                    productId = productList.optJSONObject(0).optString("productId");
                }
            } else if (assetInfo.has("mainExchangePrizeList")) {
                JSONArray list = assetInfo.optJSONArray("mainExchangePrizeList");
                if (list != null && list.length() > 0) {
                    productId = list.optJSONObject(0).optString("bizNo");
                }
            } else if (assetInfo.has("footerExchangePrizeList")) {
                JSONArray list = assetInfo.optJSONArray("footerExchangePrizeList");
                if (list != null && list.length() > 0) {
                    productId = list.optJSONObject(0).optString("bizNo");
                }
            } else {
                JSONObject backupPrize = assetInfo.optJSONObject("backupPrize");
                if (backupPrize != null && "GOLD".equalsIgnoreCase(backupPrize.optString("prizeType"))) {
                    productId = backupPrize.optString("bizNo");
                }
            }
            if (productId == null || productId.isEmpty()) {
                Log.error("黄金票🎫[提取异常]未找到有效的基金ID");
                return;
            }
            int bonusAmount = 0;
            JSONObject bonusInfo = result.optJSONObject("bonusInfo");
            if (bonusInfo != null) {
                bonusAmount = bonusInfo.optInt("bonusAmount", 0);
            }
            String exchangeMoney = null;
            JSONObject calcInfo = result.optJSONObject("calcInfo");
            if (calcInfo != null) {
                exchangeMoney = calcInfo.optString("exchangeMoney");
            }
            if (exchangeMoney == null || exchangeMoney.isEmpty()) {
                exchangeMoney = String.format("%.2f", (double) extractAmount / 1000.0);
            }
            Log.i("黄金票🎫[开始提取]#计划[" + extractAmount + "份]预计[" + exchangeMoney
                    + "元]持有[" + availableAmount + "]");
            String submitRes = AntMemberRpcCall.submitConsume(extractAmount, productId, bonusAmount);
            if (submitRes == null || submitRes.isEmpty()) {
                Log.error("黄金票🎫[提取失败]接口无返回");
                return;
            }
            JSONObject submitJson = new JSONObject(submitRes);
            if (!goldTicketOk(TAG, submitJson)) {
                String desc = submitJson.optString("resultDesc", submitJson.optString("memo"));
                if (desc != null && !desc.isEmpty()) {
                    Log.error("黄金票🎫[提取失败]" + desc);
                }
                return;
            }
            JSONObject submitResult = submitJson.optJSONObject("result");
            String writeOffNo = submitResult != null ? submitResult.optString("writeOffNo") : "";
            String successTitle = submitResult != null ? submitResult.optString("successTitle") : "";
            if ((writeOffNo != null && !writeOffNo.isEmpty())
                    || (successTitle != null && successTitle.contains("成功"))) {
                Log.other("黄金票🎫[提取成功]#" + exchangeMoney + "元#" + extractAmount + "份");
                consumeDone = true;
            } else {
                Log.error("黄金票🎫[提取失败]未返回核销码");
            }
        } catch (Throwable t) {
            Log.printStackTrace(TAG, t);
        } finally {
            if (consumeDone) {
                Status.flagToday("goldTicket::consume");
            }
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

    private void handleGameCenterBrowseTask() {
        boolean candidateChanged = false;
        try {
            AntMemberTaskListMap.load();
            for (int round = 0; round < 3; round++) {
                JSONObject homeJo = new JSONObject(AntMemberRpcCall.gameCenterHomePage());
                if (!MessageUtil.checkSuccess(TAG, homeJo)) {
                    Log.i(TAG, "游戏中心首页查询失败，积分试玩任务留待下轮");
                    return;
                }
                JSONObject data = homeJo.optJSONObject("data");
                JSONObject bvo = data == null ? null : data.optJSONObject("browseTaskVO");
                if (bvo == null) {
                    return;
                }
                String ext = bvo.optString("sceneExtInfo", "").trim();
                String taskId = bvo.optString("taskId", "").trim();
                String title = bvo.optString("taskTitle", "试玩得积分").trim();
                if (ext.isEmpty()) {
                    return;
                }
                if (AntMemberTaskListMap.get(title) == null) {
                    AntMemberTaskListMap.add(title, title);
                    candidateChanged = true;
                }
                if (AntMemberTaskList.getValue().contains(title) || TaskAlternative.isTransactionTask(title)) {
                    Log.i(TAG, "游戏中心积分试玩[" + title + "]按黑名单或交易规则跳过");
                    return;
                }
                String flag = "member::gcBrowseTask::" + (taskId.isEmpty() ? title : taskId);
                if (Status.hasFlagToday(flag)) {
                    return;
                }
                int amount = 0;
                try {
                    amount = new JSONObject(ext).optInt("amount", 0);
                } catch (Throwable ignored) {
                }
                JSONObject subJo = new JSONObject(AntMemberRpcCall.completeGameCenterBrowseTask(
                        data.optString("sceneId", "xlyy_WJCNJT"), ext));
                if (!MessageUtil.checkSuccess(TAG, subJo)) {
                    Log.i(TAG, "游戏中心积分试玩提交未成功[" + title + "]，下轮再试");
                    return;
                }
                Status.flagToday(flag);
                TimeUtil.sleep(1500);
                // 回读首页确认该签名任务项已消失或更换
                JSONObject checkJo = new JSONObject(AntMemberRpcCall.gameCenterHomePage());
                boolean confirmed = false;
                if (MessageUtil.checkSuccess(TAG, checkJo)) {
                    JSONObject checkData = checkJo.optJSONObject("data");
                    JSONObject cur = checkData == null ? null : checkData.optJSONObject("browseTaskVO");
                    if (cur == null) {
                        confirmed = true;
                    } else {
                        String curExt = cur.optString("sceneExtInfo", "");
                        String curId = cur.optString("taskId", "");
                        confirmed = (!curExt.isEmpty() && !curExt.equals(ext))
                                || (!taskId.isEmpty() && !curId.isEmpty() && !curId.equals(taskId));
                    }
                }
                if (!confirmed) {
                    Log.other("会员游戏中心⚠️未完成[" + title + "]，本次未确认完成");
                    return;
                }
                if (amount > 0) {
                    Log.other("会员游戏中心🎖️完成[" + title + "]#获得[" + amount + "积分]");
                } else {
                    Log.other("会员游戏中心🎖️完成[" + title + "]");
                }
                TimeUtil.sleep(800);
            }
        } catch (Throwable t) {
            Log.err(TAG, "handleGameCenterBrowseTask err:", t);
        } finally {
            if (candidateChanged) {
                AntMemberTaskListMap.save();
            }
        }
    }

    /**
     * 游戏中心宝箱开启：一次批量开全部待开宝箱可能出现部分失败，需循环回读直至全部开启；
     * 宝箱当日 23:59:59 失效，即使已达 30 个获取上限也必须把未开的开掉。
     */
    public void gameCenterTaskPrize() {
        try {
            int openedTotal = 0, prevNeedCnt = -1, stuckRounds = 0;
            boolean remain = false, attempted = false;
            for (int pass = 0; pass < 6; pass++) {
                JSONObject homeJo = new JSONObject(AntMemberRpcCall.gameCenterHomePage());
                if (!MessageUtil.checkSuccess(TAG, homeJo)) {
                    Log.i(TAG, "游戏中心首页查询失败，宝箱留待下轮开启");
                    return;
                }
                JSONObject homeData = homeJo.optJSONObject("data");
                JSONObject taskModule = homeData == null ? null : homeData.optJSONObject("taskModule");
                if (taskModule == null) {
                    return;
                }
                int beforeCnt = taskModule.optInt("needReceiveTaskCertCnt", 0);
                boolean needReceive = homeData.has("taskPrizePopup") || taskModule.optBoolean("needReceive", false)
                        || beforeCnt > 0;
                if (prevNeedCnt >= 0) {
                    int delta = prevNeedCnt - beforeCnt;
                    if (delta > 0) {
                        openedTotal += delta;
                        stuckRounds = 0;
                    } else if (needReceive) {
                        stuckRounds++;
                    }
                }
                prevNeedCnt = beforeCnt;
                if (!needReceive) {
                    remain = false;
                    break;
                }
                remain = true;
                if (pass >= 2 && stuckRounds >= 2) {
                    break;
                }
                attempted = true;
                JSONObject receiveJo = new JSONObject(AntMemberRpcCall.batchReceiveTaskPrize());
                if (!MessageUtil.checkSuccess(TAG, receiveJo)) {
                    Log.i(TAG, "游戏中心宝箱批量开启本次未成功，准备重试");
                }
                TimeUtil.sleep(1500);
            }
            if (remain && prevNeedCnt >= 0) {
                // 循环耗尽时再回读一次，拿最新剩余待开数修正开启个数
                JSONObject endJo = new JSONObject(AntMemberRpcCall.gameCenterHomePage());
                if (MessageUtil.checkSuccess(TAG, endJo)) {
                    JSONObject data = endJo.optJSONObject("data");
                    JSONObject tm = data == null ? null : data.optJSONObject("taskModule");
                    if (tm != null) {
                        int endCnt = tm.optInt("needReceiveTaskCertCnt", 0);
                        if (prevNeedCnt > endCnt) {
                            openedTotal += (prevNeedCnt - endCnt);
                        }
                        remain = data.has("taskPrizePopup") || tm.optBoolean("needReceive", false) || endCnt > 0;
                    }
                }
            }
            if (openedTotal > 0) {
                Log.other("游戏中心🎁开启宝箱[" + openedTotal + "个]" + (remain ? "，部分暂未开启" : ""));
            } else if (remain && attempted) {
                Log.other("游戏中心⚠️未完成宝箱开启，本次暂未开启");
            }
        } catch (Throwable t) {
            Log.err(TAG, "gameCenterTaskPrize err:", t);
        }
    }

    private static final String GC_WAR_SCENE = "xlyy_WJCNJT";
    private static final String GC_WAR_SOURCE = "zfbhy_mc_xhtwte45";

    /**
     * 游戏中心战令宝箱任务：只处理主阶梯中的 GAME_ACTION（充值 GAME_PAY 一律不做）。
     * 必须先上报本场景游玩会话再逐次发厂商动作码（缺会话会卡末格），每次间隔后回读组件进度确认推进与完成；
     * 满每日宝箱上限即停推进（规则满额后继续做无收益），推进超时预算保护会员主流程。
     */
    private void handleGameCenterWarOrderTasks() {
        try {
            if (gameCenterChestLimitReached()) {
                Log.i(TAG, "游戏中心宝箱已达今日上限，跳过战令任务推进");
                return;
            }
            List<JSONObject> candidates = collectGameCenterWarCandidates();
            if (candidates.isEmpty()) {
                Log.i(TAG, "游戏中心本轮未取到带宝箱战令的候选游戏");
                return;
            }
            // 已收录厂商映射的游戏排前，确保最快推进已验证可达满宝箱的游戏
            List<JSONObject> ordered = new ArrayList<>();
            for (JSONObject c : candidates) {
                if (GameTask.matchAppId(c.optString("appId")) != null) {
                    ordered.add(c);
                }
            }
            for (JSONObject c : candidates) {
                if (GameTask.matchAppId(c.optString("appId")) == null) {
                    ordered.add(c);
                }
            }

            long deadline = System.currentTimeMillis() + 4 * 60_000L;
            Set<String> loggedDone = new HashSet<>();
            Set<String> blackSet = AntMemberTaskList.getValue();

            for (JSONObject cand : ordered) {
                if (Thread.currentThread().isInterrupted() || System.currentTimeMillis() >= deadline) {
                    break;
                }
                if (gameCenterChestLimitReached()) {
                    Log.i(TAG, "游戏中心宝箱已达今日获取上限，停止推进战令任务");
                    break;
                }
                String appId = cand.optString("appId", "");
                String gameName = cand.optString("name", appId);
                if (appId.isEmpty() || Status.hasFlagToday("member::gcWoNoVendor::" + appId)) {
                    continue;
                }
                if (blackSet != null && blackSet.contains(gameName)) {
                    Log.i(TAG, "游戏中心战令游戏[" + gameName + "]按黑名单跳过");
                    continue;
                }
                JSONArray mainTasks = queryGameCenterMainTasks(appId);
                if (mainTasks == null || mainTasks.length() == 0) {
                    continue;
                }

                LinkedHashMap<String, List<JSONObject>> groups = new LinkedHashMap<>();
                Map<String, String> rewardByTaskId = new LinkedHashMap<>();
                for (int i = 0; i < mainTasks.length(); i++) {
                    JSONObject t = mainTasks.optJSONObject(i);
                    if (t == null || !"GAME_ACTION".equals(t.optString("taskType"))) {
                        continue;
                    }
                    String tName = t.optString("taskName", "");
                    String tDesc = t.optString("taskDesc", "");
                    if (tName.contains("充值") || tName.contains("支付") || tDesc.contains("充值")) {
                        continue;
                    }
                    if (blackSet != null && blackSet.contains(gameName + "·" + tName)) {
                        continue;
                    }
                    String taskId = t.optString("taskId", "");
                    int hash = taskId.indexOf('#');
                    String baseAction = hash > 0 ? taskId.substring(0, hash) : taskId;
                    if (baseAction.isEmpty()) {
                        continue;
                    }
                    List<JSONObject> list = groups.get(baseAction);
                    if (list == null) {
                        list = new ArrayList<>();
                        groups.put(baseAction, list);
                    }
                    list.add(t);
                    rewardByTaskId.put(taskId, formatGameCenterWarReward(t));
                }
                if (groups.isEmpty()) {
                    continue;
                }

                claimGameCenterUnreceivedPrizes(appId, mainTasks);

                boolean stopAll = false;
                boolean earnedAny = false;
                for (Map.Entry<String, List<JSONObject>> entry : groups.entrySet()) {
                    if (Thread.currentThread().isInterrupted() || System.currentTimeMillis() >= deadline - 15_000L) {
                        stopAll = true;
                        break;
                    }
                    if (gameCenterChestLimitReached()) {
                        Log.i(TAG, "游戏中心宝箱已达今日获取上限，停止推进战令任务");
                        stopAll = true;
                        break;
                    }
                    String baseAction = entry.getKey();
                    if (Status.hasFlagToday("member::gcWoStall::" + appId + "::" + baseAction)) {
                        continue;
                    }
                    List<JSONObject> groupTasks = entry.getValue();
                    if (isGameCenterGroupDone(groupTasks)) {
                        continue;
                    }

                    GameTask game = GameTask.matchAppId(appId);
                    if (game == null) {
                        game = GameTask.resolveAny(appId, GC_WAR_SCENE, baseAction, gameName);
                        if (game == null) {
                            // 首次取码依赖容器桥接写回，稍等重试一次再放弃
                            TimeUtil.sleep(3000);
                            game = GameTask.resolveAny(appId, GC_WAR_SCENE, baseAction, gameName);
                        }
                        if (game == null) {
                            Status.flagToday("member::gcWoNoVendor::" + appId);
                            Log.i(TAG, "游戏中心⏭️[" + gameName + "]未识别可代报厂商协议，本轮跳过");
                            break;
                        }
                    }

                    int targetMax = 1;
                    for (JSONObject t : groupTasks) {
                        JSONObject pv = t.optJSONObject("taskProgressVO");
                        int total = pv == null ? 1 : pv.optInt("totalProgress", 1);
                        if (total > targetMax) {
                            targetMax = total;
                        }
                    }
                    GameEventReporter.reportScenePlaySession(appId, GC_WAR_SCENE, GC_WAR_SOURCE, game.getVersion());

                    int maxIter = Math.min(targetMax + 8, 40);
                    int lastCur = -1, stall = 0;
                    boolean groupDone = false;
                    for (int iter = 0; iter < maxIter; iter++) {
                        if (Thread.currentThread().isInterrupted() || System.currentTimeMillis() >= deadline) {
                            stopAll = true;
                            break;
                        }
                        if (iter % 4 == 3 && gameCenterChestLimitReached()) {
                            Log.i(TAG, "游戏中心宝箱已达今日获取上限，停止推进战令任务");
                            stopAll = true;
                            break;
                        }
                        GameTask.reportSingleAction(game, GC_WAR_SCENE, baseAction);
                        TimeUtil.sleep(3500);

                        JSONArray freshAll = queryGameCenterMainTasks(appId);
                        if (freshAll == null) {
                            continue;
                        }
                        mainTasks = freshAll;
                        List<JSONObject> freshGroup = new ArrayList<>();
                        for (int j = 0; j < freshAll.length(); j++) {
                            JSONObject tj = freshAll.optJSONObject(j);
                            if (tj == null || !"GAME_ACTION".equals(tj.optString("taskType"))) {
                                continue;
                            }
                            String tid = tj.optString("taskId", "");
                            int hi = tid.indexOf('#');
                            String bAct = hi > 0 ? tid.substring(0, hi) : tid;
                            if (baseAction.equals(bAct)) {
                                freshGroup.add(tj);
                            }
                        }
                        int maxCur = 0;
                        for (JSONObject tj : freshGroup) {
                            JSONObject pv = tj.optJSONObject("taskProgressVO");
                            int cur = pv == null ? 0 : pv.optInt("currentProgress", 0);
                            if (cur > maxCur) {
                                maxCur = cur;
                            }
                            if (isGameCenterTaskDone(tj) && loggedDone.add(appId + "::" + tj.optString("taskId"))) {
                                logGameCenterWarTaskDone(gameName, tj, rewardByTaskId.get(tj.optString("taskId", "")));
                                earnedAny = true;
                            }
                        }
                        if (isGameCenterGroupDone(freshGroup)) {
                            groupDone = true;
                            break;
                        }
                        if (maxCur > lastCur) {
                            lastCur = maxCur;
                            stall = 0;
                        } else {
                            stall++;
                            // 会话失效或动作未被接收时会原地踏步，补一次游玩会话再观察
                            if (stall == 3) {
                                GameEventReporter.reportScenePlaySession(appId, GC_WAR_SCENE, GC_WAR_SOURCE, game.getVersion());
                                TimeUtil.sleep(1000);
                            } else if (stall >= 6) {
                                Status.flagToday("member::gcWoStall::" + appId + "::" + baseAction);
                                Log.i(TAG, "游戏中心⏭️[" + gameName + "]动作多次上报进度未推进，今日暂停该动作");
                                break;
                            }
                        }
                    }
                    if (groupDone) {
                        // 组完成后立即回读首页宝箱数，若已满上限后续组不再跑
                        if (gameCenterChestLimitReached()) {
                            Log.i(TAG, "游戏中心宝箱已达今日获取上限，停止推进战令任务");
                            stopAll = true;
                            break;
                        }
                    }
                    TimeUtil.sleep(600);
                }

                claimGameCenterUnreceivedPrizes(appId, mainTasks);
                if (earnedAny) {
                    gameCenterTaskPrize();
                }
                if (stopAll) {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.err(TAG, "handleGameCenterWarOrderTasks err:", t);
        }
    }

    private boolean gameCenterChestLimitReached() {
        try {
            JSONObject homeJo = new JSONObject(AntMemberRpcCall.gameCenterHomePage());
            if (!MessageUtil.checkSuccess(TAG, homeJo)) {
                return false;
            }
            JSONObject data = homeJo.optJSONObject("data");
            JSONObject tm = data == null ? null : data.optJSONObject("taskModule");
            if (tm == null) {
                return false;
            }
            int upper = tm.optInt("dailyTaskCertCntUpperLimit", GAME_CENTER_CERT_LIMIT);
            if (upper <= 0) {
                upper = GAME_CENTER_CERT_LIMIT;
            }
            return tm.optBoolean("reachTaskCertLimit", false)
                    || tm.optInt("dailyTaskCertCnt", 0) >= upper;
        } catch (Throwable t) {
            Log.i(TAG, "游戏中心宝箱上限查询异常:" + t);
            return false;
        }
    }

    private List<JSONObject> collectGameCenterWarCandidates() {
        List<JSONObject> list = new ArrayList<>();
        Set<String> seenApp = new HashSet<>();
        Set<String> seenFilterId = new HashSet<>();
        JSONArray filterIds = new JSONArray();
        try {
            JSONObject recJo = new JSONObject(AntMemberRpcCall.gameCenterRecommendGames());
            JSONObject recData = MessageUtil.checkSuccess(TAG, recJo) ? recJo.optJSONObject("data") : null;
            JSONObject todayVo = recData == null ? null : recData.optJSONObject("todayRecommendVO");
            JSONArray todayList = todayVo == null ? null : todayVo.optJSONArray("gameList");
            if (todayList != null) {
                for (int i = 0; i < todayList.length(); i++) {
                    JSONObject g = todayList.optJSONObject(i);
                    if (g == null) {
                        continue;
                    }
                    String gid = g.optString("gameId", "");
                    if (!gid.isEmpty() && seenFilterId.add(gid)) {
                        filterIds.put(gid);
                    }
                    if (g.optBoolean("needDisplayTag", false)) {
                        addWarCandidate(list, seenApp, g.optString("appId"), gid, g.optString("gameName", ""));
                    }
                }
            }
            JSONObject recentVo = recData == null ? null : recData.optJSONObject("recentPlayGameVO");
            JSONArray recentList = recentVo == null ? null : recentVo.optJSONArray("gameList");
            if (recentList != null) {
                for (int i = 0; i < recentList.length(); i++) {
                    JSONObject g = recentList.optJSONObject(i);
                    if (g != null && g.optBoolean("needDisplayTag", false)) {
                        addWarCandidate(list, seenApp, g.optString("appId"), g.optString("gameId", ""), g.optString("gameName", ""));
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "游戏中心推荐游戏读取异常:" + t);
        }

        for (int page = 0; page < 3; page++) {
            try {
                JSONObject feedJo = new JSONObject(AntMemberRpcCall.gameCenterGameFeedsTask(page, filterIds.toString()));
                if (!MessageUtil.checkSuccess(TAG, feedJo)) {
                    break;
                }
                JSONObject data = feedJo.optJSONObject("data");
                JSONArray feeds = data == null ? null : data.optJSONArray("feedsList");
                if (feeds == null || feeds.length() == 0) {
                    break;
                }
                for (int i = 0; i < feeds.length(); i++) {
                    JSONObject f = feeds.optJSONObject(i);
                    if (f == null) {
                        continue;
                    }
                    String gid = f.optString("gameId", "");
                    if (!gid.isEmpty() && seenFilterId.add(gid)) {
                        filterIds.put(gid);
                    }
                    String tag = f.optString("taskTagText", "");
                    String taskDesc = f.optString("taskDesc", "");
                    if ("玩游戏得".equals(tag) && !taskDesc.contains("充值")) {
                        addWarCandidate(list, seenApp, f.optString("appId"), gid, f.optString("mainTitle", ""));
                    }
                }
                if (data == null || !data.optBoolean("haveNextPage", false)) {
                    break;
                }
                TimeUtil.sleep(400);
            } catch (Throwable t) {
                Log.i(TAG, "游戏中心游戏流读取异常:" + t);
                break;
            }
        }
        return list;
    }

    private static void addWarCandidate(List<JSONObject> list, Set<String> seenApp, String appId, String gameId, String name) {
        if (appId == null || appId.length() < 12 || !seenApp.add(appId)) {
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("appId", appId);
            o.put("gameId", gameId == null ? "" : gameId);
            o.put("name", name == null || name.isEmpty() ? appId : name);
            list.add(o);
        } catch (Throwable ignored) {
        }
    }

    private JSONArray queryGameCenterMainTasks(String appId) {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.queryGameCenterComponent(appId));
            if (!MessageUtil.checkSuccess(TAG, jo)) {
                return null;
            }
            JSONObject data = jo.optJSONObject("data");
            JSONObject vo = data == null ? null : data.optJSONObject("externalGameCenterTaskComponentVO");
            return vo == null ? null : vo.optJSONArray("mainTaskList");
        } catch (Throwable t) {
            Log.i(TAG, "游戏中心战令面板查询异常:" + t);
            return null;
        }
    }

    private static boolean isGameCenterTaskDone(JSONObject t) {
        String st = t.optString("taskStatus", "");
        if ("COMPLETED".equals(st) || "RECEIVED".equals(st)) {
            return true;
        }
        JSONObject pv = t.optJSONObject("taskProgressVO");
        if (pv == null) {
            return false;
        }
        int total = pv.optInt("totalProgress", 0);
        return total > 0 && pv.optInt("currentProgress", 0) >= total;
    }

    private static boolean isGameCenterGroupDone(List<JSONObject> group) {
        if (group == null || group.isEmpty()) {
            return true;
        }
        for (JSONObject t : group) {
            if (!isGameCenterTaskDone(t)) {
                return false;
            }
        }
        return true;
    }

    /** 主任务奖励多数完成即自动发放（receivedPrize 直接为 true），仅对已完成但未发放成功的奖品手动补领 */
    private void claimGameCenterUnreceivedPrizes(String appId, JSONArray mainTasks) {
        if (mainTasks == null) {
            return;
        }
        for (int i = 0; i < mainTasks.length(); i++) {
            JSONObject t = mainTasks.optJSONObject(i);
            if (t == null || !"GAME_ACTION".equals(t.optString("taskType"))
                    || !"COMPLETED".equals(t.optString("taskStatus"))) {
                continue;
            }
            JSONArray prizes = t.optJSONArray("fixedPrizeList");
            if (prizes == null) {
                continue;
            }
            String activityId = t.optString("activityId", "");
            int taskIndex = t.optInt("taskIndex", 0);
            if (activityId.isEmpty() || taskIndex <= 0) {
                continue;
            }
            for (int j = 0; j < prizes.length(); j++) {
                JSONObject p = prizes.optJSONObject(j);
                if (p == null || p.optBoolean("receivedPrize", false)
                        || !p.optBoolean("rewardUnLocked", true)) {
                    continue;
                }
                String prizeId = p.optString("prizeId", "");
                if (prizeId.isEmpty()) {
                    continue;
                }
                try {
                    AntMemberRpcCall.receiveGameCenterTaskPrize(activityId, appId, taskIndex, prizeId);
                    TimeUtil.sleep(800);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void logGameCenterWarTaskDone(String gameName, JSONObject t, String rewardSnapshot) {
        String reward = rewardSnapshot != null ? rewardSnapshot : formatGameCenterWarReward(t);
        String title = gameName + "-" + t.optString("taskName", t.optString("taskId", ""));
        Log.other("游戏中心🎖️完成[" + title + "]" + (reward.isEmpty() ? "" : "#获得[" + reward + "]"));
    }

    /** 任务完成后服务端会移除奖品数量字段，奖励文案须在推进前按下发值解析 */
    private static String formatGameCenterWarReward(JSONObject t) {
        int boxCnt = 0, pointCnt = 0;
        JSONArray prizes = t.optJSONArray("fixedPrizeList");
        if (prizes != null) {
            for (int i = 0; i < prizes.length(); i++) {
                JSONObject p = prizes.optJSONObject(i);
                if (p == null) {
                    continue;
                }
                String provider = p.optString("prizeProviderType", "");
                String pName = p.optString("prizeName", "");
                int num = parsePrizeNumber(p.optString("prizeAmount", "0"));
                if ("GAME_CERTIFICATE_ASSET".equals(provider) || pName.contains("宝箱")) {
                    boxCnt += num;
                } else if ("PROMO_CAMP".equals(provider) || "积分".equals(pName)) {
                    pointCnt += num;
                }
            }
        }
        String reward = boxCnt > 0 ? boxCnt + "宝箱" : "";
        if (pointCnt > 0) {
            reward = reward.isEmpty() ? pointCnt + "积分" : reward + "+" + pointCnt + "积分";
        }
        return reward;
    }

    private static int parsePrizeNumber(String amount) {
        try {
            String digits = amount.replaceAll("[^0-9]", "");
            return digits.isEmpty() ? 0 : Integer.parseInt(digits);
        } catch (Throwable t) {
            return 0;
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
            // 时长类独立任务：单次未落状态可能只是服务端延迟，限轮重试
            Set<String> countdownTids = new HashSet<>();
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

                // 时长类任务（COUNT_DOWN）：记录 tid（回读未推进时允许限轮重试）
                if ("COUNT_DOWN".equals(toCompleteVO.optString("taskType", ""))) {
                    countdownTids.add(taskTemplateId);
                }
                // 今日已上报且回读确认状态没推进：不再重复上报（次日再试），避免每轮刷同一批
                if (Status.hasFlagToday("AntMember::sesame::" + taskTitle)) {
                    continue;
                }
                // 游戏标题任务：走统一游戏上报，不 join/push（push 会被 promiseActivityExtCheck 拒并被误拉黑）。
                // 但时长游戏（COUNT_DOWN + shichang）必须走普通 push 通道：服务端信倒计时结束，不走动作码
                if (!isSesameDurationGameTask(toCompleteVO)
                        && (GameTask.isGameTaskTitle(taskTitle) || GameTask.isGenericGameHubTitle(taskTitle))) {
                    Log.member("芝麻信用💳[" + taskTitle + "]为游戏任务，改走统一游戏上报");
                    reportSesameGameTask(taskTitle, taskTemplateId,
                            extractSesameJumpUrl(toCompleteVO), toCompleteVO);
                    continue;
                }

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
                            if ("PROMISE_TEMPLATE_NOT_EXIST".equals(responseObj.optString("resultCode", ""))) {
                                Log.record("芝麻信用💳[" + taskTitle + "]#生活记录模板不存在，跳过");
                            } else {
                                Log.error(TAG + "芝麻信用💳领取任务[" + taskTitle + "]失败#响应=" + MessageUtil.briefResponse(s));
                            }
                            continue;
                        }
                    }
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
                    // 游戏类任务的 push 必被校验拒，不能因此永久拉黑——留给游戏上报通道
                    if (GameTask.isGameTaskTitle(taskTitle) || GameTask.isGenericGameHubTitle(taskTitle)) {
                        Status.flagToday("AntMember::sesame::" + taskTitle);
                        Log.member("芝麻信用💳[" + taskTitle + "]#游戏任务push被拒#不拉黑，交游戏上报");
                        continue;
                    }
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
                        if (countdownTids.contains(tid)) {
                            // 时长类多次任务单次未落状态可能只是延迟：限轮重试，不置整天停试
                            String retryKey = "AntMember::sesameCdRetry::" + tid;
                            int tries = Status.getIntFlagToday(retryKey);
                            if (tries < 3) {
                                Status.setIntFlagToday(retryKey, tries + 1);
                                Log.member("芝麻信用💳[" + title + "]本轮剩余次数暂未推进#当前(" + progress + ")，下轮再试");
                            } else {
                                Log.member("芝麻信用💳[" + title + "]多次尝试暂未推进#仍为(" + progress + ")，今日不再重试");
                                Status.flagToday("AntMember::sesame::" + title);
                            }
                        } else {
                            // 未推进：今日不再重试，避免每轮刷同一批。
                            // 不自动拉黑——这类任务服务端要求真实参与，但状态可能异步未落，
                            // 一次未推进不足以判定"做不了"，留给用户手动勾选黑名单
                            Log.member("芝麻信用💳[" + title + "]上报未生效#仍为(" + progress + "天)，今日不再重试");
                            Status.flagToday("AntMember::sesame::" + title);
                        }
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
    
    /** 芝麻时长游戏（如「玩60秒xx」）：服务端按倒计时结束 push 完结记录判定，无需真实等满时间；区别于 zhuanhua 转化任务。 */
    private static boolean isSesameDurationGameTask(JSONObject vo) {
        return vo != null
                && "COUNT_DOWN".equals(vo.optString("taskType", ""))
                && "shichang".equals(vo.optString("gameTaskType", ""));
    }

    /** 芝麻粒里的任务/转化类游戏任务：走统一游戏上报，只当日防重，绝不因 push 被拒而永久拉黑。 */
    private boolean reportSesameGameTask(String taskTitle, String taskTemplateId, String jumpUrl,
                                         JSONObject vo) {
        String hint = GameTask.buildTaskHint(taskTitle, vo);
        GameTask.GameReportOutcome outcome = GameTask.handleTargetUrlTask(
                jumpUrl, "zmxyzmlrw", taskTemplateId, taskTitle, hint,
                () -> probeSesameTaskDone(taskTemplateId), 0,
                new GameTask.BlacklistTarget("MemberCreditSesameTaskList", taskTitle));
        // 无论本次列表是否已确认完成，当日都不再对同一任务重复动作（避免每轮重刷）
        Status.flagToday("AntMember::sesame::" + taskTitle);
        Log.member("芝麻信用💳[" + taskTitle + "]游戏任务上报#结果=" + outcome);
        return outcome == GameTask.GameReportOutcome.COMPLETED;
    }

    /** 芝麻粒任务列表探针：对应 templateId 标记已完成、或已不在 toCompleteVOS 待完成列表视为完成。 */
    private static boolean probeSesameTaskDone(String taskTemplateId) {
        try {
            JSONObject jo = new JSONObject(AntMemberRpcCall.CreditAccumulateStrategyRpcManager());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return false;
            }
            JSONObject data = jo.optJSONObject("data");
            if (data == null) {
                return false;
            }
            JSONArray list = data.optJSONArray("toCompleteVOS");
            if (list == null) {
                return false;
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject vo = list.optJSONObject(i);
                if (vo == null || !taskTemplateId.equals(vo.optString("templateId", ""))) {
                    continue;
                }
                return vo.optBoolean("finishFlag", false)
                        || "已完成".equals(vo.optString("actionText", ""));
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "probeSesameTaskDone err:" + t.getMessage());
            return false;
        }
    }

    /** 从芝麻粒任务对象里提取跳转链接或 appId（供统一游戏上报解析游戏 appId）。 */
    private static String extractSesameJumpUrl(JSONObject vo) {
        if (vo == null) {
            return "";
        }
        for (String key : new String[]{"targetUrl", "jumpUrl", "url", "actionUrl", "linkUrl", "schemeUrl"}) {
            String u = vo.optString(key, "");
            if (!u.isEmpty() && GameTask.extractGameAppId(u) != null) {
                return u;
            }
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("appId(?:%3D|=|\"\\s*:\\s*\")(\\d{12,})").matcher(vo.toString());
        if (m.find()) {
            return "alipays://platformapi/startapp?appId=" + m.group(1);
        }
        return "";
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
    /** 临时性网络错误（error=46/48 网络不可用/稍后重试）：不当作失败告警，下轮重试 */
    private static boolean isTransientNetError(JSONObject jo) {
        if (jo == null) {
            return false;
        }
        String err = jo.optString("error", "").trim();
        String msg = jo.optString("errorMessage", jo.optString("resultView", ""));
        return "46".equals(err) || "48".equals(err)
                || msg.contains("网络不可用") || msg.contains("稍后重试");
    }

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
                        } else if (isTransientNetError(joinJo)) {
                            // 网络波动（46/48）：临时故障，下轮重试，只记运行日志
                            Log.record("芝麻炼金⚗攒粒任务[" + title + "]网络波动，下轮重试");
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
                    else if (isTransientNetError(finishJo)) {
                        // 46/48 网络不可用、稍后重试：临时故障，下轮会重新尝试，不打 ERROR
                        Log.record("芝麻炼金⚗攒粒任务[" + title + "]网络波动，下轮重试");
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
