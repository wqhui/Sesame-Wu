package com.sesame.wu.model.task.ancientTree;

import org.json.JSONArray;
import org.json.JSONObject;

import com.sesame.wu.data.ModelFields;
import com.sesame.wu.data.ModelGroup;
import com.sesame.wu.data.modelFieldExt.BooleanModelField;
import com.sesame.wu.data.modelFieldExt.SelectModelField;
import com.sesame.wu.data.task.ModelTask;
import com.sesame.wu.entity.AreaCode;
import com.sesame.wu.model.base.TaskCommon;
import com.sesame.wu.util.Log;
import com.sesame.wu.util.MessageUtil;
import com.sesame.wu.util.Status;
import com.sesame.wu.util.TimeUtil;

import java.util.Calendar;
import java.util.Collection;
import java.util.LinkedHashSet;

public class AncientTree extends ModelTask {

    /** 日志里的模块名：check() 与 run() 入口共用，避免两处叫法不一致 */
    private static final String MODULE_NAME = "古树保护";
    private static final String TAG = AncientTree.class.getSimpleName();

    @Override
    public String getName() {
        return "古树";
    }

    @Override
    public ModelGroup getGroup() {
        return ModelGroup.FOREST;
    }

    private BooleanModelField ancientTreeOnlyWeek;
    private SelectModelField ancientTreeCityCodeList;

    @Override
    public ModelFields getFields() {
        ModelFields modelFields = new ModelFields();
        modelFields.addField(ancientTreeOnlyWeek = new BooleanModelField("ancientTreeOnlyWeek", "仅星期一、三、五运行保护古树",
                false));
        modelFields.addField(ancientTreeCityCodeList = new SelectModelField("ancientTreeCityCodeList", "古树区划代码列表",
                new LinkedHashSet<>(), AreaCode::getList));
        return modelFields;
    }

    @Override
    public Boolean check() {
        String pause = TaskCommon.pauseReason(MODULE_NAME, null);
        if (pause != null) {
            Log.other(pause);
            return false;
        }
        if (!TaskCommon.IS_AFTER_8AM) {
            return false;
        }
        if (!ancientTreeOnlyWeek.getValue()) {
            return true;
        }
        // 星期用系统常量判定：原先按 "星期一" 这类本地化文本比较，非中文系统下永远匹配不上，
        // 勾选后功能等于永久关闭
        int dayOfWeek = Calendar.getInstance().get(Calendar.DAY_OF_WEEK);
        return dayOfWeek == Calendar.MONDAY
                || dayOfWeek == Calendar.WEDNESDAY
                || dayOfWeek == Calendar.FRIDAY;
    }

    @Override
    public void run() {
        // 保底：check() 只挡 startTask，本轮若在窗口开始前已启动，这里再挡一次
        if (TaskCommon.skipModuleThisRound(MODULE_NAME, null)) {
            return;
        }
        try {
            Log.record("开始检测古树保护"); ancientTree(ancientTreeCityCodeList.getValue());
        } catch (Throwable t) {
            Log.i(TAG, "start.run err:"); Log.printStackTrace(TAG, t);
        }
    }

    private static void ancientTree(Collection<String> ancientTreeCityCodeList) {
        try {
            for (String cityCode : ancientTreeCityCodeList) {
                if (!Status.canAncientTreeToday(cityCode))
                    continue; ancientTreeProtect(cityCode); Thread.sleep(1000L);
            }
        } catch (Throwable th) {
            Log.i(TAG, "ancientTree err:"); Log.printStackTrace(TAG, th);
        }
    }

    private static void ancientTreeProtect(String cityCode) {
        try {
            JSONObject jo = new JSONObject(AncientTreeRpcCall.homePage(cityCode));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            } JSONObject data = jo.getJSONObject("data"); if (!data.has("districtBriefInfoList")) {
                return;
            } JSONArray districtBriefInfoList = data.getJSONArray("districtBriefInfoList");
            for (int i = 0; i < districtBriefInfoList.length(); i++) {
                JSONObject districtBriefInfo = districtBriefInfoList.getJSONObject(i);
                int userCanProtectTreeNum = districtBriefInfo.optInt("userCanProtectTreeNum", 0);
                if (userCanProtectTreeNum < 1)
                    continue; JSONObject districtInfo = districtBriefInfo.getJSONObject("districtInfo");
                String districtCode = districtInfo.getString("districtCode"); districtDetail(districtCode);
                TimeUtil.sleep(1000L);
            } Status.ancientTreeToday(cityCode);
        } catch (Throwable th) {
            Log.i(TAG, "ancientTreeProtect err:"); Log.printStackTrace(TAG, th);
        }
    }

    private static void districtDetail(String districtCode) {
        try {
            JSONObject jo = new JSONObject(AncientTreeRpcCall.districtDetail(districtCode));
            if (!MessageUtil.checkResultCode(TAG, jo)) {
                return;
            } JSONObject data = jo.getJSONObject("data"); if (!data.has("ancientTreeList")) {
                return;
            } JSONObject districtInfo = data.getJSONObject("districtInfo");
            String cityCode = districtInfo.getString("cityCode"); String cityName = districtInfo.getString("cityName");
            String districtName = districtInfo.getString("districtName");
            JSONArray ancientTreeList = data.getJSONArray("ancientTreeList");
            for (int i = 0; i < ancientTreeList.length(); i++) {
                JSONObject ancientTreeItem = ancientTreeList.getJSONObject(i);
                if (ancientTreeItem.getBoolean("hasProtected"))
                    continue;
                JSONObject ancientTreeControlInfo = ancientTreeItem.getJSONObject("ancientTreeControlInfo");
                int quota = ancientTreeControlInfo.optInt("quota", 0);
                int useQuota = ancientTreeControlInfo.optInt("useQuota", 0); if (quota <= useQuota)
                    continue; String itemId = ancientTreeItem.getString("projectId");
                JSONObject ancientTreeDetail = new JSONObject(AncientTreeRpcCall.projectDetail(itemId, cityCode));
                if (!MessageUtil.checkResultCode(TAG, ancientTreeDetail)) {
                    continue;
                } data = ancientTreeDetail.getJSONObject("data"); if (data.getBoolean("canProtect")) {
                    int currentEnergy = data.getInt("currentEnergy");
                    JSONObject ancientTree = data.getJSONObject("ancientTree");
                    String activityId = ancientTree.getString("activityId");
                    String projectId = ancientTree.getString("projectId");
                    JSONObject ancientTreeInfo = ancientTree.getJSONObject("ancientTreeInfo");
                    String name = ancientTreeInfo.getString("name"); int age = ancientTreeInfo.getInt("age");
                    int protectExpense = ancientTreeInfo.getInt("protectExpense");
                    cityCode = ancientTreeInfo.getString("cityCode"); if (currentEnergy < protectExpense)
                        break; TimeUtil.sleep(200);
                    jo = new JSONObject(AncientTreeRpcCall.protect(activityId, projectId, cityCode));
                    if (MessageUtil.checkResultCode(TAG, jo)) {
                        Log.forest("保护古树🎐[" + cityName + "-" + districtName + "]#" + age + "年" + name + ",消耗能量" + protectExpense + "g");
                    }
                } TimeUtil.sleep(500L);
            }
        } catch (Throwable th) {
            Log.i(TAG, "districtDetail err:"); Log.printStackTrace(TAG, th);
        }
    }
}
