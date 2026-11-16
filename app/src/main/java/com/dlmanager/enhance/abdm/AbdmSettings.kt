package com.dlmanager.enhance.abdm

import android.util.Log
import java.io.File
import java.util.Properties

/**
 * ABDM 引擎设置的跨进程存储。
 *
 * 设置页在 UI 进程（com.android.providers.downloads.ui）写，
 * 下载引擎在 provider 进程（com.android.providers.downloads）读，
 * 两个包各有独立 SharedPreferences，所以用公共目录下的 properties 文件做交换。
 */
object AbdmSettings {
    private const val TAG = "DLM-Settings"
    private const val FILE_PATH = "/storage/emulated/0/Download/DLManager/abdm_settings.properties"

    data class Values(
        /** 引擎总开关：关掉则回退原生迅雷 */
        var enabled: Boolean = true,
        /** 每任务线程（分段/连接）数 1..32 */
        var threads: Int = 8,
        /** 动态分段（PartSplitSupport） */
        var dynamicPart: Boolean = true,
        /** 最小分段大小 KB */
        var minPartKb: Int = 512,
        /** 全局限速 MB/s，0 = 不限 */
        var speedLimitMbps: Long = 0,
        /** 失败重试次数 */
        var retry: Int = 3,
        /** 最大并发下载任务数 */
        var maxConcurrent: Int = 3,
        /** 稀疏文件预分配 */
        var sparse: Boolean = true,
    )

    @Volatile
    private var cached: Values? = null
    @Volatile
    private var cachedMtime: Long = -1

    fun file(): File = File(FILE_PATH)

    /** 读取设置；文件 mtime 变化时自动重载（设置页改完立即生效） */
    fun load(): Values {
        val f = file()
        val mtime = if (f.exists()) f.lastModified() else -1L
        cached?.let { if (mtime == cachedMtime) return it }
        val v = runCatching {
            val p = Properties()
            if (f.exists()) f.inputStream().use { p.load(it) }
            Values(
                enabled = p.getProperty("enabled")?.toBooleanStrictOrNull() ?: true,
                threads = (p.getProperty("threads")?.toIntOrNull() ?: 8).coerceIn(1, 32),
                dynamicPart = p.getProperty("dynamic_part")?.toBooleanStrictOrNull() ?: true,
                minPartKb = (p.getProperty("min_part_kb")?.toIntOrNull() ?: 512).coerceIn(1, 65536),
                speedLimitMbps = p.getProperty("speed_limit_mbps")?.toLongOrNull() ?: 0L,
                retry = (p.getProperty("retry")?.toIntOrNull() ?: 3).coerceIn(0, 20),
                maxConcurrent = (p.getProperty("max_concurrent")?.toIntOrNull() ?: 3).coerceIn(1, 32),
                sparse = p.getProperty("sparse")?.toBooleanStrictOrNull() ?: true,
            )
        }.getOrElse {
            Log.w(TAG, "load failed, use defaults: $it")
            Values()
        }
        cached = v
        cachedMtime = mtime
        return v
    }

    fun save(v: Values) {
        runCatching {
            val f = file()
            f.parentFile?.mkdirs()
            val p = Properties().apply {
                setProperty("enabled", v.enabled.toString())
                setProperty("threads", v.threads.toString())
                setProperty("dynamic_part", v.dynamicPart.toString())
                setProperty("min_part_kb", v.minPartKb.toString())
                setProperty("speed_limit_mbps", v.speedLimitMbps.toString())
                setProperty("retry", v.retry.toString())
                setProperty("max_concurrent", v.maxConcurrent.toString())
                setProperty("sparse", v.sparse.toString())
            }
            f.outputStream().use { p.store(it, "DLManagerEnhance ABDM settings") }
            cached = v
            cachedMtime = f.lastModified()
            Log.i(TAG, "saved: $v")
        }.onFailure { Log.e(TAG, "save failed", it) }
    }

    /** 读-改-写 */
    fun update(block: (Values) -> Unit): Values {
        val v = load()
        block(v)
        save(v)
        return v
    }
}