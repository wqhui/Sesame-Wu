package com.sesame.wu.rpc.bridge;

import org.json.JSONException;
import org.json.JSONObject;
import com.sesame.wu.data.RuntimeInfo;
import com.sesame.wu.entity.RpcEntity;
import com.sesame.wu.hook.ApplicationHook;
import com.sesame.wu.model.normal.base.BaseModel;
import com.sesame.wu.rpc.intervallimit.RpcIntervalLimit;
import com.sesame.wu.util.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

public class OldRpcBridge implements RpcBridge {

    private static final String TAG = OldRpcBridge.class.getSimpleName();

    private ClassLoader loader;

    private Class<?> h5PageClazz;

    private Method rpcCallMethod;

    private Method getResponseMethod;

    private Object curH5PageImpl;

    @Override
    public RpcVersion getVersion() {
        return RpcVersion.NEW;
    }

    public void load() throws Exception {
        loader = ApplicationHook.getClassLoader();
        try {
            h5PageClazz = loader.loadClass(ClassUtil.H5PAGE_NAME);
            Log.i(TAG, "rpc loadClass successfully");
        } catch (ClassNotFoundException t) {
            Log.i(TAG, "rpc loadClass err:");
            Log.printStackTrace(TAG, t);
            throw new RuntimeException(t);
        } catch (Throwable t) {
            Log.i(TAG, "rpc loadClass err:");
            Log.printStackTrace(TAG, t);
            throw t;
        }
        if (rpcCallMethod == null) {
            try {
                rpcCallMethod = loader.loadClass("com.alipay.mobile.nebulaappproxy.api.rpc.H5RpcUtil").getMethod(
                        "rpcCall", String.class, String.class, String.class,
                        boolean.class, loader.loadClass(ClassUtil.JSON_OBJECT_NAME), String.class, boolean.class, h5PageClazz,
                        int.class, String.class, boolean.class, int.class, String.class);
                getResponseMethod = loader.loadClass("com.alipay.mobile.nebulaappproxy.api.rpc.H5Response").getMethod("getResponse");
                Log.i(TAG, "get oldRpcCallMethod successfully");
            } catch (Exception e) {
                Log.i(TAG, "get oldRpcCallMethod err:");
                throw e;
            }
        }
    }

    @Override
    public void unload() {
        getResponseMethod = null;
        rpcCallMethod = null;
        h5PageClazz = null;
        loader = null;
    }

    public String requestString(RpcEntity rpcEntity, int tryCount, int retryInterval) {
        RpcEntity resRpcEntity = requestObject(rpcEntity, tryCount, retryInterval);
        if (resRpcEntity != null) {
            return resRpcEntity.getResponseString();
        }
        return null;
    }

    @Override
    public RpcEntity requestObject(RpcEntity rpcEntity, int tryCount, int retryInterval) {
        if (ApplicationHook.isOffline()) {
            return null;
        }
        // 账号会话已切换：拦截在途任务的请求，避免打到新账号
        if (!AccountSession.isCurrentThreadAllowed()) {
            Log.i(TAG, "账号会话已切换，拦截在途任务的请求");
            return null;
        }
        int id = rpcEntity.hashCode();
        String method = rpcEntity.getRequestMethod();
        String args = rpcEntity.getRequestData();
        try {
            int count = 0;
            do {
                count++;
                Object resp;
                try {
                    RpcIntervalLimit.enterIntervalLimit(method);
                    if (rpcCallMethod.getParameterTypes().length == 12) {
                        resp = rpcCallMethod.invoke(
                                null, method, args, "", true, null, null, false, curH5PageImpl, 0, "", false, -1);
                    } else {
                        resp = rpcCallMethod.invoke(
                                null, method, args, "", true, null, null, false, curH5PageImpl, 0, "", false, -1, "");
                    }
                } catch (Throwable t) {
                    rpcEntity.setError();
                    Log.error("old rpc request | id: " + id + " | method: " + method + " err:");
                    Log.printStackTrace(t);
                    if (t instanceof InvocationTargetException) {
                        Throwable cause = t.getCause();
                        if (cause != null) {
                            String msg = cause.getMessage();
                            if (!StringUtil.isEmpty(msg)) {
                                if (msg.contains("登录超时")) {
                                    if (!ApplicationHook.isOffline()) {
                                        ApplicationHook.setOffline(true);
                                        NotificationUtil.updateStatusText("登录超时");
                                        if (BaseModel.getTimeoutRestart().getValue()) {
                                            Log.record("尝试重新登录");
                                            ApplicationHook.reLoginByBroadcast();
                                        }
                                    }
                                } else if (msg.contains("[1004]") && "alipay.antmember.forest.h5.collectEnergy".equals(method)) {
                                    if (BaseModel.getWaitWhenException().getValue() > 0) {
                                        long waitTime = System.currentTimeMillis() + BaseModel.getWaitWhenException().getValue();
                                        RuntimeInfo.getInstance().put(RuntimeInfo.RuntimeInfoKey.ForestPauseTime, waitTime);
                                        NotificationUtil.updateStatusText("异常");
                                        Log.record("触发异常,等待至" + TimeUtil.getCommonDate(waitTime));
                                    }
                                    if (retryInterval < 0) {
                                        try {
                                            Thread.sleep(600 + RandomUtil.delay());
                                        } catch (InterruptedException e) {
                                            Log.printStackTrace(e);
                                        }
                                    } else if (retryInterval > 0) {
                                        try {
                                            Thread.sleep(retryInterval);
                                        } catch (InterruptedException e) {
                                            Log.printStackTrace(e);
                                        }
                                    }
                                } else if (msg.contains("MMTPException")) {
                                    try {
                                        String jsonString = "{\"resultCode\":\"FAIL\",\"memo\":\"MMTPException\",\"resultDesc\":\"MMTPException\"}";
                                        rpcEntity.setResponseObject(new JSONObject(jsonString), jsonString);
                                        return rpcEntity;
                                    } catch (JSONException e) {
                                        Log.printStackTrace(e);
                                    }
                                    if (retryInterval < 0) {
                                        try {
                                            Thread.sleep(600 + RandomUtil.delay());
                                        } catch (InterruptedException e) {
                                            Log.printStackTrace(e);
                                        }
                                    } else if (retryInterval > 0) {
                                        try {
                                            Thread.sleep(retryInterval);
                                        } catch (InterruptedException e) {
                                            Log.printStackTrace(e);
                                        }
                                    }
                                    continue;
                                }
                            }
                        }
                    }
                    return null;
                }
                try {
                    String resultStr = (String) getResponseMethod.invoke(resp);
                    JSONObject resultObject = new JSONObject(resultStr);
                    rpcEntity.setResponseObject(resultObject, resultStr);
                    // 风控硬阻塞（1009 / 访问受限）：被拦后官方连只读查询也不放行，
                    // 必须全局停机而不是拉黑任务——拉黑单个任务没有意义（别的任务照样被拦），
                    // 且风控是临时的，拉黑会变成永久跳过。
                    if (TaskBlacklist.isHardBlocked(resultObject)) {
                        if (!ApplicationHook.isOffline()) {
                            ApplicationHook.setOffline(true);
                            NotificationUtil.updateStatusText("命中风控，已暂停");
                            Log.record("命中风控(1009/访问受限)，已进入离线模式");
                        }
                        return null;
                    }
                    if (resultObject.optString("memo", "").contains("系统繁忙")) {
                        ApplicationHook.setOffline(true);
                        NotificationUtil.updateStatusText("系统繁忙，可能需要滑动验证");
                        Log.record("系统繁忙，可能需要滑动验证");
                        return null;
                    }
                    if (!resultObject.optBoolean("success")
                            && !resultObject.optBoolean("isSuccess")) {
                        rpcEntity.setError();
                        String oldResp = rpcEntity.getResponseString();
                        if (com.sesame.wu.util.MessageUtil.isNetworkErrorText(oldResp)) {
                            Log.record("⚠️网络波动 | id: " + id + " | method: " + method + " | data: " + oldResp);
                        } else {
                            Log.error("old rpc response | id: " + id + " | method: " + method + " args: " + args + " | data:" + oldResp);
                        }
                    }
                    return rpcEntity;
                } catch (Throwable t) {
                    Log.error("old rpc response | id: " + id + " | method: " + method + " get err:");
                }
                return null;
            } while (count < tryCount);
            return null;
        } finally {
            Log.i("Old RPC\n方法: " + method + "\n参数: " + args + "\n数据: " + rpcEntity.getResponseString() + "\n");
        }
    }

}
