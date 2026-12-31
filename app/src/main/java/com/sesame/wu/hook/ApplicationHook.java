package com.sesame.wu.hook;

import static com.sesame.wu.hook.SimplePageManager.addHandler;
import static com.sesame.wu.hook.SimplePageManager.enableWindowMonitoring;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import com.sesame.wu.util.compat.XC_MethodHook;

import com.sesame.wu.util.XHelpers;
import com.sesame.wu.util.compat.XC_LoadPackage;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import java.util.Objects;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.sesame.wu.util.compat.XC_MethodReplacement;
import com.sesame.wu.BuildConfig;
import com.sesame.wu.data.AppConfig;
import com.sesame.wu.data.ConfigV2;
import com.sesame.wu.data.Model;
import com.sesame.wu.data.TokenConfig;
import com.sesame.wu.data.task.BaseTask;
import com.sesame.wu.data.task.ModelTask;
import com.sesame.wu.entity.AlipayVersion;
import com.sesame.wu.entity.FriendWatch;
import com.sesame.wu.entity.RpcEntity;
import com.sesame.wu.model.base.TaskCommon;
import com.sesame.wu.model.extensions.TestRpc;
import com.sesame.wu.model.normal.base.BaseModel;
import com.sesame.wu.model.task.antMember.AntMemberRpcCall;
import com.sesame.wu.rpc.bridge.NewRpcBridge;
import com.sesame.wu.rpc.bridge.OldRpcBridge;
import com.sesame.wu.rpc.bridge.RpcBridge;
import com.sesame.wu.rpc.bridge.RpcVersion;
import com.sesame.wu.rpc.intervallimit.RpcIntervalLimit;
import com.sesame.wu.util.ClassUtil;
import com.sesame.wu.util.FileUtil;
import com.sesame.wu.util.Log;
import com.sesame.wu.util.NotificationUtil;
import com.sesame.wu.util.PermissionUtil;
import com.sesame.wu.util.Statistics;
import com.sesame.wu.util.Status;
import com.sesame.wu.util.StringUtil;
import com.sesame.wu.util.TimeUtil;
import com.sesame.wu.util.idMap.UserIdMap;
import lombok.Getter;

/**
 * Sesame-Wu 核心业务（框架无关）。
 *
 * <p>不依赖 libxposed 或传统 Xposed 任何 API：仅通过
 * {@link com.sesame.wu.util.XHelpers} 与
 * {@link com.sesame.wu.util.compat.XC_MethodHook} 等自研兼容层完成 hook。
 * 两种运行时（API 102 现代版 / API ≤93 传统版）的入口类负责把
 * {@link #handleLoadPackage(com.sesame.wu.util.compat.XC_LoadPackage.LoadPackageParam)}
 * 接到各自框架。
 */
public class ApplicationHook {

    private static final String TAG = ApplicationHook.class.getSimpleName();

    @Getter
    private static final String modelVersion = BuildConfig.VERSION_NAME;

    private static final Map<Object, Object[]> rpcHookMap = new ConcurrentHashMap<>();

    private static final Map<String, PendingIntent> wakenAtTimeAlarmMap = new ConcurrentHashMap<>();

    @Getter
    private static ClassLoader classLoader = null;

    @Getter
    private static Object microApplicationContextObject = null;

    // 新增：全局静态变量，存储当前进程名
    public static String processName; // 供其他方法（如 startIfNeeded）调用

    @Getter
    private static Context context = null; // 全局上下文，对应 Kotlin 的 appContext
    @SuppressLint("StaticFieldLeak")
    private static Service service; // 目标 Service 实例，也是 Context 子类

    @Getter
    private static AlipayVersion alipayVersion = new AlipayVersion("");

    /** 宿主全局 Context（未就绪时为 null），供拉起游戏等需要 Context 的场景使用 */
    public static android.content.Context getContext() {
        return context;
    }

    /** 宿主 ClassLoader：反射宿主内部类时用 */
    public static ClassLoader getClassLoader() {
        return classLoader;
    }

    /** 当前宿主版本号字符串；未注入时返回空串（厂商上报拼 User-Agent 用） */
    public static String getAlipayVersionString() {
        AlipayVersion ver = alipayVersion;
        return ver == null ? "" : ver.getVersionString();
    }

    @Getter
    private static volatile boolean hooked = false;

    private static volatile boolean init = false;

    /** 标记一次重载是否正在进行，避免重载期间被主线程反复丢后台线程造成重复初始化 */
    private static volatile boolean initializing = false;

    private static volatile Calendar dayCalendar;

    @Getter
    private static volatile boolean offline = false;

    @Getter
    private static final AtomicInteger reLoginCount = new AtomicInteger(0);

    @Getter
    private static Handler mainHandler;

    private static BaseTask mainTask;

    private static RpcBridge rpcBridge;

    @Getter
    private static RpcVersion rpcVersion;

    private static PowerManager.WakeLock wakeLock;

    private static PendingIntent alarm0Pi;

    private static XC_MethodHook.Unhook rpcRequestUnhook;

    private static XC_MethodHook.Unhook rpcResponseUnhook;

    // 抓包(HTTP/WebView)相关 hook 句柄与安装标记,用于卸载与幂等安装
    private static XC_MethodHook.Unhook webviewCaptureUnhook;

    private static XC_MethodHook.Unhook okhttpCaptureUnhook;

    private static volatile boolean captureHooksInstalled = false;

    private static BroadcastReceiver broadcastReceiver = null;

    private static volatile boolean broadcastReceiverRegistered = false;

    public static void setOffline(boolean offline) {
        ApplicationHook.offline = offline;
    }

    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // 先提取进程名并赋值给全局变量
        processName = lpparam.processName; // 新增：将 Xposed 提供的进程名赋值给全局变量
        // 子进程（:lite* 等小游戏容器）：授权码只能在容器进程里取，这里起一个 worker 替主进程取码
        if (ClassUtil.PACKAGE_NAME.equals(lpparam.packageName)
                && !ClassUtil.PACKAGE_NAME.equals(lpparam.processName)) {
            // 只有 :lite* 是 ariver 游戏容器，才有 Oauth2AuthCodeServiceImpl 的服务环境；
            // 其他子进程（:push/:tools/:gpu_process 等）调用会直接 NPE，不要起 worker
            if (lpparam.processName == null || !lpparam.processName.contains(":lite")) {
                return;
            }
            try {
                classLoader = lpparam.classLoader;
                AuthCodeHelper.init(lpparam.classLoader);
                new Thread(() -> {
                    while (!Thread.currentThread().isInterrupted()) {
                        try {
                            Thread.sleep(1_500);
                            for (String reqKey : AuthCodeBridge.pending()) {
                                try {
                                    String appId = AuthCodeBridge.appIdOfKey(reqKey);
                                    if (appId.isEmpty()) {
                                        continue;
                                    }
                                    String code = AuthCodeHelper.fetchDirect(appId);
                                    if (code != null) {
                                        AuthCodeBridge.putKey(reqKey, code);
                                        Log.record("授权码桥✅[" + lpparam.processName + "][" + appId + "]");
                                    }
                                } finally {
                                    // 每个请求只取一次：无论成败都消费掉，避免失败或缓存过期后每 1.5 秒重复取授权码
                                    AuthCodeBridge.consume(reqKey);
                                }
                            }
                        } catch (InterruptedException e) {
                            return;
                        } catch (Throwable ignored) {
                        }
                    }
                }, "authcode-worker").start();
                Log.record("授权码桥🧩容器进程[" + lpparam.processName + "]已就绪");
                // 子进程同样可能弹出验证弹窗：按开关安装拼图/滑块自动验证 Hook
                if (com.sesame.wu.util.FeatureFlagStore.isSlideCaptchaEnabled()) {
                    PuzzleCaptchaHook.install(lpparam.classLoader);
                    Log.i(TAG, "子进程拼图 Hook 已安装: " + lpparam.processName);
                }
            } catch (Throwable t) {
                Log.record("授权码桥⚠️容器进程挂载失败[" + lpparam.processName + "]:" + t);
            }
            return;
        }
        if (ClassUtil.PACKAGE_NAME.equals(lpparam.packageName) && ClassUtil.PACKAGE_NAME.equals(lpparam.processName)) {
            if (hooked) {
                return;
            }
            classLoader = lpparam.classLoader;

            XHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    context = (Context) param.args[0];
                    // 加载与 UI 共享的应用级配置(日志各分项开关等)。
                    // 必须在任何 Log.xxx 之前：Log 各方法按 AppConfig 的开关决定是否写入，
                    // 而 AppConfig.INSTANCE 默认是 Java 字段初值，不加载则 UI 里的开关在本进程全部不生效
                    // (抓包记录 enableDebugLog 默认 false，不加载就永远写不出抓包日志)。
                    try {
                        AppConfig.load();
                    } catch (Throwable th) {
                        Log.printStackTrace(TAG, th);
                    }
                    alipayVersion = new AlipayVersion(context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName);
                    try {
                        AlipayMiniMarkHelper.init(classLoader);
                        AuthCodeHelper.init(classLoader);
                        // 载入游戏协议映射（模块自带 game/games.json）；失败只影响扩展游戏，内置条目不受影响
                        com.sesame.wu.model.task.antGame.GameTask.load();
                        // 不再在启动早期预取授权码：此时 ARiver 的 OAuth 门面尚未初始化，
                        // 每次启动都会抛 NPE 刷一屏「获取授权码失败」；真正需要取码时按需调用即可
                        // ========== 关键改动：异步执行 initSimplePageManager，不阻塞 ==========
                        // 用线程直接执行（项目中大量使用 Thread 方式，贴合风格）
                        //new Thread(() -> {
                        //    try {
                        initSimplePageManager();
                        //     } catch (Throwable t) {
                        // 复用项目日志风格，捕获异步执行异常
                        //         Log.i(TAG, "initSimplePageManager async err:");
                        //         Log.printStackTrace(TAG, t);
                        //     }
                        // }, "InitSimplePageManager-Thread").start();
                    } catch (Exception e) {
                        Log.printStackTrace(e);
                    }
                    super.afterHookedMethod(param);
                }
            });
            try {
                // H5Page 是【参数】而不是类名，必须先探测：类不存在时整个 hook 根本不会执行
                Class<?> h5Page = XHelpers.findClassIfExists(ClassUtil.H5PAGE_NAME, classLoader);
                if (h5Page == null) {
                    Log.record("⚠️Hook 不可用（类不存在）：" + ClassUtil.H5PAGE_NAME);
                } else {
                    hookIfExists("com.alipay.mobile.nebulaappproxy.api.rpc.H5AppRpcUpdate", "matchVersion",
                            COUNTER_NONE, h5Page, Map.class, String.class, XC_MethodReplacement.returnConstant(false));
                    Log.i(TAG, "hook matchVersion successfully");
                }
            } catch (Throwable t) {
                Log.printStackTrace("hook matchVersion 失败", t);
            }
            try {
                // Java 层拦截 native 层通过 JNI 弹出的 Toast:命中「芝麻开门/芝麻关门」等文案时直接吞掉
                XHelpers.findAndHookMethod("android.widget.Toast", classLoader, "show", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            Object toast = param.thisObject;
                            if (toast == null) {
                                return;
                            }
                            Object text = XHelpers.callMethod(toast, "getText");
                            if (text == null) {
                                return;
                            }
                            String s = String.valueOf(text);
                            // 只精确拦截 native 层的「芝麻开门/芝麻关门」文案,避免误伤其他含「芝麻」的正常提示
                            if (s.contains("芝麻开门") || s.contains("芝麻关门")) {
                                param.setResult(null);
                            }
                        } catch (Throwable t) {
                            // 不阻断正常流程
                        }
                    }
                });
                Log.i(TAG, "hook toast filter successfully");
            } catch (Throwable t) {
                Log.printStackTrace("hook toast filter 失败", t);
            }
            try {
                hookIfExists("com.alipay.mobile.quinox.LauncherActivity", "onResume",
                        COUNTER_SWITCH, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Log.i(TAG, "Activity onResume");
                        String targetUid = getUserId();
                        if (targetUid == null) {
                            Log.record("用户未登录");
                            Toast.show("用户未登录");
                            return;
                        }
                        if (!init) {
                            initHandler(true);
                            return;
                        }
                        String currentUid = UserIdMap.getCurrentUid();
                        if (!targetUid.equals(currentUid)) {
                            if (currentUid != null) {
                                initHandler(true);
                                Log.record("用户已切换");
                                Toast.show("用户已切换");
                                return;
                            }
                            UserIdMap.initUser(targetUid);
                        }
                        if (offline) {
                            offline = false;
                            execHandler();
                            ((Activity) param.thisObject).finish();
                            Log.i(TAG, "Activity reLogin");
                        }
                    }
                });
                Log.i(TAG, "hook login successfully");
            } catch (Throwable t) {
                Log.printStackTrace("hook login 失败", t);
            }
            // 兜底：AlipayLogin.onResume 在部分版本/场景下比 LauncherActivity 更稳定（reOpenApp 也会显式拉起）
            try {
                hookIfExistsOptional(ClassUtil.CURRENT_USING_ACTIVITY, "onResume", COUNTER_SWITCH, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        String targetUid = getUserId();
                        if (targetUid == null) {
                            // 已初始化过就不必重复提示未登录
                            if (!init) {
                                Log.record("用户未登录");
                                Toast.show("用户未登录");
                            }
                            return;
                        }

                        // 切号检查：登录页 resume 是最可靠的切号信号之一。
                        // 原先这里只有「if (init) return」，导致已登录状态下切号
                        // （App 不冷启动、只跳到登录页）完全感知不到。
                        String currentUid = UserIdMap.getCurrentUid();
                        if (init && currentUid != null && !targetUid.equals(currentUid)) {
                            Log.record("用户已切换（登录页）");
                            Toast.show("用户已切换");
                            initHandler(true);
                            return;
                        }

                        // 如果 LauncherActivity hook 已触发过 init，则跳过本次兜底
                        if (init) {
                            return;
                        }
                        Log.i(TAG, "Login onResume (fallback)");
                        initHandler(true);
                    }
                });
                Log.i(TAG, "hook login resume (fallback) successfully");
            } catch (Throwable t) {
                // 该兜底 hook 只在部分版本存在 AlipayLogin.onResume 时才生效；
                // 当前支付宝版本没有 onResume（主 hook 是上面的 LauncherActivity）属预期情况，
                // 不打错误堆栈——否则每次启动/重开都刷 30+ 行
                if (String.valueOf(t.getMessage()).contains("Method not found")) {
                    Log.i(TAG, "hook login resume (fallback) 跳过: " + t.getMessage());
                } else {
                    Log.printStackTrace("hook login resume 失败", t);
                }
            }
            try {
                XHelpers.findAndHookMethod("android.app.Service", classLoader, "onCreate", new XC_MethodHook() {

                    @SuppressLint("WakelockTimeout")
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        // 1. 获取目标 Service 实例（appService 是 Service 子类，也是 Context 类型）
                        Service appService = (Service) param.thisObject;
                        if (!ClassUtil.CURRENT_USING_SERVICE.equals(appService.getClass().getCanonicalName())) {
                            return;// 非目标 Service，直接返回，保障只处理支付宝前台服务
                        }

                        // 2. 兜底赋值全局 context（对应 Kotlin appContext 的二次赋值）
                        context = appService.getApplicationContext(); // 获取应用全局上下文，更新全局变量
                        service = appService; // 存储 Service 实例，供后续复用

                        // 3. 调用 registerBroadcastReceiver，传入参数 Context（appService）
                        // 这里的 appService 就是对应 Kotlin registerBroadcastReceiver(appContext!!) 的参数
                        registerBroadcastReceiver(appService);

                        // 主动通知 App 本模块已被 LSPosed 启用并注入支付宝，用于显示「已激活」
                        try {
                            appService.sendBroadcast(new Intent("com.sesame.wu.status"));
                        } catch (Throwable ignored) {}

                        Log.i(TAG, "Service onCreate");
                        context = appService.getApplicationContext();
                        service = appService;
                        mainHandler = new Handler(Looper.getMainLooper());
                        mainTask = BaseTask.newInstance("MAIN_TASK", new Runnable() {

                            private volatile long lastExecTime = 0;

                            @Override
                            public void run() {
                                if (!init) {
                                    return;
                                }
                                Log.record("应用版本：" + alipayVersion.getVersionString());
                                Log.record("模块版本：" + modelVersion);
                                Log.record("开始执行");
                                try {
                                    int checkInterval = BaseModel.getCheckInterval().getValue();
                                    if (lastExecTime + 2000 > System.currentTimeMillis()) {
                                        Log.record("执行间隔较短，跳过执行");
                                        execDelayedHandler(nextCheckDelay(checkInterval));
                                        return;
                                    }
                                    updateDay();
                                    String targetUid = getUserId();
                                    String currentUid = UserIdMap.getCurrentUid();
                                    if (targetUid == null || currentUid == null) {
                                        Log.record("用户为空，放弃执行");
                                        reLogin();
                                        return;
                                    }
                                    if (!targetUid.equals(currentUid)) {
                                        Log.record("开始切换用户");
                                        Toast.show("开始切换用户");
                                        reLogin();
                                        return;
                                    }
                                    lastExecTime = System.currentTimeMillis();
                                    try {
                                        FutureTask<Boolean> checkTask = new FutureTask<>(AntMemberRpcCall::check);
                                        Thread checkThread = new Thread(checkTask);
                                        checkThread.start();
                                        if (!checkTask.get(10, TimeUnit.SECONDS)) {
                                            long waitTime = 10000 - System.currentTimeMillis() + lastExecTime;
                                            if (waitTime > 0) {
                                                Thread.sleep(waitTime);
                                            }
                                            Log.record("执行失败：检查超时");
                                            reLogin();
                                            return;
                                        }
                                        reLoginCount.set(0);
                                    } catch (InterruptedException | ExecutionException |
                                             TimeoutException e) {
                                        Log.record("执行失败：检查中断");
                                        reLogin();
                                        return;
                                    } catch (Exception e) {
                                        Log.record("执行失败：检查异常");
                                        reLogin();
                                        Log.printStackTrace(TAG, e);
                                        return;
                                    }
                                    TaskCommon.update();
                                    ModelTask.startAllTask(false);
                                    lastExecTime = System.currentTimeMillis();

                                    try {
                                        List<String> execAtTimeList = BaseModel.getExecAtTimeList().getValue();
                                        if (execAtTimeList != null) {
                                            Calendar lastExecTimeCalendar = TimeUtil.getCalendarByTimeMillis(lastExecTime);
                                            Calendar nextExecTimeCalendar = TimeUtil.getCalendarByTimeMillis(lastExecTime + checkInterval);
                                            for (String execAtTime : execAtTimeList) {
                                                Calendar execAtTimeCalendar = TimeUtil.getTodayCalendarByTimeStr(execAtTime);
                                                if (execAtTimeCalendar != null && lastExecTimeCalendar.compareTo(execAtTimeCalendar) < 0 && nextExecTimeCalendar.compareTo(execAtTimeCalendar) > 0) {
                                                    Log.record("设置定时执行:" + execAtTime);
                                                    execDelayedHandler(execAtTimeCalendar.getTimeInMillis() - lastExecTime);
                                                    FileUtil.clearLog();
                                                    return;
                                                }
                                            }
                                        }
                                    } catch (Exception e) {
                                        Log.i(TAG, "execAtTime err:");
                                        Log.printStackTrace(TAG, e);
                                    }

                                    execDelayedHandler(nextCheckDelay(checkInterval));
                                    FileUtil.clearLog();
                                } catch (Exception e) {
                                    Log.record("执行异常:");
                                    Log.printStackTrace(e);
                                }
                            }
                        });
                        dayCalendar = Calendar.getInstance();
                        Statistics.load();
                        FriendWatch.load();
                        initHandler(true);
                    }
                });
                Log.i(TAG, "hook service onCreate successfully");
            } catch (Throwable t) {
                Log.printStackTrace("hook service onCreate 失败", t);
            }
            try {
                XHelpers.findAndHookMethod("android.app.Service", classLoader, "onDestroy", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Service service = (Service) param.thisObject;
                        if (!ClassUtil.CURRENT_USING_SERVICE.equals(service.getClass().getCanonicalName())) {
                            return;
                        }
                        Log.record("支付宝前台服务被销毁");
                        NotificationUtil.updateStatusText("支付宝前台服务被销毁");
                        destroyHandler(true);
                        FriendWatch.unload();
                        Statistics.unload();
                        restartByBroadcast();
                    }
                });
            } catch (Throwable t) {
                Log.printStackTrace("hook service onDestroy 失败", t);
            }
            try {
                // 逐个独立尝试：原先 4 个挤在一个 try 里，第一个类缺失会让后面 3 个全跳过
                hookIfExists("com.alipay.mobile.common.fgbg.FgBgMonitorImpl", "isInBackground",
                        COUNTER_FG_BG, XC_MethodReplacement.returnConstant(false));
                hookIfExists("com.alipay.mobile.common.fgbg.FgBgMonitorImpl", "isInBackground",
                        COUNTER_FG_BG, boolean.class, XC_MethodReplacement.returnConstant(false));
                hookIfExists("com.alipay.mobile.common.fgbg.FgBgMonitorImpl", "isInBackgroundV2",
                        COUNTER_FG_BG, XC_MethodReplacement.returnConstant(false));
                hookIfExists("com.alipay.mobile.common.transport.utils.MiscUtils", "isAtFrontDesk",
                        COUNTER_FG_BG, Context.class, XC_MethodReplacement.returnConstant(true));
                Log.i(TAG, "hook other service (FgBg + MiscUtils) done");
            } catch (Throwable t) {
                Log.printStackTrace("hook other service 失败", t);
            }
            hooked = true;

            // 滑块/拼图验证自动处理（受「自动过滑块/拼图验证」开关控制）+ VPN/访问被拒绝 弹窗关闭
            try {
                PuzzleCaptchaHook.install(classLoader);
                // 旧的 CaptchaDialog 提示弹窗处理：命中「请检查是否使用了代理软件或VPN」时关闭弹窗
                CaptchaHook.setupHook(classLoader);
                CaptchaHook.updateHooks(true);
                Log.record("验证码处理：拼图/滑块 Hook 已安装，VPN 提示弹窗拦截已启用");
            } catch (Throwable t) {
                Log.printStackTrace("安装拼图/滑块验证 Hook 失败", t);
            }

            // 汇总：能挂上几个、缺哪些，一眼可见（避免类缺失被静默吞掉）
            Log.record("Hook 状态：切号检测 " + switchHookOk + " 项、前后台感知 " + fgBgHookOk + " 项");
            if (switchHookOk == 0) {
                Log.error("账号切换检测全部失败，切号后将无法自动重载。已尝试："
                        + "① com.alipay.mobile.quinox.LauncherActivity#onResume、"
                        + "② " + ClassUtil.CURRENT_USING_ACTIVITY + "#onResume（均不存在或 hook 失败）");
            }
            if (fgBgHookOk == 0) {
                Log.error("前后台感知全部失败，后台任务可能被限流变慢。已尝试："
                        + "① com.alipay.mobile.common.fgbg.FgBgMonitorImpl#isInBackground(isInBackgroundV2)、"
                        + "② com.alipay.mobile.common.transport.utils.MiscUtils#isAtFrontDesk（均不存在或 hook 失败）");
            }
            Log.i(TAG, "load success: " + lpparam.packageName);
        }
    }

    /** 切号检测成功挂上的 hook 数量；为 0 说明切号后无法自动重载。 */
    private static int switchHookOk = 0;

    /** 前后台感知成功挂上的 hook 数量；为 0 说明后台任务可能被限流。 */
    private static int fgBgHookOk = 0;

    /**
     * 类不存在时静默跳过（写运行日志便于排查），存在则真去 hook，并把结果累加到计数器。
     *
     * <p>不同支付宝版本里这些类时有时无。用 findClassIfExists 探测，可以把「版本差异」
     * 和「真的 hook 失败」区分开，也避免像合并 try 那样——一个类缺失就把后面几个 hook 全跳过。
     *
     * @param okCounterRef 传 0 表示不计数
     */
    /**
     * 与 {@link #hookIfExists} 相同，但「类不存在 / 方法不存在」属当前版本预期差异时只记 debug 日志、不打错误日志。
     * <p>用于兜底 hook（如 AlipayLogin#onResume）：主 hook 已生效时该方法缺失是正常情况，不应每次启动刷 ERROR。
     */
    private static boolean hookIfExistsOptional(String className, String methodName, int counter, Object... parameterTypesAndCallback) {
        boolean ok;
        try {
            if (XHelpers.findClassIfExists(className, classLoader) == null) {
                Log.i(TAG, "hook 跳过（类不存在）：" + className + "#" + methodName);
                return false;
            }
            XHelpers.findAndHookMethod(className, classLoader, methodName, parameterTypesAndCallback);
            ok = true;
        } catch (Throwable t) {
            boolean methodMissing = String.valueOf(t.getMessage()).contains("Method not found")
                    || t.getCause() instanceof NoSuchMethodException;
            if (methodMissing) {
                Log.i(TAG, "hook 跳过（方法不存在）：" + className + "#" + methodName);
                return false;
            }
            Log.printStackTrace("Hook 失败：" + className + "#" + methodName, t);
            return false;
        }
        if (ok) {
            if (counter == COUNTER_SWITCH) {
                switchHookOk++;
            } else if (counter == COUNTER_FG_BG) {
                fgBgHookOk++;
            }
        }
        return ok;
    }

    /** RPC 桥是否已就绪（登录/初始化流程完成后才赋值）；供启动期后台任务判断是否可发请求 */
    public static boolean isRpcReady() {
        return rpcBridge != null;
    }

    private static boolean hookIfExists(String className, String methodName, int counter, Object... parameterTypesAndCallback) {
        boolean ok;
        if (XHelpers.findClassIfExists(className, classLoader) == null) {
            // 这类失败直接决定功能可不可用，写错误日志并写清原因，
            // 否则用户得先去开「查看运行日志」才能排查
            Log.error("Hook 不可用（类不存在）：" + className + "#" + methodName);
            ok = false;
        } else {
            try {
                XHelpers.findAndHookMethod(className, classLoader, methodName, parameterTypesAndCallback);
                ok = true;
            } catch (Throwable t) {
                boolean methodMissing = String.valueOf(t.getMessage()).contains("Method not found")
                        || t.getCause() instanceof NoSuchMethodException;
                Log.error("Hook 失败（" + (methodMissing ? "方法不存在" : t.getClass().getSimpleName())
                        + "）：" + className + "#" + methodName);
                Log.printStackTrace("Hook 失败：" + className + "#" + methodName, t);
                ok = false;
            }
        }
        if (ok) {
            if (counter == COUNTER_SWITCH) {
                switchHookOk++;
            } else if (counter == COUNTER_FG_BG) {
                fgBgHookOk++;
            }
        }
        return ok;
    }

    private static final int COUNTER_NONE = 0;
    private static final int COUNTER_SWITCH = 1;
    private static final int COUNTER_FG_BG = 2;

    private static void setWakenAtTimeAlarm() {
        try {
            unsetWakenAtTimeAlarm();
            try {
                PendingIntent pendingIntent = PendingIntent.getBroadcast(context, 0, new Intent("com.eg.android.AlipayGphone.sesame.execute"), getPendingIntentFlag());
                Calendar calendar = Calendar.getInstance();
                calendar.add(Calendar.DAY_OF_MONTH, 1);
                calendar.set(Calendar.HOUR_OF_DAY, 0);
                calendar.set(Calendar.MINUTE, 0);
                calendar.set(Calendar.SECOND, 0);
                calendar.set(Calendar.MILLISECOND, 0);
                if (setAlarmTask(calendar.getTimeInMillis(), pendingIntent)) {
                    alarm0Pi = pendingIntent;
                    Log.record("设置定时唤醒:0|000000");
                }
            } catch (Exception e) {
                Log.i(TAG, "setWakenAt0 err:");
                Log.printStackTrace(TAG, e);
            }
            List<String> wakenAtTimeList = BaseModel.getWakenAtTimeList().getValue();
            if (wakenAtTimeList != null && !wakenAtTimeList.isEmpty()) {
                Calendar nowCalendar = Calendar.getInstance();
                // 从 0 开始：原实现从下标 1 起，第一个唤醒时刻永远不注册（只配一个时刻时整体失效）。
                // request code 用 seq(1..n) 而不是下标：0 已被上面的 00:00 闹钟占用，
                // 复用同一个 request code 会让两个 PendingIntent 互相顶掉
                for (int i = 0, len = wakenAtTimeList.size(); i < len; i++) {
                    try {
                        int seq = i + 1;
                        String wakenAtTime = wakenAtTimeList.get(i);
                        Calendar wakenAtTimeCalendar = TimeUtil.getTodayCalendarByTimeStr(wakenAtTime);
                        if (wakenAtTimeCalendar != null) {
                            if (wakenAtTimeCalendar.compareTo(nowCalendar) > 0) {
                                PendingIntent wakenAtTimePendingIntent = PendingIntent.getBroadcast(context, seq, new Intent("com.eg.android.AlipayGphone.sesame.execute"), getPendingIntentFlag());
                                if (setAlarmTask(wakenAtTimeCalendar.getTimeInMillis(), wakenAtTimePendingIntent)) {
                                    String wakenAtTimeKey = seq + "|" + wakenAtTime;
                                    wakenAtTimeAlarmMap.put(wakenAtTimeKey, wakenAtTimePendingIntent);
                                    Log.record("设置定时唤醒:" + wakenAtTimeKey);
                                }
                            }
                        }
                    } catch (Exception e) {
                        Log.i(TAG, "setWakenAtTime err:");
                        Log.printStackTrace(TAG, e);
                    }
                }
            }
        } catch (Exception e) {
            Log.i(TAG, "setWakenAtTimeAlarm err:");
            Log.printStackTrace(TAG, e);
        }
    }

    private static void unsetWakenAtTimeAlarm() {
        try {
            for (Map.Entry<String, PendingIntent> entry : wakenAtTimeAlarmMap.entrySet()) {
                try {
                    String wakenAtTimeKey = entry.getKey();
                    PendingIntent wakenAtTimePendingIntent = entry.getValue();
                    if (unsetAlarmTask(wakenAtTimePendingIntent)) {
                        wakenAtTimeAlarmMap.remove(wakenAtTimeKey);
                        Log.record("取消定时唤醒:" + wakenAtTimeKey);
                    }
                } catch (Exception e) {
                    Log.i(TAG, "unsetWakenAtTime err:");
                    Log.printStackTrace(TAG, e);
                }
            }
            try {
                if (unsetAlarmTask(alarm0Pi)) {
                    alarm0Pi = null;
                    Log.record("取消定时唤醒:0|000000");
                }
            } catch (Exception e) {
                Log.i(TAG, "unsetWakenAt0 err:");
                Log.printStackTrace(TAG, e);
            }
        } catch (Exception e) {
            Log.i(TAG, "unsetWakenAtTimeAlarm err:");
            Log.printStackTrace(TAG, e);
        }
    }

    @SuppressLint("WakelockTimeout")
    /**
     * 切换账号/首启的重载入口。
     * 重载（force=true）包含大量文件 IO、整份配置 JSON 反序列化、反射建 Model、逐 Model 装 Hook，
     * 这些若在「主线程」同步执行会把支付宝界面卡住（表现为"切号卡死不动"）。
     * 因此这里只做需要 UI 反馈的快速前置检查，真正的重活统一交给 {@link #runInit} 在后台线程执行。
     */
    private Boolean initHandler(Boolean force) {
        if (service == null) {
            return false;
        }
        // 快速前置检查：未登录/无闹钟权限，留在调用线程同步返回（Toast 内部已切主线程，后台调用也安全）
        if (force) {
            String userId = getUserId();
            if (userId == null) {
                Log.record("用户未登录");
                Toast.show("用户未登录");
                return false;
            }
            if (!PermissionUtil.checkAlarmPermissions()) {
                Log.record("支付宝无闹钟权限");
                mainHandler.postDelayed(() -> {
                    if (!PermissionUtil.checkOrRequestAlarmPermissions(context)) {
                        android.widget.Toast.makeText(context, "请授予支付宝使用闹钟权限", android.widget.Toast.LENGTH_SHORT).show();
                    }
                }, 2000);
                return false;
            }
        }
        // 主线程调用则丢到后台线程执行，避免卡 UI；广播重启等已在后台线程的场景直接同步执行
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (initializing) {
                return false;
            }
            initializing = true;
            final Boolean f = force;
            new Thread(() -> runInit(f), "Sesame-Wu-InitHandler").start();
            return null;
        }
        return runInit(force);
    }

    /**
     * 真正执行重载，必须在非主线程调用。
     * synchronized 保证同一时刻只有一处重载，防止切号与首启/广播重启并发触发重复初始化。
     */

    @SuppressLint("WakelockTimeout")
    private synchronized Boolean runInit(Boolean force) {
        if (service == null) {
            return false;
        }

        destroyHandler(force);
        try {
            if (force) {
                String userId = getUserId();
                if (userId == null) {
                    Log.record("用户未登录");
                    Toast.show("用户未登录");
                    return false;
                }
                if (!PermissionUtil.checkAlarmPermissions()) {
                    Log.record("支付宝无闹钟权限");
                    mainHandler.postDelayed(() -> {
                        if (!PermissionUtil.checkOrRequestAlarmPermissions(context)) {
                            android.widget.Toast.makeText(context, "请授予支付宝使用闹钟权限", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }, 2000);
                    return false;
                }

                //调用 startIfNeeded 方法，参数与 Kotlin 保持一致
                ModuleHttpServerManager.getInstance().startIfNeeded(8080, "ET3vB^#td87sQqKaY*eMUJXP", processName, "com.eg.android.AlipayGphone");

                UserIdMap.initUser(userId);
                Model.initAllModel();
                Log.record("模块版本：" + modelVersion);
                Log.record("开始加载");
                ConfigV2.load(userId);

                boolean enableModule = Model.getModel(BaseModel.class).getEnableField().getValue();
                if (!enableModule) {
                    Log.record("Sesame-Wu 已禁用");
                    Toast.show("Sesame-Wu 已禁用");
                    return false;
                }
                if (BaseModel.getBatteryPerm().getValue() && !init && !PermissionUtil.checkBatteryPermissions()) {
                    Log.record("支付宝无始终在后台运行权限");
                    mainHandler.postDelayed(() -> {
                        if (!PermissionUtil.checkOrRequestBatteryPermissions(context)) {
                            android.widget.Toast.makeText(context, "请授予支付宝终在后台运行权限", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }, 2000);
                }
                if (BaseModel.getNewRpc().getValue()) {
                    rpcBridge = new NewRpcBridge();
                } else {
                    rpcBridge = new OldRpcBridge();
                }
                rpcBridge.load();
                rpcVersion = rpcBridge.getVersion();
                if (BaseModel.getStayAwake().getValue()) {
                    try {
                        PowerManager pm = (PowerManager) service.getSystemService(Context.POWER_SERVICE);
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, service.getClass().getName());
                        wakeLock.acquire();
                    } catch (Throwable t) {
                        Log.printStackTrace(t);
                    }
                }
                setWakenAtTimeAlarm();
                // 抓包:用独立「抓包功能」开关(与 debugMode 解耦),便于普通用户直接开启实时抓包
                boolean captureEnabled = BaseModel.getNewRpc().getValue()
                        && (BaseModel.getDebugMode().getValue() || BaseModel.getCaptureLog().getValue());
                if (captureEnabled) {
                    // 抓包日志走 Log.debug(debugLogger→抓包记录),必须强制 enableDebugLog=true,
                    // 否则钩子装上了但 Log.debug 因开关关闭直接 return,抓包记录永远为空
                    if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableDebugLog()) {
                        com.sesame.wu.data.AppConfig.INSTANCE.setEnableDebugLog(true);
                        com.sesame.wu.data.AppConfig.save();
                    }
                    installHttpCaptureHooks();
                    try {
                        rpcRequestUnhook = XHelpers.findAndHookMethod("com.alibaba.ariver.commonability.network.rpc.RpcBridgeExtension", classLoader, "rpc", String.class, boolean.class, boolean.class, String.class, classLoader.loadClass(ClassUtil.JSON_OBJECT_NAME), String.class, classLoader.loadClass(ClassUtil.JSON_OBJECT_NAME), boolean.class, boolean.class, int.class, boolean.class, String.class, classLoader.loadClass("com.alibaba.ariver.app.api.App"), classLoader.loadClass("com.alibaba.ariver.app.api.Page"), classLoader.loadClass("com.alibaba.ariver.engine.api.bridge.model.ApiContext"), classLoader.loadClass("com.alibaba.ariver.engine.api.bridge.extension" + ".BridgeCallback"), new XC_MethodHook() {

                            @SuppressLint("WakelockTimeout")
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                Object[] args = param.args;
                                Object object = args[15];
                                Object[] recordArray = new Object[4];
                                recordArray[0] = System.currentTimeMillis();
                                recordArray[1] = args[0];
                                recordArray[2] = args[4];
                                rpcHookMap.put(object, recordArray);
                            }

                            @SuppressLint("WakelockTimeout")
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                Object object = param.args[15];
                                Object[] recordArray = rpcHookMap.remove(object);
                                if (recordArray != null) {
                                    Log.debug("记录\n时间: " + recordArray[0] + "\n方法: " + recordArray[1] + "\n参数: " + recordArray[2] + "\n数据: " + recordArray[3] + "\n");
                                } else {
                                    Log.debug("删除记录ID: " + object.hashCode());
                                }
                            }

                        });
                        Log.i(TAG, "hook record request successfully");
                    } catch (Throwable t) {
                        Log.printStackTrace("hook record request 失败", t);
                    }
                    try {
                        rpcResponseUnhook = XHelpers.findAndHookMethod("com.alibaba.ariver.engine.common.bridge.internal.DefaultBridgeCallback", classLoader, "sendJSONResponse", classLoader.loadClass(ClassUtil.JSON_OBJECT_NAME), new XC_MethodHook() {

                            @SuppressLint("WakelockTimeout")
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                Object object = param.thisObject;
                                Object[] recordArray = rpcHookMap.get(object);
                                if (recordArray != null) {
                                    recordArray[3] = String.valueOf(param.args[0]);
                                }
                            }

                        });
                        Log.i(TAG, "hook record response successfully");
                    } catch (Throwable t) {
                        Log.printStackTrace("hook record response 失败", t);
                    }
                }
                NotificationUtil.start(service);
                Model.bootAllModel(classLoader);
                Status.load();
                TokenConfig.load();
                updateDay();
                BaseModel.initData();
                BaseModel.initRpcRequest();
                Log.record("加载完成");
                Toast.show("Sesame-Wu 加载成功");
                init = true;
            }
            offline = false;
            execHandler();
            return true;
        } catch (Throwable th) {
            // 用错误级别并带版本号：加载失败时用户往往没开运行日志，
            // 既看不到痕迹，也分不清装的是不是最新包
            Log.error("Sesame-Wu 加载失败 [版本 " + modelVersion
                    + " / 提交 " + BuildConfig.GIT_COMMIT_HASH + "]");
            Log.printStackTrace(TAG, th);
            Toast.show("Sesame-Wu 加载失败");
            return false;
        } finally {
            initializing = false;
        }
    }

    /**
     * 安装 HTTP / WebView 层的抓包 hook(全 try/catch 包裹,任一失败不影响其它 hook 与模块启动)。
     * 目的:alipay 内嵌 H5(如天猫金蛋)走的是 WebView XHR / mtop HTTP,而不是 ariver RpcBridgeExtension,
     * 原有 ariver 抓包钩子抓不到这些请求,这里补上一个网络层与 WebView 层的抓包。
     */
    private static void installHttpCaptureHooks() {
        if (captureHooksInstalled) {
            return;
        }
        captureHooksInstalled = true;

        // 1) WebViewClient.shouldInterceptRequest —— 抓取 H5 页面发起的网络请求(URL 级别)
        try {
            webviewCaptureUnhook = XHelpers.findAndHookMethod(
                    "android.webkit.WebViewClient", classLoader, "shouldInterceptRequest",
                    android.webkit.WebView.class, android.webkit.WebResourceRequest.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                            try {
                                Object req = param.args[1];
                                if (req == null) {
                                    return;
                                }
                                String url = String.valueOf(XHelpers.callMethod(req, "getUrl"));
                                String method = String.valueOf(XHelpers.callMethod(req, "getMethod"));
                                Log.debug("[WebView] " + method + " " + url + "\n");
                            } catch (Throwable t) {
                                Log.printStackTrace(t);
                            }
                        }
                    });
            Log.i(TAG, "hook webview shouldInterceptRequest successfully");
        } catch (Throwable t) {
            Log.printStackTrace("hook webview shouldInterceptRequest 失败", t);
        }

        // 2) OkHttp3 Interceptor —— 抓取 native HTTP 请求(含请求/响应体),覆盖 mtop 等普通 HTTP
        try {
            Class<?> okHttpClientClazz = XHelpers.findClassIfExists("okhttp3.OkHttpClient", classLoader);
            if (okHttpClientClazz != null) {
                okhttpCaptureUnhook = XHelpers.findAndHookMethod(
                        okHttpClientClazz, "newBuilder",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                                try {
                                    addOkHttpCaptureInterceptor(param.getResult());
                                } catch (Throwable t) {
                                    Log.printStackTrace(t);
                                }
                            }
                        });
                Log.i(TAG, "hook okhttp newBuilder successfully");
            } else {
                Log.i(TAG, "okhttp3.OkHttpClient not found, skip okhttp capture");
            }
        } catch (Throwable t) {
            Log.printStackTrace("hook okhttp newBuilder 失败", t);
        }
    }

    /**
     * 往 okhttp3.Builder 追加一个抓包 Interceptor,记录请求与响应。
     * 借用反射调用 Builder.addInterceptor(Interceptor),Interceptor 接口本身用无参的
     * {@link InvocationHandler} 动态代理实现,避免直接依赖 okhttp3 类型。
     */
    private static void addOkHttpCaptureInterceptor(Object builder) throws Throwable {
        if (builder == null) {
            return;
        }
        ClassLoader cl = builder.getClass().getClassLoader();
        // okhttp3.Interceptor 接口
        Class<?> interceptorClazz = XHelpers.findClassIfExists("okhttp3.Interceptor", cl);
        // okhttp3.Response(用于判断是否可用)
        Class<?> responseClazz = XHelpers.findClassIfExists("okhttp3.Response", cl);
        if (interceptorClazz == null || responseClazz == null) {
            return;
        }
        Object proxy = Proxy.newProxyInstance(
                interceptorClazz.getClassLoader(),
                new Class<?>[]{interceptorClazz},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if (args != null && args.length == 1 && "intercept".equals(method.getName())) {
                            Object chain = args[0];
                            // 先无条件放行原链路并取得响应,日志部分再 try/catch,绝不因抓包失败破坏请求
                            Object request = XHelpers.callMethod(chain, "request");
                            Object response = XHelpers.callMethod(chain, "proceed", request);
                            try {
                                String methodName = String.valueOf(XHelpers.callMethod(request, "method"));
                                String url = String.valueOf(XHelpers.callMethod(request, "url"));
                                // 响应码(仅记录,不消费 body,避免破坏后续读取)
                                String code = "";
                                try {
                                    code = String.valueOf(XHelpers.callMethod(response, "code"));
                                } catch (Throwable ignore) {
                                }
                                Log.debug("[HTTP] " + methodName + " " + url + " → " + code + "\n");
                            } catch (Throwable t) {
                                Log.printStackTrace(t);
                            }
                            return response;
                        }
                        return null;
                    }
                });
        XHelpers.callMethod(builder, "addInterceptor", proxy);
    }

    private synchronized static void destroyHandler(Boolean force) {
        try {
            if (force) {
                if (service != null) {
                    stopHandler();
                    BaseModel.destroyData();
                    Status.unload();
                    NotificationUtil.stop();
                    RpcIntervalLimit.clearIntervalLimit();
                    ConfigV2.unload();
                    Model.destroyAllModel();
                    UserIdMap.unload();
                }
                if (rpcResponseUnhook != null) {
                    try {
                        rpcResponseUnhook.unhook();
                    } catch (Exception e) {
                        Log.printStackTrace(e);
                    }
                }
                if (rpcRequestUnhook != null) {
                    try {
                        rpcRequestUnhook.unhook();
                    } catch (Exception e) {
                        Log.printStackTrace(e);
                    }
                }
                if (webviewCaptureUnhook != null) {
                    try {
                        webviewCaptureUnhook.unhook();
                    } catch (Exception e) {
                        Log.printStackTrace(e);
                    }
                }
                if (okhttpCaptureUnhook != null) {
                    try {
                        okhttpCaptureUnhook.unhook();
                    } catch (Exception e) {
                        Log.printStackTrace(e);
                    }
                }
                captureHooksInstalled = false;
                if (wakeLock != null) {
                    wakeLock.release();
                    wakeLock = null;
                }
                if (rpcBridge != null) {
                    rpcVersion = null;
                    rpcBridge.unload();
                    rpcBridge = null;
                }
            } else {
                ModelTask.stopAllTask();
            }
        } catch (Throwable th) {
            Log.i(TAG, "stopHandler err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private static void execHandler() {
        mainTask.startTask(false);
    }

    /**
     * 只收能量时间窗内把执行间隔压到多少。
     *
     * <p>取值要权衡：压得太短轮数暴增，能量雨这类高频操作容易触发滑块；
     * 压得太长又可能错过好友能量球。15 分钟在 9 小时窗口内约 36 轮，比较稳。
     */
    private static final long ENERGY_WINDOW_INTERVAL = 18 * 60 * 1000L;

    /**
     * 计算下一轮的实际排期延迟。
     *
     * <p>执行间隔默认 50 分钟，而「只收能量时间」窗口通常只有 31 分钟：
     * 按原间隔排期很容易整段错过（上一轮在窗口前跑完，下一轮就到窗口之后了），
     * 早上那一波能量收不到。
     *
     * <p>两个地方压短：当前正处在窗口内；或窗口还没开始但距开始已不足一个间隔。
     */
    private static long nextCheckDelay(long checkInterval) {
        try {
            if (checkInterval <= 0) {
                return checkInterval;
            }
            java.util.List<String> ranges = BaseModel.getEnergyTime().getValue();
            if (ranges == null || ranges.isEmpty()) {
                return checkInterval;
            }
            long now = System.currentTimeMillis();
            if (Boolean.TRUE.equals(TimeUtil.checkInTimeRange(now, ranges))) {
                return Math.min(checkInterval, ENERGY_WINDOW_INTERVAL);
            }
            // 窗口尚未开始：若距开始不足一个间隔，也压到能赶上
            for (String range : ranges) {
                if (range == null) {
                    continue;
                }
                int dash = range.indexOf('-');
                String startStr = dash > 0 ? range.substring(0, dash).trim() : range.trim();
                if (startStr.isEmpty()) {
                    continue;
                }
                java.util.Calendar start = TimeUtil.getTodayCalendarByTimeStr(startStr);
                if (start == null) {
                    continue;
                }
                long startMillis = start.getTimeInMillis();
                if (startMillis > now && startMillis - now < checkInterval) {
                    return Math.max(startMillis - now, 30_000L);
                }
            }
        } catch (Throwable t) {
            Log.printStackTrace("nextCheckDelay err:", t);
        }
        return checkInterval;
    }

    private static void execDelayedHandler(long delayMillis) {
        mainHandler.postDelayed(() -> mainTask.startTask(false), delayMillis);
        try {
            NotificationUtil.updateNextExecText(System.currentTimeMillis() + delayMillis);
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
    }

    private static void stopHandler() {
        mainTask.stopTask();
        ModelTask.stopAllTask();
    }

    public static void updateDay() {
        Calendar nowCalendar = Calendar.getInstance();
        try {
            int nowYear = nowCalendar.get(Calendar.YEAR);
            int nowMonth = nowCalendar.get(Calendar.MONTH);
            int nowDay = nowCalendar.get(Calendar.DAY_OF_MONTH);
            if (dayCalendar.get(Calendar.YEAR) != nowYear || dayCalendar.get(Calendar.MONTH) != nowMonth || dayCalendar.get(Calendar.DAY_OF_MONTH) != nowDay) {
                dayCalendar = (Calendar) nowCalendar.clone();
                dayCalendar.set(Calendar.HOUR_OF_DAY, 0);
                dayCalendar.set(Calendar.MINUTE, 0);
                dayCalendar.set(Calendar.SECOND, 0);
                Log.record("日期更新为：" + nowYear + "-" + (nowMonth + 1) + "-" + nowDay);
                setWakenAtTimeAlarm();
            }
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
        try {
            Statistics.save(nowCalendar);
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
        try {
            Status.save(nowCalendar);
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
        try {
            FriendWatch.updateDay();
        } catch (Exception e) {
            Log.printStackTrace(e);
        }
    }

    @SuppressLint({"ScheduleExactAlarm", "MissingPermission"})
    private static Boolean setAlarmTask(long triggerAtMillis, PendingIntent operation) {
        try {
            AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation);
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAtMillis, operation);
            }
            Log.i("setAlarmTask triggerAtMillis:" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(triggerAtMillis) + " operation:" + (operation == null ? "" : operation.toString()));
            return true;
        } catch (Throwable th) {
            Log.i(TAG, "setAlarmTask err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    private static Boolean unsetAlarmTask(PendingIntent operation) {
        try {
            if (operation != null) {
                AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
                alarmManager.cancel(operation);
            }
            return true;
        } catch (Throwable th) {
            Log.i(TAG, "unsetAlarmTask err:");
            Log.printStackTrace(TAG, th);
        }
        return false;
    }

    public static String requestString(RpcEntity rpcEntity) {
        return rpcBridge.requestString(rpcEntity, 3, -1);
    }

    public static String requestString(RpcEntity rpcEntity, int tryCount, int retryInterval) {
        return rpcBridge.requestString(rpcEntity, tryCount, retryInterval);
    }

    public static String requestString(String method, String data) {
        return rpcBridge.requestString(method, data);
    }

    public static String requestString(String method, String data, String relation) {
        return rpcBridge.requestString(method, data, relation);
    }

    /*public static String requestString(String method, String data, String relation, Long time) {
        return rpcBridge.requestString(method, data, relation, time);
    }*/

    public static String requestString(String method, String data, int tryCount, int retryInterval) {
        return rpcBridge.requestString(method, data, tryCount, retryInterval);
    }

    public static String requestString(String method, String data, String relation, int tryCount, int retryInterval) {
        return rpcBridge.requestString(method, data, relation, tryCount, retryInterval);
    }

    /*public static String requestString(String method, String data, String relation, Long time, int tryCount, int retryInterval) {
        return rpcBridge.requestString(method, data, relation, time, tryCount, retryInterval);
    }*/

    public static RpcEntity requestObject(RpcEntity rpcEntity) {
        return rpcBridge.requestObject(rpcEntity, 3, -1);
    }

    public static RpcEntity requestObject(RpcEntity rpcEntity, int tryCount, int retryInterval) {
        return rpcBridge.requestObject(rpcEntity, tryCount, retryInterval);
    }

    public static RpcEntity requestObject(String method, String data) {
        return rpcBridge.requestObject(method, data);
    }

    public static RpcEntity requestObject(String method, String data, String relation) {
        return rpcBridge.requestObject(method, data, relation);
    }

    /*public static RpcEntity requestObject(String method, String data, String relation, Long time) {
        return rpcBridge.requestObject(method, data, relation, time);
    }*/

    public static RpcEntity requestObject(String method, String data, int tryCount, int retryInterval) {
        return rpcBridge.requestObject(method, data, tryCount, retryInterval);
    }

    public static RpcEntity requestObject(String method, String data, String relation, int tryCount, int retryInterval) {
        return rpcBridge.requestObject(method, data, relation, tryCount, retryInterval);
    }

    /*public static RpcEntity requestObject(String method, String data, String relation, Long time, int tryCount, int retryInterval) {
        return rpcBridge.requestObject(method, data, relation, time, tryCount, retryInterval);
    }*/

    public static void reLoginByBroadcast() {
        try {
            context.sendBroadcast(new Intent("com.eg.android.AlipayGphone.sesame.reLogin"));
        } catch (Throwable th) {
            Log.i(TAG, "sesame sendBroadcast reLogin err:");
            Log.printStackTrace(TAG, th);
        }
    }

    public static void restartByBroadcast() {
        try {
            context.sendBroadcast(new Intent("com.eg.android.AlipayGphone.sesame.restart").addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES));
        } catch (Throwable th) {
            Log.i(TAG, "sesame sendBroadcast restart err:");
            Log.printStackTrace(TAG, th);
        }
    }

    private static int getPendingIntentFlag() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT;
        } else {
            return PendingIntent.FLAG_UPDATE_CURRENT;
        }
    }

    public static Object getMicroApplicationContext() {
        if (microApplicationContextObject == null) {
            return microApplicationContextObject = XHelpers.callMethod(XHelpers.callStaticMethod(XHelpers.findClass("com.alipay.mobile.framework.AlipayApplication", classLoader), "getInstance"), "getMicroApplicationContext");
        }
        return microApplicationContextObject;
    }

    public static Object getServiceObject(String service) {
        try {
            return XHelpers.callMethod(getMicroApplicationContext(), "findServiceByInterface", service);
        } catch (Throwable th) {
            Log.i(TAG, "getServiceObject err");
            Log.printStackTrace(TAG, th);
        }
        return null;
    }

    public static Object getUserObject() {
        try {
            return XHelpers.callMethod(getServiceObject(XHelpers.findClass("com.alipay.mobile.personalbase.service.SocialSdkContactService", classLoader).getName()), "getMyAccountInfoModelByLocal");
        } catch (Throwable th) {
            Log.i(TAG, "getUserObject err");
            Log.printStackTrace(TAG, th);
        }
        return null;
    }

    public static String getUserId() {
        try {
            Object userObject = getUserObject();
            if (userObject != null) {
                return (String) XHelpers.getObjectField(userObject, "userId");
            }
        } catch (Throwable th) {
            Log.i(TAG, "getUserId err");
            Log.printStackTrace(TAG, th);
        }
        return null;
    }

    public static void reLogin() {
        mainHandler.post(() -> {
            if (reLoginCount.get() < 5) {
                execDelayedHandler(reLoginCount.getAndIncrement() * 5000L);
            } else {
                execDelayedHandler(Math.max(BaseModel.getCheckInterval().getValue(), 180_000));
            }
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setClassName(ClassUtil.PACKAGE_NAME, ClassUtil.CURRENT_USING_ACTIVITY);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            offline = true;
            context.startActivity(intent);
        });
    }

    /*public static Boolean reLogin() {
        Object authService = getExtServiceByInterface("com.alipay.mobile.framework.service.ext.security.AuthService");
        if ((Boolean) XHelpers.callMethod(authService, "rpcAuth")) {
            return true;
        }
        Log.record("重新登录失败");
        return false;
    }*/

    private class AlipayBroadcastReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            Log.i("sesame broadcast action:" + action + " intent:" + intent);
            if (action != null) {
                switch (action) {
                    case "com.eg.android.AlipayGphone.sesame.restart":
                        String userId = intent.getStringExtra("userId");
                        if (StringUtil.isEmpty(userId) || Objects.equals(UserIdMap.getCurrentUid(), userId)) {
                            BroadcastReceiver.PendingResult r = goAsync();
                            new Thread(() -> {
                                try {
                                    initHandler(true);
                                } catch (Throwable th) {
                                    Log.printStackTrace(TAG, th);
                                }
                                r.finish();
                            }, "Sesame-Restart").start();
                        }
                        break;
                    case "com.eg.android.AlipayGphone.sesame.execute":
                        BroadcastReceiver.PendingResult r2 = goAsync();
                        new Thread(() -> {
                            try {
                                initHandler(false);
                            } catch (Throwable th) {
                                Log.printStackTrace(TAG, th);
                            }
                            r2.finish();
                        }, "Sesame-Execute").start();
                        break;
                    case "com.eg.android.AlipayGphone.sesame.reLogin":
                        reLogin();
                        break;
                    case "com.eg.android.AlipayGphone.sesame.status":
                        try {
                            Log.i(TAG, "broadcast: recv query, send active status");
                            context.sendBroadcast(new Intent("com.sesame.wu.status"));
                        } catch (Throwable th) {
                            Log.i(TAG, "sesame sendBroadcast status err:");
                            Log.printStackTrace(TAG, th);
                        }
                        break;
                    case "com.eg.android.AlipayGphone.sesame.rpctest":
                        try {
                            String method = intent.getStringExtra("method");
                            String data = intent.getStringExtra("data");
                            String type = intent.getStringExtra("type");
                            // Log.record("收到测试消息:\n方法:" + method + "\n数据:" + data + "\n类型:" + type);
                            TestRpc.start(method, data, type);
                        } catch (Throwable th) {
                            Log.i(TAG, "sesame rpctest err:");
                            Log.printStackTrace(TAG, th);
                        }
                        break;
                    case "com.eg.android.AlipayGphone.sesame.reloadConfig":
                        // UI 侧修改日志开关等共享配置后通知本进程重载，使开关在注入进程中即时生效
                        try {
                            AppConfig.load();
                            // 抓包开关改动后无需重启支付宝:立即重装 HTTP/WebView 抓包钩子,
                            // 否则本进程内存里的 BaseModel 开关仍是旧值,钩子不会装上/不会生效
                            boolean capEnabled = com.sesame.wu.data.AppConfig.INSTANCE.getEnableDebugLog()
                                    || (BaseModel.getNewRpc().getValue()
                                    && (BaseModel.getDebugMode().getValue() || BaseModel.getCaptureLog().getValue()));
                            if (capEnabled) {
                                if (!com.sesame.wu.data.AppConfig.INSTANCE.getEnableDebugLog()) {
                                    com.sesame.wu.data.AppConfig.INSTANCE.setEnableDebugLog(true);
                                    com.sesame.wu.data.AppConfig.save();
                                }
                                installHttpCaptureHooks();
                            }
                            Log.i(TAG, "reload AppConfig from UI");
                        } catch (Throwable th) {
                            Log.i(TAG, "sesame reloadConfig err:");
                            Log.printStackTrace(TAG, th);
                        }
                        break;
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerBroadcastReceiver(Context context) {
        try {
            if (broadcastReceiverRegistered && broadcastReceiver != null) {
                try {
                    context.unregisterReceiver(broadcastReceiver);
                    broadcastReceiverRegistered = false;
                    Log.i(TAG, "hook unregisterBroadcastReceiver successfully");
                } catch (Throwable t) {
                    Log.printStackTrace("hook unregisterBroadcastReceiver 失败", t);
                }
            }

            IntentFilter intentFilter = new IntentFilter();
            intentFilter.addAction("com.eg.android.AlipayGphone.sesame.restart");
            intentFilter.addAction("com.eg.android.AlipayGphone.sesame.execute");
            intentFilter.addAction("com.eg.android.AlipayGphone.sesame.reLogin");
            intentFilter.addAction("com.eg.android.AlipayGphone.sesame.status");
            intentFilter.addAction("com.eg.android.AlipayGphone.sesame.rpctest");
            intentFilter.addAction("com.eg.android.AlipayGphone.sesame.reloadConfig");

            broadcastReceiver = new AlipayBroadcastReceiver();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(broadcastReceiver, intentFilter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(broadcastReceiver, intentFilter);
            }
            broadcastReceiverRegistered = true;
            Log.i(TAG, "hook registerBroadcastReceiver successfully");
        } catch (Throwable th) {
            Log.printStackTrace("hook registerBroadcastReceiver 失败", th);
        }
    }

    // 滑块验证hook注册
    private void initSimplePageManager() {
        if (shouldEnableSimplePageManager()) {
            enableWindowMonitoring(classLoader);
            addHandler("com.alipay.mobile.nebulax.xriver.activity.XRiverActivity", new Captcha1Handler());
            addHandler("com.eg.android.AlipayGphone.AlipayLogin", new Captcha2Handler());
        }
    }

    /**
     * 检查目标应用版本是否需要启用SimplePageManager功能
     *
     * @return true表示版本低于等于10.6.58.99999，需要启用；false表示不需要
     */
    private boolean shouldEnableSimplePageManager() {
        if (alipayVersion.toString().isEmpty()) {
            return false;
        }

        AlipayVersion maxSupported = new AlipayVersion("10.6.58.99999");
        if (alipayVersion.compareTo(maxSupported) > 0) {
            // 只有在不支持时才打印警告
            Log.record("目标应用版本[" + alipayVersion.getVersionString() + "]高于[10.6.58.99999]不支持自动过滑块验证");
            return false;
        }

        return true;
    }
}
