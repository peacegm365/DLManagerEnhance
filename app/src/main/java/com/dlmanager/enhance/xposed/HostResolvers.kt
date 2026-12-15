package com.dlmanager.enhance.xposed

import android.content.Context
import android.os.Bundle
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.result.ClassData
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 宿主混淆类/方法运行时解析。
 *
 * 根因：小米下载管理每个版本的混淆映射整体平移 ——
 * 126.07 `J0.j` → 126.03.24 `I0.j`；`T0.D` → `S0.D`；`K0.b` → `J0.a`；`T0.r.u` → `S0.r.z`；
 * `F0.p` 在 126.03.24 直接消失。方法名同样漂移（`i0(I)`→`Y(I)`、`e0(ActionBar)`→`V(ActionBar)`、
 * `h.o(CharSequence)`→`h.l(CharSequence)`、`J0(Z)`→`D0(Z)`）。
 * 硬编码类名只能适配编译时那一个版本，这就是「未适配版本全挂」的原因。
 *
 * 解析只用**版本无关锚点**（每条锚点都在 126.07.02 与 126.03.24 两版 smali 上实测唯一命中，
 * 见 tools/anchor_probe*.py）：
 * - 产品定义的字符串：preference key、`tab_index`、`homepage_rank_url`、`RankFragment`
 * - 未混淆的第三方/系统 API：`miuix.ActionBar`、`SpringBackLayout.inflateEmptyState`、
 *   `setTitle(I)`、`VideoEntranceRespose` 参数、`Parcelable`
 * - 运行期按签名/类型在类内查找（生命周期方法名不混淆、字段按类型在类内唯一）
 *
 * 解析失败返回 null，调用方跳过对应 hook（不崩溃、不误伤）。
 */
object HostResolvers {

    private const val UI_PKG = ModuleRuntime.UI_PKG
    private const val VIEWHOLDER_PKG = "$UI_PKG.adapter.home.viewholder"
    private const val VIDEO_DTO = "com.android.providers.downloads.ui.api.home.VideoEntranceRespose"
    private const val PREF_VIEWHOLDER = "androidx.preference.m"
    private const val PREF_FRAGMENT = "androidx.preference.h"

    @Volatile private var bridge: DexKitBridge? = null
    @Volatile private var nativeReady = false

    /** 宿主 dex 路径：重置解析时用同一批 APK 重建 bridge */
    @Volatile private var apkPaths: List<String> = emptyList()

    private val cache = HashMap<String, Any?>()

    /** 宿主 base APK + split APK；DexKit 直接解析 dex，不依赖运行期类加载 */
    fun init(apkPaths: List<String>) {
        this.apkPaths = apkPaths.filter { it.startsWith("/") }.distinct()
        if (bridge != null) return
        createBridge()
    }

    private fun createBridge() {
        loadNative()
        // 无条件日志：DexKit 决定一批 hook 的生死，装到哪、成没成必须可观测
        android.util.Log.i("DLM-DexKit", "createBridge paths=$apkPaths")
        for (p in apkPaths) {
            val t0 = System.currentTimeMillis()
            runCatching { DexKitBridge.create(p) }.onSuccess {
                bridge = it
                android.util.Log.i("DLM-DexKit", "bridge created: $p (${System.currentTimeMillis() - t0}ms)")
                return
            }.onFailure {
                android.util.Log.e("DLM-DexKit", "bridge create FAIL ($p)", it)
            }
        }
        if (bridge == null) android.util.Log.e("DLM-DexKit", "NO bridge — signature-only fallback")
    }

    /**
     * 丢掉全部解析缓存并重建 DexKit bridge，供设置页「重新寻找混淆目标」使用。
     * 同版本宿主在别的设备上首次解析失败（Context 未就绪、native 加载抖动）时，
     * 可以原地重试，不必重启宿主。返回 bridge 是否可用。
     */
    fun reset(): Boolean {
        synchronized(cache) { cache.clear() }
        runCatching { bridge?.close() }
        bridge = null
        nativeReady = false
        if (apkPaths.isEmpty()) return false
        createBridge()
        return bridge != null
    }

    /** 「重新寻找混淆目标」的一行结果 */
    data class ResolveStatus(val label: String, val ok: Boolean, val detail: String? = null)

    /** 逐个重跑关键解析器，返回可直接展示的成功/失败清单 */
    fun resolveReport(cl: ClassLoader): List<ResolveStatus> = buildList {
        fun add(label: String, ok: Boolean, detail: String? = null) {
            add(ResolveStatus(label, ok, detail))
        }
        add("宿主 Context", hostContext(cl) != null)
        add("DexKit", bridge != null, if (bridge == null) "未启用，改用签名兜底" else null)
        val settings = settingsFragment(cl)
        add("设置页 Fragment", settings != null, settings?.name)
        val setup = settings?.let { settingsSetupMethod(it, cl) }
        add("设置页装配方法", setup != null, setup?.name)
        val module = moduleSettingsFragment(cl)
        add("模块设置页 Fragment", module != null, module?.name)
        val config = prefs(cl)
        add("配置单例", config != null, config?.name)
        val dir = config?.let { prefsDownloadDir(it, cl) }
        add("下载目录读取", dir != null, dir?.name)
        val resetM = downloadPathResetMethod(cl)
        add("存储目录覆写拦截", resetM != null, resetM?.let { "${it.declaringClass.name}.${it.name}" })
        val setter = downloadPathDefaultSetter(cl)
        add("默认目录写入拦截", setter != null, setter?.let { "${it.declaringClass.name}.${it.name}" })
        val gate = bottomBarGate(cl)
        add("底栏/双页开关", gate != null, gate?.let { "${it.declaringClass.name}.${it.name}" })
        val home = homeController(cl)
        add("主页控制器", home != null, home?.name)
        val rank = rankFragment(cl)
        add("热榜页 Fragment", rank != null, rank?.name)
        val list = homeListFragment(cl)
        add("首页列表 Fragment", list != null, list?.name)
        val submits = listSubmitMethods(cl)
        add("列表提交入口", submits.isNotEmpty(), "${submits.size} 个")
        val model = taskModel(cl)
        add("下载任务模型", model != null, model?.name)
        val findPref = findPreferenceMethod(cl)
        add("findPreference", findPref != null, findPref?.name)
    }

    private fun loadNative() {
        if (nativeReady) return
        // 宿主进程里模块代码由 LspModuleClassLoader 加载（dex 在内存里），
        // 其 nativeLibraryDirectories 是 base.apk!/lib/arm64-v8a 这种 zip 路径，
        // System.loadLibrary 必然 UnsatisfiedLinkError；createPackageContext 又会在
        // handleBindApplication 阶段触发 ClassLoader 重入被框架拦截。
        // 唯一可靠做法：从 classloader 描述里解析模块 APK 路径，再用同级提取目录
        // /data/app/<pkg>-xxx/lib/arm64/libdexkit.so 的绝对路径加载。
        val apk = moduleApkFile()
        val so = apk?.parentFile?.let { parent ->
            listOf("arm64", "arm64-v8a")
                .map { File(parent, "lib/$it/libdexkit.so") }
                .firstOrNull { it.exists() }
        }
        var loaded = false
        if (so != null) {
            loaded = runCatching { System.load(so.absolutePath); true }
                .onFailure { android.util.Log.e("DLM-DexKit", "System.load FAIL ${so.absolutePath}", it) }
                .getOrDefault(false)
        }
        if (!loaded) {
            // 兜底：模块自身进程（未来若加独立设置入口）走标准 loadLibrary
            loaded = runCatching { System.loadLibrary("dexkit"); true }
                .onFailure { android.util.Log.e("DLM-DexKit", "loadLibrary FAIL: ${it.message}") }
                .getOrDefault(false)
        }
        // nativeReady 必须以「真正 load 成功」为准；类存在不代表 JNI 已注册
        nativeReady = loaded && runCatching { Class.forName("org.luckypray.dexkit.DexKitBridge") }.isSuccess
        android.util.Log.i("DLM-DexKit", "native loaded=$nativeReady so=${so?.absolutePath}")
    }

    /**
     * 模块自己的 base.apk。LspModuleClassLoader 的 toString 形如
     * `LspModuleClassLoader[module=/data/app/~~x/<pkg>-y/base.apk, p1[DexPathList[...]]]`，
     * dex 全在内存（InMemoryDexFile），dexElements 里没有路径，所以从 toString 解析。
     */
    private fun moduleApkFile(): File? {
        val cl = moduleLoader() ?: return null
        return runCatching {
            Regex("module=(\\S+?\\.apk)").find(cl.toString())?.groupValues?.get(1)
                ?.let(::File)?.takeIf { it.isFile }
        }.getOrNull()
    }

    private fun moduleLoader(): ClassLoader = HostResolvers::class.java.classLoader
        ?: ClassLoader.getSystemClassLoader()

    fun close() {
        runCatching { bridge?.close() }
        bridge = null
        cache.clear()
    }

    /** 只缓存成功结果：解析失败（宿主 Context 还没就绪）不写缓存，下一次调用会重试 */
    private inline fun <T : Any> cached(key: String, compute: () -> T?): T? {
        synchronized(cache) { if (cache.containsKey(key)) return cache[key] as T? }
        val v = runCatching(compute).onFailure { Trace.log("resolve $key FAIL: $it") }.getOrNull()
        if (v != null) synchronized(cache) { cache[key] = v }
        return v
    }

    private fun load(name: String, cl: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, cl) }.getOrNull()

    private fun classData(matcher: ClassMatcher, label: String = ""): ClassData? {
        val br = bridge ?: return null
        val hits = runCatching { br.findClass(FindClass.create().matcher(matcher)) }
            .onFailure { Trace.log("dexkit findClass FAIL ($label): $it") }.getOrNull() ?: return null
        if (hits.size != 1) Trace.log("dexkit findClass $label hits=${hits.size} ${hits.map { it.name }.take(4)}")
        return hits.firstOrNull()
    }

    /** DexKit 全部命中（供需要按结构筛选的调用方使用） */
    private fun classDatas(matcher: ClassMatcher, label: String = ""): List<ClassData> {
        val br = bridge ?: return emptyList()
        return runCatching { br.findClass(FindClass.create().matcher(matcher)) }
            .onFailure { Trace.log("dexkit findClass FAIL ($label): $it") }.getOrDefault(emptyList())
    }

    /** DexKit 命中 → Class；否则按已验证版本的历史类名兜底（兜底也要通过 [valid] 结构校验） */
    private fun classOf(
        matcher: ClassMatcher,
        cl: ClassLoader,
        known: List<String>,
        label: String = "",
        valid: (Class<*>) -> Boolean = { true },
    ): Class<*>? {
        classDatas(matcher, label).forEach { data ->
            val c = runCatching { data.getInstance(cl) }
                .onFailure { Trace.log("class instance FAIL ${data.name}: $it") }
                .getOrNull()
            if (c != null && valid(c)) {
                Trace.log("resolver class ($label): ${c.name} [dexkit]")
                return c
            }
            if (c != null) Trace.log("dexkit class ${data.name} 结构校验未通过 ($label)")
        }
        return known.firstNotNullOfOrNull { load(it, cl)?.takeIf(valid) }
            ?.also { Trace.log("resolver class ($label): ${it.name} [fallback 硬编码类名]") }
    }

    private fun methodsIn(data: ClassData?, matcher: MethodMatcher, cl: ClassLoader, label: String = ""): List<Method> {
        val br = bridge ?: return emptyList()
        if (data == null) return emptyList()
        val find = FindMethod.create().matcher(matcher).searchInClass(listOf(data))
        val found = runCatching { br.findMethod(find) }
            .onFailure { Trace.log("dexkit findMethod FAIL ($label): $it") }.getOrElse { emptyList() }
        if (found.isEmpty()) Trace.log("dexkit findMethod $label: 0 hits")
        return found.mapNotNull { runCatching { it.getMethodInstance(cl) }.getOrNull() }
            .onEach { it.isAccessible = true }
    }

    private fun methods(
        matcher: MethodMatcher,
        cl: ClassLoader,
        packages: List<String> = emptyList(),
        label: String = "",
    ): List<Method> {
        val br = bridge ?: return emptyList()
        val find = FindMethod.create().matcher(matcher)
        if (packages.isNotEmpty()) find.searchPackages(packages)
        val found = runCatching { br.findMethod(find) }
            .onFailure { Trace.log("dexkit findMethod FAIL ($label): $it") }.getOrElse { emptyList() }
        if (found.isEmpty()) Trace.log("dexkit findMethod $label: 0 hits")
        return found.mapNotNull { runCatching { it.getMethodInstance(cl) }.getOrNull() }
            .onEach { it.isAccessible = true }
    }

    /** 类内按签名找方法（不依赖 DexKit）：返回全部匹配 */
    private fun bySignature(
        cls: Class<*>,
        paramCount: Int,
        returnType: Class<*>,
        firstParam: Class<*>? = null,
        declared: Boolean = true,
    ): List<Method> {
        val ms = if (declared) cls.declaredMethods.toList() else cls.methods.toList()
        return ms.filter { m ->
            m.parameterTypes.size == paramCount && m.returnType == returnType &&
                (firstParam == null || m.parameterTypes[0] == firstParam)
        }.onEach { it.isAccessible = true }
    }

    // ------------------------------------------------------------------
    // 宿主 Context —— GlobalApplication.j() 两个版本都不混淆
    // 资源 ID 各版本不同（126.07 `item_title_card`=0x7f0a01f5，126.03.24=0x7f0a01c8），
    // 只有资源名稳定，所以全部按名字解析。
    // ------------------------------------------------------------------
    fun hostContext(cl: ClassLoader): Context? = cached("hostContext") {
        val fromApp = runCatching {
            val ga = Class.forName("$UI_PKG.app.GlobalApplication", false, cl)
            ga.getDeclaredMethod("j").apply { isAccessible = true }.invoke(null) as? Context
        }.onFailure { Trace.log("hostContext(GlobalApplication) FAIL: $it") }.getOrNull()
        if (fromApp != null) return@cached fromApp
        // GlobalApplication.j() 在 Application 就绪前返回 null（静态字段 q/r 都还没赋值）。
        // 退回到当前进程的 Application —— hook 就运行在宿主进程里，这个 Context 一定属于宿主。
        runCatching {
            val at = Class.forName("android.app.ActivityThread", false, cl)
            at.getDeclaredMethod("currentApplication").apply { isAccessible = true }.invoke(null) as? Context
        }.onFailure { Trace.log("hostContext(currentApplication) FAIL: $it") }.getOrNull()
    }

    /** 按资源名解析宿主资源 ID；解析不到返回 [fallback]（fallback 为 126.07 的旧值） */
    fun resId(cl: ClassLoader, name: String, type: String, fallback: Int = 0): Int =
        cached("res:$type:$name") {
            val ctx = hostContext(cl) ?: return@cached null
            runCatching { ctx.resources.getIdentifier(name, type, UI_PKG) }.getOrDefault(0)
                .takeIf { it != 0 }
        } ?: fallback

    // ------------------------------------------------------------------
    // 设置页 Fragment（126.07=J0.j / 126.03.24=I0.j）
    // 锚点：pref_category_one 与 xunlei_usage_permission 只同时出现在这一个类
    // ------------------------------------------------------------------
    fun settingsFragment(cl: ClassLoader): Class<*>? = cached("settingsFragment") {
        classOf(
            ClassMatcher.create().usingEqStrings(listOf("pref_category_one", "xunlei_usage_permission")),
            cl, listOf("J0.j", "I0.j"),
            label = "settingsFragment",
        )
    }

    /** onCreatePreferences(Bundle, String)：126.07 名为 `T`、126.03.24 名为 `L`，按签名找 */
    fun onCreatePreferences(cls: Class<*>): Method? = bySignature(
        cls, 2, Void.TYPE, Bundle::class.java,
    ).firstOrNull { it.parameterTypes[1] == String::class.java }

    /**
     * 设置页装配方法：**只**用「体内同时出现 pref_info_flow 与 pref_category_one 的 private 无参 void」定位。
     *
     * 绝不用方法名兜底：本版本 J0.j 里的 `z1()` 属于模块设置页 J0.m、`p1()` 是跳转模块设置页的点击方法，
     * 按名字取会挂错目标（现象：点「模块设置」才出现引擎选择等条目）。
     */
    fun settingsSetupMethod(cls: Class<*>, cl: ClassLoader): Method? = cached("settingsSetup:${cls.name}") {
        val data = runCatching { bridge?.getClassData(cls) }.getOrNull()
        methodsIn(
            data,
            MethodMatcher.create().paramCount(0).returnType("void").modifiers(Modifier.PRIVATE)
                .usingStrings(listOf("pref_info_flow", "pref_category_one")),
            cl, "settingsSetup",
        ).firstOrNull()
    }

    /** 生命周期方法名两版本都不混淆（onResume / onStart） */
    fun lifecycle(cls: Class<*>, name: String): Method? = cls.declaredMethods.firstOrNull {
        it.name == name && it.parameterTypes.isEmpty()
    }?.apply { isAccessible = true }

    /** 从信息流 Activity 实际创建的设置页定位 Fragment，旧版再按偏好键查找。 */
    fun moduleSettingsFragment(cl: ClassLoader): Class<*>? = cached("moduleSettingsFragment") {
        val page = runCatching {
            val activity = bridge?.getClassData("$UI_PKG.activity.InfoFlowSettingActivity")
            val create = activity?.methods?.firstOrNull { it.name == "onCreate" }
            create?.invokes?.filter { it.name == "<init>" }
                ?.mapNotNull { load(it.declaredClassName, cl) }
                ?.singleOrNull { onCreatePreferences(it) != null }
        }.onFailure { Trace.log("infoflow fragment lookup FAIL: $it") }.getOrNull()
        page ?: classOf(
            ClassMatcher.create().usingEqStrings(
                listOf("pref_info_flow_show", "pref_info_flow_only_wifi_load", "pref_rank_show"),
            ),
            cl, listOf("J0.m", "I0.m", "N0.m"),
            label = "moduleSettingsFragment",
        )
    }

    // ------------------------------------------------------------------
    // 信息流配置单例（126.07=T0.D / 126.03.24=S0.D）
    // 锚点：info_flow_show / key_rank_show / info_flow_only_load_wifi_new / Banner_show
    // 这四个存储 key 只在该类内部读写
    // ------------------------------------------------------------------
    fun prefs(cl: ClassLoader): Class<*>? = cached("prefs") {
        classOf(
            ClassMatcher.create().usingEqStrings(
                listOf("info_flow_show", "key_rank_show", "info_flow_only_load_wifi_new", "Banner_show"),
            ),
            cl, listOf("T0.D", "S0.D", "W0.D"),
            label = "prefs",
        )
    }

    /** 单例访问器（126.07=p() / 126.03.24=r()）：static 无参返回自身类型 */
    fun prefsSingleton(cls: Class<*>): Method? = cls.declaredMethods.firstOrNull {
        Modifier.isStatic(it.modifiers) && it.parameterTypes.isEmpty() && it.returnType == cls
    }?.apply { isAccessible = true }

    /** 只取信息流原页在配置单例中成对读写的布尔键。一个开关可以对应多个存储键。 */
    fun infoFlowSwitchKeys(cls: Class<*>, cl: ClassLoader): Set<String> {
        val page = moduleSettingsFragment(cl) ?: return emptySet()
        val data = bridge?.getClassData(page) ?: return emptySet()
        val calls = data.methods.flatMap { it.invokes }
            .filter { it.declaredClassName == cls.name && !Modifier.isStatic(it.modifiers) }
        val reads = calls.filter { it.descriptor.endsWith("()Z") }.flatMap { it.usingStrings }
        val writes = calls.filter { it.descriptor.endsWith("(Z)V") }.flatMap { it.usingStrings }
        return reads.intersect(writes.toSet())
    }

    /** 同一键可能有多处读取，按完整键名找到所有读写入口。 */
    fun infoFlowSwitches(cls: Class<*>, key: String, cl: ClassLoader): Pair<List<Method>, List<Method>> {
        val data = runCatching { bridge?.getClassData(cls) }.getOrNull()
        val all = methodsIn(data, MethodMatcher.create().usingEqStrings(key), cl, "switch:$key")
            .ifEmpty { fallbackSwitchMethods(cls, key) }
        val getters = all.filter {
            !Modifier.isStatic(it.modifiers) && it.parameterTypes.isEmpty() &&
                it.returnType == Boolean::class.javaPrimitiveType
        }
        val setters = all.filter {
            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                it.parameterTypes.singleOrNull() == Boolean::class.javaPrimitiveType
        }
        return getters to setters
    }

    /** DexKit 不可用时，按两个已验证版本的方法名兜底 */
    private fun fallbackSwitchMethods(cls: Class<*>, key: String): List<Method> {
        val names = when (key) {
            "info_flow_show" -> listOf("F", "e", "V", "I", "b0")
            "key_rank_show" -> listOf("E", "d0", "H", "j0")
            "info_flow_only_load_wifi_new" -> listOf("D", "c0", "F", "i0")
            "Banner_show" -> listOf("G", "i0", "J", "o0")
            else -> emptyList()
        }
        return cls.declaredMethods.filter { it.name in names }.onEach { it.isAccessible = true }
    }

    /** 下载目录 getter（126.07=T0/D.n() / 126.03.24=S0/D.o()）：体内读 `download_path` */
    fun prefsDownloadDir(cls: Class<*>, cl: ClassLoader): Method? = cached("prefsDownloadDir") {
        val data = runCatching { bridge?.getClassData(cls) }.getOrNull()
        methodsIn(
            data,
            MethodMatcher.create().paramCount(0).returnType("java.lang.String").usingEqStrings("download_path"),
            cl,
        ).firstOrNull() ?: cls.declaredMethods.firstOrNull {
            it.parameterTypes.isEmpty() && it.returnType == String::class.java && it.name in listOf("n", "o")
        }?.apply { isAccessible = true }
    }

    /**
     * 宿主"把 download_path 覆写回默认值"的方法：
     * 126.07=`O0/a.f(SharedPreferences)` / 126.03.24=`N0/b.h(SharedPreferences)`。
     * 两版方法体都含 mkdirs + `putString("download_path", 默认常量)` + apply，且都是 private void(SharedPreferences)。
     * 这个方法在列表初始化时无条件调用，是"自定义下载目录重启后复原"的根因。
     * 命中后由调用方在配置了自定义目录时 no-op。
     */
    fun downloadPathResetMethod(cl: ClassLoader): Method? = cached("downloadPathReset") {
        methods(
            MethodMatcher.create().paramCount(1).addParamType("android.content.SharedPreferences")
                .returnType("void").modifiers(Modifier.PRIVATE)
                .usingEqStrings("download_path")
                .addInvoke("Ljava/io/File;->mkdirs()Z"),
            cl, label = "downloadPathReset",
        ).firstOrNull()
    }

    /** 新建下载后，宿主会把默认目录通过 putString("download_path", ...) + commit 写回。 */
    fun downloadPathDefaultSetter(cl: ClassLoader): Method? = cached("downloadPathDefaultSetter") {
        val cls = prefs(cl) ?: return@cached null
        val data = runCatching { bridge?.getClassData(cls) }.getOrNull()
        methodsIn(
            data,
            MethodMatcher.create().paramCount(0).returnType("void").modifiers(Modifier.PUBLIC)
                .usingEqStrings("download_path")
                .addInvoke("Landroid/content/SharedPreferences\$Editor;->putString(Ljava/lang/String;Ljava/lang/String;)Landroid/content/SharedPreferences\$Editor;")
                .addInvoke("Landroid/content/SharedPreferences\$Editor;->commit()Z"),
            cl, label = "downloadPathDefaultSetter",
        ).singleOrNull()?.let { return@cached it }

        val name = when (cls.name) {
            "T0.D", "S0.D" -> "S"
            "W0.D" -> "b0" // 126.03.24.806007 standalone
            else -> return@cached null
        }
        bySignature(cls, 0, Void.TYPE).singleOrNull { it.name == name && Modifier.isPublic(it.modifiers) }
    }

    /** 底栏/双页框架开关（D0/c.i()，两版本类名方法名都未混淆） */
    fun bottomBarGate(cl: ClassLoader): Method? = cached("bottomBarGate") {
        val cls = classOf(ClassMatcher.create().usingEqStrings(listOf("DMSUI_vip")), cl, listOf("D0.c"), label = "bottomBarGate")
            ?: return@cached null
        cls.declaredMethods.firstOrNull {
            Modifier.isStatic(it.modifiers) && it.parameterTypes.isEmpty() &&
                it.returnType == Boolean::class.javaPrimitiveType && it.name == "i"
        }?.apply { isAccessible = true }
    }

    // ------------------------------------------------------------------
    // 主页控制器（126.07=J0.h / 126.03.24=I0.h）
    // 锚点：字符串 tab_index + 声明了 void(miuix.ActionBar) 方法
    // ------------------------------------------------------------------
    fun homeController(cl: ClassLoader): Class<*>? = cached("homeController") {
        classOf(
            ClassMatcher.create()
                .usingStrings("tab_index")
                .addMethod(
                    MethodMatcher.create().paramCount(1)
                        .addParamType("miuix.appcompat.app.ActionBar").returnType("void"),
                ),
            cl, listOf("J0.h", "I0.h"),
            label = "homeController",
        )
    }

    /** ActionBar 装配方法（126.07=e0 / 126.03.24=V）：类内唯一 */
    fun homeActionBarMethod(host: Class<*>): Method? =
        host.declaredMethods.singleOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0].name == "miuix.appcompat.app.ActionBar"
        }?.apply { isAccessible = true }

    /** 切页方法（126.07=i0(I) / 126.03.24=Y(I)）：private void(int) 且体内调 setTitle(I) */
    fun homeTabSelectMethod(host: Class<*>): Method? = cached("homeTabSelect:${host.name}") {
        val data = runCatching { bridge?.getClassData(host) }.getOrNull()
        val byInvoke = methodsIn(
            data,
            MethodMatcher.create().paramCount(1).addParamType("int").returnType("void")
                .modifiers(Modifier.PRIVATE)
                .addInvoke("Landroidx/appcompat/app/a;->setTitle(I)V"),
            host.classLoader ?: ClassLoader.getSystemClassLoader(), "homeTabSelect",
        ).firstOrNull()
        if (byInvoke != null) return@cached byInvoke
        // 调用类随版本变（不同的 ActionBar 实现）时，退化为「类内唯一的 private void(int)」，
        // 且该方法体内确实写了标题相关资源（避免误命中其它分页逻辑）。
        val candidates = host.declaredMethods.filter {
            Modifier.isPrivate(it.modifiers) && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType && it.returnType == Void.TYPE
        }.onEach { it.isAccessible = true }
        candidates.takeIf { it.size == 1 }?.first()?.also {
            Trace.log("homeTabSelect: 退化为类内唯一 private void(int) = ${it.name}")
        }
    }

    /** 当前页号字段：控制器内唯一的 int 实例字段（两版本都是 j） */
    fun homePageField(host: Class<*>): Field? = host.declaredFields.singleOrNull {
        !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
    }?.apply { isAccessible = true }

    /** 按类型取类内唯一字段（ActionBar：126.07=l / 126.03.24=m；迅雷图标 ImageView：n / o） */
    fun fieldByType(cls: Class<*>, typeName: String): Field? =
        cls.declaredFields.singleOrNull { it.type.name == typeName }?.apply { isAccessible = true }

    /** ViewPager 适配器（126.07=J0/h$b / 126.03.24=I0/h$b）：控制器内类型为自身内部类的字段 */
    fun homePagerAdapter(host: Class<*>): Class<*>? {
        val fields = host.declaredFields.map { it.type }
        // 优先「控制器内部类」，其次放宽到任意具备 e(int, Fragment) 的字段类型
        return fields.firstOrNull { it.name.startsWith("${host.name}$") && it.declaredMethods.any { m -> isFragmentAt(m) } }
            ?: fields.firstOrNull { it.declaredMethods.any { m -> isFragmentAt(m) } }
                ?.also { Trace.log("pager adapter: 非内部类兜底命中 ${it.name}") }
    }

    private fun isFragmentAt(m: Method): Boolean = m.parameterTypes.size == 2 &&
        m.parameterTypes[0] == Int::class.javaPrimitiveType &&
        m.parameterTypes[1].name == "androidx.fragment.app.Fragment"

    /** 适配器插入方法（两版本都是 e(int, Fragment)） */
    fun adapterInsertMethod(adapter: Class<*>): Method? =
        adapter.declaredMethods.firstOrNull { isFragmentAt(it) }?.apply { isAccessible = true }

    /** 适配器片段列表访问器（synthetic static d(adapter) -> List） */
    fun adapterList(adapter: Class<*>): Method? = adapter.declaredMethods.firstOrNull {
        Modifier.isStatic(it.modifiers) && it.parameterTypes.size == 1 &&
            it.parameterTypes[0] == adapter && List::class.java.isAssignableFrom(it.returnType)
    }?.apply { isAccessible = true }

    /**
     * 适配器实例里保存 Fragment 的 List 字段（synthetic 访问器被 R8 内联掉时的兜底）。
     * FragmentStatePagerAdapter 用 `mFragments`（List<Fragment>），FragmentPagerAdapter 用 `mFragments`（FragmentManager）。
     */
    fun adapterListField(adapter: Class<*>): Field? = runCatching {
        hierarchy(adapter)
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull {
                List::class.java.isAssignableFrom(it.type) &&
                    (it.genericType?.typeName?.contains("Fragment") == true || it.name.contains("ragment"))
            }?.apply { isAccessible = true }
    }.getOrNull()

    /** 热榜页 Fragment（126.07=J0/s / 126.03.24=I0/q）：锚点 RankFragment + 榜单埋点前缀 */
    fun rankFragment(cl: ClassLoader): Class<*>? = cached("rankFragment") {
        classOf(
            ClassMatcher.create().usingEqStrings(listOf("RankFragment", "DownloadManager_detail_RankList_")),
            cl, listOf("J0.s", "I0.q"),
            label = "rankFragment",
        )
    }

    // ------------------------------------------------------------------
    // 首页混合列表 Fragment（126.07=J0.q / 126.03.24=I0.o）
    // 锚点：homepage_rank_url 与 DownloadManager_detail_Banner_ 只同时出现在这一个类
    // ------------------------------------------------------------------
    fun homeListFragment(cl: ClassLoader): Class<*>? = cached("homeListFragment") {
        classOf(
            ClassMatcher.create().usingEqStrings(listOf("homepage_rank_url", "DownloadManager_detail_Banner_")),
            cl, listOf("J0.q", "I0.o"),
            label = "homeListFragment",
        )
    }

    /** 空态装配方法（126.07=J0(Z) / 126.03.24=D0(Z)）：体内调 SpringBackLayout.inflateEmptyState() */
    fun listEmptyStateMethod(list: Class<*>): Method? = cached("listEmptyState:${list.name}") {
        val data = runCatching { bridge?.getClassData(list) }.getOrNull()
        methodsIn(
            data,
            MethodMatcher.create().paramCount(1).addParamType("boolean")
                .addInvoke("Lmiuix/springback/view/SpringBackLayout;->inflateEmptyState()V"),
            list.classLoader ?: ClassLoader.getSystemClassLoader(), "listEmptyState",
        ).firstOrNull()
    }

    /** 空态视图里的「下载热榜」按钮字段（126.07=H / 126.03.24=J，各自唯一的 TextView 字段） */
    fun listButtonField(list: Class<*>): Field? = list.declaredFields.singleOrNull {
        it.type == android.widget.TextView::class.java
    }?.apply { isAccessible = true }

    /**
     * 列表提交入口（126.07=r0.1/b.g0、i0.1/c.g0 / 126.03.24=r0/b.X、i0/c.X）：
     * 7 参数 = (列表回调宿主, 下载中卡片, 已下载卡片, 推荐, w0/a, 推荐, VideoEntranceRespose)。
     * 宿主自己实现的回调接口名混淆，但 `VideoEntranceRespose` 与参数形状稳定。
     */
    fun listSubmitMethods(cl: ClassLoader): List<Method> = cached("listSubmitMethods") {
        // 只按「7 参数 + 返回 void」交给 DexKit 搜，参数类型用反射校验。
        // 不能用 paramTypes(listOf(null, ...))：DexKit 的 paramTypes 不接受 null 占位，
        // 传进去会 0 命中（这是「列表提交入口 0 个」的直接原因）。
        val model = taskModel(cl)
        val candidates = methods(
            MethodMatcher.create().paramCount(7).returnType("void"),
            cl, label = "listSubmit",
        )
        android.util.Log.i("DLM-Split", "listSubmit dexkit candidates=${candidates.size}")
        val hits = candidates.filter { m ->
            val p = m.parameterTypes
            // 反编译实测：g0(n, List<K0.b>, List<K0.b>, List<AdAppInfo>, C0714a, List<AdAppInfo>, VideoEntranceRespose)
            // 末参是视频 DTO，不是任务卡模型；任务卡模型是第 2/3 参的元素类型
            p[1] == List::class.java && p[2] == List::class.java && p[6].name == VIDEO_DTO
        }
        android.util.Log.i(
            "DLM-Split",
            "listSubmit candidates=${candidates.map { "${it.declaringClass.name}.${it.name}" }} hits=${hits.map { "${it.declaringClass.name}.${it.name}" }}",
        )
        hits
    } ?: emptyList()

    // ------------------------------------------------------------------
    // 下载任务模型（126.07=K0.b / 126.03.24=J0.a）
    // 锚点：错误码常量 111085 + 展示拼接 " | " + 实现 Parcelable
    // ------------------------------------------------------------------
    fun taskModel(cl: ClassLoader): Class<*>? = cached("taskModel") {
        classOf(
            ClassMatcher.create()
                .usingEqStrings(listOf("\\b111085\\b", " | "))
                .addInterface("android.os.Parcelable"),
            cl, listOf("K0.b", "J0.a"),
            label = "taskModel",
        )?.takeIf { looksLikeTaskModel(it) }
    }

    /** 结构校验：a=卡片类型(I) b=任务号(J) c=标题 g=mimeType i=落盘路径 o=URL */
    private fun looksLikeTaskModel(cls: Class<*>): Boolean {
        val ok = runCatching {
            cls.getDeclaredField("a").type == Int::class.javaPrimitiveType &&
                cls.getDeclaredField("b").type == Long::class.javaPrimitiveType &&
                cls.getDeclaredField("c").type == String::class.java &&
                cls.getDeclaredField("g").type == String::class.java &&
                cls.getDeclaredField("i").type == String::class.java &&
                cls.getDeclaredField("o").type == String::class.java
        }.getOrDefault(false)
        if (!ok) Trace.log("task model rejected: ${cls.name}")
        return ok
    }

    /**
     * 模型字段名两版本完全一致：a=卡片类型(I) b=任务号(J) c=标题 g=mimeType i=落盘路径 o=URL。
     * 只有类型不符时才算解析失败。
     */
    fun modelField(model: Class<*>, name: String, type: Class<*>?): Field? =
        runCatching { model.getDeclaredField(name) }.getOrNull()
            ?.takeIf { it.type == type }?.apply { isAccessible = true }

    /** 展示名计算（126.07=K0.b.g() / 126.03.24=J0.a.g()）：类内唯一的 protected 无参 void */
    fun taskDisplayNameMethod(model: Class<*>): Method? = model.declaredMethods.singleOrNull {
        Modifier.isProtected(it.modifiers) && it.parameterTypes.isEmpty() && it.returnType == Void.TYPE
    }?.apply { isAccessible = true }

    // ------------------------------------------------------------------
    // Cursor → 本地文件名
    // 126.07：T0.1/l.k(Context,Cursor) + F0/p.d(Cursor)；126.03.24：只有 S0/l.l(Context,Cursor)
    // ------------------------------------------------------------------
    fun cursorNameMethods(cl: ClassLoader): List<Method> = cached("cursorNameMethods") {
        val statics = methods(
            MethodMatcher.create()
                .declaredClass(ClassMatcher.create().usingStrings(listOf("local_uri")))
                .paramCount(2).returnType("java.lang.String").modifiers(Modifier.PUBLIC or Modifier.STATIC)
                .addParamType("android.content.Context").addParamType("android.database.Cursor"),
            cl, label = "cursorName.static",
        )
        val privates = methods(
            MethodMatcher.create()
                .declaredClass(ClassMatcher.create().usingEqStrings(listOf("local_filename", "local_uri")))
                .paramCount(1).returnType("java.lang.String").modifiers(Modifier.PRIVATE)
                .addParamType("android.database.Cursor"),
            cl, label = "cursorName.private",
        )
        val hits = (statics + privates)
            .distinctBy { Triple(it.declaringClass.name, it.name, it.parameterTypes.toList()) }
        if (hits.isEmpty()) Trace.log("cursorName: 0 hits") else Trace.log("cursorName: ${hits.map { "${it.declaringClass.name}.${it.name}" }}")
        hits
    } ?: emptyList()

    // ------------------------------------------------------------------
    // 文件打开入口（126.07=T0/r.u(Context,K0.b)Z / 126.03.24=S0/r.z(Context,J0.a)Z）
    // 锚点：public static boolean(Context, 任务模型) 且体内用常量 ".apk"
    // ------------------------------------------------------------------
    fun apkOpenMethod(cl: ClassLoader, model: Class<*>): Method? = cached("apkOpenMethod") {
        methods(
            MethodMatcher.create().paramCount(2).returnType("boolean")
                .modifiers(Modifier.PUBLIC or Modifier.STATIC)
                .addParamType("android.content.Context").addParamType(model)
                .usingEqStrings(".apk")
                .addInvoke("Landroid/content/pm/PackageManager;->getPackageArchiveInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;"),
            cl, label = "apkOpen",
        ).singleOrNull() ?: sequenceOf("T0.r" to "u", "S0.r" to "z").mapNotNull { (owner, name) ->
            runCatching { load(owner, cl)?.getDeclaredMethod(name, Context::class.java, model) }.getOrNull()
        }.firstOrNull { Modifier.isStatic(it.modifiers) && it.returnType == Boolean::class.javaPrimitiveType }
    }

    /** 任务详情 Activity 里绑定模型的 void 方法（126.07=C(K0.b) / 126.03.24=F(J0.a)） */
    fun detailBindMethods(act: Class<*>, model: Class<*>): List<Method> =
        act.declaredMethods.filter {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == model && it.returnType == Void.TYPE
        }.onEach { it.isAccessible = true }

    /**
     * 迅雷加速标题所在的宿主 delegate 类（126.03.24：`DownloadListDelegate`，126.07 没有该类）。
     * 锚点：类里独有的日志串 `needShowXlTip `。
     */
    fun xunleiTitleDelegate(cl: ClassLoader): Class<*>? = cached("xunleiTitleDelegate") {
        val byDex = classData(ClassMatcher.create().usingStrings("needShowXlTip "), "xunleiText")
            ?.let { data -> runCatching { data.getInstance(cl) }.getOrNull() }
        (byDex ?: load("$UI_PKG.DownloadListDelegate", cl))
            ?.takeIf { it.declaredFields.count { f -> f.type.name == "android.widget.TextView" } == 1 }
            ?.also { Trace.log("xunlei title delegate: ${it.name}") }
    }

    /** delegate 里唯一的 TextView 字段（即「迅雷下载加速中」文本，126.03.24 = a） */
    fun xunleiTitleField(cls: Class<*>): Field? = cls.declaredFields
        .singleOrNull { it.type.name == "android.widget.TextView" }?.apply { isAccessible = true }

    /**
     * delegate 内会改视图可见性的方法（126.03.24：`j(Context,Window)` 创建、`l(Z,d)` 动画显示、
     * `z(I)` = setTitleVisibility）。锚点只用未混淆的 `View.setVisibility(I)`，
     * 因此换版本也只需要类名解析对上即可。
     */
    fun xunleiVisibilityMethods(cl: ClassLoader, delegate: Class<*>): List<Method> =
        cached("xunleiVisibility:${delegate.name}") {
            val data = runCatching { bridge?.getClassData(delegate) }.getOrNull()
            methodsIn(
                data,
                MethodMatcher.create().returnType("void")
                    .addInvoke("Landroid/view/View;->setVisibility(I)V"),
                cl, "xunleiVisibility",
            ).ifEmpty {
                // DexKit 不可用时退回 Java 反射：只挂钩能拿到 TextView 字段的方法不现实，
                // 这里退化为「类内所有无参/单 int 参 void 方法」里名字带 Visibility 的（宿主原名保留）。
                delegate.declaredMethods.filter {
                    it.returnType == Void.TYPE && it.name.contains("Visibility", true)
                }.onEach { it.isAccessible = true }
            }
        } ?: emptyList()

    // ------------------------------------------------------------------
    // 首页卡片 ViewHolder
    // ------------------------------------------------------------------
    /** 空态卡「下载热榜」按钮可见性判定（viewholder.k.k()Z，两版本方法名未变） */
    fun rankButtonMethods(cl: ClassLoader): List<Method> = cached("rankButtonMethods") {
        methods(
            MethodMatcher.create().paramCount(0).returnType("boolean").modifiers(Modifier.PRIVATE).name("k"),
            cl, listOf(VIEWHOLDER_PKG), label = "rankButton",
        ).filter { it.declaringClass.name.startsWith("$VIEWHOLDER_PKG.") }
    } ?: emptyList()

    /**
 * 「查看更多」合并卡片绑定方法（126.07=viewholder.e.c(p,I,K0.b) / 126.03.24=e.c(m,I,J0.a)）。
 * 两版宿主里 viewholder 包内有 9 个类都声明 `c(同包 holder, int, 模型)`，无法只靠签名定位；
 * 所以返回**全部**这类绑定方法，由调用方逐个挂钩 —— 卡里没有 more_button 时 findViewById 返回 null，
 * 挂钩自然无副作用。这样不依赖「哪个 holder 是合并卡」这个会随版本变的事实。
 */
    fun combinedCardBindMethods(cl: ClassLoader, model: Class<*>): List<Method> = cached("combinedCardBindMethods") {
        val data = runCatching {
            bridge?.findClass(
                FindClass.create().searchPackages(listOf(VIEWHOLDER_PKG)).matcher(
                    ClassMatcher.create().addMethod(
                        MethodMatcher.create().paramCount(3).returnType("void")
                            .paramTypes(listOf(null, "int", model.name)),
                    ),
                ),
            )?.mapNotNull { runCatching { it.getInstance(cl) }.getOrNull() } ?: emptyList()
        }.onFailure { Trace.log("dexkit findClass FAIL (combinedCard): $it") }.getOrDefault(emptyList())

        (data + listOfNotNull(runCatching { Class.forName("$VIEWHOLDER_PKG.e", false, cl) }.getOrNull()))
            .distinct()
            .flatMap { holder -> declaredCardBinds(holder, model) }
            .distinctBy { "${it.declaringClass.name}#${it.name}#${it.parameterTypes.joinToString()}" }
            .also { Trace.log("combinedCard bind: ${it.map { m -> "${m.declaringClass.simpleName}.${m.name}" }}") }
    } ?: emptyList()

    private fun declaredCardBinds(holder: Class<*>, model: Class<*>): List<Method> =
        holder.declaredMethods.filter {
            it.parameterTypes.size == 3 && it.returnType == Void.TYPE &&
                it.parameterTypes[0].name.startsWith("$VIEWHOLDER_PKG.") &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                it.parameterTypes[2] == model
        }.onEach { it.isAccessible = true }

    // ------------------------------------------------------------------
    // androidx.preference / miuix.preference 控件（宿主里方法名被混淆）
    // ------------------------------------------------------------------
    /**
     * findPreference(CharSequence)：126.07=`h.o` / 126.03.24=`h.l`。
     * `androidx.preference.h` 类名两版本都不混淆，按签名反射即可（DexKit 只作兜底）。
     */
    fun findPreferenceMethod(cl: ClassLoader): Method? = cached("findPreferenceMethod") {
        load(PREF_FRAGMENT, cl)?.let {
            bySignature(it, 1, Class.forName("androidx.preference.Preference", false, cl), CharSequence::class.java)
                .firstOrNull()
        } ?: methods(
            MethodMatcher.create().paramCount(1).returnType("androidx.preference.Preference")
                .addParamType("java.lang.CharSequence"),
            cl, listOf("androidx.preference"), label = "findPreference",
        ).firstOrNull { it.declaringClass.name == PREF_FRAGMENT }
    }

    /** PreferenceViewHolder（两版本都是 `androidx.preference.m`） */
    fun preferenceViewHolderClass(cl: ClassLoader): Class<*> =
        Class.forName(PREF_VIEWHOLDER, false, cl)

    /** Preference 类（未混淆） */
    fun preferenceClass(cl: ClassLoader): Class<*> = Class.forName("androidx.preference.Preference", false, cl)

    /** OnPreferenceClickListener 接口（方法名 126.07=`j` / 126.03.24=`i`，按签名派发） */
    fun clickListenerClass(cl: ClassLoader): Class<*> =
        Class.forName("androidx.preference.Preference\$e", false, cl)

    /** OnPreferenceChangeListener 接口（两版本都是 `Preference$d.c`） */
    fun changeListenerClass(cl: ClassLoader): Class<*> =
        Class.forName("androidx.preference.Preference\$d", false, cl)

    /**
     * 宿主下拉偏好控件的 entries / values 两个 setter：
     * 126.07 `p([CharSequence)` / `q([CharSequence)`，126.03.24 `q(...)` / `r(...)`。
     * 控件是 `xunleix.preference.DropDownPreference`（继承 `miuix.preference.DropDownPreference`），
     * setter 声明在父类上，所以沿继承链找声明类。
     * DexKit 按「写 entries 字段 f」「写 values 字段 g」区分；DexKit 不可用时
     * 退化为「两个 [CharSequence) 重载按声明顺序」（两版本实测顺序即 entries→values）。
     */
    fun dropdownSetters(cls: Class<*>): Pair<Method?, Method?> = cached("dropdownSetters:${cls.name}") {
        val cl = cls.classLoader ?: return@cached Pair(null, null)
        val arrayType = Array<CharSequence>::class.java
        val owner = hierarchy(cls).firstOrNull { owner ->
            owner.declaredMethods.count {
                it.parameterTypes.size == 1 && it.parameterTypes[0] == arrayType && it.returnType == Void.TYPE
            } >= 2
        } ?: return@cached Pair(null, null)
        val candidates = owner.declaredMethods.filter {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == arrayType && it.returnType == Void.TYPE
        }.onEach { it.isAccessible = true }
        val data = runCatching { bridge?.getClassData(owner) }.getOrNull()
        val entries = methodsIn(
            data, MethodMatcher.create().paramCount(1)
                .addParamType(arrayType).returnType("void")
                .addUsingField("Lmiuix/preference/DropDownPreference;->f:[Ljava/lang/CharSequence;"),
            cl, "dropdown.entries",
        ).firstOrNull { candidates.contains(it) }
        val values = methodsIn(
            data, MethodMatcher.create().paramCount(1)
                .addParamType(arrayType).returnType("void")
                .addUsingField("Lmiuix/preference/DropDownPreference;->g:[Ljava/lang/CharSequence;"),
            cl, "dropdown.values",
        ).firstOrNull { candidates.contains(it) && it != entries }
        if (entries != null && values != null) return@cached entries to values
        candidates.sortedBy { it.name }.let { it[0] to it[1] }
    } ?: (null to null)

    /** 当前选中值 setter（126.07 `r(String)` / 126.03.24 `s(String)`） */
    fun dropdownValueSetter(cls: Class<*>): Method? = hierarchy(cls).firstNotNullOfOrNull { owner ->
        owner.declaredMethods.singleOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java &&
                it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers)
        }?.apply { isAccessible = true }
    }

    /** 当前选中值字段（两版本都是 `c:Ljava/lang/String;`） */
    fun dropdownValueField(cls: Class<*>): Field? = hierarchy(cls).firstNotNullOfOrNull { owner ->
        owner.declaredFields.firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.type == String::class.java
        }?.apply { isAccessible = true }
    }

    /** PreferenceGroup 加/减条目：`void(Preference)` 添加、`boolean(Preference)` 移除（名随版本漂移） */
    fun preferenceGroupAdd(group: Class<*>): Method? = cached("prefGroupAdd:${group.name}") {
        hierarchy(group).firstNotNullOfOrNull { owner ->
            owner.declaredMethods.singleOrNull {
                it.parameterTypes.size == 1 && it.parameterTypes[0] == preferenceClassOrNull(owner) &&
                    it.returnType == Void.TYPE
            }?.apply { isAccessible = true }
        }
    }

    /**
     * PreferenceGroup 的「boolean(Preference)」全部候选。
     * 注意 `addPreference` 与 `removePreference` 签名的 JVM 描述符完全一致（都返回 boolean），
     * 用 `singleOrNull` 会同时命中两个 → 返回 null，导致旧条目永远移不掉。
     * 调用方须逐个尝试并按实际效果（条目是否离开 group）判定。
     */
    fun preferenceGroupRemovers(group: Class<*>): List<Method> = cached("prefGroupRemove:${group.name}") {
        val prefCls = preferenceClassOrNull(group)
        hierarchy(group).firstNotNullOfOrNull { owner ->
            owner.declaredMethods.filter {
                it.parameterTypes.size == 1 && it.parameterTypes[0] == prefCls &&
                    it.returnType == Boolean::class.javaPrimitiveType
            }.takeIf { it.isNotEmpty() }?.onEach { it.isAccessible = true }
        }
    } ?: emptyList()

    private fun preferenceClassOrNull(owner: Class<*>): Class<*>? =
        runCatching { Class.forName("androidx.preference.Preference", false, owner.classLoader) }.getOrNull()

    /** 继承链（含自身），到 Object 为止 */
    private fun hierarchy(cls: Class<*>): Sequence<Class<*>> = generateSequence(cls) { it.superclass }
}