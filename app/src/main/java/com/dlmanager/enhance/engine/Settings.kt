package com.dlmanager.enhance.engine

import android.app.Application
import android.content.ContentProvider
import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.AtomicFile
import com.dlmanager.enhance.xposed.ModuleRuntime
import com.dlmanager.enhance.xposed.Trace
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.util.Properties

/**
 * 引擎配置。
 *
 * 值按 aria2 选项名存（`max-concurrent-downloads`、`split`、`seed-ratio`…），
 * 所以 [Options] 里的整张表都能直接读写，新增选项不需要改存储代码。
 *
 * 进程模型与原来一致：配置只落在下载服务（provider 进程）私有目录，
 * UI 进程通过 DownloadProvider 的 `call` 跨进程读写并校验调用 UID。
 */
object Settings {
    private const val METHOD = "com.dlmanager.enhance.engine.settings.v1"
    private const val OP_READ = "read"
    private const val OP_UPDATE = "update"
    private const val OP_PARTS = "parts"
    private const val OP_STATS = "stats"
    private const val OP_STORE_BOOTSTRAP = "store_ed2k_bootstrap"
    private val URI = Uri.parse("content://downloads")
    private val lock = Any()

    @Volatile
    private var providerProcess = false

    /** 内存快照：选项名 → 原始字符串值 */
    class Values(private val map: MutableMap<String, String> = LinkedHashMap()) {
        operator fun get(name: String): String = map[name] ?: Options.get(name)?.default.orEmpty()
        operator fun set(name: String, value: String) {
            map[name] = value
        }

        fun has(name: String): Boolean = map.containsKey(name)

        fun bool(name: String): Boolean = get(name).toBooleanStrictOrNull()
            ?: (Options.get(name)?.default?.toBooleanStrictOrNull() ?: false)

        fun int(name: String): Int {
            val option = Options.get(name)
            val raw = get(name)
            val value = raw.toIntOrNull() ?: raw.toDoubleOrNull()?.toInt()
                ?: option?.default?.toIntOrNull() ?: 0
            return option?.let { value.coerceIn(it.min.toInt(), it.max.toInt()) } ?: value
        }

        /** aria2 的速度/大小型选项：支持 512K / 8M / 1024 这类写法 */
        fun bytes(name: String): Long = parseSize(get(name)).let { value ->
            val option = Options.get(name)
            if (option == null || option.max <= 0) value else value.coerceIn(option.min, option.max)
        }

        fun copy(): Values = Values(LinkedHashMap(map))

        fun asMap(): Map<String, String> = map.toMap()

        /** 引擎开关（模块私有选项，不在 aria2 表内） */
        var enabled: Boolean
            get() = get(KEY_ENABLED).toBooleanStrictOrNull() ?: true
            set(value) { map[KEY_ENABLED] = value.toString() }

        /** 「下载中 / 已下载」双页分离（模块通用设置） */
        var splitPages: Boolean
            get() = get(KEY_SPLIT_PAGES).toBooleanStrictOrNull() ?: true
            set(value) { map[KEY_SPLIT_PAGES] = value.toString() }

        /** 文件名在下载列表中的最大显示行数（1–5，默认三行） */
        val multilineTaskTitleLines: Int
            get() = get(KEY_MULTILINE_TITLES).toIntOrNull()?.coerceIn(1, 5)
                ?: if (get(KEY_MULTILINE_TITLES).toBooleanStrictOrNull() == false) 1 else 3

        /** 是否屏蔽下载管理自带的版本更新提醒（默认屏蔽） */
        var blockUpdateReminder: Boolean
            get() = get(KEY_BLOCK_UPDATE).toBooleanStrictOrNull() ?: true
            set(value) { map[KEY_BLOCK_UPDATE] = value.toString() }

        var debugLog: Boolean
            get() = bool("debug-log")
            set(value) { map["debug-log"] = value.toString() }

        var downloadDir: String
            get() = get("dir")
            set(value) { map["dir"] = value }
    }

    /** 模块私有选项（不写进 aria2 参数表） */
    const val KEY_ENABLED = "engine-enabled"
    const val KEY_SPLIT_PAGES = "split-pages"
    const val KEY_MULTILINE_TITLES = "multiline-task-titles"
    const val KEY_BLOCK_UPDATE = "block-update-reminder"

    fun parseSize(raw: String?): Long {
        val text = raw?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return 0L
        val match = Regex("^([0-9]+(?:\\.[0-9]+)?)\\s*([KMG]?)I?B?$").find(text) ?: return 0L
        val number = match.groupValues[1].toDoubleOrNull() ?: return 0L
        val factor = when (match.groupValues[2]) {
            "K" -> 1024.0
            "M" -> 1024.0 * 1024
            "G" -> 1024.0 * 1024 * 1024
            else -> 1.0
        }
        return (number * factor).toLong()
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0 -> "0"
        bytes % (1024 * 1024) == 0L -> "${bytes / (1024 * 1024)}M"
        bytes % 1024 == 0L -> "${bytes / 1024}K"
        else -> bytes.toString()
    }

    private fun application(): Application? = runCatching {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication")
            .invoke(null) as? Application
    }.getOrNull()

    /** 在 provider 进程注册配置桥（须早于任何可能触发 Provider 启动的调用） */
    fun installProviderBridge(api: XposedInterface, cl: ClassLoader) {
        providerProcess = true
        val cls = Class.forName("com.android.providers.downloads.provider.DownloadProvider", false, cl)
        val method = cls.getDeclaredMethod("call", String::class.java, String::class.java, Bundle::class.java)
            .apply { isAccessible = true }
        Trace.log("settings bridge: hooked ${cls.name}.call")
        api.hook(method).intercept { chain ->
            if (chain.getArg(0) != METHOD) return@intercept chain.proceed()
            val provider = chain.getThisObject() as ContentProvider
            val context = requireNotNull(provider.context) { "DownloadProvider context unavailable" }
            val callingUid = Binder.getCallingUid()
            val uiUid = context.packageManager.getApplicationInfo(ModuleRuntime.UI_PKG, 0).uid
            if (callingUid != uiUid && callingUid != Process.myUid()) {
                throw SecurityException("Unauthorized engine settings caller")
            }
            val result = when (val op = chain.getArg(1) as? String) {
                OP_PARTS -> {
                    val id = (chain.getArg(2) as? Bundle)?.getLong("host_id", -1L) ?: -1L
                    Bridge.nativeStatus(id, pieces = true)?.let { TaskStats.parts(it, nativeConnectionCount(context)) }
                        ?: Engine.partSnapshot(context, id)
                }
                OP_STATS -> {
                    val id = (chain.getArg(2) as? Bundle)?.getLong("host_id", -1L) ?: -1L
                    Bridge.nativeStatus(id)?.let { TaskStats.snapshot(it, Bridge.nativePerServerLimit(id)) }
                        ?: TaskStats.snapshot(Engine.mappedTask(id) ?: -1L)
                }
                OP_STORE_BOOTSTRAP -> {
                    val extras = requireNotNull(chain.getArg(2) as? Bundle)
                    val key = requireNotNull(extras.getString("key"))
                    val bytes = requireNotNull(extras.getByteArray("data"))
                    Bundle().apply { putString("path", Ed2kBootstrap.store(context, key, bytes)) }
                }
                OP_READ -> synchronized(lock) {
                    mergeMirror(context)
                    toBundle(readPrivate(context))
                }
                OP_UPDATE -> {
                    val current = synchronized(lock) {
                        mergeMirror(context)
                        val changes = requireNotNull(chain.getArg(2) as? Bundle)
                        readPrivate(context).also {
                            applyChanges(it, changes)
                            writePrivate(context, it)
                        }
                    }
                    Engine.applySettings(current)
                    toBundle(current)
                }
                else -> throw IllegalArgumentException("Unknown engine settings operation: $op")
            }
            // 镜像一份到宿主偏好：UI 进程早期（provider 未启动）也能读到开关状态
            if (chain.getArg(1) == OP_UPDATE || chain.getArg(1) == OP_READ) {
                runCatching { mirrorToHostPrefs(context, result) }
            }
            result
        }
    }

    internal fun fetchEd2kBootstrap(context: Context, key: String, url: String): String {
        val data = Ed2kBootstrap.fetch(url)
        Ed2kBootstrap.validate(key, data)
        val result = try {
            context.contentResolver.call(URI, METHOD, OP_STORE_BOOTSTRAP, Bundle().apply {
                putString("key", key)
                putByteArray("data", data)
            })
        } catch (error: Exception) {
            if (error.message?.contains("Unknown engine settings operation") == true) {
                throw IllegalArgumentException("列表已下载，但下载服务仍在运行旧版模块，请结束下载服务进程后重新打开再试")
            }
            throw IllegalArgumentException("列表已下载，但写入下载服务失败，请结束下载服务进程后重新打开再试", error)
        }
        // LSPosed protective hooks may fall back to the host and return null on an old bridge.
        return requireNotNull(result?.getString("path")) {
            "列表已下载，但下载服务未返回保存路径，请结束下载服务进程后重新打开再试"
        }
    }

    private fun nativeConnectionCount(context: Context): Int = synchronized(lock) {
        val values = readPrivate(context)
        minOf(values.int("split"), values.int("max-connection-per-server"))
    }

    /** 把配置镜像进宿主自己的 SharedPreferences（UI/provider 同包，跨进程可见，读取无依赖） */
    private fun mirrorToHostPrefs(context: Context, bundle: Bundle) {
        val prefs = context.getSharedPreferences("dlm_engine_mirror", Context.MODE_PRIVATE)
        val editor = prefs.edit()
        for (key in bundle.keySet()) {
            val value = bundle.getString(key) ?: continue
            editor.putString(key, value)
        }
        editor.apply()
    }

    /**
     * 合并镜像：UI 进程在 provider 尚未启动时写下的值只会落到镜像里，
     * 首次真正读写配置时把它们补进私有文件（已存在的键以文件为准）。
     */
    private fun mergeMirror(context: Context) {
        val mirror = readMirror(context) ?: return
        val current = readPrivate(context)
        var changed = false
        for ((key, value) in mirror.asMap()) {
            if (!current.has(key)) {
                current[key] = value
                changed = true
            }
        }
        if (changed) {
            writePrivate(context, current)
            Trace.log("settings: merged ${mirror.asMap().size} mirrored keys")
        }
    }

    /** 镜像读取（无跨进程调用，供 UI 进程早期使用） */
    private fun readMirror(context: Context): Values? = runCatching {
        val prefs = context.getSharedPreferences("dlm_engine_mirror", Context.MODE_PRIVATE)
        val all = prefs.all
        if (all.isEmpty()) return null
        val map = LinkedHashMap<String, String>()
        for ((key, value) in all) if (value is String) map[key] = value
        Values(map)
    }.getOrNull()

    private fun file(context: Context) = AtomicFile(File(context.filesDir, "engine/settings.properties"))

    private fun readPrivate(context: Context): Values {
        val f = file(context)
        val p = Properties()
        try {
            f.openRead().use { p.load(it) }
        } catch (e: java.io.FileNotFoundException) {
            if (!f.baseFile.exists()) return Values()
            throw e
        }
        val map = LinkedHashMap<String, String>()
        for (key in p.stringPropertyNames()) {
            p.getProperty(key)?.let { map[key] = it }
        }
        return Values(map)
    }

    private fun writePrivate(context: Context, v: Values) {
        val f = file(context)
        val dir = requireNotNull(f.baseFile.parentFile)
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create engine settings directory" }
        val p = Properties().apply {
            for ((key, value) in v.asMap()) setProperty(key, value)
        }
        val stream = f.startWrite()
        try {
            p.store(stream, "DLManagerEnhance engine settings")
            f.finishWrite(stream)
        } catch (t: Throwable) {
            f.failWrite(stream)
            throw t
        }
    }

    private fun toBundle(v: Values) = Bundle().apply {
        for ((key, value) in v.asMap()) putString(key, value)
    }

    private fun applyChanges(v: Values, b: Bundle) {
        for (key in b.keySet()) {
            val value = b.getString(key) ?: continue
            v[key] = value
        }
    }

    private fun context(): Context = checkNotNull(application()) { "Host application not ready" }

    private fun providerContext(context: Context): Context =
        if (context.packageName == ModuleRuntime.PROVIDER_PKG) context
        else context.createPackageContext(ModuleRuntime.PROVIDER_PKG, 0)

    fun load(): Values {
        val ctx = runCatching { context() }.getOrNull()
        if (providerProcess) {
            val provider = ctx?.let { providerContext(it) } ?: return Values()
            return synchronized(lock) { readPrivate(provider) }
        }
        // UI 进程：先试跨进程桥；宿主 Application 未就绪或 provider 未启动时用镜像兜底
        val result = ctx?.let { c -> runCatching { c.contentResolver.call(URI, METHOD, OP_READ, null) }.getOrNull() }
        if (result != null) {
            val values = Values(LinkedHashMap())
            applyChanges(values, result)
            return values
        }
        ctx?.let { c -> readMirror(c)?.let { return it } }
        return Values()
    }

    /** 只发送变化字段，在服务端锁内合并，避免覆盖并发修改 */
    fun update(block: (Values) -> Unit): Values {
        val before = load()
        val after = before.copy().also(block)
        val old = before.asMap()
        val changes = Bundle()
        for ((key, value) in after.asMap()) {
            if (old[key] != value) changes.putString(key, value)
        }
        val ctx = runCatching { context() }.getOrNull()
        if (providerProcess) {
            val provider = ctx?.let { providerContext(it) }
            if (provider == null) {
                before.asMap().forEach { (k, v) -> after[k] = v }
                return after
            }
            return synchronized(lock) {
                mergeMirror(provider)
                val current = readPrivate(provider)
                applyChanges(current, changes)
                writePrivate(provider, current)
                runCatching { mirrorToHostPrefs(provider, toBundle(current)) }
                current
            }
        }
        val result = ctx?.let { c -> runCatching { c.contentResolver.call(URI, METHOD, OP_UPDATE, changes) }.getOrNull() }
        if (result != null) {
            return Values(LinkedHashMap()).also { applyChanges(it, result) }
        }
        // 桥不可用：先落到宿主偏好镜像，provider 启动后首次读写时合并进私有配置
        ctx?.let { c -> runCatching { mirrorToHostPrefs(c, changes) } }
        return after
    }

    fun set(name: String, value: String) = update { it[name] = value }
}