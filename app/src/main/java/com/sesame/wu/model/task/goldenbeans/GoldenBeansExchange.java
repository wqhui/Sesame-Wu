package com.sesame.wu.model.task.goldenbeans;

import org.json.JSONObject;

import com.sesame.wu.util.Log;
import com.sesame.wu.util.Status;

/**
 * 金豆兑换处理。
 * <p>
 * 两个入口共用 {@code com.alipay.goldenbean.manureExchange} 接口：农场入口消耗肥料，
 * 芝麻炼金入口消耗芝麻粒。请求参数 exchangeBeanAmount 表示希望换到的金豆数量，
 * 实际到账以响应中的 beanDelta 为准。
 * <p>
 * 兑换量 = min(服务端可兑换额度, 用户配置的单日上限剩余)；上限为 0 表示不限制。
 */
public final class GoldenBeansExchange {

    /** 当日肥料换豆已获得的金豆数（与芝麻粒路径语义对齐；农场入口费:豆=1:1） */
    private static final String FLAG_MANURE_AMOUNT = "goldenBeans::manureExchangeBeanAmount";
    /** 当日肥料换豆已确认没得换（服务端额度用尽或已达自设上限）：后续轮次不再查资格 */
    private static final String FLAG_MANURE_FULL = "goldenBeans::manureExchangeDone";
    /** 当日芝麻粒换豆已获得的金豆数 */
    private static final String FLAG_SESAME_BEAN_AMOUNT = "goldenBeans::sesameExchangeBeanAmount";
    /** 芝麻粒换豆已达当日上限：打过标记后当天不再查询资格，避免每轮白打接口 */
    private static final String FLAG_SESAME_FULL = "goldenBeans::sesameExchangeFull";

    private GoldenBeansExchange() {
    }

    /**
     * 肥料换豆（农场入口）。
     * <p>上限与记账口径都是<b>金豆数</b>（不是肥料数）。农场入口费:豆=1:1，
     * 所以数值上与肥料一致，但配置项名称按金豆表述以免误解。
     *
     * @param dailyLimit 单日可兑换金豆数上限，0 表示不限
     */
    public static void exchangeManure(int interval, int dailyLimit) {
        try {
            // 当天已确认没得换：不再查资格，省一次接口
            if (Status.hasFlagToday(FLAG_MANURE_FULL)) {
                return;
            }
            JSONObject indexJo = GoldenBeansSupport.parse(goldenbeansRpcCall.home());
            if (!GoldenBeansSupport.ok(indexJo)) {
                Log.goldenBeans("金豆换豆⚠️资格查询失败[" + GoldenBeansSupport.describe(indexJo) + "]");
                return;
            }
            JSONObject info = indexJo.optJSONObject("manureExchangeInfo");
            if (info == null) {
                Log.goldenBeans("金豆换豆⚠️响应缺少manureExchangeInfo");
                return;
            }
            boolean farmOpened = info.optBoolean("farmOpened", false);
            boolean pageOpened = info.optBoolean("pageOpened", false);
            boolean taobaoBinding = info.optBoolean("taobaoBinding", false);
            int currentManure = info.optInt("currentManure", 0);
            int effectiveExchangeManure = info.optInt("effectiveExchangeManure", 0);
            int minExchangeAmount = info.optInt("minExchangeAmount", 0);
            int remainQuota = info.optInt("remainQuota", 0);
            // 农场入口费:豆汇率，当前为1:1；显式乘入与芝麻粒路径保持一致
            int beanReward = info.optInt("beanReward", 1);

            if (!farmOpened || !pageOpened || !taobaoBinding) {
                Log.record("金豆换豆⚠️资格未满足#跳过");
                return;
            }
            if (minExchangeAmount <= 0) {
                Log.record("金豆换豆⚠️最低兑换量无效#跳过");
                return;
            }

            int exchangedToday = Status.getIntFlagToday(FLAG_MANURE_AMOUNT);
            // 服务端可兑换金豆：(当前肥料 / 有效可兑换量) × beanReward / 剩余额度 三者最小值，再按用户上限收敛
            // beanReward=1(1:1)，此处显式乘入以与芝麻粒路径对齐，后续汇率变化时无需改调用方
            long serverLimitLong = Math.min((long) remainQuota,
                    Math.min((long) currentManure * beanReward, (long) effectiveExchangeManure * beanReward));
            long userRemaining = dailyLimit > 0
                    ? (long) Math.max(dailyLimit - exchangedToday, 0) : Long.MAX_VALUE;
            long availableLong = Math.max(Math.min(serverLimitLong, userRemaining), 0);
            int reserved = (int) Math.min(availableLong, Integer.MAX_VALUE);
            if (reserved <= 0) {
                if (remainQuota <= 0 || userRemaining <= 0) {
                    // 服务端额度用尽 / 已达自设每日上限：本地记下，后续轮次不再查资格
                    Status.flagToday(FLAG_MANURE_FULL);
                    Log.record("金豆换豆⏸️今日额度已用完#后续不再查询");
                } else {
                    Log.record("金豆换豆⏸️可兑换额度不足#跳过");
                }
                return;
            }
            if (reserved < minExchangeAmount) {
                Log.record("金豆换豆⏸️可兑换[" + reserved + "]低于服务端最低["
                        + minExchangeAmount + "]#本轮不换");
                return;
            }

            GoldenBeansSupport.pause(interval);
            JSONObject exchangeResponse = GoldenBeansSupport.parse(goldenbeansRpcCall.exchangeBean(reserved));
            if (!GoldenBeansSupport.ok(exchangeResponse)) {
                Log.goldenBeans("金豆换豆⚠️失败[" + GoldenBeansSupport.describe(exchangeResponse) + "]");
                return;
            }
            int beanDelta = exchangeResponse.optInt("beanDelta", 0);
            if (beanDelta <= 0) {
                Log.goldenBeans("金豆换豆⚠️响应缺少有效beanDelta#不记录额度");
                return;
            }
            Log.goldenBeans("金豆换豆🌱请求[" + reserved + "豆]消耗["
                    + exchangeResponse.optInt("manureCost", -1) + "肥料]#获得[" + beanDelta + "豆]");
            Status.setIntFlagToday(FLAG_MANURE_AMOUNT, exchangedToday + beanDelta);
            GoldenBeansSupport.pause(interval);
            goldenbeansRpcCall.pull("JAR_INFO", "EXCHANGE_MANURE", "TASK_LIST");
        } catch (Throwable th) {
            Log.i(GoldenBeansSupport.TAG, "exchangeManure err:");
            Log.printStackTrace(GoldenBeansSupport.TAG, th);
        }
    }

    /**
     * 芝麻粒换豆（芝麻炼金入口）。
     *
     * @param dailyBeanLimit 单日可兑换金豆数上限，0 表示不限
     */
    public static void exchangeSesame(int interval, int dailyBeanLimit) {
        try {
            // 当天已确认换满：不再查询资格，省一次接口也省一条日志
            if (Status.hasFlagToday(FLAG_SESAME_FULL)) {
                return;
            }
            JSONObject indexJo = GoldenBeansSupport.parse(goldenbeansRpcCall.homeOf(
                    GoldenBeansEntry.ALCHEMY.bizType, GoldenBeansEntry.ALCHEMY.source));
            if (!GoldenBeansSupport.ok(indexJo)) {
                Log.goldenBeans("金豆芝麻粒换豆⚠️资格查询失败[" + GoldenBeansSupport.describe(indexJo) + "]");
                return;
            }
            JSONObject info = indexJo.optJSONObject("manureExchangeInfo");
            if (info == null) {
                Log.goldenBeans("金豆芝麻粒换豆⚠️响应缺少manureExchangeInfo");
                return;
            }
            boolean pageOpened = info.optBoolean("pageOpened", false);
            int beanReward = info.optInt("beanReward", 0);
            int currentManure = info.optInt("currentManure", 0);
            int effectiveExchangeManure = info.optInt("effectiveExchangeManure", 0);
            int minExchangeAmount = info.optInt("minExchangeAmount", 0);
            int remainQuota = info.optInt("remainQuota", 0);
            int exchangedToday = Status.getIntFlagToday(FLAG_SESAME_BEAN_AMOUNT);

            // 服务端可兑换金豆：剩余额度 / 当前芝麻粒可换 / 有效芝麻粒可换 三者最小值，再按用户上限收敛
            long serverLimit = Math.min((long) remainQuota,
                    Math.min((long) currentManure * beanReward, (long) effectiveExchangeManure * beanReward));
            long userRemaining = dailyBeanLimit > 0
                    ? Math.max(dailyBeanLimit - exchangedToday, 0) : Long.MAX_VALUE;
            long available = Math.max(Math.min(serverLimit, userRemaining), 0);
            // beanReward 是「1 芝麻粒可换的金豆数」，所以兑换数量必须是它的整数倍，
            // 否则等价于要换 12.5 个芝麻粒，服务端会拒为「兑换数量不正确」。
            // 例：单日上限 1000、beanReward 80 → 实际兑换 960（12 个芝麻粒）。
            if (beanReward > 0) {
                available = available / beanReward * beanReward;
            }

            Log.goldenBeans("金豆芝麻粒换豆资格🔍页面[" + pageOpened + "]芝麻粒[" + currentManure
                    + "]可换芝麻粒[" + effectiveExchangeManure + "]单粒换豆[" + beanReward
                    + "]最低兑换[" + minExchangeAmount + "]剩余额度[" + remainQuota
                    + "]单日上限[" + (dailyBeanLimit > 0 ? String.valueOf(dailyBeanLimit) : "不限")
                    + "]今日已换[" + exchangedToday + "]可兑换[" + available + "]");
            if (available <= 0) {
                // 服务端额度/芝麻粒已用尽：当天不再查询
                if (!Status.hasFlagToday(FLAG_SESAME_FULL)) {
                    Log.record("金豆芝麻粒换豆✅今日额度已用尽，今天不再查询");
                    Status.flagToday(FLAG_SESAME_FULL);
                }
                return;
            }

            if (!pageOpened || beanReward <= 0 || minExchangeAmount <= 0) {
                Log.record("金豆芝麻粒换豆⏸️服务端资格未满足#跳过");
                return;
            }
            if (available < minExchangeAmount) {
                Log.record("金豆芝麻粒换豆⏸️可兑换[" + available + "]低于服务端最低["
                        + minExchangeAmount + "]#本轮不换");
                return;
            }

            int exchangeBeanAmount = (int) Math.min(available, Integer.MAX_VALUE);
            GoldenBeansSupport.pause(interval);
            JSONObject exchangeResponse = GoldenBeansSupport.parse(goldenbeansRpcCall.exchangeBeanOf(
                    GoldenBeansEntry.ALCHEMY.bizType, GoldenBeansEntry.ALCHEMY.source, exchangeBeanAmount));
            if (!GoldenBeansSupport.ok(exchangeResponse)) {
                Log.goldenBeans("金豆芝麻粒换豆⚠️失败[" + GoldenBeansSupport.describe(exchangeResponse) + "]");
                return;
            }
            int beanDelta = exchangeResponse.optInt("beanDelta", 0);
            if (beanDelta <= 0) {
                Log.goldenBeans("金豆芝麻粒换豆⚠️响应缺少有效beanDelta#不记录额度");
                return;
            }

            GoldenBeansSupport.pause(interval);
            JSONObject syncResponse = GoldenBeansSupport.parse(goldenbeansRpcCall.pullOf(
                    GoldenBeansEntry.ALCHEMY.bizType, GoldenBeansEntry.ALCHEMY.source,
                    "JAR_INFO", "EXCHANGE_MANURE", "TASK_LIST"));
            if (!GoldenBeansSupport.ok(syncResponse)) {
                Log.goldenBeans("金豆芝麻粒换豆⚠️回查失败[" + GoldenBeansSupport.describe(syncResponse) + "]");
                return;
            }
            JSONObject afterInfo = syncResponse.optJSONObject("manureExchangeInfo");
            Status.setIntFlagToday(FLAG_SESAME_BEAN_AMOUNT, exchangedToday + beanDelta);
            Log.goldenBeans("金豆芝麻粒换豆🌾请求[" + exchangeBeanAmount + "]消耗["
                    + exchangeResponse.optInt("manureCost", -1) + "芝麻粒]#获得[" + beanDelta + "豆]"
                    + "剩余芝麻粒["
                    + (afterInfo != null ? afterInfo.optInt("currentManure", -1) : -1) + "]");
        } catch (Throwable th) {
            Log.i(GoldenBeansSupport.TAG, "exchangeSesame err:");
            Log.printStackTrace(GoldenBeansSupport.TAG, th);
        }
    }
}
