package com.xposed.wetypehook

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.AssetManager
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Rect
import android.inputmethodservice.InputMethodService
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import com.xposed.wetypehook.wetype.hook.WeTypeResourceHooks
import com.xposed.wetypehook.wetype.hook.WeTypeKeyboardSymbols
import com.xposed.wetypehook.wetype.hook.WeTypeKeyboardCorners
import com.xposed.wetypehook.wetype.hook.WeTypeThemeMode
import com.xposed.wetypehook.wetype.hook.WeTypeUpdateHooks
import com.xposed.wetypehook.wetype.hook.WeTypeWindowHooks
import com.xposed.wetypehook.wetype.hook.VietnameseTelexHooks
import com.xposed.wetypehook.wetype.settings.WeTypeSettings
import com.xposed.wetypehook.xposed.HookEnvironment
import com.xposed.wetypehook.xposed.Log
import com.xposed.wetypehook.xposed.findMethod
import com.xposed.wetypehook.xposed.getObjectAs
import com.xposed.wetypehook.xposed.getStaticObject
import com.xposed.wetypehook.xposed.hookAfter
import com.xposed.wetypehook.xposed.hookBefore
import com.xposed.wetypehook.xposed.hookReplace
import com.xposed.wetypehook.xposed.hookReturnConstant
import com.xposed.wetypehook.xposed.invokeMethodAs
import com.xposed.wetypehook.xposed.invokeStaticMethodAuto
import com.xposed.wetypehook.xposed.loadClassOrNull
import com.xposed.wetypehook.xposed.putStaticObject
import com.xposed.wetypehook.xposed.sameAs
import dalvik.system.BaseDexClassLoader
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val TAG = "miuiime"
private const val WETYPE_PACKAGE = "com.tencent.wetype"
private const val MIUI_PHRASE_PACKAGE = "com.miui.phrase"
private const val MIUI_INPUT_PROVIDER = "com.miui.provider.InputProvider"
private const val INPUT_METHOD_BOTTOM_MANAGER = "com.miui.inputmethod.InputMethodBottomManager"
private const val WETYPE_ABOUT_ACTIVITY = "com.tencent.wetype.plugin.hld.ui.ImeAboutActivity"
private const val WETYPE_ABOUT_LOGO_TAG_KEY = 0x4D495549
private const val WETYPE_FONT_ASSET = "fonts/WE-Regular.ttf"
private const val TRANSPARENT_BOTTOM_VIEW_DARK_CONTENT = 0xFFF5F5F5.toInt()
private const val TRANSPARENT_BOTTOM_VIEW_LIGHT_CONTENT = 0xFF202020.toInt()
private const val TARGET_KIND_SYSTEM = "system"
private const val TARGET_KIND_PACKAGE = "package"
private const val TARGET_KIND_PHRASE = "phrase"
private const val STATE_TARGET_KIND = "target_kind"
private const val STATE_PACKAGE_NAME = "package_name"
private const val STATE_SOURCE_DIR = "source_dir"
private const val STATE_TARGETS = "targets"

private val WETYPE_COLOR_REPLACEMENTS = mapOf(
    "ime_skin_candidate_end_color" to Color.TRANSPARENT,
    "ime_skin_candidate_start_color" to Color.TRANSPARENT,
    "ime_skin_dark_candidate_end_color" to Color.TRANSPARENT,
    "ime_skin_dark_candidate_start_color" to Color.TRANSPARENT,
    "ime_skin_dark_keyboard_end_color" to Color.TRANSPARENT,
    "ime_skin_keyboard_end_color" to Color.TRANSPARENT
)
class MainHook : XposedModule() {
    private val miuiImeList = setOf(
        "com.iflytek.inputmethod.miui",
        "com.sohu.inputmethod.sogou.xiaomi",
        "com.baidu.input_mi",
        "com.miui.catcherpatch",
        "com.xiaomi.type"
    )
    private val installedHookTokens = ConcurrentHashMap.newKeySet<String>()
    private val imeInputFramesByDecor = WeakHashMap<View, WeakReference<ViewGroup>>()
    private val miuiBottomInsetCompensations = WeakHashMap<ViewGroup, MiuiBottomInsetCompensation>()
    private val adjustedImeContentViews = WeakHashMap<ViewGroup, WeakReference<View>>()
    private data class BottomIconTranslation(var original: Float, var applied: Float)
    private val bottomIconTranslations = WeakHashMap<View, BottomIconTranslation>()
    private data class KeyboardGeometryAccess(
        val keys: Field,
        val drawRect: Method,
        val visible: Method
    )
    private val keyboardGeometryAccess = mutableMapOf<Class<*>, KeyboardGeometryAccess?>()
    private val miuiBottomFrameViews = WeakHashMap<
        ViewGroup,
        Triple<WeakReference<ViewGroup>, WeakReference<View>, WeakReference<View>>
    >()
    private var navBarColor: Int? = null
    private var bottomViewSourceColor: Int? = null
    private var modulePath: String? = null
    private var moduleAssetManager: AssetManager? = null
    private var assetManagerAddAssetPathMethod: Method? = null
    private var viewListenerInfoField: Field? = null
    private var onClickListenerField: Field? = null
    private val originalAboutLogoStates = WeakHashMap<View, AboutLogoState>()

    private val activeTargets = LinkedHashMap<String, ActiveTarget>()

    private data class ActiveTarget(
        val kind: String,
        val packageName: String? = null,
        val sourceDir: String? = null
    )

    private data class AboutLogoState(
        val clickListener: View.OnClickListener?,
        val isClickable: Boolean
    )

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        HookEnvironment.attach(this, null, TAG)
        modulePath = moduleApplicationInfo.sourceDir
        ModuleRuntime.updateModuleApkPath(modulePath)
        Log.i(
            "Loaded in ${param.processName}: $frameworkName $frameworkVersion " +
                "($frameworkVersionCode), API $apiVersion, properties=0x${frameworkProperties.toString(16)}"
        )

    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (frameworkProperties and XposedInterface.PROP_CAP_SYSTEM == 0L) {
            Log.i("Skip system_server: framework does not advertise system process support")
            return
        }
        HookEnvironment.updateClassLoader(param.classLoader)
        recordActiveTarget(ActiveTarget(TARGET_KIND_SYSTEM))
        val isMiuiImeSupport = PropertyUtils["ro.miui.support_miui_ime_bottom", "0"] == "1"
        if (isMiuiImeSupport) {
            HookEnvironment.withHookScope("system.permission") {
                startPermissionHook()
            }
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val packageName = param.packageName
        if (!param.isFirstPackage) {
            Log.i("Skip secondary package $packageName")
            return
        }

        HookEnvironment.updateClassLoader(param.classLoader)
        val isMiuiImeSupport = PropertyUtils["ro.miui.support_miui_ime_bottom", "0"] == "1"
        if (packageName == MIUI_PHRASE_PACKAGE) {
            recordActiveTarget(ActiveTarget(
                kind = TARGET_KIND_PHRASE,
                packageName = packageName,
                sourceDir = param.applicationInfo.sourceDir
            ))
            if (isMiuiImeSupport) {
                HookEnvironment.withHookScope("phrase.validation") {
                    startPackageValidationHook(param.applicationInfo.sourceDir, param.classLoader)
                }
            }
        } else {
            recordActiveTarget(ActiveTarget(TARGET_KIND_PACKAGE, packageName))
            startHook(packageName, param.classLoader, isMiuiImeSupport)
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        param.setSavedInstanceState(activeTargetsBundle())
        HookEnvironment.prepareForHotReload()

        val hostClean = WeTypeHostLauncher.prepareForHotReload()
        val windowClean = WeTypeWindowHooks.prepareForHotReload()
        val resourcesClean = runOnMainThreadBlocking {
            WeTypeResourceHooks.prepareForHotReload()
        }
        val mainClean = cleanupExternalState()
        if (!hostClean || !windowClean || !resourcesClean || !mainClean) {
            Log.e("Reject hot reload because target-process callbacks could not be fully cleaned")
            return false
        }
        WeTypeSettings.prepareForHotReload()
        Log.i("Old generation is ready for hot reload")
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        HookEnvironment.attach(this, null, TAG)
        modulePath = moduleApplicationInfo.sourceDir
        ModuleRuntime.updateModuleApkPath(modulePath)
        val targets = (param.savedInstanceState as? Bundle).toActiveTargets()
        synchronized(activeTargets) {
            activeTargets.clear()
            targets.forEach(::recordActiveTargetLocked)
        }
        if (targets.isEmpty()) {
            Log.i("Hot reload has no active target state; remove old hooks")
            HookEnvironment.finishHotReload(param.oldHookHandles)
            return
        }

        val isMiuiImeSupport = PropertyUtils["ro.miui.support_miui_ime_bottom", "0"] == "1"
        val bottomManagersToReconcile = LinkedHashSet<Class<*>>()
        val packageNamesToReconcile = LinkedHashSet<String>()
        targets.forEach { target ->
            val classLoader = resolveHotReloadClassLoader(target, param.oldHookHandles)
            HookEnvironment.updateClassLoader(classLoader)
            when (target.kind) {
                TARGET_KIND_SYSTEM -> if (isMiuiImeSupport) {
                    HookEnvironment.withHookScope("system.permission") { startPermissionHook() }
                }

                TARGET_KIND_PHRASE -> if (isMiuiImeSupport && target.sourceDir != null) {
                    HookEnvironment.withHookScope("phrase.validation") {
                        startPackageValidationHook(target.sourceDir, classLoader)
                    }
                }

                TARGET_KIND_PACKAGE -> target.packageName?.let { packageName ->
                    startHook(packageName, classLoader, isMiuiImeSupport)
                    bottomManagersToReconcile += reinstallDynamicBottomManagerHooks(
                        param.oldHookHandles,
                        packageName
                    )
                    packageNamesToReconcile += packageName
                }
            }
        }
        HookEnvironment.finishHotReload(param.oldHookHandles)
        runOnMainThreadBlocking {
            bottomManagersToReconcile.forEach(::reconcileCurrentImeFrame)
        }
        if (WETYPE_PACKAGE in packageNamesToReconcile) reconcileCurrentWeTypeUiAfterHotReload()
        Log.i("Hot reload completed for ${targets.joinToString { it.packageName ?: it.kind }}")
    }

    private fun startHook(
        packageName: String,
        classLoader: ClassLoader,
        isMiuiImeSupport: Boolean
    ) {
        val isWeType = packageName == WETYPE_PACKAGE

        if (isWeType) {
            installWeTypeHooksWhenReady(packageName)
        }

        if (!isMiuiImeSupport) return

        Log.i("miuiime is supported")

        val isNonCustomize = packageName !in miuiImeList
        if (isNonCustomize) {
            HookEnvironment.withHookScope("miui.base") {
                installBaseImeHooks(isWeType)
            }
        }

        HookEnvironment.withHookScope("miui.delete-unsupported") {
            hookDeleteNotSupportIme(
                "android.inputmethodservice.InputMethodServiceInjector\$MiuiSwitchInputMethodListener",
                classLoader
            )
        }

        HookEnvironment.withHookScope("miui.dynamic-loader") {
            hookInputMethodModuleManager(packageName)
        }

        Log.i("Hook MIUI IME Done!")
    }

    private fun installWeTypeHooksWhenReady(sourcePackage: String) {
        fun install(context: Context) {
            if (context.packageName != sourcePackage) return
            if (!installedHookTokens.add("wetype.application-ready")) return
            // Tinker replaces Context/LoadedApk's loader during attachBaseContext. The loader
            // supplied by onPackageReady still resolves the original APK's duplicate classes.
            HookEnvironment.updateClassLoader(context.classLoader)
            WeTypeSettings.ensureHostSnapshot(context)
            WeTypeThemeMode.install(context.classLoader, context.applicationInfo.sourceDir)
            installWeTypeHooks(sourcePackage)
            Log.i("Success: Hook WeType with attached application class loader")
        }
        val application = runCatching {
            Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
                .apply { isAccessible = true }
                .invoke(null) as? Context
        }.getOrNull()
        if (application != null) {
            // Hot reload does not replay Application.attach.
            install(application)
            return
        }
        HookEnvironment.withHookScope("wetype.application-ready") {
            findMethod("android.app.Application") {
                name == "attach" && parameterTypes.sameAs(Context::class.java)
            }.hookAfter { param ->
                val context = param.thisObject as? Context ?: return@hookAfter
                install(context)
            }
        }
    }

    private fun installWeTypeHooks(sourcePackage: String) {
        // Application.attach is not replayed when an already running process hot reloads.
        val application = runCatching {
            Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
                .invoke(null) as? Context
        }.getOrNull()
        application?.let(WeTypeSettings::ensureHostSnapshot)

        HookEnvironment.withHookScope("wetype.activation") { hookActivationHeartbeat(sourcePackage) }
        HookEnvironment.withHookScope("wetype.font") { hookWeTypeFont() }
        HookEnvironment.withHookScope("wetype.keyboard-symbols") {
            WeTypeKeyboardSymbols.hook(::getModuleAssetManager)
        }
        HookEnvironment.withHookScope("wetype.colors") { hookWeTypeTransparentColors() }
        HookEnvironment.withHookScope("wetype.overlay-underlay") { WeTypeWindowHooks.hookTransparentOverlayUnderlay() }
        HookEnvironment.withHookScope("wetype.self-draw-colors") { hookWeTypeSelfDrawKeyColors() }
        HookEnvironment.withHookScope("wetype.key-corner") { hookWeTypeKeyboardKeyCorner() }
        HookEnvironment.withHookScope("wetype.key-smooth-corner") { WeTypeKeyboardCorners.hook() }
        HookEnvironment.withHookScope("wetype.candidate-text") { hookWeTypeCandidateSpecialTextColor() }
        HookEnvironment.withHookScope("wetype.candidate-alpha") { hookWeTypeCandidateBackgroundAlpha() }
        HookEnvironment.withHookScope("wetype.candidate-margin") { hookWeTypeCandidateBackgroundLeftMargin() }
        HookEnvironment.withHookScope("wetype.candidate-corner") { hookWeTypeCandidateBackgroundCorner() }
        HookEnvironment.withHookScope("wetype.pinyin-margin") { hookWeTypeCandidatePinyinLeftMargin() }
        HookEnvironment.withHookScope("wetype.window-blur") { hookWeTypeWindowBlur() }
        HookEnvironment.withHookScope("wetype.disable-update") { hookWeTypeDisableHotUpdate() }
        HookEnvironment.withHookScope("wetype.intent-entry") { hookWeTypeIntentEntry() }
        HookEnvironment.withHookScope("wetype.activity-result") { hookWeTypeActivityResultEntry() }
        HookEnvironment.withHookScope("wetype.about-entry") { hookWeTypeAboutLogoEntry() }
        HookEnvironment.withHookScope("wetype.keyboard-logo") { WeTypeResourceHooks.hookKeyboardLogo() }
                 HookEnvironment.withHookScope("wetype.toolbar-icon") { WeTypeResourceHooks.hookToolbarIconBackground() }
                             HookEnvironment.withHookScope("wetype.vietnamese-telex") {
            VietnameseTelexHooks.hook(sourcePackage)
            runCatching {
                val imeEditTextClass = com.xposed.wetypehook.xposed.loadClassOrNull(
                    "com.tencent.wetype.plugin.hld.view.imeedittext.ImeEditText"
                )
                imeEditTextClass?.declaredMethods?.filter {
                    android.view.inputmethod.InputConnection::class.java.isAssignableFrom(it.returnType)
                }?.forEach { method ->
                    method.hookAfter { param ->
                        val original = param.result as? android.view.inputmethod.InputConnection ?: return@hookAfter
                        param.result = VietnameseTelexHooks.wrapInputConnection(original)
                    }
                }
            }
            // Xóa sạch dòng chữ Hán thừa 我... +... trong khung Tạo Emoji
            runCatching {
                findMethod("android.widget.TextView") {
                    name == "setText" && parameterTypes.size >= 1
                }.hookBefore { param ->
                    val raw = param.args.firstOrNull()?.toString() ?: return@hookBefore
                    if (raw.contains("试一试")) {
                        param.args[0] = "Thử ngay: Gõ chữ để tạo nhãn dán"
                    }
                }
            }
        
        
                        runCatching {
                findMethod("android.inputmethodservice.InputMethodService") {
                    name == "onStartInputView" && parameterTypes.size == 2
                }.hookBefore { param ->
                    val info = param.args.firstOrNull() as? android.view.inputmethod.EditorInfo ?: return@hookBefore
                    if (info.packageName == sourcePackage) {
                        info.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    }
                }
            }
        }
            HookEnvironment.withHookScope("wetype.ui-translate") {
        val emojiTabTitles = setOf(
                "Mặt cười & Con người", "Nhãn dán đề xuất", "Động vật & Thiên nhiên",
                "Đồ ăn & Thức uống", "Hoạt động & Địa điểm", "Ký hiệu", "Cờ các nước"
            )
            val dict = mapOf(
                                // Giao diện Giọng nói & Thanh gợi ý (Ảnh 1 - 5)
                "从删除键下滑可恢复删除内容" to "Vuốt xuống phím xóa để khôi phục",
                "松手撤回" to "Thả tay để hủy",
                "撤回" to "Hủy bỏ",
                "松手搜索" to "Thả tay để tìm",
                "搜索" to "Tìm kiếm",
                "松手编辑 · 上滑搜索" to "Thả tay để sửa · Vuốt lên để tìm",
                "编辑" to "Chỉnh sửa",
                "轻触编辑" to "Chạm để chỉnh sửa",
                "按住说话" to "Nhấn giữ để nói",

                "全键盘、九宫格、手写" to "QWERTY, 9 phím, viết tay",
                "五笔、双拼、笔画输入" to "Ngũ Bút, Song Bính, nét chữ",
                "常用" to "Hay dùng",
                "中" to "Trung",
                "英" to "Anh",
                "一二三四" to "Số",
                                // Bảng nhớ tạm & Mẫu câu (Ảnh 3, 4, 5, 6)
                "3个月内暂无复制内容" to "Chưa có nội dung sao chép trong 3 tháng",
                "剪贴板已开启" to "Đã bật Bảng nhớ tạm",
                "3个月内复制的内容将在这里显示" to "Nội dung sao chép trong 3 tháng sẽ hiện ở đây",
                "开启剪贴板" to "Bật bảng nhớ tạm",
                "取消" to "Hủy",
                "为提供复制内容快速粘贴上屏能力，开启剪贴板以后，我们会在本地识别到你进行复制操作时读取手机剪贴板信息，该信息将展示在剪贴板使用。" to "Để dán nhanh nội dung vừa sao chép, ứng dụng sẽ đọc bộ nhớ tạm trên máy khi bạn sao chép và hiển thị tại đây.",
                "经常输入的内容可以添加至常用语" to "Có thể thêm nội dung hay dùng vào Mẫu câu",
                "输入前3个字或其拼音首字母即可快速发送" to "Nhập 3 ký tự đầu để chèn nhanh mẫu câu",
                "添加常用语" to "Thêm mẫu câu",

                // Popup Gõ Plus & Khởi tạo lần đầu (Ảnh 7, 8, 9, 10)
                "关闭「拼写Plus」" to "Tắt「Gõ Plus」",
                "关闭后，将无法为你提供云输入、表情推荐、语音文字整理、颜文字、跨设备粘贴和同步等功能。" to "Sau khi tắt, các tính năng nhập đám mây, gợi ý emoji, chuyển giọng nói, ký tự biểu cảm và đồng bộ sẽ ngừng hoạt động.",
                "关闭" to "Tắt",
                "欢迎使用微信输入法" to "Chào mừng đến với WeType",
                "不同意" to "Từ chối",
                "同意并继续" to "Đồng ý và tiếp tục",
                "选择你喜欢的中文键盘" to "Chọn bố cục bàn phím ưa thích",
                "按住转文字" to "Nhấn giữ để chuyển giọng nói",
                "选择双拼方案" to "Chọn sơ đồ gõ tắt",
                "保存" to "Lưu",
                "键盘布局" to "Bố cục bàn phím",
                "全键盘" to "Bàn phím đầy đủ",
                "九宫格" to "Bàn phím 9 phím",




                // Cử chỉ & thanh công cụ
                "上滑清空" to "Vuốt lên xóa",
                "下滑撤回" to "Vuốt xuống hoàn tác",
                "收起键盘" to "Thu gọn phím",
                "点击下方图标 · 固定在工具栏" to "Chạm biểu tượng dưới để ghim",
                "点击下方图标，固定在工具栏" to "Chạm biểu tượng dưới để ghim",
                "快速使用复制内容" to "Dùng nhanh nội dung đã chép",
                "最近使用" to "Gần đây",
                "常用功能" to "Hay dùng",
                "语音输入" to "Giọng nói",
                "语音按钮" to "Nút nói",
                "优化键盘" to "Tối ưu phím",
                "定制表情" to "Tạo Emoji",
                "语音转文字" to "Giọng nói",
                "表情" to "Biểu tượng",
                "键盘选择" to "Chọn phím",
                "定制工具栏" to "Công cụ",
                "剪贴板" to "Sao chép",
                "常用语" to "Mẫu câu",
                "手写找字" to "Viết tay",
                "AI 录音笔" to "Ghi âm AI",
                "边写边译" to "Dịch nhanh",
                "排版成图" to "Tạo ảnh",
                "繁体输入" to "Phồn thể",
                "键盘调节" to "Cỡ phím",
                "文字整理" to "Sắp chữ",
                "灵动表达" to "Gợi ý hay",
                "问 AI" to "Hỏi AI",
                "悬浮键盘" to "Phím nổi",
                "单手模式" to "Một tay",
                "小程序" to "Tiện ích",
                "字体滤镜" to "Kiểu chữ",
                "隔空传送" to "Truyền file",

                // Bảng Emoji & Sticker
                "表情符号与人物" to "Mặt cười & Con người",
                "推荐表情" to "Nhãn dán đề xuất",
                "动物与自然" to "Động vật & Thiên nhiên",
                "食物与饮料" to "Đồ ăn & Thức uống",
                "活动与地点" to "Hoạt động & Địa điểm",
                "符号" to "Ký hiệu",
                "旗帜" to "Cờ các nước",
                "显示表情键" to "Hiện phím Emoji",
                "关闭" to "Đóng",
                "输入表情文字..." to "Nhập chữ lên ảnh...",
                "描述表情图片..." to "Mô tả hình ảnh...",
                "合成" to "Tạo ảnh",

                // Trang chủ & Cài đặt chính (Ngắn gọn vừa khít 100% ô vuông)
                "微信输入法" to "Bàn phím WeType",
                "简洁、好用、打字快" to "Gọn nhẹ, mượt mà, gõ nhanh",
                "功能" to "Tính năng",
                "设置" to "Cài đặt",
                "更多" to "Khác",
                "开始录音" to "Ghi âm",
                "继续录音" to "Ghi tiếp",
                "分享" to "Chia sẻ",
                "录音转写内容" to "Bản ghi âm đã chuyển chữ",
                "无录音转写内容" to "Chưa có bản ghi âm nào",
                "删除该内容" to "Xóa nội dung này",
                "删除后，内容无法恢复，已分享的链接也会失效" to "Sau khi xóa sẽ không thể khôi phục và liên kết đã chia sẻ sẽ hết hiệu lực",
                "取消" to "Hủy",
                "删除" to "Xóa",
                "删 除" to "Xóa",
                "AI 实时总结中..." to "AI đang tóm tắt trực tiếp...",
                "AI 总结全文中..." to "AI đang tóm tắt toàn văn...",
                "完成后会提醒你查看" to "Sẽ thông báo cho bạn khi hoàn tất",
                "退出页面、熄屏等操作不影响录音" to "Thoát trang hoặc tắt màn hình vẫn tiếp tục ghi âm",
                "录音精准转写 · AI 实时总结" to "Chuyển giọng nói thành chữ · Tóm tắt AI",
                "录音精准转录，AI 自动总结" to "Chuyển giọng nói & tóm tắt AI",
                "实时将录音转化为清晰、可分享的内容" to "Chuyển ghi âm thành văn bản rõ ràng",
                "跨设备发送图片、视频和文件" to "Gửi ảnh, video và tệp giữa các thiết bị",
                "布局和显示" to "Hiển thị",
                "数字键盘、上滑输入、候选字、高度调节等" to "Phím số, vuốt nhập, từ gợi ý, chiều cao phím",
                "按键效果" to "Hiệu ứng",
                "声音、触感、按键气泡" to "Âm thanh, độ rung, bong bóng phím",
                "语音、手写找字等常用功能固定在工具栏" to "Ghim giọng nói, viết tay lên thanh công cụ",
                "辅助输入" to "Hỗ trợ",
                "回车键发送、智能加空格、英文首字母大写等" to "Enter gửi, tự thêm dấu cách, viết hoa đầu câu",
                "跨设备粘贴同步" to "Đồng bộ",
                "文字、图片跨设备粘贴，词库同步" to "Đồng bộ sao chép chữ, ảnh và từ điển",
                "键盘管理" to "Bàn phím",
                "全键盘、九宫格、手写五笔、双拼、笔画输入" to "QWERTY, 9 phím, viết tay, Ngũ Bút",
                "设置长按空格启用语音" to "Cài đặt nhấn giữ dấu cách để nói",
                "拼写 Plus" to "Gõ Plus",
                "拼写Plus" to "Gõ Plus",
                "拼写Plus · 高效输入" to "Gõ Plus · Nhập liệu hiệu quả",
                "智能拼写、表情、颜文字等智能推荐" to "Gợi ý thông minh, biểu tượng cảm xúc",
                "单机模式" to "Offline",
                "无需联网，纯本地使用" to "Không cần mạng, dùng ngoại tuyến",
                "换机助手" to "Chuyển máy",
                "同步个人词库、设置项、常用语等到新设备" to "Đồng bộ từ điển, cài đặt sang máy mới",
                "隐私与权限" to "Quyền hạn",
                "电脑版" to "Bản PC",
                "关于" to "Info",
                "帮助与反馈" to "Trợ giúp",

                                // Các trang chi tiết: Hiển thị, Hiệu ứng, Bàn phím, Giọng nói, Đồng bộ, Gõ Plus, Trợ giúp
                "深色模式" to "Chế độ tối",
                "跟随系统" to "Hệ thống",
                "浅色模式" to "Sáng",
                "全键盘 - 拼音分词键" to "Phím ngắt âm Pinyin",
                "大写键" to "Shift",
                "分词键" to "Ngắt âm",
                "拼音显示" to "Hiển thị Pinyin",
                "显示在输入框" to "Ô nhập",
                "显示在候选栏" to "Thanh gợi ý",
                "键盘上显示表情键" to "Hiện phím Emoji",
                "键盘高度调节" to "Chiều cao bàn phím",
                "九宫格键盘 - 侧边栏" to "Thanh bên 9 phím",
                "拼音侧边栏" to "Bên Pinyin",
                "数字侧边栏" to "Bên số",
                "候选字大小" to "Cỡ chữ gợi ý",
                "全键盘 - 数字输入" to "Nhập số trên QWERTY",
                "全键盘数字" to "Hàng số",
                "九宫格数字" to "Bảng số 9 ô",
                "上滑输入数字和符号" to "Vuốt lên nhập số & ký hiệu",
                "数字和符号" to "Số & ký hiệu",
                "仅数字" to "Chỉ số",
                "声音" to "Âm thanh",
                "系统处于震动模式，你不会听到按键声音。" to "Máy đang ở chế độ rung nên không phát âm thanh phím.",
                "触感强度" to "Độ rung phím",
                "无" to "Tắt",
                "弱" to "Nhẹ",
                "较弱" to "Hơi nhẹ",
                "适中" to "Vừa",
                "较强" to "Mạnh vừa",
                "强" to "Mạnh",
                "全键盘 - 按键气泡" to "Bong bóng khi bấm phím",
                "回车键发送" to "Dùng phím Enter để gửi",
                "中文和数字间加空格" to "Thêm cách giữa chữ & số",
                "中文和英文间加空格" to "Thêm cách giữa Trung & Anh",
                "验证码" to "Tự động điền mã OTP",
                "启用此功能需开启相应系统权限 >" to "Cần cấp quyền hệ thống để bật >",
                "英文键盘 - 首字母自动大写" to "Tự viết hoa đầu câu",
                "双击空格输入句号" to "Nhấn đúp cách chèn dấu chấm",
                "模糊拼音" to "Pinyin gần âm",
                "英文键盘 - 单词自动改正" to "Tự sửa lỗi chính tả",
                "输入后联想" to "Gợi ý từ tiếp theo",
                "主键盘" to "Phím chính",
                "编辑" to "Sửa",
                "九宫格拼音" to "Pinyin 9 phím",
                "全键盘拼音" to "Pinyin 26",
                "笔画键盘" to "Nét chữ",
                "手写键盘" to "Viết tay",
                "五笔键盘" to "Ngũ Bút",
                "双拼键盘" to "Song Bính",
                "键盘切换键" to "Phím chuyển bàn phím",
                "标点设置" to "Cài đặt dấu câu",
                "智能添加标点" to "Tự thêm dấu",
                "语音个人词典" to "Từ điển giọng nói",
                "按住空格语音转文字" to "Nhấn giữ cách để nói",
                "开启后，长按空格键可语音转文字" to "Nhấn giữ phím cách để chuyển giọng nói thành chữ",
                "松手直接发送" to "Thả tay để gửi ngay",
                "松手后，将直接发送语音转文字内容" to "Thả tay ra sẽ gửi ngay nội dung vừa nói",
                "智能文字整理" to "Tự sắp xếp văn bản",
                "自动分段分点、理顺逻辑、去口水词" to "Tự chia đoạn, sắp xếp ý và lọc từ thừa",
                "离线语音" to "Giọng nói ngoại tuyến",
                "网络不好也能正常语音转文字" to "Chuyển giọng nói thành chữ ngay cả khi mạng yếu",
                "支持中文、英文及多种方言自由说" to "Hỗ trợ nói tự do tiếng Trung, tiếng Anh và phương ngữ",
                "连续输入不限时⻓，超长会议轻松记" to "Nhập liên tục không giới hạn thời gian ghi chú",
                "连续输入不限时长，超长会议轻松记" to "Nhập liên tục không giới hạn thời gian ghi chú",
                "支持离线语音，网络不好也能用" to "Hỗ trợ giọng nói ngoại tuyến khi mạng yếu",
                "语音中直接说修改要求，自动帮你改" to "Nói yêu cầu chỉnh sửa khi đọc, AI sẽ tự sửa",
                "已启用" to "Đã bật",
                "当前已是最新版本" to "Bạn đang dùng phiên bản mới nhất",
                "无需联网，单机离线使用" to "Không cần mạng, dùng hoàn toàn ngoại tuyến",
                "确保高效输入，打字效率不降..." to "Đảm bảo nhập liệu mượt mà, tốc độ không giảm",
                "不支持跨设备等联网功能" to "Không hỗ trợ đồng bộ đa thiết bị cần mạng",
                "开启单机模式" to "Bật chế độ ngoại tuyến",
                "启用单机模式需额外下载词库和离线语音模型到本地" to "Cần tải thêm bộ từ điển và mô hình giọng nói về máy",
                "跨设备粘贴传送" to "Đồng bộ & Truyền dữ liệu",
                "跨设备复制粘贴" to "Sao chép dán đa thiết bị",
                "复制文字、图片后，关联设备可粘贴" to "Sao chép chữ hoặc ảnh, thiết bị liên kết có thể dán",
                "同步个人词库" to "Đồng bộ từ điển",
                "关联设备可同步个人词库" to "Thiết bị liên kết có thể đồng bộ từ điển cá nhân",
                "同步常用语" to "Đồng bộ mẫu câu",
                "关联设备可同步常用语的内容" to "Thiết bị liên kết có thể đồng bộ nội dung mẫu câu",
                "AI 录音笔同步" to "Đồng bộ ghi âm AI",
                "关联设备之间可同步历史录音总结" to "Đồng bộ lịch sử tóm tắt ghi âm giữa các thiết bị",
                "关联我的其他设备" to "Liên kết thiết bị khác",
                "关联后即可互传文件" to "Sau khi liên kết có thể truyền tệp qua lại",
                "去关联" to "Liên kết",
                "传给其他人" to "Gửi cho người khác",
                "无需流量，快速收发照片、视频和文件" to "Không tốn dữ liệu di động, gửi nhận nhanh ảnh và tệp",
                "扫一扫" to "Quét QR",
                "传文件" to "Gửi tệp",
                "查看匹配码" to "Mã ghép nối",
                "关联设备" to "Liên kết thiết bị",
                "本机" to "Thiết bị này",
                "打开另一台设备" to "Mở trên thiết bị khác",
                "扫描以上二维码进行同步" to "Quét mã QR phía trên để đồng bộ",
                "在另外一台设备中的「最新版本微信输入法 App → 换机助手 → 扫一扫」扫描该二维码" to "Trên thiết bị kia, mở «WeType → Chuyển máy → Quét QR» để quét mã này",
                "本次将同步两部设备的个人词库、基础设置、常用语、功能使用记录、关联的跨设备等" to "Đồng bộ từ điển cá nhân, cài đặt, mẫu câu và thiết bị liên kết",
                "智能拼写" to "Đánh vần thông minh",
                "精准匹配候选词，打字更高效" to "Khớp từ gợi ý chính xác, gõ nhanh và hiệu quả hơn",
                "快捷分享书影音、小程序等内容" to "Chia sẻ nhanh sách, phim, nhạc và tiện ích nhỏ",
                "表情包" to "Gói nhãn dán",
                "推荐动态表情，聊天氛围拉满" to "Gợi ý nhãn dán động sinh động cho cuộc trò chuyện",
                "无需翻找，打字即可发送 Emoji" to "Không cần tìm kiếm, gõ chữ để gửi ngay Emoji",
                "颜文字" to "Biểu tượng ký tự",
                "智能搭配颜文字，让表达生动有趣" to "Phối hợp biểu tượng ký tự thông minh giúp câu chữ sinh động",
                "拼写检查" to "Kiểm tra chính tả",
                "及时发现错别字，一键精准改错" to "Phát hiện kịp thời lỗi chính tả, sửa chuẩn chỉ với một chạm",
                "一键润色或扩写内容" to "Trau chuốt hoặc mở rộng nội dung chỉ với một chạm",
                "智能回答你输入的问题 ①" to "Trả lời thông minh câu hỏi bạn vừa nhập",
                "将输入的内容整理为更清晰的表达" to "Sắp xếp nội dung đã nhập thành câu văn rõ ràng hơn",
                "一键排版，轻松出图" to "Tự động căn chỉnh bố cục, xuất ảnh dễ dàng",
                "在候选栏快速使用复制的内容" to "Dùng nhanh nội dung vừa sao chép ngay trên thanh gợi ý",
                "复制的内容" to "Nội dung đã sao chép",
                "剪贴板历史记录" to "Lịch sử khay nhớ tạm",
                "操作小技巧" to "Mẹo thao tác nhanh",
                "上滑清空和下滑撤回文字" to "Vuốt lên xóa sạch & vuốt xuống hoàn tác",
                "左滑删除和右滑复原文字" to "Vuốt trái xóa chữ & vuốt phải khôi phục",
                "输入法的长按小技巧" to "Các mẹo nhấn giữ trên bàn phím",
                "左右滑动移动光标位置" to "Vuốt trái hoặc phải để di chuyển con trỏ",
                "一键清空候选词" to "Xóa nhanh từ gợi ý bằng một chạm",
                "连续输入大写字母" to "Nhập liên tục chữ cái viết hoa",
                "收起/降下键盘" to "Thu gọn hoặc hạ bàn phím xuống",
                "在微信使用回车键发送消息" to "Dùng phím Enter gửi tin trong WeChat",
                "手写时可连续叠写多字" to "Viết đè liên tục nhiều chữ khi viết tay",
                "输入法使用问题" to "Vấn đề thường gặp",
                "语音输入转换不了文字" to "Giọng nói không chuyển được thành chữ",
                "我要反馈" to "Gửi phản hồi",
                "麦克风" to "Micro",
                "使用时允许" to "Cho phép khi dùng",
                "短信验证码" to "Mã xác minh SMS",
                "已开启" to "Đã bật",
                "个人词典" to "Từ điển cá nhân",
                "腾讯公司 版权所有" to "Bản quyền thuộc về Tencent",
                "用户协议 · 隐私政策 · 信息收集清单" to "Điều khoản · Chính sách bảo mật · Danh mục dữ liệu"
            )
                    findMethod("android.widget.TextView") {
                name == "setHint" && parameterTypes.size >= 1 &&
                    CharSequence::class.java.isAssignableFrom(parameterTypes.first())
            }.hookBefore { param ->
                val raw = param.args.firstOrNull()?.toString()?.trim() ?: return@hookBefore
                val vi = dict[raw]
                if (vi != null) param.args[0] = vi
            }
                    findMethod("android.widget.TextView") {
                name == "setText" && parameterTypes.size >= 1 &&
                    CharSequence::class.java.isAssignableFrom(parameterTypes.first())
            }.hookBefore { param ->
                val raw = param.args.firstOrNull()?.toString()?.trim() ?: return@hookBefore
                if (raw.isEmpty() || raw.length > 120) return@hookBefore
                val normalized = raw.replace("\n", "").replace("\r", "").trim()
                val vi = dict[raw] ?: dict[normalized] ?: when {
                    raw.contains("试一试") -> "Thử ngay: Gõ chữ để tạo nhãn dán"
                    normalized.startsWith("全键盘、九宫格") -> "QWERTY, 9 phím, viết tay, Ngũ Bút"
                    normalized.startsWith("实时将录音转为") -> "Chuyển ghi âm thành văn bản rõ ràng"
                    else -> null
                }
                if (vi != null) {
                    param.args[0] = vi
                    val tv = param.thisObject as? android.widget.TextView ?: return@hookBefore
                    if (vi in emojiTabTitles) {
                        tv.isSingleLine = true
                        tv.maxLines = 1
                        tv.ellipsize = null
                        return@hookBefore
                    }
                    // Chi thu nho khi co chu goc lon (> 42px) de khong lam be xiu chu tren thanh tieu de & nut tron
                    if (vi.length <= 36) {
                        tv.isSingleLine = true
                        tv.maxLines = 1
                        tv.ellipsize = android.text.TextUtils.TruncateAt.END
                        if (vi.length >= 6 && tv.textSize > 42f) {
                            val scale = when {
                                vi.length >= 26 -> 0.72f
                                vi.length >= 16 -> 0.78f
                                else -> 0.84f
                            }
                            tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, tv.textSize * scale)
                        }
                    } else {
                        tv.isSingleLine = false
                        tv.maxLines = 3
                        tv.ellipsize = android.text.TextUtils.TruncateAt.END
                        tv.setLineSpacing(0f, 0.85f)
                        if (tv.textSize > 38f) {
                            tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, tv.textSize * 0.76f)
                        }
                    }
                }
            }
        }
    }

    private fun installBaseImeHooks(forceTransparentBottomView: Boolean) {
        val injectorClass = loadClassOrNull("android.inputmethodservice.InputMethodServiceInjector")
            ?: loadClassOrNull("android.inputmethodservice.InputMethodServiceStubImpl")
        injectorClass?.let { clazz ->
            hookSIsImeSupport(clazz)
            hookIsXiaoAiEnable(clazz)
            setPhraseBgColor(clazz, forceTransparentBottomView)
        } ?: Log.e("Failed:Class not found: InputMethodServiceInjector")
    }

    private fun hookInputMethodModuleManager(packageName: String) {
        runCatching {
            findMethod("android.inputmethodservice.InputMethodModuleManager") {
                name == "loadDex" && parameterTypes.sameAs(ClassLoader::class.java, String::class.java)
            }.hookBefore { param ->
                runCatching {
                    val targetClassLoader = param[0] as? ClassLoader ?: return@runCatching
                    val dexPath = param[1] as? String ?: return@runCatching
                    if (targetClassLoader !is BaseDexClassLoader) return@runCatching

                    if (!isBottomManagerLoaded(targetClassLoader)) {
                        targetClassLoader.invokeMethodAs<Any?>("addDexPath", dexPath)
                    }
                    HookEnvironment.withHookScope("miui.dynamic-bottom") {
                        installBottomManagerHooks(targetClassLoader, packageName)
                    }
                    param.result = null
                }.onFailure {
                    Log.e("Failed:Handle InputMethodModuleManager.loadDex")
                    Log.i(it)
                }
            }
        }.onFailure {
            Log.e("Failed:Hook InputMethodModuleManager.loadDex")
            Log.i(it)
        }
    }

    private fun isBottomManagerLoaded(classLoader: ClassLoader): Boolean =
        runCatching {
            Class.forName(INPUT_METHOD_BOTTOM_MANAGER, true, classLoader)
        }.isSuccess

    private fun installBottomManagerHooks(classLoader: ClassLoader, packageName: String) {
        val isNonCustomize = packageName !in miuiImeList
        hookDeleteNotSupportIme(
            "$INPUT_METHOD_BOTTOM_MANAGER\$MiuiSwitchInputMethodListener",
            classLoader
        )
        val bottomManagerClass = loadClassOrNull(INPUT_METHOD_BOTTOM_MANAGER, classLoader) ?: run {
            Log.e("Failed:Class not found: $INPUT_METHOD_BOTTOM_MANAGER")
            return
        }

        if (isNonCustomize) {
            hookSIsImeSupport(bottomManagerClass)
            hookIsXiaoAiEnable(bottomManagerClass)
            hookMiuiBottomInsetCompatibility(bottomManagerClass)
        }
        hookSupportImeList(bottomManagerClass)
        if (packageName == WETYPE_PACKAGE) hookMiuiClipboardMaterial(bottomManagerClass)
    }

    private fun hookMiuiClipboardMaterial(clazz: Class<*>) {
        val token = classHookToken("clipboardMaterial", clazz)
        if (!installedHookTokens.add(token)) return
        runCatching {
            val enabled = clazz.getDeclaredMethod("isHyperMaterialEnabled")
            val popup = clazz.getDeclaredField("sClipboardWindow")
            val inputAreaHidden = popup.type.getDeclaredField("mInputAreaHidden")
            if (inputAreaHidden.type != Boolean::class.javaPrimitiveType ||
                enabled.returnType != Boolean::class.javaPrimitiveType ||
                !Modifier.isStatic(enabled.modifiers) || !Modifier.isStatic(popup.modifiers) ||
                !PopupWindow::class.java.isAssignableFrom(popup.type)
            ) return@runCatching
            popup.isAccessible = true
            inputAreaHidden.isAccessible = true
            enabled.hookReturnConstant(true)
            var previousWindow = WeakReference<PopupWindow>(null)
            WeTypeWindowHooks.setMiuiClipboardVisibilityProvider {
                val window = (popup.get(null) as? PopupWindow)?.also {
                    if (previousWindow.get() !== it) previousWindow = WeakReference(it)
                } ?: previousWindow.get()
                // Native dismissal restores the input area after its exit transition.
                // Bottom-view recreation may clear the static reference before that.
                val active = window != null && (window.isShowing || inputAreaHidden.getBoolean(window))
                if (!active) previousWindow.clear()
                active
            }
        }.onFailure {
            installedHookTokens.remove(token)
            Log.i("Failed:Hook MIUI clipboard material")
            Log.i(it)
        }
    }

    private fun hookMiuiBottomInsetCompatibility(clazz: Class<*>) {
        val token = classHookToken("miuiBottomInsetCompatibility", clazz)
        if (!installedHookTokens.add(token)) return

        val hookInstalled = runCatching {
            clazz.findMethod {
                name == "addMiuiBottomView" &&
                    Modifier.isStatic(modifiers) &&
                    parameterTypes.size >= 6 &&
                    Context::class.java.isAssignableFrom(parameterTypes[0]) &&
                    LayoutInflater::class.java.isAssignableFrom(parameterTypes[1]) &&
                    ViewGroup::class.java.isAssignableFrom(parameterTypes[2]) &&
                    ViewGroup::class.java.isAssignableFrom(parameterTypes[3]) &&
                    View::class.java.isAssignableFrom(parameterTypes[4]) &&
                    View::class.java.isAssignableFrom(parameterTypes[5])
            }.hookAfter { param ->
                val fullscreenArea = param.argumentOrNull(2) as? ViewGroup ?: return@hookAfter
                val inputFrame = param.argumentOrNull(3) as? ViewGroup ?: return@hookAfter
                val rootView = param.argumentOrNull(4) as? View ?: return@hookAfter
                val bottomArea = param.argumentOrNull(5) as? View ?: return@hookAfter
                registerMiuiBottomFrame(fullscreenArea, inputFrame, rootView, bottomArea)
            }
            true
        }.onFailure {
            installedHookTokens.remove(token)
            Log.i("Failed:Hook MIUI bottom inset compatibility")
            Log.i(it)
        }.getOrDefault(false)
        if (!hookInstalled) return
        hookImeRootMeasurement()

        clazz.declaredMethods
            .filter { it.name == "onWindowShown" || it.name == "changeViewForMiuiBottom" }
            .forEach { method ->
                runCatching {
                    method.isAccessible = true
                    method.hookAfter {
                        reconcileCurrentImeFrame(clazz)
                    }
                }.onFailure {
                    Log.i("Failed:Hook MIUI bottom inset lifecycle method ${method.name}")
                    Log.i(it)
                }
            }
    }

    private fun registerMiuiBottomFrame(
        fullscreenArea: ViewGroup,
        inputFrame: ViewGroup,
        rootView: View,
        bottomArea: View
    ) {
        miuiBottomFrameViews[inputFrame]?.let { previous ->
            if (previous.first.get() !== fullscreenArea) {
                restoreMiuiBottomFrame(inputFrame, previous.first.get())
            }
        }
        miuiBottomFrameViews[inputFrame] = Triple(
            WeakReference(fullscreenArea),
            WeakReference(rootView),
            WeakReference(bottomArea)
        )
        imeInputFramesByDecor[rootView.rootView] = WeakReference(inputFrame)
    }

    private fun hookImeRootMeasurement() {
        val token = "miuiBottomRootMeasurement"
        if (!installedHookTokens.add(token)) return
        runCatching {
            // The host legitimately rebuilds its layout during lifecycle and inset
            // dispatch. Release our values before those callbacks, retaining any
            // conflict decision for this frame. Only unexpected writes between
            // measurements should make the compensation yield permanently.
            InputMethodService::class.java.declaredMethods.filter {
                it.name == "showWindow" || it.name == "hideWindow" ||
                    it.name == "doStartInput" || it.name == "updateFullscreenMode"
            }.forEach { method ->
                method.isAccessible = true
                method.hookBefore { param ->
                    val inputFrame = param.thisObject?.getObjectAs<ViewGroup>("mInputFrame")
                        ?: return@hookBefore
                    restoreMiuiBottomFrame(inputFrame, miuiBottomFrameViews[inputFrame]?.first?.get())
                }
            }
            // Intercept the window root once per dispatch instead of every child View.
            findMethod("android.view.ViewRootImpl") {
                name == "dispatchApplyInsets" && parameterTypes.sameAs(View::class.java)
            }.hookBefore { param ->
                val decorView = param.argumentOrNull(0) as? View ?: return@hookBefore
                val inputFrame = imeInputFramesByDecor[decorView]?.get() ?: return@hookBefore
                restoreMiuiBottomFrame(inputFrame, miuiBottomFrameViews[inputFrame]?.first?.get())
            }
            val measure = findMethod("com.android.internal.policy.DecorView") {
                name == "onMeasure" && parameterTypes.sameAs(Int::class.java, Int::class.java)
            }
            measure.hookBefore { param ->
                val inputFrame = imeInputFramesByDecor[param.thisObject]?.get() ?: return@hookBefore
                // Normalize before the window measures either sibling. Doing this after
                // layout exposes an unadjusted IME height until the next traversal.
                // One window-level hook also avoids intercepting each child measurement.
                reconcileMiuiBottomFrame(inputFrame)
            }
            findMethod("com.android.internal.policy.DecorView") {
                name == "onLayout" && parameterTypes.sameAs(
                    Boolean::class.java, Int::class.java, Int::class.java, Int::class.java, Int::class.java
                )
            }.hookAfter { param ->
                val inputFrame = imeInputFramesByDecor[param.thisObject]?.get() ?: return@hookAfter
                reconcileMiuiBottomIcons(inputFrame)
            }
        }.onFailure {
            installedHookTokens.remove(token)
            Log.e("Failed:Hook MIUI input root measurement")
            Log.i(it)
        }
    }

    private fun reconcileCurrentImeFrame(clazz: Class<*>) {
        val helper = runCatching { clazz.getStaticObject("sBottomViewHelper") }.getOrNull()
        val currentInputFrame = helper?.getObjectAs<ViewGroup>("mInputFrame")
        if (currentInputFrame != null && !miuiBottomFrameViews.containsKey(currentInputFrame)) {
            val fullscreenArea = helper.getObjectAs<ViewGroup>("mFullscreenArea")
            val rootView = helper.getObjectAs<View>("mRootView")
            val bottomArea = helper.getObjectAs<View>("mMiuiBottomArea")
            if (fullscreenArea != null && rootView != null && bottomArea != null) {
                registerMiuiBottomFrame(fullscreenArea, currentInputFrame, rootView, bottomArea)
            } else {
                Log.i("Failed:Rebind current MIUI bottom frame after hot reload")
            }
        }
        val inputFrames = currentInputFrame?.let(::listOf)
            ?: miuiBottomFrameViews.keys.toList()
        inputFrames.forEach { inputFrame ->
            reconcileMiuiBottomFrame(inputFrame)
            reconcileMiuiBottomIcons(inputFrame)
        }
    }

    private fun reconcileMiuiBottomIcons(inputFrame: ViewGroup) {
        if (inputFrame.context.packageName != WETYPE_PACKAGE) return
        val bottomArea = miuiBottomFrameViews[inputFrame]?.third?.get() ?: return
        val padding = if (inputFrame.visibility == View.VISIBLE && bottomArea.visibility == View.VISIBLE) {
            resolveWeTypeKeyBottomPadding(inputFrame)
        } else 0

        val icons = mutableListOf<View>()
        fun collect(view: View) {
            if (view is android.widget.ImageView && view.id != View.NO_ID) {
                val name = runCatching { view.resources.getResourceName(view.id) }.getOrNull()
                if (name == "com.miui.phrase:id/input_bottom_button_left" ||
                    name == "com.miui.phrase:id/input_bottom_button_right"
                ) icons += view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) collect(view.getChildAt(index))
            }
        }
        if (padding > 0) collect(bottomArea)
        bottomIconTranslations.keys.toList().filterNot(icons::contains).forEach(::restoreMiuiBottomIcon)
        icons.forEach { icon ->
            val translation = bottomIconTranslations.getOrPut(icon) {
                BottomIconTranslation(icon.translationY, icon.translationY)
            }
            if (icon.translationY != translation.applied) translation.original = icon.translationY
            val target = translation.original - padding / 2f
            translation.applied = target
            if (icon.translationY != target) {
                icon.translationY = target
            }
        }
    }

    private fun resolveWeTypeKeyBottomPadding(inputFrame: ViewGroup): Int {
        // Self-drawn keys keep their padding inside drawRect, not View.paddingBottom.
        var bottom = 0
        fun collect(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view.javaClass.name.startsWith("com.tencent.wetype.plugin.hld.")) {
                val access = resolveKeyboardGeometryAccess(view.javaClass)
                if (access != null) runCatching {
                    val keys = access.keys.get(view) as? Map<*, *> ?: return@runCatching
                    val keyBottom = keys.values.maxOfOrNull { key ->
                        if (key == null || access.visible.invoke(key) != true) return@maxOfOrNull 0
                        val rect = access.drawRect.invoke(key) as? Rect ?: return@maxOfOrNull 0
                        if (rect.isEmpty || rect.top < 0 || rect.bottom > view.height) 0 else rect.bottom
                    } ?: 0
                    if (keyBottom > 0) {
                        val bounds = Rect(0, 0, view.width, keyBottom)
                        inputFrame.offsetDescendantRectToMyCoords(view, bounds)
                        bottom = maxOf(bottom, bounds.bottom)
                    }
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) collect(view.getChildAt(index))
            }
        }
        collect(inputFrame)
        return if (bottom > 0) (inputFrame.height - bottom).coerceAtLeast(0) else 0
    }

    private fun resolveKeyboardGeometryAccess(type: Class<*>): KeyboardGeometryAccess? {
        if (keyboardGeometryAccess.containsKey(type)) return keyboardGeometryAccess[type]
        val access = runCatching {
            // The public accessor identifies the self-draw base class across host versions.
            val owner = type.getMethod("getActionButton").declaringClass
            val metadata = kotlinMetadataStrings(owner)
            val index = metadata.indexOf("imeButtonMap")
            if (index < 1) return@runCatching null
            val keys = owner.getDeclaredField(metadata[index - 1])
                .takeIf { Map::class.java.isAssignableFrom(it.type) } ?: return@runCatching null
            val keyType = owner.getMethod("getActionButton").returnType
            val drawRect = resolveKeyPropertyGetter(keyType, "drawRect", Rect::class.java)
                ?: return@runCatching null
            val visible = resolveKeyPropertyGetter(keyType, "isVisible", Boolean::class.javaPrimitiveType!!)
                ?: return@runCatching null
            keys.isAccessible = true
            KeyboardGeometryAccess(keys, drawRect, visible)
        }.getOrNull()
        keyboardGeometryAccess[type] = access
        return access
    }

    private fun resolveKeyPropertyGetter(type: Class<*>, property: String, resultType: Class<*>): Method? {
        val metadata = kotlinMetadataStrings(type)
        val index = metadata.indexOf(property)
        if (index < 0) return null
        return (index - 1 downTo maxOf(0, index - 4)).firstNotNullOfOrNull { offset ->
            type.declaredMethods.firstOrNull {
                it.name == metadata[offset] && it.parameterTypes.isEmpty() && it.returnType == resultType
            }
        }?.apply { isAccessible = true }
    }

    private fun kotlinMetadataStrings(type: Class<*>): Array<String> {
        val metadata = type.declaredAnnotations.firstOrNull {
            it.annotationClass.java.name == "kotlin.Metadata"
        } ?: return emptyArray()
        @Suppress("UNCHECKED_CAST")
        return metadata.annotationClass.java.getMethod("d2").invoke(metadata) as Array<String>
    }

    private fun restoreMiuiBottomIcon(icon: View) {
        val translation = bottomIconTranslations.remove(icon) ?: return
        if (icon.translationY == translation.applied) icon.translationY = translation.original
    }

    private fun reconcileMiuiBottomFrame(inputFrame: ViewGroup) {
        val frameViews = miuiBottomFrameViews[inputFrame] ?: return
        val fullscreenArea = frameViews.first.get() ?: return
        val rootView = frameViews.second.get() ?: return
        val bottomArea = frameViews.third.get() ?: return
        val contentView = (0 until inputFrame.childCount)
            .firstNotNullOfOrNull { index ->
                inputFrame.getChildAt(index).takeIf { it.visibility == View.VISIBLE }
            }
        val navigationInset = rootView.rootWindowInsets
            ?.getInsets(WindowInsets.Type.navigationBars())
            ?.bottom

        val adjustedContentReference = adjustedImeContentViews[inputFrame]
        val adjustedContentView = adjustedContentReference?.get()
        if (adjustedContentReference != null && adjustedContentView !== contentView) {
            restoreMiuiBottomFrame(inputFrame, fullscreenArea)
        }
        val compensation = miuiBottomInsetCompensations.getOrPut(inputFrame) {
            MiuiBottomInsetCompensation()
        }
        val frameParams = inputFrame.layoutParams as? LinearLayout.LayoutParams
        val update = compensation.reconcile(
            eligible = contentView != null && supportsBottomInsetCompensation(
                rootView, fullscreenArea, inputFrame, contentView, bottomArea
            ),
            navigationInset = navigationInset,
            paddingBottom = contentView?.paddingBottom,
            spacerLayout = fullscreenSpacerLayout(fullscreenArea),
            // Full-height frames such as Gboard already own the remaining space.
            useFlexibleSpacer = frameParams?.height == ViewGroup.LayoutParams.WRAP_CONTENT &&
                frameParams.weight == 0f
        )
        applyMiuiBottomInsetUpdate(update, contentView, fullscreenArea)
        if (compensation.hasAdjustedPadding && contentView != null) {
            if (adjustedContentView !== contentView) {
                adjustedImeContentViews[inputFrame] = WeakReference(contentView)
            }
        } else {
            adjustedImeContentViews.remove(inputFrame)
        }
    }

    private fun fullscreenSpacerLayout(fullscreenArea: ViewGroup?): MiuiFullscreenSpacerLayout? =
        (fullscreenArea?.layoutParams as? LinearLayout.LayoutParams)?.let {
            MiuiFullscreenSpacerLayout(it.height, it.weight)
        }

    private fun applyMiuiBottomInsetUpdate(
        update: MiuiBottomInsetUpdate,
        contentView: View?,
        fullscreenArea: ViewGroup?
    ) {
        update.paddingBottom?.let { paddingBottom ->
            if (contentView != null && contentView.paddingBottom != paddingBottom) {
                contentView.setPadding(
                    contentView.paddingLeft,
                    contentView.paddingTop,
                    contentView.paddingRight,
                    paddingBottom
                )
            }
        }
        update.spacerLayout?.let { layout ->
            val params = fullscreenArea?.layoutParams as? LinearLayout.LayoutParams ?: return@let
            if (params.height != layout.height || params.weight != layout.weight) {
                params.height = layout.height
                params.weight = layout.weight
                fullscreenArea.layoutParams = params
            }
        }
    }

    private fun restoreMiuiBottomFrame(inputFrame: ViewGroup, fullscreenArea: ViewGroup?) {
        val contentView = adjustedImeContentViews.remove(inputFrame)?.get()
        val update = miuiBottomInsetCompensations[inputFrame]?.release(
            contentView?.paddingBottom, fullscreenSpacerLayout(fullscreenArea)
        ) ?: return
        applyMiuiBottomInsetUpdate(update, contentView, fullscreenArea)
    }

    private fun supportsBottomInsetCompensation(
        rootView: View,
        fullscreenArea: ViewGroup,
        inputFrame: ViewGroup,
        contentView: View,
        bottomArea: View
    ): Boolean {
        // Use the layout contract, not last frame's coordinates or measured heights.
        // In particular, isShown is false while the IME is preparing its first frame.
        if (rootView !is LinearLayout || rootView.orientation != LinearLayout.VERTICAL ||
            fullscreenArea.parent !== rootView || inputFrame.parent !== rootView ||
            bottomArea.parent !== rootView || fullscreenArea.visibility != View.INVISIBLE ||
            (inputFrame.visibility != View.VISIBLE &&
                !(inputFrame.visibility == View.INVISIBLE && WeTypeWindowHooks.isMiuiClipboardActive())) ||
            bottomArea.visibility != View.VISIBLE ||
            fullscreenArea.layoutParams !is LinearLayout.LayoutParams ||
            inputFrame.paddingBottom != 0
        ) return false
        val frameParams = inputFrame.layoutParams as? LinearLayout.LayoutParams ?: return false
        val contentParams = contentView.layoutParams as? FrameLayout.LayoutParams ?: return false
        val bottomParams = bottomArea.layoutParams as? LinearLayout.LayoutParams ?: return false
        val verticalGravity = contentParams.gravity and Gravity.VERTICAL_GRAVITY_MASK
        val wrapsContent = frameParams.height == ViewGroup.LayoutParams.WRAP_CONTENT && frameParams.weight == 0f
        val fillsAvailableSpace = frameParams.height == 0 && frameParams.weight > 0f ||
            frameParams.height == ViewGroup.LayoutParams.MATCH_PARENT && frameParams.weight == 0f
        return (wrapsContent || fillsAvailableSpace) &&
            (contentParams.height == ViewGroup.LayoutParams.WRAP_CONTENT ||
                contentParams.height == ViewGroup.LayoutParams.MATCH_PARENT) &&
            contentParams.topMargin == 0 && contentParams.bottomMargin == 0 &&
            (contentParams.gravity == -1 || verticalGravity == Gravity.TOP || verticalGravity == 0) &&
            bottomParams.height != 0 && bottomParams.weight == 0f
    }

    private fun hookSupportImeList(clazz: Class<*>) {
        val token = classHookToken("getSupportIme", clazz)
        if (!installedHookTokens.add(token)) return

        runCatching {
            clazz.getDeclaredMethod("getSupportIme").apply {
                isAccessible = true
            }.hookReplace { _ ->
                val bottomViewHelper = clazz.getStaticObject("sBottomViewHelper") ?: return@hookReplace null
                bottomViewHelper.getObjectAs<InputMethodManager>("mImm")?.enabledInputMethodList
            }
        }.onFailure {
            installedHookTokens.remove(token)
            Log.e("Failed:Hook method getSupportIme")
            Log.i(it)
        }
    }

    private fun hookActivationHeartbeat(sourcePackage: String) {
        findMethod("android.app.Application") {
            name == "attach" && parameterTypes.sameAs(Context::class.java)
        }.hookAfter { param ->
            val context = param[0] as? Context ?: return@hookAfter
            WeTypeSettings.ensureHostSnapshot(context)
            notifyActivationHeartbeat(context, sourcePackage)
        }

        findMethod("android.inputmethodservice.InputMethodService") {
            name == "onStartInputView" && parameterTypes.size == 2
        }.hookBefore { param ->
            val service = param.thisObject as? InputMethodService ?: return@hookBefore
            if (service.packageName != sourcePackage) return@hookBefore
            WeTypeSettings.ensureHostSnapshot(service)
            notifyActivationHeartbeat(service, sourcePackage)
        }
    }

    private fun notifyActivationHeartbeat(context: Context, sourcePackage: String) {
        ModuleActivationTracker.notifyActivationFromHook(
            context = context,
            sourcePackage = sourcePackage,
            sourceProcess = runCatching {
                context.applicationInfo.processName ?: context.packageName
            }.getOrNull()
        )
    }

    private fun hookWeTypeFont() {
        WeTypeResourceHooks.hookFont(
            fontAsset = WETYPE_FONT_ASSET,
            getModuleAssetManager = ::getModuleAssetManager
        )
    }

    private fun hookWeTypeTransparentColors() {
        WeTypeResourceHooks.hookAppearanceColors(WETYPE_COLOR_REPLACEMENTS)
    }

    private fun hookWeTypeSelfDrawKeyColors() {
        WeTypeResourceHooks.hookSelfDrawKeyColors()
    }

    private fun hookWeTypeKeyboardKeyCorner() {
        WeTypeResourceHooks.hookKeyboardKeyCorner()
    }

    private fun hookWeTypeCandidateSpecialTextColor() {
        WeTypeResourceHooks.hookCandidateSpecialTextColor()
    }

    private fun hookWeTypeCandidateBackgroundAlpha() {
        WeTypeResourceHooks.hookCandidateBackgroundAlpha()
    }

    private fun hookWeTypeCandidateBackgroundLeftMargin() {
        WeTypeResourceHooks.hookCandidateBackgroundLeftMargin()
    }

    private fun hookWeTypeCandidateBackgroundCorner() {
        WeTypeResourceHooks.hookCandidateBackgroundCorner()
    }

    private fun hookWeTypeCandidatePinyinLeftMargin() {
        WeTypeResourceHooks.hookCandidatePinyinLeftMargin()
    }

    private fun hookWeTypeDisableHotUpdate() {
        WeTypeUpdateHooks.hookDisableHotUpdate()
    }

    private fun hookWeTypeWindowBlur() {
        WeTypeWindowHooks.hookWindowBlur()
    }

    private fun hookWeTypeIntentEntry() {
        runCatching {
            findMethod("android.app.Activity") {
                name == "onNewIntent" && parameterTypes.contentEquals(arrayOf(Intent::class.java))
            }.hookAfter { param ->
                val activity = param.thisObject as? Activity ?: return@hookAfter
                val intent = param.args[0] as? Intent ?: return@hookAfter
                if (intent.getBooleanExtra(EXTRA_OPEN_WETYPE_EMBEDDED_SETTINGS, false)) {
                    activity.intent = intent
                }
            }
            findMethod("android.app.Activity") {
                name == "onResume" && parameterTypes.isEmpty()
            }.hookAfter { param ->
                val activity = param.thisObject as? Activity ?: return@hookAfter
                val intent = activity.intent ?: return@hookAfter
                if (!intent.getBooleanExtra(EXTRA_OPEN_WETYPE_EMBEDDED_SETTINGS, false)) return@hookAfter
                intent.removeExtra(EXTRA_OPEN_WETYPE_EMBEDDED_SETTINGS)
                activity.window?.decorView?.let { decorView ->
                    HookEnvironment.postTracked(decorView) {
                        WeTypeHostLauncher.show(activity)
                    }
                }
            }
        }.onFailure {
            Log.e("Failed:Hook WeType intent entry")
            Log.i(it)
        }
    }

    private fun hookWeTypeActivityResultEntry() {
        runCatching {
            findMethod("android.app.Activity") {
                name == "onActivityResult" && parameterTypes.size == 3
            }.hookAfter { param ->
                val requestCode = param.args[0] as? Int ?: return@hookAfter
                val resultCode = param.args[1] as? Int ?: return@hookAfter
                HostActivityResultBridge.dispatch(requestCode, resultCode, param.args[2] as? Intent)
            }
        }.onFailure {
            Log.e("Failed:Hook WeType activity result entry")
            Log.i(it)
        }
    }

    private fun hookWeTypeAboutLogoEntry() {
        runCatching {
            findMethod(WETYPE_ABOUT_ACTIVITY) {
                name == "onResume" && parameterTypes.isEmpty()
            }.hookAfter { param ->
                val activity = param.thisObject as? Activity ?: return@hookAfter
                activity.window?.decorView?.let { decorView ->
                    HookEnvironment.postTracked(decorView) {
                        hookWeTypeAboutLogoClick(activity)
                    }
                }
            }
        }.onFailure {
            Log.e("Failed:Hook WeType about logo entry")
            Log.i(it)
        }
    }

    private fun hookWeTypeAboutLogoClick(activity: Activity) {
        runCatching {
            val decorView = activity.window?.decorView ?: return
            val logoView = findFirstViewByClassName(decorView, "com.tencent.wetype.plugin.hld.view.ImeRadiusImageView") ?: return
            if (logoView.getTag(WETYPE_ABOUT_LOGO_TAG_KEY) == true) return

            val originalClickListener = resolveOnClickListener(logoView)
            originalAboutLogoStates[logoView] = AboutLogoState(
                clickListener = originalClickListener,
                isClickable = logoView.isClickable
            )
            logoView.isClickable = true
            logoView.setTag(WETYPE_ABOUT_LOGO_TAG_KEY, true)
            logoView.setOnClickListener { view ->
                runCatching {
                    originalClickListener?.onClick(view)
                }.onFailure {
                    Log.e("Failed:Invoke original WeType about logo listener")
                    Log.i(it)
                }
                WeTypeHostLauncher.show(activity)
            }
        }.onFailure {
            Log.e("Failed:Attach WeType about logo click hook")
            Log.i(it)
        }
    }

    private fun findFirstViewByClassName(view: View?, className: String): View? {
        if (view == null) return null
        if (view.javaClass.name == className) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findFirstViewByClassName(view.getChildAt(i), className)
                if (found != null) return found
            }
        }
        return null
    }

    private fun resolveOnClickListener(view: View): View.OnClickListener? {
        return runCatching {
            val listenerInfoField = viewListenerInfoField ?: View::class.java.getDeclaredField("mListenerInfo").apply {
                isAccessible = true
            }.also { viewListenerInfoField = it }
            val listenerInfo = listenerInfoField.get(view) ?: return null
            val clickListenerField = onClickListenerField ?: listenerInfo.javaClass.getDeclaredField("mOnClickListener").apply {
                isAccessible = true
            }.also { onClickListenerField = it }
            clickListenerField.get(listenerInfo) as? View.OnClickListener
        }.getOrNull()
    }

    private fun getModuleAssetManager(): AssetManager {
        moduleAssetManager?.let { return it }
        val resolvedModulePath = ModuleRuntime.resolveModuleApkPath()
            ?: modulePath
            ?: error("Module apk path is unavailable")
        val assetManager = AssetManager::class.java.getDeclaredConstructor().newInstance()
        val addAssetPath = assetManagerAddAssetPathMethod ?: AssetManager::class.java.getMethod(
            "addAssetPath",
            String::class.java
        ).also { assetManagerAddAssetPathMethod = it }
        check(addAssetPath.invoke(assetManager, resolvedModulePath) as Int != 0) {
            "Failed to add module asset path: $resolvedModulePath"
        }
        moduleAssetManager = assetManager
        return assetManager
    }

    private fun hookSIsImeSupport(clazz: Class<*>) {
        runCatching {
            clazz.putStaticObject("sIsImeSupport", 1)
            Log.i("Success:Hook field sIsImeSupport")
        }.onFailure {
            Log.i("Failed:Hook field sIsImeSupport")
            Log.i(it)
        }
    }

    private fun hookIsXiaoAiEnable(clazz: Class<*>) {
        val token = classHookToken("isXiaoAiEnable", clazz)
        if (!installedHookTokens.add(token)) return

        runCatching {
            clazz.getMethod("isXiaoAiEnable").hookReturnConstant(false)
        }.onFailure {
            installedHookTokens.remove(token)
            Log.i("Failed:Hook method isXiaoAiEnable")
            Log.i(it)
        }
    }

    private fun setPhraseBgColor(clazz: Class<*>, forceTransparent: Boolean) {
        val token = classHookToken("phraseBgColor:${forceTransparent}", clazz)
        if (!installedHookTokens.add(token)) return

        runCatching {
            val setNavigationBarColorMethod = findMethod("com.android.internal.policy.PhoneWindow") {
                name == "setNavigationBarColor" && parameterTypes.sameAs(Int::class.java)
            }
            setNavigationBarColorMethod.hookBefore { param ->
                if (forceTransparent) {
                    bottomViewSourceColor = param[0] as? Int
                    param[0] = Color.TRANSPARENT
                }
            }
            setNavigationBarColorMethod.hookAfter { param ->
                if (forceTransparent) {
                    navBarColor = Color.TRANSPARENT
                    customizeBottomViewColor(clazz, true)
                    return@hookAfter
                }
                if (param[0] == 0) return@hookAfter

                navBarColor = param[0] as Int
                customizeBottomViewColor(clazz, false)
            }

            clazz.findMethod { name == "customizeBottomViewColor" }.hookBefore { param ->
                if (!forceTransparent) return@hookBefore
                if (param.argumentCount > 1 && param[1] is Int) {
                    param[1] = Color.TRANSPARENT
                }
                val contentColor = resolveTransparentBottomViewContentColor()
                if (param.argumentCount > 2 && param[2] is Int) {
                    param[2] = contentColor
                }
                if (param.argumentCount > 3 && param[3] is Int) {
                    param[3] = withAlpha(contentColor, 0x66)
                }
            }

            clazz.findMethod { name == "addMiuiBottomView" }.hookAfter {
                customizeBottomViewColor(clazz, forceTransparent)
            }
        }.onFailure {
            installedHookTokens.remove(token)
            Log.i("Failed to set the color of the MiuiBottomView")
            Log.i(it)
        }
    }

    private fun customizeBottomViewColor(clazz: Class<*>, forceTransparent: Boolean) {
        if (forceTransparent) {
            val contentColor = resolveTransparentBottomViewContentColor()
            clazz.invokeStaticMethodAuto(
                "customizeBottomViewColor",
                true,
                Color.TRANSPARENT,
                contentColor,
                withAlpha(contentColor, 0x66)
            )
            return
        }

        navBarColor?.let { colorValue ->
            val invertedColor = -0x1 - colorValue
            clazz.invokeStaticMethodAuto(
                "customizeBottomViewColor",
                true,
                colorValue,
                invertedColor or -0x1000000,
                invertedColor or 0x66000000
            )
        }
    }

    private fun resolveTransparentBottomViewContentColor(): Int {
        val isDarkMode = WeTypeSettings.isHostDarkMode(Resources.getSystem())
        return if (isDarkMode) TRANSPARENT_BOTTOM_VIEW_DARK_CONTENT else TRANSPARENT_BOTTOM_VIEW_LIGHT_CONTENT
    }

    private fun withAlpha(color: Int, alpha: Int): Int = Color.argb(
        alpha.coerceIn(0, 255),
        Color.red(color),
        Color.green(color),
        Color.blue(color)
    )

    private fun hookDeleteNotSupportIme(className: String, classLoader: ClassLoader) {
        val token = "$className@${System.identityHashCode(classLoader)}:deleteNotSupportIme"
        if (!installedHookTokens.add(token)) return

        runCatching {
            findMethod(className, classLoader) { name == "deleteNotSupportIme" }
                .hookReturnConstant(null)
        }.onFailure {
            installedHookTokens.remove(token)
            Log.i("Failed:Hook method deleteNotSupportIme")
            Log.i(it)
        }
    }

    private fun startPermissionHook() {
        runCatching {
            findMethod("com.android.server.inputmethod.InputMethodManagerServiceImpl") {
                name == "isCallingBetweenCustomIME"
            }.hookAfter { param ->
                if (param.result == true) return@hookAfter
                val context = param[0] as? Context ?: return@hookAfter
                val uid = param[1] as? Int ?: return@hookAfter
                val currentInputMethodPackageName = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.DEFAULT_INPUT_METHOD
                )?.substringBefore('/') ?: return@hookAfter
                val packagesForUid = context.packageManager.getPackagesForUid(uid) ?: return@hookAfter
                if (packagesForUid.contains(currentInputMethodPackageName)) {
                    param.result = true
                }
            }
        }.onFailure {
            Log.i("Failed: Hook method isCallingBetweenCustomIME")
            Log.i(it)
        }
    }

    /**
     * Hook InputProvider 的输入法白名单，修复当前输入法无法获取剪贴板的问题
     */
    private fun startPackageValidationHook(sourceDir: String, classLoader: ClassLoader) {
        runCatching {
            System.loadLibrary("dexkit")
            DexKitBridge.create(sourceDir).use { bridge ->
                val validationMethod = bridge.findMethod {
                    matcher {
                        declaredClass = MIUI_INPUT_PROVIDER
                        returnType = "boolean"
                        usingStrings(
                            "InputProvider",
                            "Invalid caller UID: ",
                            "No package name for UID: ",
                            "Package validation failed: ",
                            "Unexpected error during package validation"
                        )
                    }
                }.singleOrNull()?.getMethodInstance(classLoader) ?: run {
                    Log.e("Failed:Locate package validation method in $MIUI_INPUT_PROVIDER")
                    return@use
                }
                validationMethod.hookBefore { param ->
                    runCatching {
                        val provider = param.thisObject ?: return@runCatching
                        val context = provider.invokeMethodAs<Context>("getContext")
                            ?: return@runCatching
                        val currentInputMethodPackageName = Settings.Secure.getString(
                            context.contentResolver,
                            Settings.Secure.DEFAULT_INPUT_METHOD
                        )?.substringBefore('/') ?: return@runCatching
                        val packagesForUid = context.packageManager
                            .getPackagesForUid(Binder.getCallingUid()) ?: return@runCatching
                        if (packagesForUid.contains(currentInputMethodPackageName)) {
                            param.result = true
                        }
                    }.onFailure {
                        Log.i("Failed:Validate calling package for clipboard access")
                        Log.i(it)
                    }
                }
                Log.i("Success:Hook package validation")
            }
        }.onFailure {
            Log.e("Failed:Hook package validation")
            Log.i(it)
        }
    }

    private fun classHookToken(hookName: String, clazz: Class<*>): String =
        "${clazz.name}@${System.identityHashCode(clazz.classLoader)}:$hookName"

    private fun ActiveTarget.toBundle(): Bundle = Bundle().apply {
        putString(STATE_TARGET_KIND, kind)
        packageName?.let { putString(STATE_PACKAGE_NAME, it) }
        sourceDir?.let { putString(STATE_SOURCE_DIR, it) }
    }

    private fun activeTargetsBundle(): Bundle = Bundle().apply {
        val targets = synchronized(activeTargets) {
            ArrayList(activeTargets.values.map { target -> target.toBundle() })
        }
        putParcelableArrayList(STATE_TARGETS, targets)
    }

    private fun Bundle?.toActiveTargets(): List<ActiveTarget> {
        if (this == null) return emptyList()
        return getParcelableArrayList<Bundle>(STATE_TARGETS)
            ?.mapNotNull { targetBundle -> targetBundle.toActiveTarget() }
            .orEmpty()
    }

    private fun recordActiveTarget(target: ActiveTarget) {
        synchronized(activeTargets) {
            recordActiveTargetLocked(target)
        }
    }

    private fun recordActiveTargetLocked(target: ActiveTarget) {
        activeTargets["${target.kind}:${target.packageName.orEmpty()}"] = target
    }

    private fun Bundle.toActiveTarget(): ActiveTarget? {
        val kind = getString(STATE_TARGET_KIND) ?: return null
        if (kind !in setOf(TARGET_KIND_SYSTEM, TARGET_KIND_PACKAGE, TARGET_KIND_PHRASE)) return null
        return ActiveTarget(
            kind = kind,
            packageName = getString(STATE_PACKAGE_NAME),
            sourceDir = getString(STATE_SOURCE_DIR)
        )
    }

    private fun resolveHotReloadClassLoader(
        target: ActiveTarget,
        oldHookHandles: List<XposedInterface.HookHandle>
    ): ClassLoader {
        if (target.kind == TARGET_KIND_PACKAGE || target.kind == TARGET_KIND_PHRASE) {
            currentApplicationClassLoader()?.let { return it }
        }
        val preferredPrefixes = when (target.kind) {
            TARGET_KIND_SYSTEM -> listOf("com.android.server.")
            TARGET_KIND_PHRASE -> listOf(MIUI_INPUT_PROVIDER)
            TARGET_KIND_PACKAGE -> listOfNotNull(
                target.packageName,
                INPUT_METHOD_BOTTOM_MANAGER
            )
            else -> emptyList()
        }
        oldHookHandles.firstNotNullOfOrNull { handle ->
            val executable = runCatching { handle.executable }.getOrNull() ?: return@firstNotNullOfOrNull null
            executable.declaringClass.classLoader?.takeIf {
                preferredPrefixes.any(executable.declaringClass.name::startsWith)
            }
        }?.let { return it }

        Thread.currentThread().contextClassLoader
            ?.takeUnless { it === MainHook::class.java.classLoader }
            ?.let { return it }
        oldHookHandles.firstNotNullOfOrNull { handle ->
            runCatching { handle.executable.declaringClass.classLoader }.getOrNull()
        }?.let { return it }
        return ClassLoader.getSystemClassLoader()
    }

    private fun currentApplicationClassLoader(): ClassLoader? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentApplication")
            .apply { isAccessible = true }
            .invoke(null)
            .let { (it as? Context)?.classLoader }
    }.getOrNull()

    private fun reinstallDynamicBottomManagerHooks(
        oldHookHandles: List<XposedInterface.HookHandle>,
        packageName: String
    ): List<Class<*>> {
        val isNonCustomize = packageName !in miuiImeList
        val bottomManagerClasses = oldHookHandles.mapNotNull { handle ->
            val declaringClass = runCatching { handle.executable.declaringClass }.getOrNull()
                ?: return@mapNotNull null
            if (!declaringClass.name.startsWith(INPUT_METHOD_BOTTOM_MANAGER)) return@mapNotNull null
            declaringClass
        }.distinctBy { clazz -> System.identityHashCode(clazz.classLoader) }
        bottomManagerClasses.forEach { bottomManagerClass ->
            val classLoader = bottomManagerClass.classLoader ?: return@forEach
            HookEnvironment.withHookScope("miui.dynamic-bottom") {
                installBottomManagerHooks(classLoader, packageName)
            }
        }
        return if (isNonCustomize) bottomManagerClasses else emptyList()
    }

    /**
     * API 102 hot reload does not replay lifecycle callbacks for already resumed activities.
     * Reattach only the external view state that the old generation explicitly removed.
     */
    private fun reconcileCurrentWeTypeUiAfterHotReload() {
        val reconciled = runOnMainThreadBlocking {
            currentProcessActivities().forEach { activity ->
                if (activity.javaClass.name == WETYPE_ABOUT_ACTIVITY) {
                    hookWeTypeAboutLogoClick(activity)
                }
                val intent = activity.intent ?: return@forEach
                if (!intent.getBooleanExtra(EXTRA_OPEN_WETYPE_EMBEDDED_SETTINGS, false)) {
                    return@forEach
                }
                intent.removeExtra(EXTRA_OPEN_WETYPE_EMBEDDED_SETTINGS)
                WeTypeHostLauncher.show(activity)
            }
            currentProcessInputMethodServices().forEach(
                WeTypeWindowHooks::reconcileCurrentInputMethodService
            )
            val windowViews = currentProcessWindowViews()
            WeTypeWindowHooks.reconcileCurrentOverlayUnderlays(windowViews)
            WeTypeResourceHooks.reconcileCurrentKeyboardLogos(windowViews)
        }
        if (!reconciled) {
            Log.e("Failed:Reconcile current WeType UI after hot reload")
        }
    }

    private fun currentProcessWindowViews(): List<View> = runCatching {
        val windowManagerGlobalClass = Class.forName("android.view.WindowManagerGlobal")
        val windowManagerGlobal = windowManagerGlobalClass
            .getDeclaredMethod("getInstance")
            .apply { isAccessible = true }
            .invoke(null) ?: return@runCatching emptyList()
        val views = windowManagerGlobalClass
            .getDeclaredField("mViews")
            .apply { isAccessible = true }
            .get(windowManagerGlobal) as? Collection<*> ?: return@runCatching emptyList()
        views.filterIsInstance<View>()
    }.onFailure { error ->
        Log.e("Failed:Inspect current window views after hot reload")
        Log.i(error)
    }.getOrDefault(emptyList())

    private fun currentProcessInputMethodServices(): List<InputMethodService> = runCatching {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val currentActivityThread = activityThreadClass
            .getDeclaredMethod("currentActivityThread")
            .apply { isAccessible = true }
            .invoke(null) ?: return@runCatching emptyList()
        val services = activityThreadClass
            .getDeclaredField("mServices")
            .apply { isAccessible = true }
            .get(currentActivityThread) as? Map<*, *> ?: return@runCatching emptyList()
        services.values.filterIsInstance<InputMethodService>()
    }.onFailure { error ->
        Log.e("Failed:Inspect current input method services after hot reload")
        Log.i(error)
    }.getOrDefault(emptyList())

    private fun currentProcessActivities(): List<Activity> = runCatching {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val currentActivityThread = activityThreadClass
            .getDeclaredMethod("currentActivityThread")
            .apply { isAccessible = true }
            .invoke(null) ?: return@runCatching emptyList()
        val activities = activityThreadClass
            .getDeclaredField("mActivities")
            .apply { isAccessible = true }
            .get(currentActivityThread) as? Map<*, *> ?: return@runCatching emptyList()
        activities.values.mapNotNull { record ->
            record ?: return@mapNotNull null
            runCatching {
                record.javaClass.getDeclaredField("activity")
                    .apply { isAccessible = true }
                    .get(record) as? Activity
            }.getOrNull()
        }.filterNot(Activity::isFinishing)
    }.onFailure { error ->
        Log.e("Failed:Inspect current activities after hot reload")
        Log.i(error)
    }.getOrDefault(emptyList())

    private fun cleanupExternalState(): Boolean = runOnMainThreadBlocking {
        bottomIconTranslations.keys.toList().forEach(::restoreMiuiBottomIcon)
        keyboardGeometryAccess.clear()
        miuiBottomFrameViews.forEach { (inputFrame, frameViews) ->
            restoreMiuiBottomFrame(inputFrame, frameViews.first.get())
        }
        originalAboutLogoStates.forEach { (view, state) ->
            view.setOnClickListener(state.clickListener)
            view.isClickable = state.isClickable
            view.setTag(WETYPE_ABOUT_LOGO_TAG_KEY, null)
        }

        imeInputFramesByDecor.clear()
        miuiBottomInsetCompensations.clear()
        adjustedImeContentViews.clear()
        miuiBottomFrameViews.clear()
        originalAboutLogoStates.clear()
        installedHookTokens.clear()
        navBarColor = null
        bottomViewSourceColor = null
        runCatching { moduleAssetManager?.close() }
        moduleAssetManager = null
        assetManagerAddAssetPathMethod = null
        viewListenerInfoField = null
        onClickListenerField = null
    }

    private fun runOnMainThreadBlocking(block: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).onFailure {
                Log.e("Failed:Cleanup main hook state for hot reload")
                Log.i(it)
            }.isSuccess
        }

        val completed = CountDownLatch(1)
        var failure: Throwable? = null
        if (!Handler(Looper.getMainLooper()).post {
                try {
                    block()
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    completed.countDown()
                }
            }
        ) {
            return false
        }
        val finished = runCatching { completed.await(2, TimeUnit.SECONDS) }.getOrDefault(false)
        failure?.let {
            Log.e("Failed:Cleanup main hook state for hot reload")
            Log.i(it)
        }
        return finished && failure == null
    }
}
