package com.sesame.wu.mtop.intervallimit;

import com.sesame.wu.rpc.intervallimit.DefaultIntervalLimit;
import com.sesame.wu.rpc.intervallimit.FixedOrRangeIntervalLimit;
import com.sesame.wu.rpc.intervallimit.IntervalLimit;
import com.sesame.wu.util.TimeUtil;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MTOP 接口限流表。
 * 与 RpcIntervalLimit 结构一致，但独立存储，互不影响。
 */
public class MtopIntervalLimit {

    /**
     * 未单独配置的 MTOP 接口用全局间隔。
     *
     * <p>原来写死 {@code DefaultIntervalLimit(50)}——50ms 太短，小游戏上报会在服务端
     * 留下明显的机器特征。改成跟随设置里的「全局请求间隔」，与其它 RPC 一致，
     * 并且每次取值都重新读配置，改完设置立即生效。
     */
    private static final IntervalLimit DEFAULT_LIMIT = new IntervalLimit() {
        private volatile long time = 0L;

        @Override
        public Integer getInterval() {
            int min = com.sesame.wu.model.normal.base.BaseModel.getGlobalRpcIntervalMin();
            int max = com.sesame.wu.model.normal.base.BaseModel.getGlobalRpcIntervalMax();
            if (min < 0) {
                min = 0;
            }
            if (max < min) {
                max = min;
            }
            return max == min ? min : com.sesame.wu.util.RandomUtil.nextInt(min, max + 1);
        }

        @Override
        public Long getTime() {
            return time;
        }

        @Override
        public void setTime(Long time) {
            this.time = time == null ? 0L : time;
        }
    };

    private static final Map<String, IntervalLimit> MTOP_LIMIT_MAP = new ConcurrentHashMap<>();

    public static synchronized void addIntervalLimit(String apiName, Integer interval) {
        MTOP_LIMIT_MAP.put(apiName, new DefaultIntervalLimit(interval));
    }

    public static synchronized void addIntervalLimit(String apiName, String fixedOrRange) {
        MTOP_LIMIT_MAP.put(apiName, new FixedOrRangeIntervalLimit(fixedOrRange, 0, Integer.MAX_VALUE));
    }

    public static synchronized void addIntervalLimit(String apiName, IntervalLimit intervalLimit) {
        MTOP_LIMIT_MAP.put(apiName, intervalLimit);
    }

    public static synchronized void updateIntervalLimit(String apiName, Integer interval) {
        MTOP_LIMIT_MAP.put(apiName, new DefaultIntervalLimit(interval));
    }

    public static synchronized void updateIntervalLimit(String apiName, IntervalLimit intervalLimit) {
        MTOP_LIMIT_MAP.put(apiName, intervalLimit);
    }

    public static synchronized void clearIntervalLimit() {
        MTOP_LIMIT_MAP.clear();
    }

    public static void enterIntervalLimit(String apiName) {
        IntervalLimit intervalLimit = MTOP_LIMIT_MAP.get(apiName);
        if (intervalLimit == null) {
            intervalLimit = DEFAULT_LIMIT;
        }
        synchronized (intervalLimit) {
            long sleep = intervalLimit.getInterval() - System.currentTimeMillis() + intervalLimit.getTime();
            if (sleep > 0) {
                TimeUtil.sleep(sleep);
            }
            intervalLimit.setTime(System.currentTimeMillis());
        }
    }
}
