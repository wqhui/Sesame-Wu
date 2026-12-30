package com.sesame.wu.model.task.antForestPatrol;

import com.sesame.wu.hook.ApplicationHook;
import com.sesame.wu.util.RandomUtil;

/**
 * 保护地巡护（新版动物伙伴）接口封装。
 * <p>
 * 仅包含「动物伙伴领取能量 / 自动派遣 / 保护证书兑换」这条独立能力链路所需接口，
 * 沿用仓库既有约定：source 放在请求体内，不额外附加 header。
 */
public class AntForestPatrolRpcCall {

    private static final String MONOPOLY_SOURCE = "monopoly_home_popup";
    private static final String FOREST_SOURCE = "chInfo_ch_appcenter__chsub_9patch";

    private static String uniqueId() {
        return System.currentTimeMillis() + RandomUtil.getRandomString(8);
    }

    /** 查询新版巡护入口（含动物候选列表 creatureList） */
    public static String queryMonopolyEntryInfo() {
        String args1 = "[{\"source\":\"" + MONOPOLY_SOURCE + "\",\"uniqueId\":\"" + uniqueId() + "\"}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.queryMonopolyEntryInfo", args1);
    }

    /** 新版保护地：地图页（含全部保护地列表 regionList 与当前保护地展区） */
    public static String queryMonopolyMapPage() {
        String args = "[{\"source\":\"monopoly_home_animal\",\"uniqueId\":\"" + uniqueId() + "\"}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.queryMonopolyMapPage", args);
    }

    /** 新版保护地：切换当前巡护的保护地（regionCode 为查询地图页得到的区域码） */
    public static String switchMonopolyRegion(String regionCode) {
        String args = "[{\"regionCode\":\"" + regionCode
                + "\",\"source\":\"monopoly_home_animal\",\"uniqueId\":\"" + uniqueId() + "\"}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.switchMonopolyRegion", args);
    }

    /** 查询当前占用中的动物伙伴（含可领取能量状态） */
    public static String queryUsingCreatureInfo(String uid) {
        String args1 = "[{\"source\":\"" + FOREST_SOURCE + "\",\"targetUserId\":\"" + uid
                + "\",\"uniqueId\":\"" + uniqueId() + "\",\"version\":\"20260623\"}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.queryUsingCreatureInfo", args1);
    }

    /**
     * 领取新版动物伙伴派遣能量
     *
     * @param creatureCode 动物标识
     * @param shortDay     服务端下发的日期标识（yesterdayShortDay）
     */
    public static String collectMonopolyCreatureEnergy(String creatureCode, String shortDay) {
        String args1 = "[{\"creatureCode\":\"" + creatureCode + "\",\"shortDay\":\"" + shortDay
                + "\",\"source\":\"" + FOREST_SOURCE + "\",\"uniqueId\":\"" + uniqueId() + "\"}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.collectMonopolyCreatureEnergy", args1);
    }

    /**
     * 派遣新版动物伙伴
     *
     * @param creatureCode 动物标识
     */
    public static String assignMonopolyCreature(String creatureCode) {
        String args1 = "[{\"creatureCode\":\"" + creatureCode
                + "\",\"secondConfirm\":false,\"source\":\"" + MONOPOLY_SOURCE
                + "\",\"uniqueId\":\"" + uniqueId() + "\"}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.assignMonopolyCreature", args1);
    }

    /**
     * 查询保护证书可兑换资格
     *
     * @param projectId 证书项目标识（来自巡护地图下发链接）
     */
    public static String queryCertificate(String projectId) {
        String args1 = "[{\"projectId\":\"" + projectId
                + "\",\"source\":\"monopoly_auto_exchange\",\"version\":\"20240704\"}]";
        return ApplicationHook.requestString("alipay.antforest.forest.h5.queryTreeForExchange", args1);
    }

    /**
     * 兑换保护证书
     *
     * @param projectId 证书项目标识
     */
    public static String exchangeCertificate(long projectId) {
        String args1 = "[{\"projectId\":" + projectId
                + ",\"source\":\"monopoly_auto_exchange\",\"sToken\":\"" + System.currentTimeMillis()
                + "\",\"userManualSelect\":false,\"version\":\"20230501\"}]";
        return ApplicationHook.requestString("alipay.antmember.forest.h5.exchangeTree", args1);
    }

    /** 领取新版巡护首页机会道具 */
    public static String triggerMonopolyHomeProps() {
        String args1 = "[{\"source\":\"" + MONOPOLY_SOURCE + "\",\"uniqueId\":\"" + uniqueId() + "\"}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.triggerHomePageProps", args1);
    }

    /** 新版巡护掷骰子 */
    public static String rollMonopolyDice(boolean guideRoll) {
        String ext = guideRoll ? ",\"extParams\":\"{\\\"guideRoll\\\":true,\\\"source\\\":\\\"newUserGuide\\\"}\"" : "";
        String args1 = "[{\"source\":\"" + MONOPOLY_SOURCE + "\",\"uniqueId\":\"" + uniqueId()
                + "\"" + ext + "}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.rollDice", args1);
    }

    /** 确认新版巡护事件（慈善/特殊事件） */
    public static String confirmMonopolyEvent(String eventId, String actionKey) {
        String args1 = "[{\"source\":\"" + MONOPOLY_SOURCE + "\",\"uniqueId\":\"" + uniqueId()
                + "\",\"eventId\":\"" + eventId + "\",\"status\":\"CONFIRMED\""
                + ",\"decisionData\":{\"actionKey\":\"" + actionKey
                + "\",\"source\":\"ROLL_DICE_STEP\"}}]";
        return ApplicationHook.requestString("alipay.antisle.monopoly.h5.eventConfirm", args1);
    }

    /** 查询新版巡护任务列表（大富翁任务） */
    public static String listMonopolyTasks(String regionCode, String sceneCode) {
        // regionCode 必须放在 extend 内，服务端才按区域返回完整任务列表
        String args1 = "[{\"extend\":{\"regionCode\":\"" + regionCode + "\"},\"sceneCode\":\"" + sceneCode
                + "\",\"source\":\"ANTFOREST\",\"requestType\":\"RPC\""
                + ",\"zoneId\":\"Asia/Shanghai\",\"uniqueId\":\"" + uniqueId() + "\"}]";
        return ApplicationHook.requestString("com.alipay.antieptask.listTaskopengreen", args1);
    }

    /** 完成新版巡护浏览类任务 */
    public static String finishMonopolyTask(String taskType, String sceneCode) {
        String outBizNo = taskType + "_" + System.currentTimeMillis() + "_" + RandomUtil.getRandomString(8);
        String args1 = "[{\"taskType\":\"" + taskType + "\",\"sceneCode\":\"" + sceneCode
                + "\",\"source\":\"ANTFOREST\",\"requestType\":\"H5\""
                + ",\"outBizNo\":\"" + outBizNo + "\"}]";
        return ApplicationHook.requestString("com.alipay.antieptask.finishTaskopengreen", args1);
    }

    /** 领取新版巡护任务奖励 */
    public static String receiveMonopolyTask(String taskType, String sceneCode) {
        String args1 = "[{\"taskType\":\"" + taskType + "\",\"sceneCode\":\"" + sceneCode
                + "\",\"source\":\"ANTFOREST\",\"requestType\":\"RPC\""
                + ",\"ignoreLimit\":false}]";
        return ApplicationHook.requestString("com.alipay.antieptask.receiveTaskAwardopengreen", args1);
    }
}
