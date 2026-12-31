package com.sesame.wu.model.task.antOcean;

import org.json.JSONArray;
import org.json.JSONObject;

import com.sesame.wu.data.ConfigV2;
import com.sesame.wu.data.ModelFields;
import com.sesame.wu.data.ModelGroup;
import com.sesame.wu.data.modelFieldExt.BooleanModelField;
import com.sesame.wu.data.modelFieldExt.ChoiceModelField;
import com.sesame.wu.data.modelFieldExt.SelectModelField;
import com.sesame.wu.data.modelFieldExt.StringModelField;
import com.sesame.wu.data.task.ModelTask;
import com.sesame.wu.data.task.TaskAttemptPolicy;
import com.sesame.wu.data.task.TaskAttemptPolicy.Outcome;
import com.sesame.wu.data.task.TaskAward;
import com.sesame.wu.entity.AlipayAntOceanAntiepTaskList;
import com.sesame.wu.entity.AlipayAntOceanFishBlackList;
import com.sesame.wu.entity.AlipayUser;
import com.sesame.wu.hook.ApplicationHook;
import com.sesame.wu.hook.Toast;
import com.sesame.wu.model.base.TaskAlternative;
import com.sesame.wu.model.task.antGame.GameTask;
import com.sesame.wu.model.base.TaskCommon;
import com.sesame.wu.model.task.antFarm.AntFarm.TaskStatus;
import com.sesame.wu.model.task.antForest.AntForestRpcCall;
import com.sesame.wu.util.Log;
import com.sesame.wu.util.MessageUtil;
import com.sesame.wu.util.Statistics;
import com.sesame.wu.util.Status;
import com.sesame.wu.util.StringUtil;
import com.sesame.wu.util.TaskBlacklist;
import com.sesame.wu.util.TimeUtil;
import com.sesame.wu.util.idMap.AntOceanAntiepTaskListMap;
import com.sesame.wu.util.idMap.AntOceanFishBlackListMap;
import com.sesame.wu.util.idMap.UserIdMap;

import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * @author Constanline
 * @since 2023/08/01
 */
public class AntOcean extends ModelTask {

    /** 日志里的模块名：check() 与 run() 入口共用，避免两处叫法不一致 */
    private static final String MODULE_NAME = "神奇海洋";
    private static final String TAG = AntOcean.class.getSimpleName();

    /**
     * 海洋随机任务里可直接 finishTask 完成、再 receiveTaskAward 领奖的类型：
     * 跳转虽是 render 网页会场，但服务端支持直接上报完成并转为 FINISHED（抓包验证）。
     */
    private static final Set<String> DIRECT_FINISH_TASK_TYPES =
            new HashSet<>(Arrays.asList("ANTOCEAN_GONGYI", "DAOLIU_GUGONG", "DAOLIU_MEISHIHONGBAO"));

    /**
     * 获取任务名称
     *
     * @return 海洋任务名称
     */
    @Override
    public String getName() {
        return "海洋";
    }

    /**
     * 获取任务分组
     *
     * @return 森林分组
     */
    @Override
    public ModelGroup getGroup() {
        return ModelGroup.FOREST;
    }

    private BooleanModelField queryTaskList;
    /** 海洋任务的生效时间段，空表示不限 */
    private StringModelField queryTaskListTimeRange;
    private BooleanModelField AutoAntOceanAntiepTaskList;

    /**
     * 本轮已遇「硬阻塞」（风控 / 访问被拒）：置位后不再对后续好友发清理请求。
     * 每轮 run() 开头重置。见 {@link MessageUtil#isHardBlocked}。
     */
    private boolean rpcStoppedThisRun = false;
    private SelectModelField AntOceanAntiepTaskList;
    private BooleanModelField AutoAntOceanFishBlackList;  // 自动添加摸鱼黑名单
    private SelectModelField AntOceanFishBlackList;  // 摸鱼黑名单列表
    private ChoiceModelField cleanOceanType;
    private SelectModelField cleanOceanList;
    private BooleanModelField exchangeUniversalPiece;
    private BooleanModelField useUniversalPiece;
    private BooleanModelField replica;
    private BooleanModelField antfishEnable;  // 开启摸鱼功能

    private BooleanModelField antfishAutoTask;  // 自动完成任务获得次数


    @Override
    public ModelFields getFields() {
        ModelFields modelFields = new ModelFields();
        modelFields.addField(queryTaskListTimeRange = new StringModelField("queryTaskListTimeRange", "海洋 | 生效时间(范围)", "0000-2400"));
        modelFields.addField(queryTaskList = new BooleanModelField("queryTaskList", "海洋任务", false));
        modelFields.addField(AutoAntOceanAntiepTaskList = new BooleanModelField("AutoAntOceanAntiepTaskList", "海洋任务 | 自动黑白名单", true));
        modelFields.addField(AntOceanAntiepTaskList = new SelectModelField("AntOceanAntiepTaskList", "海洋任务 | 黑名单列表", new LinkedHashSet<>(), AlipayAntOceanAntiepTaskList::getList));
        modelFields.addField(cleanOceanType = new ChoiceModelField("cleanOceanType", "清理海域 | 动作", CleanOceanType.NONE, CleanOceanType.nickNames));
        modelFields.addField(cleanOceanList = new SelectModelField("cleanOceanList", "清理海域 | 好友列表", new LinkedHashSet<>(), AlipayUser::getList));
        modelFields.addField(exchangeUniversalPiece = new BooleanModelField("exchangeUniversalPiece", "万能拼图 | 制作", false));
        modelFields.addField(useUniversalPiece = new BooleanModelField("useUniversalPiece", "万能拼图 | 使用", false));
        modelFields.addField(replica = new BooleanModelField("replica", "潘多拉海域", false));
        modelFields.addField(antfishEnable = new BooleanModelField("antfishEnable", "海洋摸鱼 | 开启摸鱼", false));
        modelFields.addField(antfishAutoTask = new BooleanModelField("antfishAutoTask", "海洋摸鱼 | 摸鱼任务", false));
        modelFields.addField(AutoAntOceanFishBlackList = new BooleanModelField("AutoAntOceanFishBlackList", "海洋摸鱼 | 自动黑名单", true));
        modelFields.addField(AntOceanFishBlackList = new SelectModelField("AntOceanFishBlackList", "摸鱼任务 | 黑名单列表", new LinkedHashSet<>(), AlipayAntOceanFishBlackList::getList));
        return modelFields;
    }

    @Override
    public Boolean check() {
        String pause = TaskCommon.pauseReason(MODULE_NAME, queryTaskListTimeRange.getValue());
        if (pause != null) {
            Log.forest(pause);
            return false;
        }
        return true;
    }

    @Override
    public void run() {
        // 保底：check() 只挡 startTask，本轮若在窗口开始前已启动，这里再挡一次。
        // 海洋的生效时间在入口统一判断，这样清理海域、万能拼图、潘多拉这些子功能也一并受限
        if (TaskCommon.skipModuleThisRound(MODULE_NAME, queryTaskListTimeRange.getValue())) {
            return;
        }
        try {
            rpcStoppedThisRun = false;
            if (!queryOceanStatus()) {
                return;
            }

            //初始任务列表
            if (!Status.hasFlagToday("BlackList::initAntOceanAntiep")) {
                initAntOceanAntiepTaskListMap(AutoAntOceanAntiepTaskList.getValue(), queryTaskList.getValue(),AutoAntOceanFishBlackList.getValue(),antfishAutoTask.getValue());
                Status.flagToday("BlackList::initAntOceanAntiep");
            }

            queryHomePage();

            if (queryTaskList.getValue()) {
                queryTaskList();
            }
            if (cleanOceanType.getValue() != CleanOceanType.NONE) {
                queryUserRanking();
            }
            if (exchangeUniversalPiece.getValue()) {
                exchangeUniversalPiece();
            }
            if (useUniversalPiece.getValue()) {
                useUniversalPiece();
            }

            //开启新海域修复
            openWAIT_FOR_UNLOCK();

            if (replica.getValue()) {
                queryReplicaHome();
            }

            //添加蹲点清理自己海洋
            autocleanOcean(UserIdMap.getCurrentUid());

            // 生效时间与只收能量时间由入口统一判断，这里只留功能开关
            if (antfishEnable.getValue()) {
                antfishRun();
            }

        } catch (Throwable t) {
            Log.i(TAG, "AntOcean.start.run err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean queryOceanStatus() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryOceanStatus());
            if (MessageUtil.checkResultCode(TAG, jo)) {
                if (!jo.getBoolean("opened")) {
                    getEnableField().setValue(false);
                    Log.record("请先开启神奇海洋，并完成引导教程");
                    return false;
                }
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryOceanStatus err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    public static void initAntOceanAntiepTaskListMap(boolean AutoAntOceanAntiepTaskList, boolean queryTaskList,boolean AutoAntOceanFishBlackList,boolean antfishAutoTask) {
        try {
            //初始化AntOceanAntiepTaskListMap
            AntOceanAntiepTaskListMap.load();
            // 1. 定义黑名单（需要添加的任务）和白名单（需要移除的任务）
            // 预置黑名单集中登记在 TaskBlacklist（该列表原条目"玩一玩"小游戏已释放）
            Set<String> blackList = TaskBlacklist.presetBlackList("AntOcean", "AntOceanAntiepTaskList");

            Set<String> whiteList = new HashSet<>();// 从黑名单中移除该任务
            //whiteList.add("逛一芝麻树");
            // 可继续添加更多白名单任务
            for (String task : blackList) {
                AntOceanAntiepTaskListMap.add(task, task);
            }

            if (queryTaskList) {
                JSONObject jo = new JSONObject(AntOceanRpcCall.queryTaskList());
                if (MessageUtil.checkResultCode(TAG, jo)) {

                    JSONArray ja = jo.getJSONArray("antOceanTaskVOList");
                    for (int i = 0; i < ja.length(); i++) {
                        jo = ja.getJSONObject(i);
                        JSONObject bizInfo = new JSONObject(jo.getString("bizInfo"));
                        String taskTitle = bizInfo.optString("taskTitle");
                        AntOceanAntiepTaskListMap.add(taskTitle, taskTitle);
                    }
                }
                //保存任务到配置文件
                AntOceanAntiepTaskListMap.save();
                Log.record("同步任务🉑海洋普通任务列表");

                //自动按模块初始化设定调整黑名单和白名单
                if (AutoAntOceanAntiepTaskList) {
                    // 初始化黑白名单（使用集合统一操作）
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields AntOcean = config.getModelFieldsMap().get("AntOcean");
                    SelectModelField AntOceanAntiepTaskList = (SelectModelField) AntOcean.get("AntOceanAntiepTaskList");
                    if (AntOceanAntiepTaskList == null) {
                        return;
                    }

                    // 2. 批量添加黑名单任务（确保存在）
                    Set<String> currentValues = AntOceanAntiepTaskList.getValue();//该处直接返回列表地址
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                AntOceanAntiepTaskList.add(task, 0);
                            }
                        }

                        MessageUtil.registerTaskWhiteList("AntOceanAntiepTaskList", whiteList);
                    }
                    // 4. 保存配置
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲海洋普通任务自动设置: " + AntOceanAntiepTaskList.getValue());
                    } else {
                        Log.record("神奇海洋普通任务黑白名单设置失败");
                    }
                }
            }

            //初始化AntOceanFishBlackListMap
            AntOceanFishBlackListMap.load();
            // 1. 定义黑名单（需要添加的任务）和白名单（需要移除的任务）
            // 预置黑名单集中登记在 TaskBlacklist（该列表原条目"玩一玩"小游戏已释放）
            blackList = TaskBlacklist.presetBlackList("AntOcean", "AntOceanFishBlackList");
            whiteList = new HashSet<>();// 从黑名单中移除该任务
            //whiteList.add("逛一芝麻树");
            // 可继续添加更多白名单任务
            for (String task : blackList) {
                AntOceanFishBlackListMap.add(task, task);
            }

            //初始化AntOceanFishBlackListMap
            if (antfishAutoTask) {
                JSONObject jo = new JSONObject(AntOceanRpcCall.antfishListTask());
                    if (!MessageUtil.checkResultCode(TAG, jo)) {
                        return;
                    }
                    JSONArray taskInfoList = jo.optJSONArray("taskInfoList");
                    if (taskInfoList == null || taskInfoList.length() == 0) {
                        return;
                    }
                    for (int i = 0; i < taskInfoList.length(); i++) {
                        JSONObject taskInfo = taskInfoList.optJSONObject(i);
                        if (taskInfo == null) continue;
                        JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                        if (taskBaseInfo == null) continue;
                        JSONObject bizInfo = new JSONObject(taskBaseInfo.optString("bizInfo", "{}"));
                        String taskTitle = bizInfo.getString("taskTitle");
                        AntOceanFishBlackListMap.add(taskTitle, taskTitle);
                    }

                AntOceanFishBlackListMap.save();
                Log.record("同步任务🉑海洋去摸鱼任务列表");
                //自动按模块初始化设定调整黑名单和白名单
                if (AutoAntOceanFishBlackList) {
                    // 初始化黑白名单（使用集合统一操作）
                    ConfigV2 config = ConfigV2.INSTANCE;
                    ModelFields AntForestV2 = config.getModelFieldsMap().get("AntOcean");
                    SelectModelField AntOceanFishBlackList = (SelectModelField) AntForestV2.get("AntOceanFishBlackList");
                    if (AntOceanFishBlackList == null) {
                        return;
                    }

                    // 2. 批量添加黑名单任务（确保存在）
                    Set<String> currentValues = AntOceanFishBlackList.getValue();//该处直接返回列表地址
                    if (currentValues != null) {
                        for (String task : blackList) {
                            if (!currentValues.contains(task)) {
                                AntOceanFishBlackList.add(task, 0);
                            }
                        }

                        MessageUtil.registerTaskWhiteList("AntOceanFishBlackList", whiteList);
                    }
                    // 4. 保存配置
                    if (ConfigV2.save(UserIdMap.getCurrentUid(), false)) {
                        Log.record("黑白名单🈲海洋去摸鱼任务自动设置: " + AntOceanFishBlackList.getValue());
                    } else {
                        Log.record("海洋去摸鱼任务黑白名单设置失败");
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "initAntOceanAntiepTaskListMap err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void queryHomePage() {
        // 蹲点清理是排在线程池里的子任务，不经过 run() 入口，这里自己再挡一次生效时间
        if (!TimeUtil.isInTimeWindow(queryTaskListTimeRange.getValue())) {
            return;
        }
        try {
            JSONObject joHomePage = new JSONObject(AntOceanRpcCall.queryHomePage());
            if (!MessageUtil.checkResultCode(TAG, joHomePage)) {
                return;
            }

            if (joHomePage.has("bubbleVOList")) {
                collectEnergy(joHomePage.getJSONArray("bubbleVOList"));
            }

            JSONObject userInfoVO = joHomePage.getJSONObject("userInfoVO");
            int rubbishNumber = userInfoVO.optInt("rubbishNumber", 0);
            String userId = userInfoVO.getString("userId");
            cleanOcean(userId, rubbishNumber);

            JSONObject ipVO = userInfoVO.optJSONObject("ipVO");
            if (ipVO != null) {
                int surprisePieceNum = ipVO.optInt("surprisePieceNum", 0);
                if (surprisePieceNum > 0) {
                    ipOpenSurprise();
                }
            }

            queryMiscInfo();
        } catch (Throwable t) {
            Log.i(TAG, "queryHomePage err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void collectEnergy(JSONArray bubbleVOList) {
        try {
            for (int i = 0; i < bubbleVOList.length(); i++) {
                JSONObject bubble = bubbleVOList.getJSONObject(i);
                if (!"ocean".equals(bubble.getString("channel"))) {
                    continue;
                }
                if ("AVAILABLE".equals(bubble.getString("collectStatus"))) {
                    long bubbleId = bubble.getLong("id");
                    String userId = bubble.getString("userId");
                    JSONObject jo = new JSONObject(AntForestRpcCall.collectEnergy(null, userId, bubbleId));
                    if (MessageUtil.checkResultCode(TAG, jo)) {
                        JSONArray retBubbles = jo.optJSONArray("bubbles");
                        if (retBubbles != null) {
                            for (int j = 0; j < retBubbles.length(); j++) {
                                JSONObject retBubble = retBubbles.optJSONObject(j);
                                if (retBubble != null) {
                                    int collectedEnergy = retBubble.getInt("collectedEnergy");
                                    Log.forest("神奇海洋🐳收取[" + UserIdMap.getMaskName(userId) + "]的海洋能量#" + collectedEnergy + "g");
                                    Statistics.addData(Statistics.DataType.COLLECTED, collectedEnergy);
                                }
                            }
                            Statistics.save();
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "collectEnergy err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void cleanOcean(String userId, int rubbishNumber) {
        try {
            for (int i = 0; i < rubbishNumber; i++) {
                JSONObject jo = new JSONObject(AntOceanRpcCall.cleanOcean(userId));
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    JSONArray cleanRewardVOS = jo.getJSONArray("cleanRewardVOS");
                    checkReward(cleanRewardVOS);
                    Log.forest("神奇海洋🐳清理[" + UserIdMap.getMaskName(userId) + "]海域");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "cleanOcean err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void autocleanOcean(String UserId) {
        try {
            JSONObject joHomePage = new JSONObject(AntOceanRpcCall.queryHomePage());
            if (!MessageUtil.checkResultCode(TAG, joHomePage)) {
                return;
            }
            JSONObject userInfoVO = joHomePage.getJSONObject("userInfoVO");
            Long canCleanLaterTime = userInfoVO.getLong("canCleanLaterTime");
            long updateTime = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
            addChildTask(new ChildModelTask(UserId, "Ocean", this::queryHomePage, updateTime));
            String taskId = "Ocean|" + UserId;
            if (!hasChildTask(taskId)) {
                addChildTask(new ChildModelTask(taskId, "Ocean", this::queryHomePage, canCleanLaterTime));
                Log.record("神奇海洋🐳蹲添加蹲点在[" + TimeUtil.getCommonDate(canCleanLaterTime) + "]执行清理海洋#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryHomePage err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void ipOpenSurprise() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.ipOpenSurprise());
            if (MessageUtil.checkResultCode(TAG, jo)) {
                JSONArray rewardVOS = jo.getJSONArray("surpriseRewardVOS");
                checkReward(rewardVOS);
            }
        } catch (Throwable t) {
            Log.i(TAG, "ipOpenSurprise err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void combineFish(String fishId) {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.combineFish(fishId));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                JSONObject fishDetailVO = jo.getJSONObject("fishDetailVO");
                String name = fishDetailVO.getString("name");
                Log.forest("神奇海洋🐳迎回[" + name + "]");
            }
            //检测是否能开启限时挑战
            createSeaAreaExtraCollect();
        } catch (Throwable t) {
            Log.i(TAG, "combineFish err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void checkReward(JSONArray rewards) {
        try {
            for (int i = 0; i < rewards.length(); i++) {
                JSONObject reward = rewards.getJSONObject(i);
                String name = reward.getString("name");
                JSONArray attachReward = reward.getJSONArray("attachRewardBOList");
                if (attachReward.length() > 0) {
                    Log.forest("神奇海洋🐳获得[" + name + "]拼图");
                    boolean canCombine = true;
                    for (int j = 0; j < attachReward.length(); j++) {
                        JSONObject detail = attachReward.getJSONObject(j);
                        if (detail.optInt("count", 0) == 0) {
                            canCombine = false;
                            break;
                        }
                    }
                    if (canCombine && reward.optBoolean("unlock", false)) {
                        String fishId = reward.getString("id");
                        combineFish(fishId);
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "checkReward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void queryReplicaHome() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryReplicaHome());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }

            if (jo.has("userReplicaAssetVO")) {
                JSONObject userReplicaAssetVO = jo.getJSONObject("userReplicaAssetVO");
                int canCollectAssetNum = userReplicaAssetVO.getInt("canCollectAssetNum");
                collectReplicaAsset(canCollectAssetNum);
            }

            if (jo.has("userCurrentPhaseVO")) {
                JSONObject userCurrentPhaseVO = jo.getJSONObject("userCurrentPhaseVO");
                String phaseCode = userCurrentPhaseVO.getString("phaseCode");
                String code = jo.getJSONObject("userReplicaInfoVO").getString("code");
                if ("COMPLETED".equals(userCurrentPhaseVO.getString("phaseStatus"))) {
                    unLockReplicaPhase(code, phaseCode);
                }
            }

            queryReplicaTaskList();
        } catch (Throwable t) {
            Log.i(TAG, "queryReplicaHome err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void collectReplicaAsset(int canCollectAssetNum) {
        try {
            for (int i = 0; i < canCollectAssetNum; i++) {
                JSONObject jo = new JSONObject(AntOceanRpcCall.collectReplicaAsset());
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    Log.forest("神奇海洋🐳[学习海洋科普知识]#获得[潘多拉能量*1]");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "collectReplicaAsset err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void unLockReplicaPhase(String replicaCode, String replicaPhaseCode) {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.unLockReplicaPhase(replicaCode, replicaPhaseCode));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                String name = jo.getJSONObject("currentPhaseInfo").getJSONObject("extInfo").getString("name");
                Log.forest("神奇海洋🐳迎回[" + name + "]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "unLockReplicaPhase err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void queryReplicaTaskList() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryReplicaTaskList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONArray ja = jo.getJSONArray("antOceanTaskVOList");
            for (int i = 0; i < ja.length(); i++) {
                JSONObject taskObj = ja.getJSONObject(i);
                String taskStatus = taskObj.getString("taskStatus");
                String taskType = taskObj.getString("taskType");
                JSONObject bizInfo = new JSONObject(taskObj.optString("bizInfo", "{}"));
                String taskTitle = bizInfo.optString("taskTitle", taskType);
                if (TaskStatus.FINISHED.name().equals(taskStatus)) {
                    receiveReplicaTaskAward(taskType, taskTitle);
                    continue;
                }
                if (!TaskStatus.TODO.name().equals(taskStatus)) {
                    continue;
                }
                final String sc = taskObj.optString("sceneCode", "ANTOCEAN_AVATAR_TASK");
                OceanGameStep gs = tryOceanGameStep(taskObj, bizInfo, "ANTOCEAN_AVATAR_TASK", "ANTOCEAN_AVATAR_TASK",
                        () -> findReplicaTaskItem(taskType),
                        () -> AntOceanRpcCall.finishTask(sc, taskType),
                        () -> jsonOrNull(AntOceanRpcCall.receiveReplicaTaskAward(taskType)),
                        () -> TaskAttemptPolicy.isDone(probeReplicaStatus(sc, taskType)),
                        null);
                if (gs.outcome == GameTask.GameReportOutcome.COMPLETED) {
                    if (gs.claimedInside) {
                        Log.other("神奇海洋🐳完成并领取[" + taskTitle + "]奖励#获得[潘多拉能量*" + gs.gained + "]");
                    } else {
                        receiveReplicaTaskAward(taskType, taskTitle);
                    }
                } else if (gs.outcome == GameTask.GameReportOutcome.NOT_GAME) {
                    Log.i("潘多拉任务跳过需真实行为完成[" + taskTitle + "]");
                } else {
                    Log.i("潘多拉任务本轮游戏未确认完成[" + taskTitle + "]");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryReplicaTaskList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void receiveReplicaTaskAward(String taskType, String taskTitle) {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.receiveReplicaTaskAward(taskType));
            if (MessageUtil.checkSuccess(TAG, jo)) {
                int incAwardCount = jo.getInt("incAwardCount");
                Log.forest("神奇海洋🐳领取[" + taskTitle + "]奖励#获得[潘多拉能量*" + incAwardCount + "]");
            }
        } catch (Throwable t) {
            Log.i(TAG, "receiveReplicaTaskAward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void queryMiscInfo() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryMiscInfo());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONObject miscHandlerVOMap = jo.getJSONObject("miscHandlerVOMap");
            JSONObject homeTipsRefresh = miscHandlerVOMap.getJSONObject("HOME_TIPS_REFRESH");
            if (homeTipsRefresh.optBoolean("fishCanBeCombined") || homeTipsRefresh.optBoolean("canBeRepaired")) {
                querySeaAreaDetailList();
            }
            switchOceanChapter();
        } catch (Throwable t) {
            Log.i(TAG, "queryMiscInfo err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void createSeaAreaExtraCollect() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.querySeaAreaDetailList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            //判断神秘海域
            boolean awardSeaAreaCanCreateExtraCollect = jo.optBoolean("awardSeaAreaCanCreateExtraCollect", false);
            if (awardSeaAreaCanCreateExtraCollect) {
                JSONObject Extrajo = new JSONObject(AntOceanRpcCall.createSeaAreaExtraCollect());
                if (MessageUtil.checkResultCode(TAG, Extrajo)) {
                    if (Extrajo.has("seaAreaExtraCollectVO")) {
                        Log.forest("神奇海洋🐳开启了神秘海域#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "createSeaAreaExtraCollect err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void querySeaAreaDetailList() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.querySeaAreaDetailList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            //判断神秘海域
            boolean awardSeaAreaCanCreateExtraCollect = jo.optBoolean("awardSeaAreaCanCreateExtraCollect", false);
            if (awardSeaAreaCanCreateExtraCollect) {
                JSONObject Extrajo = new JSONObject(AntOceanRpcCall.createSeaAreaExtraCollect());
                if (MessageUtil.checkResultCode(TAG, Extrajo)) {
                    if (Extrajo.has("seaAreaExtraCollectVO")) {
                        Log.forest("神奇海洋🐳开启了神秘海域#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                    }
                }
            }
            int seaAreaNum = jo.getInt("seaAreaNum");
            int fixSeaAreaNum = jo.getInt("fixSeaAreaNum");
            int currentSeaAreaIndex = jo.getInt("currentSeaAreaIndex");
            if (currentSeaAreaIndex < fixSeaAreaNum && seaAreaNum > fixSeaAreaNum) {
                queryOceanPropList();
            }
            JSONArray seaAreaVOs = jo.getJSONArray("seaAreaVOs");
            for (int i = 0; i < seaAreaVOs.length(); i++) {
                JSONObject seaAreaVO = seaAreaVOs.getJSONObject(i);
                JSONArray fishVOs = seaAreaVO.getJSONArray("fishVO");
                for (int j = 0; j < fishVOs.length(); j++) {
                    JSONObject fishVO = fishVOs.getJSONObject(j);
                    if (!fishVO.getBoolean("unlock") && "COMPLETED".equals(fishVO.getString("status"))) {
                        String fishId = fishVO.getString("id");
                        combineFish(fishId);
                    }
                }
                if (seaAreaVO.has("seaAreaExtraCollectVO")) {
                    JSONObject seaAreaExtraCollectVO = seaAreaVO.getJSONObject("seaAreaExtraCollectVO");
                    String ExtraStatus = seaAreaExtraCollectVO.optString("status");
                    if (!ExtraStatus.equals("FINISHED")) {
                        JSONArray ExtrafishVOs = seaAreaExtraCollectVO.getJSONArray("fishVO");
                        for (int j = 0; j < ExtrafishVOs.length(); j++) {
                            JSONObject ExtrafishVO = ExtrafishVOs.getJSONObject(j);
                            if (!ExtrafishVO.getBoolean("unlock") && "COMPLETED".equals(ExtrafishVO.getString("status"))) {
                                String ExtrafishId = ExtrafishVO.getString("id");
                                combineFish(ExtrafishId);
                            }
                        }
                    }
                }
                seaAreaVO = seaAreaVOs.getJSONObject(seaAreaVOs.length() - 1);
                String LastseaAreaStatus = seaAreaVO.optString("status");
                if (LastseaAreaStatus.equals("WAIT_FOR_UNLOCK")) {
                    AntOceanRpcCall.repairSeaArea();
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "querySeaAreaDetailList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void openWAIT_FOR_UNLOCK() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.querySeaAreaDetailList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            //判断神秘海域
            boolean awardSeaAreaCanCreateExtraCollect = jo.optBoolean("awardSeaAreaCanCreateExtraCollect", false);
            if (awardSeaAreaCanCreateExtraCollect) {

                String args = "[{\"source\":\"chInfo_ch_appcenter__chsub_9patch\",\"uniqueId\":\"" + AntOceanRpcCall.getUniqueId() + "\"}]";
                String Extrastr = ApplicationHook.requestString("alipay.antocean.ocean.h5.createSeaAreaExtraCollect", args);
                JSONObject Extrajo = new JSONObject(Extrastr == null ? "{}" : Extrastr);
                if (MessageUtil.checkResultCode(TAG, Extrajo)) {
                    if (Extrajo.has("seaAreaExtraCollectVO")) {
                        Log.forest("神奇海洋🐳开启了神秘海域#[" + UserIdMap.getShowName(UserIdMap.getCurrentUid()) + "]");
                    }
                }
            }
            JSONArray seaAreaVOs = jo.getJSONArray("seaAreaVOs");
            JSONObject seaAreaVO = seaAreaVOs.getJSONObject(seaAreaVOs.length() - 1);
            String LastseaAreaStatus = seaAreaVO.optString("status");
            if (LastseaAreaStatus.equals("WAIT_FOR_UNLOCK")) {
                AntOceanRpcCall.repairSeaArea();
            }
        } catch (Throwable t) {
            Log.i(TAG, "querySeaAreaDetailList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void queryOceanPropList() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryOceanPropList());
            if (MessageUtil.checkResultCode(TAG, jo)) {
                AntOceanRpcCall.repairSeaArea();
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryOceanPropList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static void switchOceanChapter() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryOceanChapterList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            String currentChapterCode = jo.getString("currentChapterCode");
            JSONArray chapterVOs = jo.getJSONArray("userChapterDetailVOList");
            boolean isFinish = false;
            String dstChapterCode = "";
            String dstChapterName = "";
            for (int i = 0; i < chapterVOs.length(); i++) {
                JSONObject chapterVO = chapterVOs.getJSONObject(i);
                int repairedSeaAreaNum = chapterVO.getInt("repairedSeaAreaNum");
                int seaAreaNum = chapterVO.getInt("seaAreaNum");
                if (chapterVO.getString("chapterCode").equals(currentChapterCode)) {
                    isFinish = repairedSeaAreaNum >= seaAreaNum;
                } else {
                    if (repairedSeaAreaNum >= seaAreaNum || !chapterVO.getBoolean("chapterOpen")) {
                        continue;
                    }
                    dstChapterName = chapterVO.getString("chapterName");
                    dstChapterCode = chapterVO.getString("chapterCode");
                }
            }
            if (isFinish && !StringUtil.isEmpty(dstChapterCode)) {
                jo = new JSONObject(AntOceanRpcCall.switchOceanChapter(dstChapterCode));
                if (MessageUtil.checkResultCode(TAG, jo)) {
                    Log.forest("神奇海洋🐳切换到[" + dstChapterName + "]系列");
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "switchOceanChapter err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void queryUserRanking() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryUserRanking());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            if (Status.hasFlagToday("Ocean::HELP_CLEAN_ALL_FRIEND_LIMIT")) {
                return;
            }
            JSONArray fillFlagVOList = jo.getJSONArray("fillFlagVOList");
            for (int i = 0; i < fillFlagVOList.length(); i++) {
                JSONObject fillFlag = fillFlagVOList.getJSONObject(i);
                if (cleanOceanType.getValue() != CleanOceanType.NONE) {
                    cleanFriendOcean(fillFlag);
                    if (rpcStoppedThisRun) {
                        return;
                    }
                }
            }
            int pos = 20;
            List<String> idList = new ArrayList<>();
            JSONArray allRankingList = jo.getJSONArray("allRankingList");
            while (pos < allRankingList.length()) {
                JSONObject friend = allRankingList.getJSONObject(pos);
                String userId = friend.optString("userId", "");
                if (userId.equals(UserIdMap.getCurrentUid()) || userId.isEmpty()) {
                    pos++;
                    continue;
                }
                idList.add(userId);
                pos++;
                if (pos % 20 == 0) {
                    jo = new JSONObject(AntOceanRpcCall.fillUserFlag(new JSONArray(idList).toString()));
                    if (!MessageUtil.checkResultCode(TAG, jo)) {
                        return;
                    }
                    fillFlagVOList = jo.getJSONArray("fillFlagVOList");
                    for (int i = 0; i < fillFlagVOList.length(); i++) {
                        JSONObject fillFlag = fillFlagVOList.getJSONObject(i);
                        if (cleanOceanType.getValue() != CleanOceanType.NONE) {
                            cleanFriendOcean(fillFlag);
                            if (rpcStoppedThisRun) {
                                return;
                            }
                            if (Status.hasFlagToday("Ocean::HELP_CLEAN_ALL_FRIEND_LIMIT")) {
                                return;
                            }
                        }
                    }
                    idList.clear();
                }
            }
            if (!idList.isEmpty()) {
                jo = new JSONObject(AntOceanRpcCall.fillUserFlag(new JSONArray(idList).toString()));
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    return;
                }
                fillFlagVOList = jo.getJSONArray("fillFlagVOList");
                for (int i = 0; i < fillFlagVOList.length(); i++) {
                    JSONObject fillFlag = fillFlagVOList.getJSONObject(i);
                    if (cleanOceanType.getValue() != CleanOceanType.NONE) {
                        cleanFriendOcean(fillFlag);
                        if (Status.hasFlagToday("Ocean::HELP_CLEAN_ALL_FRIEND_LIMIT")) {
                            return;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryUserRanking err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private void cleanFriendOcean(JSONObject fillFlag) {
        if (!fillFlag.optBoolean("canClean")) {
            return;
        }
        try {
            String userId = fillFlag.getString("userId");
            boolean isCleanOcean = cleanOceanList.getValue().contains(userId);
            if (cleanOceanType.getValue() != CleanOceanType.CLEAN) {
                isCleanOcean = !isCleanOcean;
            }
            if (!isCleanOcean) {
                return;
            }
            if (cleanFriendOcean(userId)) {
                TimeUtil.sleepRandom();
            }
        } catch (Throwable t) {
            Log.i(TAG, "cleanFriendOcean err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private Boolean cleanFriendOcean(String userId) {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryFriendPage(userId));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                // 硬阻塞（风控 / 访问被拒）：本轮不再对后续好友发请求——
                // 原先一律 return false 会被当普通「没清成」，继续对下一个好友发，既刷不出结果又加重风控
                if (MessageUtil.isHardBlocked(jo)) {
                    rpcStoppedThisRun = true;
                    Log.record("神奇海洋🐳好友清理停止#服务端拒绝访问，本轮不再清理好友");
                }
                return false;
            }
            if (Status.hasFlagToday("Ocean::HELP_CLEAN_ALL_FRIEND_LIMIT")) {
                return false;
            }
            jo = new JSONObject(AntOceanRpcCall.cleanFriendOcean(userId));
            if (jo.has("resultDesc")) {
                if (jo.getString("resultDesc").contains("上限")) {
                    Log.record("神奇海洋🐳" + jo.getString("resultDesc"));
                    Status.flagToday("Ocean::HELP_CLEAN_ALL_FRIEND_LIMIT");
                }
                return false;
            }
            if (MessageUtil.checkResultCode(TAG, jo)) {
                Log.forest("神奇海洋🐳帮助[" + UserIdMap.getMaskName(userId) + "]清理海域");
                JSONArray cleanRewardVOS = jo.getJSONArray("cleanRewardVOS");
                checkReward(cleanRewardVOS);
                return true;
            }
            if (MessageUtil.isHardBlocked(jo)) {
                rpcStoppedThisRun = true;
                Log.record("神奇海洋🐳好友清理停止#服务端拒绝访问，本轮不再清理好友");
            }
        } catch (Throwable t) {
            Log.i(TAG, "cleanFriendOcean err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    private static boolean isTargetTask(String taskType) {
        // 在这里添加其他任务类型，以便后续扩展
        return "DAOLIU_TAOJINBI".equals(taskType) // 去逛淘金币看淘金仔
                || "DAOLIU_NNYY".equals(taskType) // 逛余额宝新春活动
                || "ANTOCEAN_TASK#DAOLIU_GUANGHUABEIBANGHAI".equals(taskType) // 逛逛花呗活动会场
                || "BUSINESS_LIGHTS01".equals(taskType) // 逛一逛市集15s
                || "DAOLIU_ELEMEGUOYUAN".equals(taskType) // 去逛饿了么夺宝
                || "ZHUANHUA_NONGCHANGYX".equals(taskType) // 去玩趣味小游戏
                || "ZHUANHUA_HUIYUN_OZB".equals(taskType); // 一键传球欧洲杯

    }

    private void queryTaskList() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryTaskList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            JSONArray ja = jo.optJSONArray("antOceanTaskVOList");
            if (ja == null) {
                // 缺少任务列表时视为无效快照，避免误判任务状态
                Log.i(TAG, "海洋任务列表缺失，跳过本轮处理:" + jo);
                return;
            }
            for (int i = 0; i < ja.length(); i++) {
                jo = ja.getJSONObject(i);
                String taskStatus = jo.optString("taskStatus");
                String sceneCode = jo.getString("sceneCode");
                String taskType = jo.getString("taskType");
                JSONObject bizInfo = new JSONObject(jo.getString("bizInfo"));
                String taskTitle = bizInfo.optString("taskTitle");

                // 结合权益次数、已领奖次数与上限判定阶段，允许「已领取但仍有剩余额度」的任务继续推进。
                // rightsTimes 同时是策略档位号：完成动作走 TaskAttemptPolicy 时进定位键，
                // 否则首档落下的当日标记会把后续档位全挡下（见 oceanTaskKey）
                Integer rightsTimes = optTaskProgressInt(jo, "rightsTimes");
                Integer rightsTimesLimit = optTaskProgressInt(jo, "rightsTimesLimit");
                if (rightsTimesLimit != null && rightsTimesLimit <= 0) {
                    rightsTimesLimit = null;
                }
                Integer receivedCount = optTaskProgressInt(jo.optJSONObject("extend"), "alreadyReceiveAwardCount");

                // 多档任务额度已用满：本档位循环的终态，直接跳过。
                // 等价于 TaskAttemptPolicy.Site#exhausted 的语义（只跳过、不进黑名单），
                // 但次数信息本轮列表已经拿到，没必要为它再发一次列表请求，故留在调度层判。
                boolean terminal = rightsTimesLimit != null && receivedCount != null
                        && receivedCount >= rightsTimesLimit;
                if (terminal) {
                    continue;
                }
                boolean rewardReady = isRewardReadyStatus(taskStatus)
                        || (rightsTimes != null && receivedCount != null && rightsTimes > receivedCount);
                if (rewardReady) {
                    receiveTaskAward(sceneCode, taskType, taskTitle);
                    continue;
                }
                // 已领取但权益次数未用满：属于可重复任务，需要重新完成后再领奖
                boolean readyToComplete = isRewardReceivedStatus(taskStatus) && rightsTimes != null
                        && rightsTimesLimit != null && rightsTimes < rightsTimesLimit;
                if (readyToComplete) {
                    if (tryOceanDailyGameStep(jo, bizInfo, sceneCode, taskType, taskTitle)) {
                        continue;
                    }
                    if (!finishOceanTask(jo, rightsTimes)) {
                        continue;
                    }
                    TimeUtil.sleepRandom();
                    receiveTaskAward(sceneCode, taskType, taskTitle);
                    continue;
                }
                if (TaskStatus.TODO.name().equals(taskStatus)) {
                    if (tryOceanDailyGameStep(jo, bizInfo, sceneCode, taskType, taskTitle)) {
                        continue;
                    }
                    if (!finishOceanTask(jo, rightsTimes)) {
                        continue;
                    }
                }
                TimeUtil.sleepRandom();

                receiveTaskAward(sceneCode, taskType, taskTitle);
            }
        } catch (Throwable t) {
            Log.i(TAG, "queryTaskList err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /** 待领奖状态：已完成但尚未领取 */
    private static boolean isRewardReadyStatus(String taskStatus) {
        return TaskStatus.FINISHED.name().equals(taskStatus)
                || "COMPLETE".equals(taskStatus)
                || "WAIT_RECEIVE".equals(taskStatus)
                || "TO_RECEIVE".equals(taskStatus);
    }

    /** 已领奖状态 */
    private static boolean isRewardReceivedStatus(String taskStatus) {
        return TaskStatus.RECEIVED.name().equals(taskStatus) || "HAS_RECEIVED".equals(taskStatus);
    }

    /**
     * 读取任务进度字段，兼容服务端下发数字或字符串两种形式。
     *
     * @return 字段不存在或无法解析时返回 null
     */
    private static Integer optTaskProgressInt(JSONObject source, String key) {
        if (source == null || !source.has(key) || source.isNull(key)) {
            return null;
        }
        Object value = source.opt(key);
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (Throwable th) {
            return null;
        }
    }

    //日常任务
    private static void receiveTaskAward(String sceneCode, String taskType, String taskTitle) {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.receiveTaskAward(sceneCode, taskType));
            TimeUtil.sleepRandom();
            if (MessageUtil.checkSuccess(TAG, jo)) {
                String awardCount = jo.optString("incAwardCount");
                Log.forest("海洋任务🎖️领取[" + taskTitle + "]奖励#获得[" + awardCount + "块拼图]");
                return;
            }
            // 领奖收口：领奖响应不可信（102/限流可能已发放），先按任务列表复核"已领到"，
            // 未确认才交自动拉黑（顺序由 TaskAward 固定，调用点写不反）
            TimeUtil.sleepRandom();
            TaskAward.confirmReceivedOrBlackList("海洋任务🎖️领取",
                    k -> probeOceanStatus(sceneCode, taskType), taskTitle, taskTitle,
                    () -> MessageUtil.checkResultCodeAndMarkTaskBlackList("AntOceanAntiepTaskList", taskTitle, jo),
                    msg -> Log.forest(msg));
        } catch (Throwable t) {
            Log.i(TAG, "receiveTaskAward err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 海洋任务完成：完成与否以任务列表为准（见 {@link TaskAttemptPolicy}），响应不可信；
     * 400000040「不支持rpc调用」由 TaskAttemptPolicy 代为伪申报。
     *
     * @param rightsTimes 该任务当前已用权益次数，即策略档位号（多档任务见 {@link #oceanTaskKey}）
     */
    private Boolean finishOceanTask(JSONObject task, Integer rightsTimes) {
        try {
            if (task.has("taskProgress")) {
                // 进度类任务（如"连续N天来海洋"）无法用 RPC 直接完成，也不能拉黑（否则会永久跳过真任务）
                return false;
            }
            // 周期/持续型任务：跳过，不尝试也不拉黑（常驻列表、每轮结果相同；静默）
            if (TaskAttemptPolicy.isCyclicTask(task)) {
                return false;
            }
            JSONObject bizInfo = new JSONObject(task.getString("bizInfo"));
            String taskTitle = bizInfo.optString("taskTitle");
            //黑名单任务跳过
            if (AntOceanAntiepTaskList.getValue().contains(taskTitle)) {
                // 黑名单里的任务原本直接跳过。这类多为游戏或跳转第三方，
                // 正常流程做不了，先交给链接/小游戏执行器试一次（每日有次数上限）。
                try {
                    com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                            new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask(
                                    "AntOceanAntiepTaskList", taskTitle,
                                    bizInfo.optString("taskDesc", bizInfo.optString("desc", "")),
                                    bizInfo.optString("targetUrl", ""),
                                    task.optString("taskStatus", ""))
                                    .bizKey(task.optString("taskType", "")));
                } catch (Throwable t) {
                    Log.printStackTrace("海洋黑名单任务交执行器失败", t);
                }
                return false;
            }
            String sceneCode = task.getString("sceneCode");
            String taskType = task.getString("taskType");
            if (isOceanAnswerTask(taskType, taskTitle, bizInfo.optString("taskJumpUrl", ""))) {
                // 答题操作
                if (answerQuestion()) {
                    Log.forest("海洋任务🧾完成[" + taskTitle + "]");
                    return true;
                }
                return false;
            }
            //不完成限时任务号容易黑
            //else if (taskTitle.startsWith("随机任务：") || taskTitle.startsWith("绿色任务：")|| taskTitle.startsWith("限时任务：")) {
            if (taskTitle.startsWith("随机任务：") || taskTitle.startsWith("绿色任务：")) {
                // 做不了的当天只试一次、临时故障留待下一轮（见 TaskAttemptPolicy）；
                // 定位键带档位号，多档任务才能逐档推进而不是停在第一档
                Outcome outcome = TaskAttemptPolicy.handle(
                        oceanTaskKey(sceneCode, taskType, rightsTimes), taskTitle, null,
                        () -> attemptFinishOceanTask(sceneCode, taskType, taskTitle), Log::forest,
                        new TaskAttemptPolicy.Site("AntOceanAntiepTaskList", "海洋任务", taskType, sceneCode,
                                (k) -> probeOceanStatus(sceneCode, taskType))
                                // 本家值：任务场景 + ANTFOCEAN
                                .withScene(sceneCode).withSource("ANTFOCEAN"));
                return outcome == Outcome.DONE || outcome == Outcome.TRIGGERED;
            }
        } catch (Throwable t) {
            Log.i(TAG, "finishOceanTask err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /**
     * 海洋任务完成上报：做不了的只记一行、不拉黑；"不支持rpc"交给通用类伪申报。
     */
    private static Outcome attemptFinishOceanTask(String sceneCode, String taskType, String taskTitle) {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.finishTask(sceneCode, taskType));
            //检查并标记黑名单任务
            MessageUtil.checkResultCodeAndMarkTaskBlackList("AntOceanAntiepTaskList", taskTitle, jo);
            if (MessageUtil.checkSuccess(TAG, jo)) {
                Log.forest("海洋任务🧾完成[" + taskTitle + "]");
                return Outcome.DONE;
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                return Outcome.RETRY;
            }
            // 不支持rpc调用（400000040）→ 由 TaskAttemptPolicy 代为伪申报
            if (TaskAlternative.hit(jo, sceneCode)) {
                return Outcome.UNSUPPORTED;
            }
            Log.forest("海洋任务⚠️未完成[" + taskTitle + "]，需在支付宝内手动完成");
            return Outcome.UNABLE;
        } catch (Throwable t) {
            Log.error("attemptFinishOceanTask err:");
            Log.printStackTrace(TAG, t);
        }
        return Outcome.RETRY;
    }

    /** 列表状态探针：重拉海洋任务列表，按 sceneCode+taskType 匹配该任务当前状态。 */
    private static TaskAttemptPolicy.ProbeResult probeOceanStatus(String sceneCode, String taskType) {
        // statusOf 返回 null 表示该项不匹配
        return TaskAttemptPolicy.probeByList(TAG, AntOceanRpcCall::queryTaskList, "antOceanTaskVOList",
                jo -> MessageUtil.checkResultCode(TAG, jo),
                t -> sceneCode.equals(t.optString("sceneCode")) && taskType.equals(t.optString("taskType"))
                        ? t.optString("taskStatus") : null);
    }

    /**
     * 海洋任务的策略定位键：**档位必须进键**。
     * <p>TaskAttemptPolicy 的「当天只试一次」按定位键记账，而多档任务（rightsTimesLimit&gt;1）
     * 每一档都要重新完成一次；若各档共用同一个键，首档落下的当日标记会把后续档位全部挡下，
     * 任务永远停在第一档。故用服务端下发的 rightsTimes（已用权益次数）当档位号。
     */
    private static String oceanTaskKey(String sceneCode, String taskType, Integer rightsTimes) {
        return "ocean::" + sceneCode + "/" + taskType + "#" + (rightsTimes == null ? 0 : rightsTimes);
    }

    // 海洋答题任务
    /** 答题任务判定：按 taskType / 标题 / 跳转链接三处任一命中，避免标题被改后漏掉 */
    private static boolean isOceanAnswerTask(String taskType, String taskTitle, String taskJumpUrl) {
        return (taskType != null && taskType.contains("ANTOCEAN_DATI_PINTU"))
                || (taskTitle != null && taskTitle.contains("答题学海洋"))
                || (taskJumpUrl != null && taskJumpUrl.contains("ANTOCEAN_DATI_PINTU"));
    }

    private static final class OceanGameStep {
        final GameTask.GameReportOutcome outcome;
        final boolean claimedInside;
        final int gained;

        OceanGameStep(GameTask.GameReportOutcome outcome, boolean claimedInside, int gained) {
            this.outcome = outcome;
            this.claimedInside = claimedInside;
            this.gained = gained;
        }
    }

    /**
     * 海洋三入口共用的游戏/时长任务分流：时长与浏览类走本家极速/多档逐档结项，动作游戏走厂商动作码上报，
     * 全程以本入口列表回读为准；返回 NOT_GAME 表示非游戏/时长任务交调用方原流程。
     * 多档内部已逐档领取（claimedInside=true，附带真实累加获得数），单档由外层按本入口原领奖方法领取。
     */
    private static OceanGameStep tryOceanGameStep(JSONObject taskBaseInfo, JSONObject bizInfo,
                                                  String defaultScene, String defaultChannel,
                                                  java.util.function.Supplier<JSONObject> itemSupplier,
                                                  java.util.function.Supplier<String> finishRpc,
                                                  java.util.function.Supplier<JSONObject> claimRpc,
                                                  java.util.function.Supplier<Boolean> doneCheck,
                                                  GameTask.BlacklistTarget blacklistTarget) {
        if (taskBaseInfo == null || bizInfo == null) {
            return new OceanGameStep(GameTask.GameReportOutcome.NOT_GAME, false, 0);
        }
        String taskType = taskBaseInfo.optString("taskType", "");
        String sceneCode = taskBaseInfo.optString("sceneCode", "");
        if (sceneCode.isEmpty()) {
            sceneCode = defaultScene;
        }
        // 答题任务走本家答题流程，不做游戏/时长分流（跳转链接是 render 页面，会被下面的网页会场分支拦掉）
        if (isOceanAnswerTask(taskType, bizInfo.optString("taskTitle", ""),
                bizInfo.optString("taskJumpUrl", bizInfo.optString("targetUrl", "")))) {
            return new OceanGameStep(GameTask.GameReportOutcome.NOT_GAME, false, 0);
        }
        // 服务端标记 autoCompleteTask=true 的任务无需真实行为，finishTask 可直接完成、再由 receiveTaskAward 领奖
        // （帮好友清理垃圾 autoCompleteTask=false 时 finishTask 必被拒，可互证）；跳转虽是 render 网页会场也不能拦
        if (bizInfo.optBoolean("autoCompleteTask", false) || DIRECT_FINISH_TASK_TYPES.contains(taskType)) {
            return new OceanGameStep(GameTask.GameReportOutcome.NOT_GAME, false, 0);
        }
        String title = bizInfo.optString("taskTitle", "");
        String taskDesc = bizInfo.optString("taskDesc", bizInfo.optString("taskContent", ""));
        String taskJumpUrl = bizInfo.optString("taskJumpUrl", bizInfo.optString("targetUrl", ""));
        String hint = GameTask.buildTaskHint(title, bizInfo);

        // 时长极速结项只认服务端明确的浮球/倒计时/逛玩标记，不能仅凭描述含「30s」字样（导流会场非浮球任务不支持结项）
        boolean floatBall = GameTask.isFloatBallDurationTask(taskBaseInfo)
                || "VISIT_FLOAT_BALL".equals(bizInfo.optString("taskProdPlayType"))
                || GameTask.isCountDownGameTask(bizInfo);
        boolean llrw = GameTask.isLlrwBrowseKey(taskType, taskJumpUrl);
        int timeCount = bizInfo.optInt("timeCount", 0);
        boolean descSeconds = (taskDesc + " " + title).matches(".*[0-9]+\\s*(?:s|S|秒).*")
                && !taskJumpUrl.contains("outer_multi_type_task");
        boolean isDurationLike = floatBall || llrw
                || (bizInfo.optBoolean("isStrollTask", false) && (timeCount > 0 || descSeconds));

        if (isDurationLike) {
            int[] cr = currentRights(itemSupplier, taskBaseInfo);
            if (cr[1] > 1) {
                final int beforeRights = cr[0];
                int[] gained = {0};
                GameTask.MultiStageResult ms = GameTask.runMultiStageTask(itemSupplier, finishRpc,
                        () -> claimOnce(claimRpc, gained));
                // 末档已推进但领奖未成功的再补领一次，防多档停在最后一档漏领
                JSONObject afterMs = itemSupplier != null ? itemSupplier.get() : null;
                if (afterMs != null && ("FINISHED".equals(afterMs.optString("taskStatus"))
                        || "TO_RECEIVE".equals(afterMs.optString("taskStatus")))) {
                    claimOnce(claimRpc, gained);
                }
                boolean anyProgress = ms.finishedAll || gained[0] > 0 || ms.rightsTimes > beforeRights;
                return new OceanGameStep(anyProgress ? GameTask.GameReportOutcome.COMPLETED
                        : GameTask.GameReportOutcome.ATTEMPTED, true, gained[0]);
            }
            GameTask.GameReportOutcome r = GameTask.finishDurationTaskFast(
                    "ocean::" + sceneCode + "::" + taskType + "#" + cr[0],
                    () -> Boolean.TRUE.equals(doneCheck.get()), finishRpc);
            return new OceanGameStep(r, false, 0);
        }

        // 交易与纯浏览任务不当作游戏动作上报，交调用方原流程
        if (title.contains("充值") || title.contains("支付") || title.contains("付款")
                || GameTask.isPureBrowseTask(title, hint)) {
            return new OceanGameStep(GameTask.GameReportOutcome.NOT_GAME, false, 0);
        }
        String appId = GameTask.extractGameAppId(taskJumpUrl);
        // 网页会场类非纯浏览任务不支持直接结项，不回落普通伪申报以免被自动拉黑
        if (taskJumpUrl.contains("render.alipay.com")) {
            return new OceanGameStep(GameTask.GameReportOutcome.ATTEMPTED, false, 0);
        }
        if (appId == null || appId.length() < 12 || GameTask.isGenericGameHubTitle(title)) {
            return new OceanGameStep(GameTask.GameReportOutcome.NOT_GAME, false, 0);
        }

        // 目标次数优先取服务端 taskRequire，缺失时从玩法描述首段提取（如「完成10个居民订单」）
        int taskRequire = taskBaseInfo.optInt("taskRequire", 0);
        if (taskRequire <= 0) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9]+)").matcher(taskDesc);
            if (m.find()) {
                try {
                    int num = Integer.parseInt(m.group(1));
                    if (num > 0 && num <= 60) {
                        taskRequire = num;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        GameTask.GameReportOutcome gr = GameTask.handleTargetUrlTask(taskJumpUrl, defaultChannel,
                sceneCode + "::" + taskType, title, hint,
                () -> Boolean.TRUE.equals(doneCheck.get()), taskRequire, blacklistTarget);
        return new OceanGameStep(gr, false, 0);
    }

    private static int[] currentRights(java.util.function.Supplier<JSONObject> itemSupplier, JSONObject fallback) {
        int r = fallback.optInt("rightsTimes", 0);
        int l = fallback.optInt("rightsTimesLimit", 1);
        if (itemSupplier != null) {
            try {
                JSONObject cur = itemSupplier.get();
                if (cur != null) {
                    r = cur.optInt("rightsTimes", r);
                    l = cur.optInt("rightsTimesLimit", l);
                }
            } catch (Throwable ignored) {
            }
        }
        return new int[]{Math.max(r, 0), Math.max(l, 1)};
    }

    private static boolean claimOnce(java.util.function.Supplier<JSONObject> claimRpc, int[] gained) {
        try {
            JSONObject jo = claimRpc.get();
            if (jo == null) {
                return false;
            }
            boolean ok = MessageUtil.checkSuccess(TAG, jo) || MessageUtil.checkResultCode(TAG, jo);
            if (ok) {
                int inc = jo.optInt("incAwardCount", 0);
                if (inc > 0) {
                    gained[0] += inc;
                }
            }
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    private static JSONObject jsonOrNull(String s) {
        try {
            return s == null || s.trim().isEmpty() ? null : new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject findOceanTaskItem(String sceneCode, String taskType) {
        JSONObject jo = jsonOrNull(AntOceanRpcCall.queryTaskList());
        JSONArray arr = jo != null && MessageUtil.checkResultCode(TAG, jo) ? jo.optJSONArray("antOceanTaskVOList") : null;
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t != null && sceneCode.equals(t.optString("sceneCode")) && taskType.equals(t.optString("taskType"))) {
                return t;
            }
        }
        return null;
    }

    private static JSONObject findReplicaTaskItem(String taskType) {
        JSONObject jo = jsonOrNull(AntOceanRpcCall.queryReplicaTaskList());
        JSONArray arr = jo != null && MessageUtil.checkResultCode(TAG, jo) ? jo.optJSONArray("antOceanTaskVOList") : null;
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t != null && taskType.equals(t.optString("taskType"))) {
                return t;
            }
        }
        return null;
    }

    private static JSONObject findAntfishTaskItem(String taskType) {
        JSONObject jo = jsonOrNull(AntOceanRpcCall.antfishListTask());
        JSONArray arr = jo != null && MessageUtil.checkResultCode(TAG, jo) ? jo.optJSONArray("taskInfoList") : null;
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject info = arr.optJSONObject(i);
            JSONObject base = info != null ? info.optJSONObject("taskBaseInfo") : null;
            if (base != null && taskType.equals(base.optString("taskType"))) {
                try {
                    JSONObject copy = new JSONObject(base.toString());
                    JSONObject tr = info.optJSONObject("taskRights");
                    if (tr != null) {
                        copy.put("rightsTimes", tr.optInt("rightsTimes", copy.optInt("rightsTimes", 0)));
                        copy.put("rightsTimesLimit", tr.optInt("rightsTimesLimit", copy.optInt("rightsTimesLimit", 1)));
                    }
                    return copy;
                } catch (Throwable ignored) {
                    return base;
                }
            }
        }
        return null;
    }

    private static TaskAttemptPolicy.ProbeResult probeReplicaStatus(String sceneCode, String taskType) {
        return TaskAttemptPolicy.probeByList(TAG, AntOceanRpcCall::queryReplicaTaskList, "antOceanTaskVOList",
                jo -> MessageUtil.checkResultCode(TAG, jo),
                t -> sceneCode.equals(t.optString("sceneCode")) && taskType.equals(t.optString("taskType"))
                        ? t.optString("taskStatus") : null);
    }

    /** 海洋日常任务：先跑游戏/时长分流；返回 true 表示已按该路径处理完（外层不要再走普通分支）。 */
    private boolean tryOceanDailyGameStep(JSONObject taskObj, JSONObject bizInfo, String sceneCode,
                                          String taskType, String taskTitle) {
        try {
            if (AntOceanAntiepTaskList.getValue().contains(taskTitle)) {
                return false;
            }
            OceanGameStep gs = tryOceanGameStep(taskObj, bizInfo, sceneCode, sceneCode,
                    () -> findOceanTaskItem(sceneCode, taskType),
                    () -> AntOceanRpcCall.finishTask(sceneCode, taskType),
                    () -> jsonOrNull(AntOceanRpcCall.receiveTaskAward(sceneCode, taskType)),
                    () -> TaskAttemptPolicy.isDone(probeOceanStatus(sceneCode, taskType)),
                    new GameTask.BlacklistTarget("AntOceanAntiepTaskList", taskTitle));
            if (gs.outcome == GameTask.GameReportOutcome.NOT_GAME) {
                return false;
            }
            if (gs.outcome == GameTask.GameReportOutcome.COMPLETED) {
                if (gs.claimedInside) {
                    Log.other("海洋任务🎖️完成并领取[" + taskTitle + "]"
                            + (gs.gained > 0 ? "奖励#获得[" + gs.gained + "块拼图]" : ""));
                } else {
                    TimeUtil.sleep(500);
                    receiveTaskAward(sceneCode, taskType, taskTitle);
                }
            } else {
                Log.record("海洋任务本轮游戏未确认完成[" + taskTitle + "]");
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "tryOceanDailyGameStep err:");
            Log.printStackTrace(TAG, t);
            return false;
        }
    }

    private static Boolean answerQuestion() {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.getQuestion());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return false;
            }
            if (jo.getBoolean("answered")) {
                Log.record("问题已经被回答过，跳过答题流程");
                return false;
            }
            String questionId = jo.getString("questionId");
            JSONArray options = jo.getJSONArray("options");
            String answer = options.getString(0);
            TimeUtil.sleepRandom();
            jo = new JSONObject(AntOceanRpcCall.submitAnswer(answer, questionId));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                Log.record("海洋答题成功");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "answerQuestion err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    // 制作万能拼图
    private static void exchangeUniversalPiece() {
        try {
            // 获取道具兑换列表的JSON数据
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryOceanPropList());
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            // 获取重复拼图数量
            int duplicatePieceNum = jo.getInt("duplicatePieceNum");
            while (duplicatePieceNum >= 10) {
                // 如果重复拼图数量大于等于10，则执行道具兑换操作
                int exchangeNum = Math.min(duplicatePieceNum / 10, 50);
                if (!exchangeUniversalPiece(exchangeNum)) {
                    break;
                }
                TimeUtil.sleepRandom();
                duplicatePieceNum -= exchangeNum * 10;
            }
        } catch (Throwable t) {
            Log.i(TAG, "exchangeUniversalPiece error:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static Boolean exchangeUniversalPiece(int number) {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.exchangeUniversalPiece(number));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                String duplicatePieceNum = jo.getString("duplicatePieceNum");
                String exchangeNum = jo.getString("exchangeNum");
                Log.forest("神奇海洋🐳制作[万能拼图*" + exchangeNum + "]#剩余[重复拼图*" + duplicatePieceNum + "]");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "exchangeUniversalPiece error:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    // 使用万能拼图
    private static void useUniversalPiece() {
        try {
            // 获取道具使用类型列表的JSON数据
            JSONObject jo = new JSONObject(AntOceanRpcCall.queryOceanPropList("UNIVERSAL_PIECE"));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }
            // 获取道具类型列表中的holdsNum值
            JSONArray oceanPropVOByTypeList = jo.getJSONArray("oceanPropVOByTypeList");
            // 遍历每个道具类型信息
            for (int i = 0; i < oceanPropVOByTypeList.length(); i++) {
                JSONObject oceanPropVO = oceanPropVOByTypeList.getJSONObject(i);
                int holdsNum = oceanPropVO.getInt("holdsNum");
                int pageNum = 0;
                boolean hasMore = true;
                while (holdsNum > 0 && hasMore) {
                    // 查询鱼列表的JSON数据
                    pageNum++;
                    jo = new JSONObject(AntOceanRpcCall.queryFishList(pageNum));
                    // 检查是否成功获取到鱼列表并且 hasMore 为 true
                    if (!MessageUtil.checkResultCode(TAG, jo)) {
                        // 如果没有成功获取到鱼列表或者 hasMore 为 false，则停止后续操作
                        return;
                    }
                    hasMore = jo.optBoolean("hasMore");
                    // 获取鱼列表中的fishVOS数组
                    if (!jo.has("fishVOS")) {
                        return;
                    }
                    JSONArray fishVOS = jo.getJSONArray("fishVOS");
                    holdsNum -= useUniversalPiece(fishVOS, holdsNum);
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "useUniversalPiece error:");
            Log.printStackTrace(TAG, t);
        }
    }

    private static int useUniversalPiece(JSONArray fishVOS, int holdsNum) {
        int count = 0;
        try {
            for (int i = 0; i < fishVOS.length() && count < holdsNum; i++) {
                JSONObject fishVO = fishVOS.getJSONObject(i);
                if (!fishVO.has("pieces")) {
                    continue;
                }
                count += useUniversalPiece(fishVO, holdsNum - count);
            }
        } catch (Throwable t) {
            Log.i(TAG, "useUniversalPiece error:");
            Log.printStackTrace(TAG, t);
        }
        return count;
    }

    private static int useUniversalPiece(JSONObject fishVO, int holdsNum) {
        JSONArray assetsDetails = new JSONArray();
        try {
            int order = fishVO.getInt("order");
            String name = fishVO.getString("name");
            JSONArray pieces = fishVO.getJSONArray("pieces");
            for (int i = 0; i < pieces.length(); i++) {
                JSONObject piece = pieces.getJSONObject(i);
                if (piece.getInt("num") > 1) {
                    continue;
                }
                JSONObject assetsDetail = new JSONObject();
                assetsDetail.put("assets", order);
                assetsDetail.put("assetsNum", 1);
                assetsDetail.put("attachAssets", Integer.parseInt(piece.getString("id")));
                assetsDetail.put("propCode", "UNIVERSAL_PIECE");
                assetsDetails.put(assetsDetail);
                if (assetsDetails.length() == holdsNum) {
                    break;
                }
            }
            if (useUniversalPiece(assetsDetails, name, holdsNum - assetsDetails.length())) {
                TimeUtil.sleepRandom();
                return assetsDetails.length();
            }
        } catch (Throwable t) {
            Log.i(TAG, "useUniversalPiece error:");
            Log.printStackTrace(TAG, t);
        }
        return 0;
    }

    private static Boolean useUniversalPiece(JSONArray assetsDetails, String name, int holdsNum) {
        try {
            if (assetsDetails.length() == 0) {
                return false;
            }
            JSONObject jo = new JSONObject(AntOceanRpcCall.useUniversalPiece(assetsDetails));
            if (MessageUtil.checkResultCode(TAG, jo)) {
                int userCount = assetsDetails.length();
                Log.forest("神奇海洋🐳使用[万能拼图*" + userCount + "]迎回[" + name + "]#剩余[万能拼图*" + holdsNum + "]");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "useUniversalPiece error:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    public interface CleanOceanType {

        int NONE = 0;
        int CLEAN = 1;
        int NOT_CLEAN = 2;

        String[] nickNames = {"不清理海域", "清理已选好友", "清理未选好友"};

    }

    // ========== 神秘海洋（摸鱼）相关方法 ==========

    /**
     * 神秘海洋主方法
     */
    /** 摸鱼各步之间的随机停顿（600~1500ms），避免固定节奏 */
    private void fishPause() {
        TimeUtil.sleepRandom();
    }

    private void antfishRun() {
        try {
            // 各步之间留随机间隔：原来这一步接一步连发，请求节奏过于固定
            // 1. 查询海洋状态
            if (!antfishQueryStatus()) {
                return;
            }
            fishPause();

            // 2. 查询主页信息
            antfishQueryHomePage();
            fishPause();

            // 3. 查询并处理任务
            if (antfishAutoTask.getValue()) {
                antfishHandleTasks();
                fishPause();
            }

            // 4. 执行摸鱼
            touchfish();
            fishPause();

            // 5. AI翻牌（点赞）领绿色能量：不消耗摸鱼次数，摸鱼跑完后单独跑一遍，直接产绿色能量
            appraiseFish();

        } catch (Throwable t) {
            Log.i(TAG, "antfishRun err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 查询海洋状态
     */
    private boolean antfishQueryStatus() {
        try {
            String result = AntOceanRpcCall.antfishStatus();
            JSONObject jo = new JSONObject(result);

            if (MessageUtil.checkResultCode(TAG, jo)) {
                String fishStatus = jo.optString("fishStatus", "DEFAULT_AI_FISH");
                int level = jo.optInt("level", 0);
                if("DEFAULT_AI_FISH".equals(fishStatus)){
                    drawFish();
                }
                //Log.record("海洋摸鱼🐟状态[" + fishStatus + "]等级" + level);
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "antfishQueryStatus err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /**
     * 查询主页信息
     */
    private void antfishQueryHomePage() {
        try {
            String result = AntOceanRpcCall.antfishHomepage();
            JSONObject jo = new JSONObject(result);

            if (MessageUtil.checkResultCode(TAG, jo)) {
                // 获取当前赛季信息
                String seasonTitle = "";
                String seasonId = "";
                String projectName = "";
                String region = "";
                String fishLevelName = "";
                String fishInteractStatus= "";
                String nickName = "";
                // 鱼主人（被谁困住的），解救日志要写清楚来源
                String captorName = "";
                int touchEnergy = 0;
                int touchTotal = 0;
                int remainTouchChance = 0;
                JSONObject currentSeasonInfo = jo.optJSONObject("currentSeasonInfo");
                if (currentSeasonInfo != null) {
                    seasonId = currentSeasonInfo.optString("seasonId", "");
                    seasonTitle = "";
                    JSONObject extInfo = currentSeasonInfo.optJSONObject("extInfo");
                    if (extInfo != null) {
                        seasonTitle = extInfo.optString("seasonTitle", "");
                    }
                }

                // 获取能量
                long energy = jo.optLong("energy", 0);
                //Log.record("海洋摸鱼🐟当前能量" + energy);

                // 获取项目信息
                JSONObject project = jo.optJSONObject("project");
                if (project != null) {
                    projectName = project.optString("projectName", "");
                    region = project.optString("region", "");
                }
                // 获取摸鱼信息
                JSONObject myFish = jo.optJSONObject("myFish");
                if (myFish != null) {
                    nickName = myFish.optString("nickName", "");
                    touchEnergy = myFish.optInt("touchEnergy", 0);

                    // 获取鱼等级信息
                    JSONObject currentLevel = myFish.optJSONObject("currentLevel");
                    if (currentLevel != null) {
                        fishLevelName = currentLevel.optString("name", "");
                    }
                    JSONObject interactVO = myFish.optJSONObject("interactVO");
                    if (interactVO != null) {
                        touchTotal = interactVO.optInt("touchTotal", 0);
                        fishInteractStatus = interactVO.optString("fishInteractStatus", "");
                        remainTouchChance = interactVO.optInt("remainTouchChance", 0);
                        
                        // 解析鱼主人信息：解救日志要写清楚是从谁手上解救的
                        JSONObject owner = interactVO.optJSONObject("owner");
                        if (owner != null) {
                            String ownerNickName = owner.optString("nickName", "");
                            String ownerUserId = owner.optString("userId", "");
                            if (!ownerNickName.isEmpty()) {
                                captorName = ownerNickName;
                                Log.record("海洋摸鱼🐟当前鱼状态["+ fishInteractStatus +"]主人[" + ownerNickName + "](" + ownerUserId + ")");
                            } else if (!ownerUserId.isEmpty()) {
                                captorName = ownerUserId;
                            }
                        }
                    }
                }
                Log.record("海洋摸鱼🐟当前赛季[" + seasonTitle + "](" + seasonId + ")项目[" + projectName + "](" + region + ")用户[" + nickName + "]鱼状态["+ fishInteractStatus +"]等级[" + fishLevelName + "]可摸鱼"+remainTouchChance+"累计摸" + touchTotal + "累计获得能量" + touchEnergy + "g(总"+energy+"g)");
                //鱼被困了，解救鱼
                if("CAPTURED".equals(fishInteractStatus)){
                    rescueFish(captorName);
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "antfishQueryHomePage err:");
            Log.printStackTrace(TAG, t);
        }
    }

    private boolean drawFish() {
        try {
            // 鱼图片URL列表
            String[] fishImgUrls = {
                "https://mdn.alipayobjects.com/afts/img/JNVwTJAPzqMAAAAAQOAAAAgA9KBtAQJr/original?bz=ai_fish",
                "https://mdn.alipayobjects.com/afts/img/ZK3FTK8eQ-IAAAAAQIAAAAgA9KBtAQJr/original?bz=ai_fish",
                "https://mdn.alipayobjects.com/afts/img/Se_RQ7215tsAAAAAQQAAAAgA9KBtAQJr/original?bz=ai_fish",
                "https://mdn.alipayobjects.com/afts/img/n8yQSYH-lvgAAAAAQGAAAAgA9KBtAQJr/original?bz=ai_fish",
                "https://mdn.alipayobjects.com/afts/img/_rKKT6IJRWcAAAAAQKAAAAgA9KBtAQJr/original?bz=ai_fish",
                "https://mdn.alipayobjects.com/afts/img/_zy6QaSffRMAAAAAQGAAAAgA9KBtAQJr/original?bz=ai_fish",
                "https://mdn.alipayobjects.com/afts/img/3tFWT43StnAAAAAAQHAAAAgA9KBtAQJr/original?bz=ai_fish"
            };
            
            // 随机选择一张图片
            int randomIndex = (int) (Math.random() * fishImgUrls.length);
            String imgUrl = fishImgUrls[randomIndex];
            
            // 从URL中提取imgId（img/和/original之间的部分）
            String imgId = imgUrl.substring(imgUrl.indexOf("img/") + 4, imgUrl.indexOf("/original"));
            
            String result = AntOceanRpcCall.drawFish(imgId, imgUrl);
            JSONObject jo = new JSONObject(result);

            if (MessageUtil.checkResultCode(TAG, jo)) {
                Log.forest("开通摸鱼🐟提交画鱼成功");
                Toast.show("开通摸鱼🐟提交画鱼成功");
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "antfishFinishTask err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    //解救鱼
    private boolean rescueFish(String captorName) {
        try {
            String result = AntOceanRpcCall.rescueFish();
            JSONObject jo = new JSONObject(result);
            if (MessageUtil.checkResultCode(TAG, jo)) {
                // 解析解救后的状态
                JSONObject myFish = jo.optJSONObject("myFish");
                if (myFish != null) {
                    JSONObject interactVO = myFish.optJSONObject("interactVO");
                    if (interactVO != null) {
                        String fishInteractStatus = interactVO.optString("fishInteractStatus", "");
                        int remainChance = interactVO.optInt("remainTouchChance", 0);
                        int touchTotal = interactVO.optInt("touchTotal", 0);
                        
                        String fromDesc = (captorName == null || captorName.trim().isEmpty()) ? "" : "从[" + captorName + "]";
                        Log.forest("摸鱼解救🐟" + fromDesc + "解救成功[" + fishInteractStatus + "]可摸鱼次数" + remainChance + "累计摸鱼" + touchTotal);
                        Toast.show("摸鱼解救🐟" + fromDesc + "解救成功[" + fishInteractStatus + "]");
                    } else {
                        Log.forest("摸鱼任务🐟解救成功");
                    }
                } else {
                    Log.forest("摸鱼任务🐟解救成功");
                }
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "rescueFish err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /**
     * 处理任务（查询并完成任务获取摸鱼次数）
     */
    private void antfishHandleTasks() {
        try {
            String result = AntOceanRpcCall.antfishListTask();
            JSONObject jo = new JSONObject(result);

            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            }

            JSONArray taskInfoList = jo.optJSONArray("taskInfoList");
            if (taskInfoList == null || taskInfoList.length() == 0) {
                Log.forest("海洋摸鱼🐟暂无任务");
                return;
            }

            //Log.forest("海洋摸鱼🐟发现 " + taskInfoList.length() + " 个任务");

            for (int i = 0; i < taskInfoList.length(); i++) {
                JSONObject taskInfo = taskInfoList.optJSONObject(i);
                if (taskInfo == null) continue;

                // 解析任务基础信息
                JSONObject taskBaseInfo = taskInfo.optJSONObject("taskBaseInfo");
                if (taskBaseInfo == null) continue;

                String taskType = taskBaseInfo.optString("taskType", "");
                String taskStatus = taskBaseInfo.optString("taskStatus", "");
                String taskMode = taskBaseInfo.optString("taskMode", "");

                // 解析 bizInfo
                JSONObject bizInfo = new JSONObject(taskBaseInfo.optString("bizInfo", "{}"));
                String taskTitle = bizInfo.optString("taskTitle", "未知任务");

                // 解析任务奖励信息
                JSONObject taskRights = taskInfo.optJSONObject("taskRights");
                int awardCount = taskRights != null ? taskRights.optInt("awardCount", 0) : 0;

                // 已完成任务领取奖励
                if ("FINISHED".equals(taskStatus)) {
                    if (antfishReceiveTaskAward(taskType)) {
                        Log.forest("摸鱼任务🎖️领取[" + taskTitle + "]获得摸鱼次数*" + awardCount);
                    }
                    continue;
                }
                //黑名单任务跳过
                if (AntOceanFishBlackList.getValue().contains(taskTitle)) {
                    // 同上：先交给链接/小游戏执行器试一次
                    if ("TODO".equals(taskStatus)) {
                        try {
                            com.sesame.wu.model.task.antGame.GameTaskExecutor.handleGameTask(
                                    new com.sesame.wu.model.task.antGame.GameTaskExecutor.GameTask(
                                            "AntOceanFishBlackList", taskTitle,
                                            "", "", taskStatus)
                                            .bizKey(taskType));
                        } catch (Throwable t) {
                            Log.printStackTrace("摸鱼黑名单任务交执行器失败", t);
                        }
                    }
                    continue;
                }
                // 处理其他 TODO 状态任务
                if ("TODO".equals(taskStatus)) {
                    boolean fishDone = false;
                    // 游戏与时长任务走统一分流极速/上报完成并核对，不再把游戏任务送进普通伪申报误拉黑
                    OceanGameStep gs = tryOceanGameStep(taskBaseInfo, bizInfo, "ANTAIFISH", "ANTAIFISH",
                            () -> findAntfishTaskItem(taskType),
                            () -> AntOceanRpcCall.antfishFinishTask(taskType),
                            () -> jsonOrNull(AntOceanRpcCall.antfishReceiveTaskAward(taskType)),
                            () -> TaskAttemptPolicy.isDone(probeAntfishStatus(taskType)),
                            new GameTask.BlacklistTarget("AntOceanFishBlackList", taskTitle));
                    if (gs.outcome != GameTask.GameReportOutcome.NOT_GAME) {
                        if (gs.outcome == GameTask.GameReportOutcome.COMPLETED) {
                            if (gs.claimedInside) {
                                Log.other("摸鱼任务🎖️完成并领取[" + taskTitle + "]获得摸鱼次数*"
                                        + (gs.gained > 0 ? gs.gained : awardCount));
                            } else {
                                fishDone = true;
                            }
                        } else {
                            Log.record("摸鱼任务本轮游戏未确认完成[" + taskTitle + "]");
                        }
                    } else {
                        fishDone = antfishFinishTask(taskTitle, taskType);
                    }
                    if (fishDone) {
                        if (antfishReceiveTaskAward(taskType)) {
                            Log.forest("摸鱼任务🎖️领取[" + taskTitle + "]获得摸鱼次数*" + awardCount);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "antfishHandleTasks err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 完成任务：完成与否以任务列表为准（探针复核），响应不可信；
     * 400000040「不支持rpc调用」由 TaskAttemptPolicy 代为伪申报（同 antiep 家族）。
     */
    private boolean antfishFinishTask(String taskTitle, String taskType) {
        Outcome outcome = TaskAttemptPolicy.handle("ocean::fish::" + taskType, taskTitle, null,
                () -> attemptAntfishFinishTask(taskTitle, taskType), Log::forest,
                new TaskAttemptPolicy.Site("AntOceanFishBlackList", "摸鱼任务", taskType, "ANTAIFISH",
                        (k) -> probeAntfishStatus(taskType))
                        // 本家值：ANTAIFISH
                        .withScene("ANTAIFISH").withSource("ANTAIFISH"));
        return outcome == Outcome.DONE || outcome == Outcome.TRIGGERED;
    }

    /** 摸鱼任务完成上报：做不了的只记一行、不拉黑；"不支持rpc"交给通用类伪申报 */
    private Outcome attemptAntfishFinishTask(String taskTitle, String taskType) {
        try {
            JSONObject jo = new JSONObject(AntOceanRpcCall.antfishFinishTask(taskType));
            MessageUtil.checkResultCodeAndMarkTaskBlackList("AntOceanFishBlackList", taskTitle, jo);
            if (MessageUtil.checkResultCode(TAG, jo)) {
                Log.forest("摸鱼任务🧾完成[" + taskTitle + "]");
                return Outcome.DONE;
            }
            if (MessageUtil.isRetryable(jo) || MessageUtil.isServerBusy(jo)) {
                return Outcome.RETRY;
            }
            // 不支持rpc调用（400000040）→ 由 TaskAttemptPolicy 代为伪申报
            if (TaskAlternative.hit(jo, "ANTAIFISH")) {
                return Outcome.UNSUPPORTED;
            }
        } catch (Throwable t) {
            Log.error("attemptAntfishFinishTask err:");
            Log.printStackTrace(TAG, t);
            return Outcome.RETRY;
        }
        return Outcome.UNABLE;
    }

    /** 列表状态探针：重拉摸鱼任务列表（ANTAIFISH），按 taskType 匹配该任务当前状态。 */
    private static TaskAttemptPolicy.ProbeResult probeAntfishStatus(String taskType) {
        // 摸鱼任务的状态在 taskBaseInfo 子对象内，故用 statusOf 形态：不匹配返回 null
        return TaskAttemptPolicy.probeByList(TAG, AntOceanRpcCall::antfishListTask, "taskInfoList",
                jo -> MessageUtil.checkResultCode(TAG, jo),
                taskInfo -> {
                    JSONObject base = taskInfo.optJSONObject("taskBaseInfo");
                    if (base == null || !taskType.equals(base.optString("taskType"))) {
                        return null;
                    }
                    return base.optString("taskStatus");
                });
    }

    /**
     * 领取任务奖励
     */
    private boolean antfishReceiveTaskAward(String taskType) {
        try {
            if (Status.hasFlagToday("Ocean::ANTAIFISH_TaskAward")) {
                return false;
            }
            String result = AntOceanRpcCall.antfishReceiveTaskAward(taskType);
            JSONObject jo = new JSONObject(result);
            if (!jo.optBoolean("success", false)) {
                Log.record("领取海洋摸鱼[" + jo.optString("desc", "无返回结果") + "]今天不再执行");
                Status.flagToday("Ocean::ANTAIFISH_TaskAward_Limitid");
            }
            if (MessageUtil.checkResultCode(TAG, jo)) {
                return true;
            }
        } catch (Throwable t) {
            Log.i(TAG, "antfishReceiveTaskAward err:");
            Log.printStackTrace(TAG, t);
        }
        return false;
    }

    /**
     * 执行摸鱼
     */
    private void touchfish() {
        try {
            // 先查询主页获取剩余摸鱼次数
            String homeResult = AntOceanRpcCall.antfishHomepage();
            JSONObject homeJo = new JSONObject(homeResult);

            if (!MessageUtil.checkResultCode(TAG, homeJo)) {
                return;
            }

            // 从主页响应中获取摸鱼相关信息
            JSONObject myFish = homeJo.optJSONObject("myFish");
            if (myFish == null) {
                Log.record("海洋摸鱼未获取到[我的鱼信息]");
                return;
            }

            // 获取交互状态
            JSONObject interactVO = myFish.optJSONObject("interactVO");
            if (interactVO == null) {
                Log.forest("海洋摸鱼🐟未获取到交互状态信息");
                return;
            }

            int remainTouchChance = interactVO.optInt("remainTouchChance", 0);

            //Log.forest("海洋摸鱼🐟剩余摸鱼次数" + remainTouchChance);

            if (remainTouchChance <= 0) {
                //Log.forest("海洋摸鱼🐟今日摸鱼次数已用完");
                return;
            }

            // 执行摸鱼循环
            int touchCount = 0;
            int totalEnergy = 0;
            // 护底：防止服务端未返回剩余摸鱼次数导致 while 永不退出（线程永久挂起，只能重启进程恢复）
            int touchGuard = 0;
            final int MAX_TOUCH = 200;
            while (remainTouchChance > 0 && touchGuard < MAX_TOUCH) {
                touchGuard++;
                String touchResult = AntOceanRpcCall.antfishTouchfish();
                JSONObject touchJo = new JSONObject(touchResult);

                if (!MessageUtil.checkResultCode(TAG, touchJo)) {
                    Log.record("海洋摸鱼🐟摸鱼失败");
                    break;
                }

                touchCount++;

                // 解析摸鱼结果
                String touchType = touchJo.optString("touchType", "");
                JSONArray touchRewardList = touchJo.optJSONArray("touchRewardList");

                int energyGain = 0;
                String rewardDesc = "";
                String rewardType = "";

                // 循环处理奖励列表
                for (int i = 0; touchRewardList != null && i < touchRewardList.length(); i++) {
                    JSONObject reward = touchRewardList.optJSONObject(i);
                    if (reward == null) continue;

                    JSONObject extInfo = reward.optJSONObject("extInfo");
                    if (extInfo == null) continue;

                    JSONObject popup = extInfo.optJSONObject("popup");
                    if (popup == null) continue;

                    energyGain += popup.optInt("rightsNums", 0);
                    if (rewardDesc.isEmpty()) {
                        rewardDesc = popup.optString("name", "");
                    }
                    if (rewardType.isEmpty()) {
                        rewardType = reward.optString("rewardType", "");
                    }

                    // 检查是否摸到鱼
                    JSONObject captureInfoVO = touchJo.optJSONObject("captureInfoVO");
                    if (captureInfoVO != null && "touchFish".equals(touchType)) {
                        String captureNickName = captureInfoVO.optString("nickName", "");
                        String captureUserId = captureInfoVO.optString("userId", "未知ID");
                        String displayName = captureNickName.isEmpty() ? captureUserId : captureNickName;
                        Log.forest("海洋摸鱼🐟摸到了[" + displayName + "]的鱼获得" + popup.optInt("rightsNums", 0) + "g能量");
                        Toast.show("海洋摸鱼🐟获得" + popup.optInt("rightsNums", 0) + "g能量");
                    } else {
                        Log.forest("海洋摸鱼🐟[" + popup.optString("name", "") + "]" + popup.optInt("rightsNums", 0) + "g");
                        Toast.show("海洋摸鱼🐟获得" + popup.optInt("rightsNums", 0) + "g能量");
                    }

                    totalEnergy += energyGain;
                    Statistics.addData(Statistics.DataType.COLLECTED, energyGain);
                }

                // 更新剩余次数：仅当响应明确带回 myFish.interactVO 时才采用，
                // 否则视为无法继续，安全退出避免死循环
                boolean remainUpdated = false;
                JSONObject myFishResult = touchJo.optJSONObject("myFish");
                if (myFishResult != null) {
                    JSONObject interactResult = myFishResult.optJSONObject("interactVO");
                    if (interactResult != null) {
                        remainTouchChance = interactResult.optInt("remainTouchChance", 0);
                        remainUpdated = true;
                    }
                }
                if (!remainUpdated) {
                    Log.record("海洋摸鱼🐟服务端未返回剩余摸鱼次数，结束摸鱼循环避免死循环");
                    break;
                }
                // 每次摸鱼之间随机停顿 1~3 秒，避免连续请求间隔过短触发风控
                if (remainTouchChance > 0) {
                    TimeUtil.sleep(1000L + (long) (Math.random() * 2000L));
                }
            }

            if (touchGuard >= MAX_TOUCH) {
                Log.record("海洋摸鱼🐟摸鱼循环达到上限[" + MAX_TOUCH + "]，强制退出（疑似服务端未正确递减剩余次数）");
            }

            if (touchCount > 0) {
                Log.forest("海洋摸鱼🐟本次共摸鱼" + touchCount + "次获得" + totalEnergy + "g能量");
                Toast.show("海洋摸鱼🐟获得" + totalEnergy + "g能量");
            }

        } catch (Throwable t) {
            Log.i(TAG, "antfishDrawFish err:");
            Log.printStackTrace(TAG, t);
        }
    }

    /**
     * 海洋摸鱼 · AI 翻牌（点赞）领绿色能量。
     *
     * <p><b>这个功能是干嘛的</b>：先「AI翻牌列表查询」拿到当前可翻的鱼牌，
     * 再对每张 {@code appraiseVO.canAppraise == true} 的牌调一次「AI翻牌」（点赞）；
     * 同一张牌按 赛季 + 图片 + 用户 去重，保证同一轮不会反复翻同一张牌。
     *
     * <p><b>产什么收益</b>：翻牌成功后服务端直接发放<b>绿色能量</b>
     * （奖励列表里 {@code extInfo.rewardType == "energy"} 的 {@code popup.rightsNums} 之和）。
     * 这份能量不落成能量球，因此不需要再回主页收球；这里累计后计入统计并按「收能量」记账。
     *
     * <p><b>循环出口</b>：剩余翻牌奖励次数 {@code appraiseRewardRemainNum} 用尽、
     * 这次翻牌没拿到能量、列表里已经没有可翻的牌，或者离线 / 线程被中断。
     *
     * <p><b>满额为什么还要单独记当天标记</b>：奖励次数领完后服务端<b>仍然</b>会返回
     * {@code canAppraise == true} 的鱼牌，只在本次循环里判停挡不住空点——本方法每一轮
     * 都会被 {@code run()} 调一次，不记标记的话每轮都要重拉一次列表、再对第一张牌空点一次。
     * 因此确认满额后用 {@link Status#flagToday(String)} 记下 {@code Ocean::FISH_APPRAISE_LIMIT}，
     * 当天后续轮次直接返回，不再发任何翻牌请求（标记随 status.json 每日重置自动清空）。
     */
    private void appraiseFish() {
        // 今日已确认满额：连列表都不查，避免每轮一次无意义的空点
        if (Status.hasFlagToday("Ocean::FISH_APPRAISE_LIMIT")) {
            return;
        }
        int earned = 0;
        // 去重键：seasonId:imageId:userId —— 同一张牌本轮只翻一次
        Set<String> attempted = new HashSet<>();
        try {
            while (!ApplicationHook.isOffline() && !Thread.currentThread().isInterrupted()) {
                JSONObject jo = new JSONObject(AntOceanRpcCall.queryNeedAppraiseFishList());
                if (!MessageUtil.checkResultCode(TAG, jo)) {
                    Log.error("AI翻牌列表查询失败#resultCode=" + jo.optString("resultCode")
                            + " resultDesc=" + jo.optString("resultDesc")
                            + " | 响应=" + MessageUtil.briefJson(jo));
                    return;
                }
                // 剩余翻牌奖励次数已用尽（字段缺失时按未知处理，不提前退出）
                if (jo.has("appraiseRewardRemainNum") && jo.optInt("appraiseRewardRemainNum", 0) <= 0) {
                    // 服务端已明确告知归零：记当天标记，后续轮次不必再来问一遍
                    Status.flagToday("Ocean::FISH_APPRAISE_LIMIT");
                    break;
                }
                JSONArray fishList = jo.optJSONArray("fishList");
                if (fishList == null || fishList.length() == 0) {
                    break;
                }
                boolean acted = false;
                for (int i = 0; i < fishList.length(); i++) {
                    JSONObject fish = fishList.optJSONObject(i);
                    if (fish == null) {
                        continue;
                    }
                    JSONObject appraiseVO = fish.optJSONObject("appraiseVO");
                    if (appraiseVO == null || !appraiseVO.optBoolean("canAppraise", false)) {
                        continue; // 这张牌不可翻
                    }
                    String seasonId = fish.optString("seasonId", "");
                    String imageId = fish.optString("imageId", "");
                    String targetUserId = fish.optString("userId", "");
                    if (seasonId.isEmpty() || imageId.isEmpty() || targetUserId.isEmpty()) {
                        continue; // 牌面缺少赛季 / 图片 / 用户标识，翻不了，跳过（避免发无效请求）
                    }
                    if (!attempted.add(seasonId + ":" + imageId + ":" + targetUserId)) {
                        continue; // 本轮已经翻过这张牌
                    }
                    JSONObject result = new JSONObject(AntOceanRpcCall.fishAppraise(seasonId, imageId, targetUserId));
                    if (!MessageUtil.checkResultCode(TAG, result)) {
                        // 「用户手绘的鱼才能被评价，换条试试」：这类牌不支持评价，跳过换下一条即可，不算失败
                        if ("FISH_NOT_SUPPORT_APPRAISE".equals(result.optString("resultCode", ""))) {
                            Log.i(TAG, "AI翻牌跳过不支持的鱼#" + result.optString("resultDesc", ""));
                            continue;
                        }
                        Log.error("AI翻牌失败#resultCode=" + result.optString("resultCode")
                                + " resultDesc=" + result.optString("resultDesc")
                                + " | 响应=" + MessageUtil.briefJson(result));
                        return;
                    }
                    JSONArray rewardList = result.optJSONArray("appraiseRewardList");
                    int amount = sumAppraiseEnergy(rewardList);
                    earned += amount;
                    acted = true;
                    // 连续翻牌之间留出随机停顿（1~2 秒），避免请求过密
                    TimeUtil.sleep(1000L + (long) (Math.random() * 1000L));
                    // 翻牌没拿到能量（例如今天奖励已领完）或剩余奖励次数归零 → 本轮到此为止
                    if (amount <= 0) {
                        // 翻牌成功却一条奖励都没有：这是「今日奖励次数已领完」的信号
                        // （服务端此时仍会推出可评的鱼），记当天标记，后续轮次不再空点。
                        // 若奖励列表里有东西、只是不是能量（拼图等，rightsNums>0），
                        // 则不下满额结论，避免把一天的点赞次数误封掉。
                        boolean anyReward = false;
                        for (int j = 0; rewardList != null && j < rewardList.length(); j++) {
                            JSONObject reward = rewardList.optJSONObject(j);
                            JSONObject extInfo = reward == null ? null : reward.optJSONObject("extInfo");
                            JSONObject popup = extInfo == null ? null : extInfo.optJSONObject("popup");
                            if (popup != null && popup.optInt("rightsNums", 0) > 0) {
                                anyReward = true;
                                break;
                            }
                        }
                        if (!anyReward) {
                            Status.flagToday("Ocean::FISH_APPRAISE_LIMIT");
                            Log.i(TAG, "AI翻牌：今日奖励次数已领完#当天不再翻牌");
                        }
                        return;
                    }
                    if (result.has("appraiseRewardRemainNum")
                            && result.optInt("appraiseRewardRemainNum", 0) <= 0) {
                        // 这一张就是今天最后一张：记标记，下一轮直接跳过
                        Status.flagToday("Ocean::FISH_APPRAISE_LIMIT");
                        return;
                    }
                }
                // 列表里一张可翻的牌都没有 → 退出，避免空转轮询
                if (!acted) {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.error("appraiseFish err:");
            Log.printStackTrace(TAG, t);
        } finally {
            // finally 保证中途 return 时也能把已获得的能量写日志、记账
            if (earned > 0) {
                Log.forest("海洋摸鱼🐟AI翻牌获得绿色能量" + earned + "g");
                Statistics.addData(Statistics.DataType.COLLECTED, earned);
                Statistics.save();
            }
        }
    }

    /**
     * 汇总一次翻牌的绿色能量收益：只认 {@code extInfo.rewardType == "energy"} 的奖励，
     * 取 {@code popup.rightsNums}（克数）累加；拼图 / 道具等其它奖励不计入能量。
     *
     * @param rewardList 翻牌响应里的 appraiseRewardList，可能为 null
     * @return 本次翻牌获得的绿色能量克数，没有能量奖励时返回 0
     */
    private static int sumAppraiseEnergy(JSONArray rewardList) {
        int amount = 0;
        if (rewardList == null) {
            return amount;
        }
        for (int i = 0; i < rewardList.length(); i++) {
            JSONObject reward = rewardList.optJSONObject(i);
            if (reward == null) {
                continue;
            }
            JSONObject extInfo = reward.optJSONObject("extInfo");
            if (extInfo == null || !"energy".equals(extInfo.optString("rewardType", ""))) {
                continue;
            }
            JSONObject popup = extInfo.optJSONObject("popup");
            if (popup != null) {
                amount += popup.optInt("rightsNums", 0);
            }
        }
        return amount;
    }

}
