package com.sesame.wu.ui.miuix

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.window.Dialog
import com.sesame.wu.data.ConfigPreload
import com.sesame.wu.data.ConfigV2
import com.sesame.wu.data.Model
import com.sesame.wu.data.ModelField
import com.sesame.wu.data.ModelGroup
import com.sesame.wu.data.AppConfig
import com.sesame.wu.data.modelFieldExt.ChoiceModelField
import com.sesame.wu.data.modelFieldExt.EmptyModelField
import com.sesame.wu.data.modelFieldExt.IntegerModelField
import com.sesame.wu.data.modelFieldExt.SelectAndCountModelField
import com.sesame.wu.data.modelFieldExt.SelectAndCountOneModelField
import com.sesame.wu.data.modelFieldExt.SelectModelField
import com.sesame.wu.data.modelFieldExt.SelectOneModelField
import com.sesame.wu.entity.IdAndName
import com.sesame.wu.entity.KVNode
import com.sesame.wu.util.FileUtil
import com.sesame.wu.util.Log
import com.sesame.wu.util.PermissionUtil
import com.sesame.wu.util.StringUtil
import com.sesame.wu.util.ToastUtil
import com.sesame.wu.util.idMap.UserIdMap
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

class MiuixSettingsActivity : MiuixBaseActivity() {

    private var userId: String? = null

    /** 是否已具备「所有文件访问」权限；无权限时禁止进入编辑页(否则改动无法落盘,静默丢配置) */
    private var hasFilePermission by mutableStateOf(false)

    /** 保存失败 Toast 节流时间戳,避免字段连续自动保存失败时轰炸 */
    private var lastSaveFailTipAt = 0L

    /** 本次进入设置后是否改过字段：决定返回时要不要发重载广播并提示 */
    private var fieldChanged = false

    /** 三级导航状态：null=分组目录(二级)；非null=该分组字段页(三级) */
    var currentGroup by mutableStateOf<ModelGroup?>(null)

    /** 是否由「配置」页点击分组直接进入字段页(带 group 参数启动)。
     *  直进时按返回应直接退出回主界面；否则会跳到分组目录页，出现"返回后又跳到另一个配置页面"的观感。 */
    private var isDirectGroupEntry = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userId = intent.getStringExtra("userId")
        hasFilePermission = PermissionUtil.checkFilePermissions(this)
        if (hasFilePermission) {
            prepareConfig()
        }
        setAppContent {
            if (hasFilePermission) {
                SettingsContent(this, userId)
            } else {
                PermissionDeniedPage(onGrant = { PermissionUtil.checkOrRequestFilePermissions(this) })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从系统授权页返回后刷新权限状态; 授权成功才初始化配置并进入编辑页
        val granted = PermissionUtil.checkFilePermissions(this)
        if (granted != hasFilePermission) {
            hasFilePermission = granted
            if (granted) {
                prepareConfig()
            }
        }
    }

    /** 加载配置前的统一初始化(含从分组直进参数) */
    private fun prepareConfig() {
        Model.initAllModel()
        ConfigPreload.prepare(userId)
        intent.getStringExtra("group")?.let { code ->
            ModelGroup.getByCode(code)?.let {
                currentGroup = it
                isDirectGroupEntry = true
            }
        }
    }

    /**
     * 统一返回入口：顶栏返回按钮与系统返回键共用，保证「返回路径」和「保存行为」一致。
     * - 无文件权限(引导页)：直接退出，不做保存
     * - 由分组目录进入的字段页：返回分组目录
     * - 其余(分组目录 / 从配置页直进的字段页)：先保存再退出
     */
    fun goBack() {
        if (!hasFilePermission) {
            finish()
            return
        }
        if (currentGroup != null && !isDirectGroupEntry) {
            // 退回分组目录也算一次「离开配置」：改过就落盘、通知重载并给个确认
            flushIfChanged()
            currentGroup = null
        } else {
            flushIfChanged()
            finish()
        }
    }

    @Suppress("MissingSuperCall", "DEPRECATION")
    override fun onBackPressed() {
        goBack()
    }

    /**
     * 离开配置时调用：本次改过字段才落盘、通知支付宝重载并提示，
     * 没改过就什么都不做（避免每次返回都打断正在跑的任务）。
     */
    private fun flushIfChanged() {
        if (!fieldChanged) {
            return
        }
        if (ConfigV2.save(userId, true)) {
            fieldChanged = false
            sendRestartIfNeeded()
            ToastUtil.show(this, "设置已保存，下一轮任务生效")
        } else {
            showSaveFailTip()
        }
    }

    /** 字段改动后的自动保存; 失败时提示(否则改动会静默丢失,重启还原默认) */
    fun onFieldSaved() {
        fieldChanged = true
        if (!ConfigV2.save(userId, false)) {
            showSaveFailTip()
        }
    }

    private fun showSaveFailTip() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSaveFailTipAt < 2000) {
            return
        }
        lastSaveFailTipAt = now
        ToastUtil.show(this, "保存失败！请检查 Sesame-Wu 是否已开启「所有文件访问」权限(系统设置-应用-特殊权限)")
    }

    private fun sendRestartIfNeeded() {
        try {
            // 无论编辑的是账号配置还是“默认”,都通知支付宝进程重新加载;
            // 不带 userId = 当前登录账号立即重载(空 userId 在支付宝侧会匹配当前账号)
            val intent = Intent("com.eg.android.AlipayGphone.sesame.restart")
            if (!StringUtil.isEmpty(userId)) {
                intent.putExtra("userId", userId)
            }
            intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            sendBroadcast(intent)
        } catch (th: Throwable) {
            Log.printStackTrace(th)
        }
    }
}

@Composable
fun SettingsContent(activity: MiuixSettingsActivity, userId: String?) {
    val context = LocalContext.current

    // 三级导航状态:null=分组目录(二级)
    val group = activity.currentGroup
    var showDeleteDialog by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri != null) {
            val file = ConfigPreload.getConfigFile(userId)
            try {
                context.contentResolver.openOutputStream(uri)?.use { os ->
                    file.inputStream().use { it.copyTo(os) }
                }
                ToastUtil.show(context, "导出成功！")
            } catch (e: Exception) {
                ToastUtil.show(context, "导出失败！")
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val file = ConfigPreload.getConfigFile(userId)
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                if (!StringUtil.isEmpty(userId)) {
                    try {
                        val intent = Intent("com.eg.android.AlipayGphone.sesame.restart")
                        intent.putExtra("userId", userId)
                        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                        context.sendBroadcast(intent)
                    } catch (th: Throwable) {
                        Log.printStackTrace(th)
                    }
                }
                Model.initAllModel()
                ConfigPreload.prepare(userId)
                ToastUtil.show(context, "导入成功！")
            } catch (e: Exception) {
                ToastUtil.show(context, "导入失败！")
            }
        }
    }

    if (group != null) {
        GroupFieldsPage(activity, userId, group)
        return
    }

    // ============ 二级:分组目录(标题) ============
    Scaffold(
        topBar = {
            LogTopBar(
                title = "配置设置",
                onBack = { activity.goBack() },
                onImport = { importLauncher.launch("*/*") },
                onExport = {
                    // 文件名用账号昵称（取不到才退回 UID）；昵称可能含非法字符，先净化
                    val tag = FileUtil.sanitizeFileNamePart(UserIdMap.getDisplayName(userId))
                    exportLauncher.launch("[" + tag + "]-config_v2.json")
                },
                onClear = { showDeleteDialog = true }
            )
        },
        containerColor = MiuixTheme.colorScheme.surface
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // 账号上下文卡片：明确“正在编辑谁的配置”，避免改错账号（既美观又实用）
            AccountContextCard(userId)
            Spacer(Modifier.height(12.dp))
            SmallTitle(text = "配置分组")
            CardColumn {
                // 全部 ModelGroup 均展示(含空分组),不隐藏任何入口
                ModelGroup.values().forEach { g ->
                    val fieldCount = Model.getGroupModelConfig(g).values.sumOf { it.fields.size }
                    val desc = GROUP_DESC[g]
                    val subtitle = when {
                        desc.isNullOrBlank() && fieldCount > 0 -> "共 $fieldCount 项设置"
                        desc.isNullOrBlank() -> "暂无配置项"
                        fieldCount > 0 -> "$desc · 共 $fieldCount 项"
                        else -> "$desc · 暂无配置项"
                    }
                    GroupEntryRow(
                        emoji = GROUP_EMOJI[g] ?: "📦",
                        title = g.getName(),
                        subtitle = subtitle,
                        onClick = { activity.currentGroup = g }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))

            if (showDeleteDialog) {
                ConfirmDialog(
                    title = "警告",
                    text = "确认删除该配置？",
                    onConfirm = {
                        showDeleteDialog = false
                        if (ConfigPreload.getConfigFile(userId).let { com.sesame.wu.util.FileUtil.deleteFile(it) }) {
                            ToastUtil.show(context, "配置删除成功")
                        } else {
                            ToastUtil.show(context, "删除失败！请检查「所有文件访问」权限")
                        }
                        activity.finish()
                    },
                    onDismiss = { showDeleteDialog = false }
                )
            }
        }
    }
}

/**
 * 账号上下文卡片：在配置分组入口页顶部明确“正在编辑谁的配置”。
 * 默认配置会作为新账号的继承模板，账号配置只影响对应账号——这点此前常被误解，故置顶提示。
 */
@Composable
fun AccountContextCard(userId: String?) {
    val isDefault = userId.isNullOrBlank()
    CardColumn {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(40.dp)
                    .neuPressed(CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(text = if (isDefault) "🗂️" else "👤", fontSize = 18.sp)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (isDefault) "默认配置模板" else "账号配置",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onBackground
                )
                Text(
                    text = if (isDefault) "新账号首次加载时会继承此模板" else "账号：$userId",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                )
            }
        }
    }
}

/** 三级:某大类分组下的全部配置字段(懒加载,避免整页全量组合造成的卡顿) */
@Composable
fun GroupFieldsPage(activity: MiuixSettingsActivity, userId: String?, group: ModelGroup) {
    val modelConfigs = Model.getGroupModelConfig(group).values.toList()
    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = (GROUP_EMOJI[group] ?: "📦") + "  " + group.getName(),
                navigationIcon = {
                    IconButton(onClick = { activity.goBack() }) {
                        Icon(
                            imageVector = Icons.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = MiuixTheme.colorScheme.onBackground
                        )
                    }
                }
            )
        },
        containerColor = MiuixTheme.colorScheme.surface
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            if (modelConfigs.isEmpty()) {
                // 空分组:该组暂无任何配置字段
                item(key = "empty-group") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 60.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = GROUP_EMOJI[group] ?: "📦",
                            fontSize = 44.sp
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "该分组暂无配置项",
                            fontSize = 15.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                    }
                }
            } else {
                modelConfigs.forEachIndexed { mcIdx, mc ->
                    // 每个配置分区包裹进一张拟态凸起卡片，字段成组呈现，视觉更有层次
                    item(key = "section-$mcIdx") {
                        CardColumn {
                            if (!mc.name.isNullOrBlank()) {
                                SmallTitle(text = mc.name ?: "")
                            }
                            mc.fields.values.forEach { field ->
                                // 父开关关着的子项不显示：配置项多的时候一堆灰掉的子项很碍眼
                                if (isFieldVisible(field, mc.fields)) {
                                    FieldItem(field = field, onSave = { activity.onFieldSaved() })
                                }
                            }
                        }
                    }
                    item(key = "section-spacer-$mcIdx") {
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
    }
}

/**
 * 字段自身及其所有父项开关都为开时才显示。
 *
 * <p>逐级向上查、限制 10 层，避免配置写错形成环时卡死；父项找不到就按显示处理，
 * 不让一个拼写错误把整页字段藏起来。
 */
private fun isFieldVisible(field: ModelField<*>, fields: Map<String, ModelField<*>>): Boolean {
    var cursor: ModelField<*> = field
    var depth = 0
    while (cursor.parentCode != null && depth < 10) {
        val parent = fields[cursor.parentCode] ?: return true
        if (parent.value != true) {
            return false
        }
        cursor = parent
        depth++
    }
    return true
}

@Composable
fun FieldItem(field: ModelField<*>, onSave: () -> Unit) {
    val context = LocalContext.current
    when (field.type) {
        "BOOLEAN" -> {
            var checked by remember { mutableStateOf(field.value as? Boolean ?: false) }
            SwitchPreference(
                title = field.name ?: "",
                summary = field.description,
                checked = checked,
                onCheckedChange = {
                    checked = it
                    field.setObjectValue(it)
                    onSave()
                    // 开启抓包(debugMode 或独立「抓包功能」captureLog)时联动打开「抓包记录」开关,
                    // 否则 hook 装上了但 Log.debug() 因 enableDebugLog=false 直接 return, 抓包日志永远为空
                    if ((field.getCode() == "debugMode" || field.getCode() == "captureLog") && it) {
                        AppConfig.INSTANCE.enableDebugLog = true
                        AppConfig.save()
                        // 通知支付宝进程重载共享配置,否则只是把 appConfig.json 落盘,
                        // 注入进程内存里的 AppConfig.INSTANCE 仍是旧值,抓包日志依旧为空
                        try {
                            context.sendBroadcast(Intent("com.eg.android.AlipayGphone.sesame.reloadConfig").addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES))
                        } catch (th: Throwable) {
                            Log.printStackTrace(th)
                        }
                    }
                }
            )
        }

        "INTEGER", "MULTIPLY_INTEGER" -> {
            val imf = field as? IntegerModelField
            // 未设上限时不能退回固定值：不少字段的默认值远大于 100（「同步步数 | 自定义」默认 22000、
            // 「健康岛 | 停止能量泵阈值」默认 10000、「执行间隔」默认 800…），量程写死会让滑块
            // 与默认值自相矛盾，用户连默认值都调不回去。按当前值给一倍余量。
            val currentValue = field.value as? Int ?: 0
            val rawMin = (imf?.minLimit ?: 0).toFloat()
            val rawMax = (imf?.maxLimit ?: maxOf(100, currentValue * 2)).toFloat()
            val min = minOf(rawMin, rawMax)
            val max = if (maxOf(rawMin, rawMax) <= min) min + 1f else maxOf(rawMin, rawMax)
            var value by remember { mutableFloatStateOf((field.value as? Int ?: 0).toFloat().coerceIn(min, max)) }
            var showDialog by remember { mutableStateOf(false) }
            // 弹窗打开期间保持按下态，避免松手后高亮立刻消失（对齐官方 ArrowSection 示例）
            var dialogHoldDown by remember { mutableStateOf(false) }
            SliderPreference(
                title = field.name ?: "",
                summary = field.description,
                value = value.coerceIn(min, max),
                valueRange = min..max,
                valueText = value.roundToInt().toString(),
                onValueChange = { value = it.coerceIn(min, max) },
                onValueChangeFinished = {
                    field.setObjectValue(value.roundToInt())
                    onSave()
                },
                // 传了 onClick 组件会自己显示尾部箭头；点击整行（标题/摘要区）开精确输入
                onClick = {
                    showDialog = true
                    dialogHoldDown = true
                },
                holdDownState = dialogHoldDown
            )
            if (showDialog) {
                EditDialog(
                    title = field.name ?: "",
                    initial = value.roundToInt().toString(),
                    multiline = false,
                    numeric = true,
                    onConfirm = { input ->
                        val parsed = input.trim().toIntOrNull()
                        if (parsed == null) {
                            // 已过滤成纯数字，唯一可能是空串：不关弹窗，让用户接着填
                            showDialog = true
                        } else {
                            // 与滑块同一量程：超出 [min, max] 的一律收敛，避免刻度与存盘值错位
                            val applied = parsed.coerceIn(min.toInt(), max.toInt())
                            field.setObjectValue(applied)
                            // 同步本地状态，让滑块立刻反映弹窗改动的值
                            value = applied.toFloat()
                            onSave()
                            showDialog = false
                            dialogHoldDown = false
                        }
                    },
                    onDismiss = {
                        showDialog = false
                        dialogHoldDown = false
                    }
                )
            }
        }

        "STRING", "TEXT" -> {
            var showDialog by remember { mutableStateOf(false) }
            ArrowPreference(
                title = field.name ?: "",
                summary = field.configValue,
                onClick = { showDialog = true }
            )
            if (showDialog) {
                EditDialog(
                    title = field.name ?: "",
                    initial = field.configValue ?: "",
                    multiline = false,
                    onConfirm = {
                        field.setObjectValue(it)
                        onSave()
                        showDialog = false
                    },
                    onDismiss = { showDialog = false }
                )
            }
        }

        "READ_TEXT", "URL_TEXT" -> {
            ArrowPreference(
                title = field.name ?: "",
                summary = field.configValue
            )
        }

        "SELECT_ONE" -> {
            val smf = field as? SelectOneModelField
            val options = smf?.expandValue ?: emptyList()
            val current = field.value as? String
            var showDialog by remember { mutableStateOf(false) }
            ArrowPreference(
                title = field.name ?: "",
                summary = options.firstOrNull { it.id == current }?.name,
                onClick = { showDialog = true }
            )
            if (showDialog) {
                SelectionDialog(
                    title = field.name ?: "",
                    single = true,
                    withCount = false,
                    options = options,
                    selectedIds = if (current != null) setOf(current) else emptySet(),
                    onConfirm = { ids, _ ->
                        field.setObjectValue(ids.firstOrNull())
                        onSave()
                        showDialog = false
                    },
                    onDismiss = { showDialog = false }
                )
            }
        }

        "SELECT" -> {
            val smf = field as? SelectModelField
            val options = smf?.expandValue ?: emptyList()
            val current = (field.value as? Set<*>)?.mapNotNull { it?.toString() }?.toSet() ?: emptySet()
            var showDialog by remember { mutableStateOf(false) }
            ArrowPreference(
                title = field.name ?: "",
                summary = "已选 ${current.size} 项",
                onClick = { showDialog = true }
            )
            if (showDialog) {
                SelectionDialog(
                    title = field.name ?: "",
                    single = false,
                    withCount = false,
                    options = options,
                    selectedIds = current,
                    onConfirm = { ids, _ ->
                        field.setObjectValue(ids)
                        onSave()
                        showDialog = false
                    },
                    onDismiss = { showDialog = false }
                )
            }
        }

        "SELECT_AND_COUNT_ONE" -> {
            val smf = field as? SelectAndCountOneModelField
            val options = smf?.expandValue ?: emptyList()
            val kv = field.value as? KVNode<*, *>
            val current = kv?.key?.toString()
            val currentCount = (kv?.value as? Number)?.toInt() ?: 1
            var showDialog by remember { mutableStateOf(false) }
            ArrowPreference(
                title = field.name ?: "",
                summary = options.firstOrNull { it.id == current }?.name,
                onClick = { showDialog = true }
            )
            if (showDialog) {
                SelectionDialog(
                    title = field.name ?: "",
                    single = true,
                    withCount = true,
                    options = options,
                    selectedIds = if (current != null) setOf(current) else emptySet(),
                    selectedCounts = if (current != null) mapOf(current to currentCount) else emptyMap(),
                    onConfirm = { ids, counts ->
                        smf?.clear()
                        ids.firstOrNull()?.let { smf?.add(it, counts[it] ?: 1) }
                        onSave()
                        showDialog = false
                    },
                    onDismiss = { showDialog = false }
                )
            }
        }

        "SELECT_AND_COUNT" -> {
            val smf = field as? SelectAndCountModelField
            val options = smf?.expandValue ?: emptyList()
            val currentMap = field.value as? Map<*, *>
            // 同时取出每项已保存的数量，供弹窗回填（只取 key 会让数量每次被重置为 1）
            val currentCounts = currentMap?.entries
                ?.mapNotNull { (k, v) ->
                    k?.toString()?.let { key -> key to ((v as? Number)?.toInt() ?: 1) }
                }
                ?.toMap()
                ?: emptyMap()
            val current = currentCounts.keys
            var showDialog by remember { mutableStateOf(false) }
            ArrowPreference(
                title = field.name ?: "",
                summary = if (current.isEmpty()) "未选择"
                else "已选 ${current.size} 项 · 共 ${currentCounts.values.sum()} 次",
                onClick = { showDialog = true }
            )
            if (showDialog) {
                SelectionDialog(
                    title = field.name ?: "",
                    single = false,
                    withCount = true,
                    options = options,
                    selectedIds = current,
                    selectedCounts = currentCounts,
                    onConfirm = { ids, counts ->
                        smf?.clear()
                        ids.forEach { smf?.add(it, counts[it] ?: 1) }
                        onSave()
                        showDialog = false
                    },
                    onDismiss = { showDialog = false }
                )
            }
        }

        "LIST" -> {
            val list = (field.value as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
            var showDialog by remember { mutableStateOf(false) }
            ArrowPreference(
                title = field.name ?: "",
                summary = list.joinToString(","),
                onClick = { showDialog = true }
            )
            if (showDialog) {
                EditDialog(
                    title = field.name ?: "",
                    initial = list.joinToString("\n"),
                    multiline = true,
                    onConfirm = { text ->
                        val newList = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        field.setObjectValue(newList)
                        onSave()
                        showDialog = false
                    },
                    onDismiss = { showDialog = false }
                )
            }
        }

        "CHOICE" -> {
            val cmf = field as? ChoiceModelField
            val choiceArray = cmf?.expandKey ?: emptyArray()
            val current = field.value as? Int ?: 0
            var showDialog by remember { mutableStateOf(false) }
            ArrowPreference(
                title = field.name ?: "",
                summary = choiceArray.getOrNull(current),
                onClick = { showDialog = true }
            )
            if (showDialog) {
                ChoiceDialog(
                    title = field.name ?: "",
                    options = choiceArray,
                    current = current,
                    onConfirm = { idx ->
                        field.setObjectValue(idx)
                        onSave()
                        showDialog = false
                    },
                    onDismiss = { showDialog = false }
                )
            }
        }

        "EMPTY" -> {
            val emf = field as? EmptyModelField
            ArrowPreference(
                title = field.name ?: "",
                onClick = { emf?.clickRunner?.run() }
            )
        }

        else -> {
            Text(
                text = field.name ?: "",
                color = MiuixTheme.colorScheme.onBackground
            )
        }
    }
}

@Composable
fun EditDialog(
    title: String,
    initial: String,
    multiline: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    numeric: Boolean = false
) {
    var text by remember { mutableStateOf(initial) }
    Dialog(onDismissRequest = onDismiss) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(MiuixTheme.colorScheme.surface, RoundedCornerShape(16.dp))
                .padding(16.dp)
        ) {
            Column {
                Text(title, color = MiuixTheme.colorScheme.onBackground)
                Spacer(Modifier.height(8.dp))
                TextField(
                    value = text,
                    onValueChange = { input ->
                        // 数字字段只收数字并限 9 位：既挡掉非法字符，也避免超长输入让保存时
                        // toIntOrNull 溢出返回 null、点了保存却没反应（9 位最大 999999999，不会溢出）
                        text = if (numeric) input.filter { it.isDigit() }.take(9) else input
                    },
                    label = title,
                    // 数字字段直接弹数字键盘，省去在中文输入法里再切一次数字页；
                    // 非数字字段传 Default，与不传等价，行为不变
                    keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Number)
                                      else KeyboardOptions.Default,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                DialogActionButtons(
                    onConfirm = { onConfirm(text) },
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
fun SelectionDialog(
    title: String,
    single: Boolean,
    withCount: Boolean,
    options: List<IdAndName>,
    selectedIds: Set<String>,
    onConfirm: (Set<String>, Map<String, Int>) -> Unit,
    onDismiss: () -> Unit,
    selectedCounts: Map<String, Int> = emptyMap(),
) {
    var sel by remember { mutableStateOf(selectedIds) }
    // 必须回填已保存的每项数量，否则每次打开都被重置为 1，用户改完看不出效果
    var counts by remember { mutableStateOf(selectedIds.associateWith { selectedCounts[it] ?: 1 }) }
    Dialog(onDismissRequest = onDismiss) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(MiuixTheme.colorScheme.surface, RoundedCornerShape(16.dp))
                .padding(16.dp)
        ) {
            if (single) {
                // 单选：原有布局不变
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(title, color = MiuixTheme.colorScheme.onBackground)
                    Spacer(Modifier.height(8.dp))
                    options.forEach { opt ->
                        RadioButtonPreference(
                            title = opt.name,
                            selected = sel.contains(opt.id),
                            onClick = { sel = setOf(opt.id) }
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    DialogActionButtons(
                        onConfirm = { onConfirm(sel, counts) },
                        onDismiss = onDismiss,
                    )
                }
            } else {
                // 多选：三段式布局（固定头 + 可滚体 + 固定底）
                Column(Modifier.heightIn(max = 560.dp)) {
                    // 固定头部：标题
                    Text(title, color = MiuixTheme.colorScheme.onBackground)
                    Spacer(Modifier.height(8.dp))
                    // 可滚体部：选项列表
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                    ) {
                        options.forEach { opt ->
                            val checked = sel.contains(opt.id)
                            CheckboxPreference(
                                title = opt.name,
                                checked = checked,
                                onCheckedChange = { c ->
                                    sel = if (c) sel + opt.id else sel - opt.id
                                }
                            )
                            if (withCount && checked) {
                                var c by remember(opt.id) { mutableFloatStateOf((counts[opt.id] ?: 1).toFloat()) }
                                SliderPreference(
                                    title = "数量",
                                    value = c,
                                    valueRange = 0f..100f,
                                    valueText = c.roundToInt().toString(),
                                    onValueChange = { c = it },
                                    onValueChangeFinished = { counts = counts + (opt.id to c.roundToInt()) }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    // 固定底部：全选复选框 + 操作按钮
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val selectAllState = when {
                            sel.isEmpty() -> ToggleableState.Off
                            sel.size == options.size -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                        Checkbox(
                            state = selectAllState,
                            onClick = {
                                if (sel.size == options.size) {
                                    sel = emptySet()
                                    counts = emptyMap()
                                } else {
                                    sel = options.map { it.id }.toSet()
                                    counts = options.associate { it.id to (counts[it.id] ?: 1) }
                                }
                            }
                        )
                        // 复选框与标签之间留出间距（Miuix 的 Checkbox 自身没有右侧内边距）
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "全选",
                            color = MiuixTheme.colorScheme.onBackground,
                            fontSize = 15.sp
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(text = "取消", onClick = onDismiss)
                        Spacer(Modifier.width(8.dp))
                        // 主操作按钮套主色，与「取消」区分主次
                        TextButton(
                            text = "保存",
                            onClick = { onConfirm(sel, counts) },
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ChoiceDialog(
    title: String,
    options: Array<String>,
    current: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    var sel by remember { mutableStateOf(current) }
    Dialog(onDismissRequest = onDismiss) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(MiuixTheme.colorScheme.surface, RoundedCornerShape(16.dp))
                .padding(16.dp)
        ) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(title, color = MiuixTheme.colorScheme.onBackground)
                Spacer(Modifier.height(8.dp))
                options.forEachIndexed { index, opt ->
                    RadioButtonPreference(
                        title = opt,
                        selected = sel == index,
                        onClick = { sel = index }
                    )
                }
                Spacer(Modifier.height(8.dp))
                DialogActionButtons(
                    onConfirm = { onConfirm(sel) },
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

/** 缺少「所有文件访问」权限时的引导页：配置存放于支付宝共享目录,不授权则无法落盘 */
@Composable
fun PermissionDeniedPage(onGrant: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "需要「所有文件访问」权限",
            fontSize = 19.sp,
            color = MiuixTheme.colorScheme.onBackground
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Sesame-Wu 的配置保存在支付宝共享目录 /sdcard/Android/media/com.eg.android.AlipayGphone/Sesame-Wu/ 下。\n\n模块必须被授予「所有文件访问」权限才能读取与保存配置——未授权时改动会被静默丢弃，重启后界面还原为默认值。",
            fontSize = 14.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
        Spacer(Modifier.height(20.dp))
        TextButton(text = "去授权", onClick = onGrant)
    }
}
