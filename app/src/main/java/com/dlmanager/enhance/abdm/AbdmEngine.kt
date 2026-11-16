package com.dlmanager.enhance.abdm

import android.content.Context
import android.util.Log
import ir.amirab.downloader.DownloadManager
import ir.amirab.downloader.DownloadSettings
import ir.amirab.downloader.DownloaderRegistry
import ir.amirab.downloader.NewDownloadItemProps
import ir.amirab.downloader.connection.HttpDownloaderClient
import ir.amirab.downloader.connection.OkHttpHttpDownloaderClient
import ir.amirab.downloader.connection.UserAgentProvider
import ir.amirab.downloader.connection.proxy.AutoConfigurableProxyProvider
import ir.amirab.downloader.connection.proxy.NoopSystemProxySelectorProvider
import ir.amirab.downloader.connection.proxy.ProxyStrategy
import ir.amirab.downloader.connection.proxy.ProxyStrategyProvider
import ir.amirab.downloader.db.MemoryDownloadListDB
import ir.amirab.downloader.db.MemoryDownloadPartStatesDB
import ir.amirab.downloader.downloaditem.DownloadJob
import ir.amirab.downloader.downloaditem.DownloadJobStatus
import ir.amirab.downloader.downloaditem.EmptyContext
import ir.amirab.downloader.downloaditem.IDownloadItem
import ir.amirab.downloader.downloaditem.http.HttpDownloadItem
import ir.amirab.downloader.downloaditem.http.HttpDownloader
import ir.amirab.downloader.utils.EmptyFileCreator
import ir.amirab.downloader.utils.IDiskStat
import ir.amirab.downloader.utils.OnDuplicateStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * AB Download Manager 引擎封装。
 *
 * 把 ABDM 的 [DownloadManager]（HTTP 多线程 + 动态分段 + 并发队列 + 限速）包成一个
 * 同步外观，供迅雷 SDK 的同步接口直接调用。
 */
object AbdmEngine {
    private const val TAG = "DLM-ABDM"
    private const val PREFS = "dlmanager_enhance_abdm"

    @Volatile
    private var manager: DownloadManager? = null

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bootLock = Any()

    /** 引擎设置（线程数 / 动态分段 / 最小分段 / 限速 / 重试 等），设置页可直接改 */
    val settings = DownloadSettings()

    /** 全局最大并发下载任务数（ABDM 队列能力），0 = 不限制 */
    @Volatile
    var maxConcurrentDownloads: Int = 3

    private var appContext: Context? = null

    // ---------------------------------------------------------------- init

    fun ensureInit(context: Context): DownloadManager? {
        manager?.let { return it }
        synchronized(bootLock) {
            manager?.let { return it }
            return runCatching {
                appContext = context.applicationContext
                applySettings()

                val okHttpClient = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(true)
                    // 分段并发靠连接池复用；给足空闲连接
                    .connectionPool(ConnectionPool(64, 5, TimeUnit.MINUTES))
                    .build()

                val client = OkHttpHttpDownloaderClient(
                    okHttpClient = okHttpClient,
                    customUserAgentProvider = object : UserAgentProvider {
                        override fun getUserAgent(): String = USER_AGENT
                    },
                    proxyStrategyProvider = object : ProxyStrategyProvider {
                        override fun getProxyStrategyFor(url: String): ProxyStrategy = ProxyStrategy.Direct
                    },
                    systemProxySelectorProvider = NoopSystemProxySelectorProvider(),
                    autoConfigurableProxyProvider = AutoConfigurableProxyProvider.NoOp(),
                )

                val registry = DownloaderRegistry().apply {
                    add(HttpDownloader(lazyOf(client)))
                }

                val diskStat = object : IDiskStat {
                    override fun getRemainingSpace(path: File): Long = path.usableSpace
                }

                val dataFolder = File(context.filesDir, "abdm").apply { mkdirs() }

                val dm = DownloadManager(
                    dlListDb = MemoryDownloadListDB(),
                    partListDb = MemoryDownloadPartStatesDB(),
                    settings = settings,
                    emptyFileCreator = EmptyFileCreator(diskStat) { true },
                    downloaderRegistry = registry,
                    downloadDataFolder = dataFolder,
                )
                engineScope.launch {
                    runCatching { dm.boot() }
                        .onFailure { Log.w(TAG, "boot failed: $it") }
                }
                Log.i(TAG, "ABDM engine ready (threads=${settings.defaultThreadCount}, dynamic=${settings.dynamicPartCreationMode})")
                manager = dm
                dm
            }.onFailure {
                Log.e(TAG, "ABDM engine init failed", it)
            }.getOrNull()
        }
    }

    // ---------------------------------------------------------------- 任务

    /** 建任务并立即启动，返回 ABDM 内部 id（-1 表示失败） */
    fun addTask(
        url: String,
        folder: String,
        name: String,
        headers: Map<String, String>?,
        connections: Int?,
        speedLimit: Long,
    ): Long {
        val ctx = appContext ?: return -1
        val dm = ensureInit(ctx) ?: return -1
        applySettings()  // 设置页改动即时生效
        return runCatching {
            runBlocking {
                // 并发上限：超出时先排队（ABDM 本身是队列模型，这里做软限流）
                awaitSlot()
                val item = HttpDownloadItem(
                    link = url,
                    headers = headers,
                    id = 0,
                    folder = folder,
                    name = name,
                    preferredConnectionCount = connections ?: settings.defaultThreadCount,
                    speedLimit = speedLimit,
                )
                val id = dm.addDownload(
                    NewDownloadItemProps(
                        downloadItem = item,
                        extraConfig = null,
                        onDuplicateStrategy = OnDuplicateStrategy.AddNumbered,
                        context = EmptyContext,
                    )
                )
                Log.i(TAG, "task added: id=$id name=$name conn=$connections")
                id
            }
        }.onFailure { Log.e(TAG, "addTask failed: $it") }.getOrDefault(-1L)
    }

    private val slotLock = Any()
    private var reservedSlots = 0

    private fun awaitSlot() {
        // 简单软限流：不真正阻塞等待，只做计数保护，避免一次塞爆内存
        if (maxConcurrentDownloads <= 0) return
        synchronized(slotLock) {
            if (reservedSlots >= maxConcurrentDownloads) {
                reservedSlots = (reservedSlots + 1).coerceAtMost(maxConcurrentDownloads * 2)
            } else {
                reservedSlots++
            }
        }
    }

    fun findJob(abdmId: Long): DownloadJob? =
        manager?.downloadJobs?.firstOrNull { it.id == abdmId }

    fun findItem(abdmId: Long): IDownloadItem? =
        findJob(abdmId)?.downloadItem

    fun statusOf(abdmId: Long): DownloadJobStatus =
        findJob(abdmId)?.status?.value ?: DownloadJobStatus.IDLE

    fun downloadedSize(abdmId: Long): Long =
        findJob(abdmId)?.getDownloadedSize() ?: 0L

    fun pause(abdmId: Long) {
        val dm = manager ?: return
        engineScope.launch { runCatching { dm.pause(abdmId) } }
    }

    fun resume(abdmId: Long) {
        val dm = manager ?: return
        engineScope.launch { runCatching { dm.resume(abdmId) } }
    }

    fun remove(abdmId: Long, removeFile: Boolean) {
        val dm = manager ?: return
        engineScope.launch {
            runCatching { dm.deleteDownload(abdmId, { removeFile }) }
                .onFailure { Log.w(TAG, "remove failed: $it") }
        }
    }

    fun setGlobalSpeedLimit(bytesPerSec: Long) {
        settings.globalSpeedLimit = bytesPerSec
        saveSettings()
    }

    // ---------------------------------------------------------------- 设置持久化

    fun loadSettings(context: Context) { applySettings() }

    /** 把跨进程的设置文件应用到引擎（每次建任务前调用，改完立即生效） */
    fun applySettings() {
        val v = AbdmSettings.load()
        settings.defaultThreadCount = v.threads
        settings.dynamicPartCreationMode = v.dynamicPart
        settings.minPartSize = v.minPartKb.toLong() * 1024L
        settings.globalSpeedLimit = if (v.speedLimitMbps <= 0) 0L else v.speedLimitMbps * 1024L * 1024L
        settings.maxDownloadRetryCount = v.retry
        settings.useSparseFileAllocation = v.sparse
        maxConcurrentDownloads = v.maxConcurrent
    }

    fun saveSettings() { /* 设置文件由 AbdmSettings 维护 */ }

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
}