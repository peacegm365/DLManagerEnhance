package com.dlmanager.enhance.engine

/**
 * aria2 选项表。
 *
 * 表里的每一项都必须由下载引擎实际使用。
 * eD2k 和 Kad 的引导选项仅由原生 aria2-next 使用。
 *
 * 下载目录（aria2 `dir`）由主设置页宿主的原生「新建下载存储目录」维护，这里不重复放一条。
 *
 * 选项名取自 aria2 文档；一级分组见 [Group]。
 */
object Options {
    enum class Type { SWITCH, NUMBER, TEXT, SIZE }

    enum class Group(val title: String) {
        BASIC("基础"),
        CONNECTION("连接"),
        NETWORK("网络"),
        LIMIT("速度限制"),
        BITTORRENT("BitTorrent"),
        MEDIA("媒体"),
        FILE("文件"),
    }

    class Option(
        val name: String,
        val title: String,
        val summary: String,
        val type: Type,
        val default: String,
        val min: Long = 0,
        val max: Long = 0,
        /** 数值条目的单位；SIZE 类型固定按 KiB 输入，存成 aria2 的 "512K" 写法 */
        val unit: String = "",
        val group: Group,
    )

    private fun sw(name: String, title: String, summary: String, default: Boolean, group: Group) =
        Option(name, title, summary, Type.SWITCH, default.toString(), group = group)

    private fun num(
        name: String, title: String, summary: String, default: Int,
        min: Int, max: Int, unit: String, group: Group,
    ) = Option(name, title, summary, Type.NUMBER, default.toString(), min.toLong(), max.toLong(), unit, group)

    private fun size(name: String, title: String, summary: String, defaultKib: Long, maxKib: Long, group: Group) =
        Option(name, title, summary, Type.SIZE, "${defaultKib}K", 0L, maxKib, "KiB", group)

    private fun text(name: String, title: String, summary: String, default: String, group: Group) =
        Option(name, title, summary, Type.TEXT, default, group = group)

    val ALL: List<Option> = listOf(
        // ---------------- 基础 ----------------
        num(
            "max-concurrent-downloads", "最大并发任务数",
            "同时下载的任务数，超出部分排队", 3, 1, 32, "个", Group.BASIC,
        ),
        num(
            "max-connection-per-server", "多线程下载数",
            "单个任务连接同一服务器的线程上限，实际数量受分段数和文件大小限制", 16, 1, 64, "线程", Group.BASIC,
        ),
        sw("dynamic-split", "动态分段", "直连 HTTP(S) 下载时，空闲线程可接手慢线程未下载的部分。关闭后仍可多线程下载", true, Group.BASIC),
        sw("continue", "断点续传", "关闭后每次重新下载，不沿用已有分片", true, Group.BASIC),
        sw("auto-save-session", "自动保存会话", "重启后恢复未完成的下载", true, Group.BASIC),

        // ---------------- 连接 ----------------
        num("split", "分段数", "未单独设置时跟随多线程下载数；手动设置后取两者较小值", 16, 1, 64, "段", Group.CONNECTION),
        size(
            "min-split-size", "最小分段大小",
            "文件小于该值的整数倍时不继续拆段", 512, 1048576, Group.CONNECTION,
        ),
        num("connect-timeout", "连接超时", "建立连接的等待时间", 15, 1, 600, "秒", Group.CONNECTION),
        num("timeout", "读取超时", "无数据可读的等待时间", 30, 1, 3600, "秒", Group.CONNECTION),
        num("max-tries", "最大重试次数", "单段失败后的重试上限，0 表示不限", 3, 0, 1024, "次", Group.CONNECTION),
        num("retry-wait", "重试等待", "两次重试之间的间隔", 3, 0, 600, "秒", Group.CONNECTION),

        // ---------------- 网络 ----------------
        text(
            "all-proxy", "代理服务器",
            "如 http://127.0.0.1:7890 或 socks5://127.0.0.1:1080，留空直连",
            "", Group.NETWORK,
        ),
        text("ed2k-server", "eD2k 服务器", "逗号分隔的主机:端口，也可从 URL 导入 server.met 或文本列表", "", Group.NETWORK),
        text(Ed2kBootstrap.SERVERS, "eD2k 服务器列表", "可输入 server.met 或文本列表的绝对路径，或从 URL 导入", "", Group.NETWORK),
        text(Ed2kBootstrap.NODES, "Kad 节点文件", "可输入 nodes.dat 的绝对路径，或从 URL 导入", "", Group.NETWORK),
        text("no-proxy", "不使用代理的域名", "逗号分隔，后缀匹配", "", Group.NETWORK),
        text("user-agent", "User-Agent", "留空使用内置默认 UA", "", Group.NETWORK),
        text("referer", "Referer", "留空不发送", "", Group.NETWORK),
        sw("http-no-cache", "禁用缓存", "请求时附加 no-cache", false, Group.NETWORK),

        // ---------------- 速度限制 ----------------
        size(
            "max-overall-download-limit", "全局下载限速",
            "所有任务合计上限，0 为不限", 0, 1048576, Group.LIMIT,
        ),
        size(
            "max-download-limit", "单任务下载限速",
            "单个任务上限，0 为不限", 0, 1048576, Group.LIMIT,
        ),

        size("max-overall-upload-limit", "全局上传限速", "BT/eD2k 上传合计上限，0 为不限", 0, 1048576, Group.LIMIT),
        size("max-upload-limit", "单任务上传限速", "BT 单任务上传上限，0 为不限", 0, 1048576, Group.LIMIT),

        sw("enable-dht", "启用 DHT", "通过 DHT 查找 BT 节点", true, Group.BITTORRENT),
        sw("enable-peer-exchange", "启用节点交换", "与已连接节点交换其他 BT 节点", true, Group.BITTORRENT),
        sw("bt-enable-lpd", "本地节点发现", "在局域网内查找 BT 节点", true, Group.BITTORRENT),
        sw("bt-port-mapping", "BT 自动端口映射", "使用 UPnP 或 NAT-PMP", true, Group.BITTORRENT),
        num("listen-port", "BT 监听端口", "TCP 和 uTP 节点使用的监听端口", 6881, 1, 65535, "", Group.BITTORRENT),
        num("bt-max-peers", "单个种子节点上限", "0 为不限", 100, 0, 65535, "个", Group.BITTORRENT),
        num("bt-max-connections", "BT 节点总数上限", "所有种子的连接数上限", 500, 2, 65535, "个", Group.BITTORRENT),
        text("bt-tracker", "额外 Tracker", "多个地址用逗号分隔", "", Group.BITTORRENT),
        text("bt-exclude-tracker", "排除 Tracker", "多个地址用逗号分隔，* 排除全部", "", Group.BITTORRENT),
        text("bt-encryption", "BT 连接加密", "preferred / required / disabled", "preferred", Group.BITTORRENT),
        text("bt-transport", "BT 传输协议", "tcp / utp / both", "both", Group.BITTORRENT),
        num("seed-time", "做种时长", "0 为下载完即停止做种", 0, 0, Int.MAX_VALUE, "分钟", Group.BITTORRENT),
        sw("bt-first-last-piece-first", "优先下载首尾块", "优先取得文件首尾数据，便于媒体预览", true, Group.BITTORRENT),
        sw("detach-share-only", "做种不占下载名额", "BT/eD2k 下载完成后做种不占用最大并发任务数", true, Group.BITTORRENT),
        sw("force-sequential", "顺序下载种子", "优先下载靠前的数据块", false, Group.BITTORRENT),

        text("media-format", "视频输出格式", "mp4 / mkv", "mp4", Group.MEDIA),
        text("media-video", "默认视频轨", "best / none / 轨道 ID", "best", Group.MEDIA),
        text("media-audio", "默认音轨", "best / none / 语言或轨道 ID", "best", Group.MEDIA),
        text("media-subtitles", "默认字幕", "none / 语言或轨道 ID", "none", Group.MEDIA),
        num("media-record-time", "直播录制时长", "0 为录到结束", 0, 0, 31536000, "秒", Group.MEDIA),

        // ---------------- 文件 ----------------
        text(
            "file-allocation", "文件分配方式",
            "none 不预占空间 / prealloc 预先分配", "none", Group.FILE,
        ),
        sw("auto-file-renaming", "重名自动加序号", "目标文件已存在时重命名为 name.1.ext", true, Group.FILE),
        sw("allow-overwrite", "允许覆盖同名文件", "关闭时不会覆盖已存在的文件", false, Group.FILE),

        // ---------------- 调试（归入基础分组，界面里由通用设置单独渲染） ----------------
        sw("debug-log", "调试日志", "写入下载目录下的 dlmanager_enhance.log", false, Group.BASIC),
    )

    private val byName = ALL.associateBy { it.name }

    fun get(name: String): Option? = byName[name]

    fun ofGroup(group: Group): List<Option> = ALL.filter { it.group == group }
}
