package com.dlmanager.enhance.abdm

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

/** 配置只保存在下载服务私有目录；UI 通过下载服务的 Provider 访问。 */
object AbdmSettings {
    private const val TAG = "DLM-Settings"
    private const val METHOD = "com.dlmanager.enhance.abdm.settings.v1"
    private const val OP_READ = "read"
    private const val OP_UPDATE = "update"
    private val URI = Uri.parse("content://downloads")
    private val lock = Any()
    @Volatile private var providerProcess = false

    data class Values(
        var enabled: Boolean = true,
        /** 「下载中 / 已下载」双页分离；关闭后恢复宿主原生页面 */
        var splitPages: Boolean = true,
        var threads: Int = 8,
        var dynamicPart: Boolean = true,
        var minPartKb: Int = 512,
        var speedLimitMbps: Long = 0,
        var retry: Int = 3,
        var maxConcurrent: Int = 3,
        var sparse: Boolean = true,
        var debugLog: Boolean = false,
        var downloadDir: String = "",
    )

    private fun application(): Application? = runCatching {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication")
            .invoke(null) as? Application
    }.getOrNull()

    /** 在 provider 包加载时注册，须早于可能触发 Provider 启动的调用。 */
    fun installProviderBridge(api: XposedInterface, cl: ClassLoader) {
        providerProcess = true
        val cls = Class.forName("com.android.providers.downloads.provider.DownloadProvider", false, cl)
        val method = cls.getDeclaredMethod("call", String::class.java, String::class.java, Bundle::class.java)
            .apply { isAccessible = true }
        Trace.log("installProviderBridge: hooked ${cls.name}.call")
        api.hook(method).intercept { chain ->
            if (chain.getArg(0) != METHOD) {
                chain.proceed()
            } else {
            Trace.log("settings bridge HIT op=${chain.getArg(1)}")
            val provider = chain.getThisObject() as ContentProvider
                val context = requireNotNull(provider.context) { "DownloadProvider context unavailable" }
                val callingUid = Binder.getCallingUid()
                val uiUid = context.packageManager.getApplicationInfo(ModuleRuntime.UI_PKG, 0).uid
                if (callingUid != uiUid && callingUid != Process.myUid()) {
                    throw SecurityException("Unauthorized ABDM settings caller")
                }
                when (chain.getArg(1) as? String) {
                    "parts" -> AbdmEngine.partSnapshot(context, (chain.getArg(2) as? Bundle)?.getLong("host_id", -1L) ?: -1L)
                    OP_READ -> synchronized(lock) { toBundle(readPrivate(context)) }
                    OP_UPDATE -> {
                        val current = synchronized(lock) {
                            val changes = requireNotNull(chain.getArg(2) as? Bundle)
                            readPrivate(context).also {
                                applyChanges(it, changes)
                                writePrivate(context, it)
                            }
                        }
                        AbdmEngine.applySettings(current)
                        toBundle(current)
                    }
                    else -> throw IllegalArgumentException("Unknown ABDM settings operation")
                }
            }
        }
    }

    private fun file(context: Context) = AtomicFile(File(context.filesDir, "abdm/abdm_settings.properties"))

    private fun readPrivate(context: Context): Values {
        val f = file(context)
        val p = Properties()
        try {
            f.openRead().use { p.load(it) }
        } catch (e: java.io.FileNotFoundException) {
            if (!f.baseFile.exists()) return Values()
            throw e
        }
        return Values(
            enabled = p.getProperty("enabled")?.toBooleanStrictOrNull() ?: true,
            splitPages = p.getProperty("split_pages")?.toBooleanStrictOrNull() ?: true,
            threads = (p.getProperty("threads")?.toIntOrNull() ?: 8).coerceIn(1, 256),
            dynamicPart = p.getProperty("dynamic_part")?.toBooleanStrictOrNull() ?: true,
            minPartKb = (p.getProperty("min_part_kb")?.toIntOrNull() ?: 512).coerceIn(1, 2097152),
            speedLimitMbps = (p.getProperty("speed_limit_mbps")?.toLongOrNull() ?: 0).coerceAtLeast(0),
            retry = (p.getProperty("retry")?.toIntOrNull() ?: 3).coerceIn(0, 1024),
            maxConcurrent = (p.getProperty("max_concurrent")?.toIntOrNull() ?: 3).coerceAtLeast(0),
            sparse = p.getProperty("sparse")?.toBooleanStrictOrNull() ?: true,
            debugLog = p.getProperty("debug_log")?.toBooleanStrictOrNull() ?: false,
            downloadDir = p.getProperty("download_dir") ?: "",
        )
    }

    private fun writePrivate(context: Context, v: Values) {
        val f = file(context)
        val dir = requireNotNull(f.baseFile.parentFile)
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create private settings directory" }
        val p = Properties().apply {
            setProperty("enabled", v.enabled.toString())
            setProperty("split_pages", v.splitPages.toString())
            setProperty("threads", v.threads.toString())
            setProperty("dynamic_part", v.dynamicPart.toString())
            setProperty("min_part_kb", v.minPartKb.toString())
            setProperty("speed_limit_mbps", v.speedLimitMbps.toString())
            setProperty("retry", v.retry.toString())
            setProperty("max_concurrent", v.maxConcurrent.toString())
            setProperty("sparse", v.sparse.toString())
            setProperty("debug_log", v.debugLog.toString())
            setProperty("download_dir", v.downloadDir)
        }
        val stream = f.startWrite()
        try {
            p.store(stream, "DLManagerEnhance ABDM settings")
            f.finishWrite(stream)
        } catch (t: Throwable) {
            f.failWrite(stream)
            throw t
        }
    }

    private fun toBundle(v: Values) = Bundle().apply {
        putBoolean("enabled", v.enabled)
        putBoolean("split_pages", v.splitPages)
        putInt("threads", v.threads)
        putBoolean("dynamic_part", v.dynamicPart)
        putInt("min_part_kb", v.minPartKb)
        putLong("speed_limit_mbps", v.speedLimitMbps)
        putInt("retry", v.retry)
        putInt("max_concurrent", v.maxConcurrent)
        putBoolean("sparse", v.sparse)
        putBoolean("debug_log", v.debugLog)
        putString("download_dir", v.downloadDir)
    }

    private fun applyChanges(v: Values, b: Bundle) {
        if (b.containsKey("enabled")) v.enabled = b.getBoolean("enabled")
        if (b.containsKey("split_pages")) v.splitPages = b.getBoolean("split_pages")
        if (b.containsKey("threads")) v.threads = b.getInt("threads").coerceIn(1, 256)
        if (b.containsKey("dynamic_part")) v.dynamicPart = b.getBoolean("dynamic_part")
        if (b.containsKey("min_part_kb")) v.minPartKb = b.getInt("min_part_kb").coerceIn(1, 2097152)
        if (b.containsKey("speed_limit_mbps")) v.speedLimitMbps = b.getLong("speed_limit_mbps").coerceAtLeast(0)
        if (b.containsKey("retry")) v.retry = b.getInt("retry").coerceIn(0, 1024)
        if (b.containsKey("max_concurrent")) v.maxConcurrent = b.getInt("max_concurrent").coerceAtLeast(0)
        if (b.containsKey("sparse")) v.sparse = b.getBoolean("sparse")
        if (b.containsKey("debug_log")) v.debugLog = b.getBoolean("debug_log")
        if (b.containsKey("download_dir")) v.downloadDir = b.getString("download_dir") ?: ""
    }

    private fun context(): Context = checkNotNull(application()) { "Host application not ready" }

    fun load(): Values {
        val ctx = context()
        if (providerProcess) {
            val providerContext = if (ctx.packageName == ModuleRuntime.PROVIDER_PKG) ctx
                else ctx.createPackageContext(ModuleRuntime.PROVIDER_PKG, 0)
            return synchronized(lock) { readPrivate(providerContext) }
        }
        val result = checkNotNull(ctx.contentResolver.call(URI, METHOD, OP_READ, null)) {
            "DownloadProvider settings bridge unavailable"
        }
        return Values().also { applyChanges(it, result) }
    }

    /** 只发送变化字段，在服务端锁内合并，防止覆盖并发修改。 */
    fun update(block: (Values) -> Unit): Values {
        val before = load()
        val after = before.copy().also(block)
        val all = toBundle(after)
        val old = toBundle(before)
        val changes = Bundle()
        for (key in all.keySet()) {
            if (all.get(key) != old.get(key)) {
                when (val value = all.get(key)) {
                    is Boolean -> changes.putBoolean(key, value)
                    is Int -> changes.putInt(key, value)
                    is Long -> changes.putLong(key, value)
                    is String -> changes.putString(key, value)
                }
            }
        }
        val ctx = context()
        if (providerProcess) {
            val providerContext = if (ctx.packageName == ModuleRuntime.PROVIDER_PKG) ctx
                else ctx.createPackageContext(ModuleRuntime.PROVIDER_PKG, 0)
            return synchronized(lock) {
                val current = readPrivate(providerContext)
                applyChanges(current, changes)
                writePrivate(providerContext, current)
                current
            }
        }
        val result = checkNotNull(ctx.contentResolver.call(URI, METHOD, OP_UPDATE, changes)) {
            "DownloadProvider settings write failed"
        }
        return Values().also { applyChanges(it, result) }
    }
}