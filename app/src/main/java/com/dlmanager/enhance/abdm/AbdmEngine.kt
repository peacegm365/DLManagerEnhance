package com.dlmanager.enhance.abdm

import android.content.Context
import com.dlmanager.enhance.xposed.Trace
import ir.amirab.downloader.DownloadManager
import ir.amirab.downloader.queue.ManualDownloadQueue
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
import ir.amirab.downloader.db.DownloadListFileStorage
import ir.amirab.downloader.db.PartListFileStorage
import ir.amirab.downloader.db.TransactionalFileSaver
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Protocol
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * AB Download Manager 引擎封装。
 *
 * 把 ABDM 的 [DownloadManager]（HTTP 多线程 + 动态分段 + 并发队列 + 限速）包成一个
 * 同步外观，供迅雷 SDK 的同步接口直接调用。
 */
object AbdmEngine {
    private const val PREFS = "dlmanager_enhance_abdm"

    @Volatile
    private var manager: DownloadManager? = null

    @Volatile
    private var manualQueue: ManualDownloadQueue? = null
    private val queueDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val queueScope = CoroutineScope(SupervisorJob() + queueDispatcher)

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bootLock = Any()
    /** 引擎 boot 完成的同步信号；addTask 必须等到 boot 结束才入队，否则 job 永远不被调度 */
    private val bootLatch = java.util.concurrent.CountDownLatch(1)

    /** 引擎设置（线程数 / 动态分段 / 最小分段 / 限速 / 重试 等），设置页可直接改 */
    val settings = DownloadSettings()

    /** 全局最大并发下载任务数（ABDM 队列能力），0 = 不限制 */
    @Volatile
    var maxConcurrentDownloads: Int = 3

    private var appContext: Context? = null
    private val hostLocks = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()
    private val deletedHosts = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private fun hostLock(id: Long) = hostLocks.getOrPut(id) { Mutex() }
    private val taskLocks = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()
    private fun taskLock(id: Long) = taskLocks.getOrPut(id) { Mutex() }
    private fun mapping() = appContext?.getSharedPreferences("abdm_host_mapping", Context.MODE_PRIVATE)

    fun mappedTask(hostId: Long): Long = if (hostId >= 0) mapping()?.getLong(hostId.toString(), -1L) ?: -1L else -1L
    fun rememberTask(hostId: Long, abdmId: Long): Boolean = hostId >= 0 &&
        (mapping()?.edit()?.putLong(hostId.toString(), abdmId)?.commit() == true)

    fun deleteHostTask(hostId: Long, context: Context) {
        if (hostId < 0) return
        deletedHosts.add(hostId)
        val dm = ensureInit(context) ?: return
        engineScope.launch {
            if (!awaitBoot()) return@launch
            hostLock(hostId).withLock {
                val id = mappedTask(hostId)
                if (id < 0) return@withLock
                taskLock(id).withLock {
                    runCatching {
                        val item = dm.dlListDb.getById(id)
                        if (item?.status == ir.amirab.downloader.downloaditem.DownloadStatus.Completed) {
                            withContext(queueDispatcher) { manualQueue?.removeFromQueue(id) }
                            Trace.log("preserving completed AB file host=$hostId abdm=$id")
                        } else {
                            stopQueued(id)
                            dm.deleteDownload(id, { false })
                        }
                        mapping()?.edit()?.remove(hostId.toString())?.commit()
                        Trace.log("deleted host=$hostId abdm=$id")
                    }.onFailure { Trace.log("delete host=$hostId abdm=$id failed", it) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- init

    fun ensureInit(context: Context): DownloadManager? {
        manager?.let { return it }
        synchronized(bootLock) {
            manager?.let { return it }
            return runCatching {
                appContext = context.applicationContext
                applySettings()

                val okHttpClient = OkHttpClient.Builder()
                    .dispatcher(Dispatcher().apply {
                        maxRequests = Int.MAX_VALUE
                        maxRequestsPerHost = Int.MAX_VALUE
                    })
                    .protocols(listOf(Protocol.HTTP_1_1))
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
                        override fun getUserAgent(): String? = null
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
                val json = Json {
                    encodeDefaults = true
                    ignoreUnknownKeys = true
                    serializersModule = SerializersModule {
                        polymorphic(IDownloadItem::class) {
                            subclass(HttpDownloadItem::class, HttpDownloadItem.serializer())
                        }
                    }
                }
                val saver = TransactionalFileSaver(json)
                val listDir = File(dataFolder, "downloads").apply { mkdirs() }
                val partsDir = File(dataFolder, "parts").apply { mkdirs() }

                val dm = DownloadManager(
                    dlListDb = DownloadListFileStorage(listDir, saver),
                    partListDb = PartListFileStorage(partsDir, saver),
                    settings = settings,
                    emptyFileCreator = EmptyFileCreator(diskStat) { settings.useSparseFileAllocation },
                    downloaderRegistry = registry,
                    downloadDataFolder = dataFolder,
                )
                // 官方手动队列负责全局并发；所有恢复操作必须经过队列。
                val queue = ManualDownloadQueue(dm, queueScope)
                runBlocking(queueDispatcher) {
                    queue.boot()
                    queue.setMaxConcurrent(maxConcurrentDownloads)
                }
                manualQueue = queue
                dm.limitGlobalSpeed(settings.globalSpeedLimit)
                // boot 在后台完成，但用 latch 同步就绪信号：
                // 若完全异步 launch，addTask 会在引擎就绪前入队，job 无法调度，
                // 表现为进度永远为 0（日志：tid=1006 连续 6 分钟 dl=0）。
                engineScope.launch {
                    runCatching { dm.boot() }
                        .onFailure { Trace.log("boot failed: $it") }
                    bootLatch.countDown()
                }
                Trace.log("ABDM engine ready (threads=${settings.defaultThreadCount}, dynamic=${settings.dynamicPartCreationMode})")
                manager = dm
                dm
            }.onFailure {
                Trace.log("ABDM engine init failed", it)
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
        hostId: Long,
    ): Long {
        val ctx = appContext ?: return -1
        val dm = ensureInit(ctx) ?: return -1
        applySettings()  // 设置页改动即时生效
        // 等引擎 boot 完成再入队（见 bootLatch 说明）
        if (!awaitBoot()) return -1L
        return runCatching {
            runBlocking {
                hostLock(hostId).withLock {
                check(hostId >= 0 && hostId !in deletedHosts) { "host task unavailable or deleted: $hostId" }
                val existing = mappedTask(hostId)
                val existingItem = if (existing >= 0) dm.dlListDb.getById(existing) else null
                if (existingItem != null) {
                    if (existingItem.status != ir.amirab.downloader.downloaditem.DownloadStatus.Completed) {
                        taskLock(existing).withLock { enqueue(existing) }
                    }
                    return@withLock existing
                }
                // 新任务先创建，再交给官方并发队列调度。
                val item = HttpDownloadItem(
                    link = url,
                    headers = headers,
                    id = 0,
                    folder = folder,
                    name = name,
                    preferredConnectionCount = connections,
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
                if (hostId in deletedHosts) {
                    dm.deleteDownload(id, { false })
                    error("host task deleted while creating: $hostId")
                }
                if (!rememberTask(hostId, id)) {
                    dm.deleteDownload(id, { true })
                    error("failed to persist host task mapping for $hostId")
                }
                Trace.log("task added: id=$id host=$hostId name=$name conn=$connections folder=$folder")
                // 启动请求进入官方队列，不绕过全局并发限制。
                enqueue(id)
                Trace.log("queued($id)")
                // 监听 job 内部状态/错误，否则失败时看不到原因
                val job = dm.downloadJobs.firstOrNull { it.id == id }
                if (job != null) {
                    engineScope.launch {
                        job.status.collect { st ->
                            Trace.log("job[$id] status=$st")
                            if (st is DownloadJobStatus.Canceled) {
                                Trace.log("job[$id] canceled reason", st.e)
                            }
                        }
                    }
                    engineScope.launch {
                        job.isDownloadActive.collect { a -> Trace.log("job[$id] active=$a") }
                    }
                } else {
                    Trace.log("job[$id] NOT FOUND after addDownload")
                }
                id
                }
            }
        }.onFailure { Trace.log("addTask failed: $it") }.getOrDefault(-1L)
    }

    private fun enqueue(id: Long) = runBlocking(queueDispatcher) {
        val queue = requireNotNull(manualQueue)
        if (queue.getOrder(id) < 0) queue.resume(id)
    }

    private suspend fun stopQueued(id: Long) {
        withContext(queueDispatcher) {
            manualQueue?.let { queue ->
                if (id in queue.pendingItems.value) queue.removeFromQueue(id)
                else queue.pause(id)
            }
        }
    }

    fun isQueued(id: Long): Boolean = runBlocking(queueDispatcher) {
        (manualQueue?.getOrder(id) ?: -1) >= 0
    }

    fun partSnapshot(context: Context, hostId: Long): android.os.Bundle {
        val result = android.os.Bundle()
        val id = context.getSharedPreferences("abdm_host_mapping", Context.MODE_PRIVATE).getLong(hostId.toString(), -1L)
        if (id < 0) return result
        val dm = ensureInit(context) ?: return result
        if (!awaitBoot()) return result
        return runCatching {
            val job = findJob(id) as? ir.amirab.downloader.downloaditem.http.HttpDownloadJob
            val item = job?.downloadItem ?: runBlocking { dm.dlListDb.getById(id) }
            val httpItem = item as? HttpDownloadItem
            if (httpItem != null && DownloadName.isGenerated(httpItem.name)) {
                DownloadName.fromUrl(httpItem.link)?.let { result.putString("display_name", it) }
            }
            val parts = (job?.getParts() ?: (runBlocking { dm.partListDb.getParts(id) } as? ir.amirab.downloader.part.RangedParts)?.list.orEmpty()).sortedBy { it.from }
            val starts = LongArray(parts.size); val ends = LongArray(parts.size); val currents = LongArray(parts.size); val statuses = IntArray(parts.size)
            parts.forEachIndexed { i, p ->
                starts[i] = p.from; ends[i] = p.to ?: -1L; currents[i] = p.current
                statuses[i] = when (p.statusFlow.value) {
                    is ir.amirab.downloader.part.PartDownloadStatus.Canceled -> 4
                    ir.amirab.downloader.part.PartDownloadStatus.Completed -> 3
                    ir.amirab.downloader.part.PartDownloadStatus.ReceivingData -> 2
                    ir.amirab.downloader.part.PartDownloadStatus.Connecting -> 1
                    else -> if (p.isCompleted) 3 else 0
                }
            }
            result.putBoolean("completed", item?.status == ir.amirab.downloader.downloaditem.DownloadStatus.Completed)
            result.putBoolean("found", true)
            result.putLongArray("starts", starts); result.putLongArray("ends", ends); result.putLongArray("currents", currents); result.putIntArray("statuses", statuses)
            result.putInt("active", statuses.count { it == 1 || it == 2 })
            result.putInt("configured", job?.downloadItem?.preferredConnectionCount ?: settings.defaultThreadCount)
            result
        }.onFailure { Trace.log("part snapshot failed host=$hostId", it) }.getOrDefault(android.os.Bundle())
    }

    fun findJob(abdmId: Long): DownloadJob? =
        manager?.downloadJobs?.firstOrNull { it.id == abdmId }

    fun findItem(abdmId: Long): IDownloadItem? =
        findJob(abdmId)?.downloadItem ?: runCatching {
            manager?.let { dm -> runBlocking { dm.dlListDb.getById(abdmId) } }
        }.onFailure { Trace.log("read AB item failed id=$abdmId", it) }.getOrNull()

    fun statusOf(abdmId: Long): DownloadJobStatus =
        findJob(abdmId)?.status?.value ?: DownloadJobStatus.IDLE

    fun downloadedSize(abdmId: Long): Long =
        findJob(abdmId)?.getDownloadedSize() ?: 0L

    fun pause(abdmId: Long) {
        val dm = manager ?: return
        engineScope.launch { taskLock(abdmId).withLock {
            runCatching {
                if (dm.dlListDb.getById(abdmId)?.status != ir.amirab.downloader.downloaditem.DownloadStatus.Completed) stopQueued(abdmId)
            }
        } }
    }

    fun resume(abdmId: Long) {
        if (manager == null) return
        engineScope.launch { taskLock(abdmId).withLock {
            runCatching { applySettings(); enqueue(abdmId) }
                .onFailure { Trace.log("resume failed id=$abdmId", it) }
        } }
    }

    fun remove(abdmId: Long, removeFile: Boolean) {
        val dm = manager ?: return
        engineScope.launch {
            taskLock(abdmId).withLock {
                runCatching { dm.deleteDownload(abdmId, { removeFile }) }
                    .onFailure { Trace.log("remove failed: $it") }
            }
        }
    }

    /** 等待引擎 boot 完成（最多 30 秒），避免任务在就绪前入队后无法调度 */
    private fun awaitBoot(): Boolean = runCatching {
        bootLatch.await(30, TimeUnit.SECONDS).also {
            if (!it) Trace.log("boot did not finish within 30s")
        }
    }.onFailure { Trace.log("boot wait interrupted", it) }.getOrDefault(false)

    fun setTaskSpeedLimit(id: Long, bytesPerSec: Long) {
        val dm = manager ?: return
        engineScope.launch {
            taskLock(id).withLock {
                runCatching {
                    dm.updateDownloadItem(id, null) { it.speedLimit = bytesPerSec.coerceAtLeast(0L) }
                }.onFailure { Trace.log("task speed limit failed id=$id", it) }
            }
        }
    }

    // ---------------------------------------------------------------- 设置持久化

    fun loadSettings(context: Context) { applySettings() }

    /** 把跨进程的设置文件应用到引擎（每次建任务前调用，改完立即生效） */
    fun applySettings() = applySettings(AbdmSettings.load())

    @Synchronized
    fun applySettings(v: AbdmSettings.Values) {
        settings.defaultThreadCount = v.threads
        settings.dynamicPartCreationMode = v.dynamicPart
        settings.minPartSize = v.minPartKb.toLong() * 1024L
        settings.globalSpeedLimit = if (v.speedLimitMbps <= 0) 0L else v.speedLimitMbps * 1024L * 1024L
        settings.maxDownloadRetryCount = v.retry
        settings.useSparseFileAllocation = v.sparse
        maxConcurrentDownloads = v.maxConcurrent
        manager?.let { dm ->
            dm.limitGlobalSpeed(settings.globalSpeedLimit)
            dm.reloadSetting()
        }
        manualQueue?.let { queue ->
            queueScope.launch { queue.setMaxConcurrent(v.maxConcurrent) }
        }
        Trace.setEnabled(v.debugLog)
    }

    fun saveSettings() { /* 设置文件由 AbdmSettings 维护 */ }

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
}