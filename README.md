<div align="center">
  <h1>DLManagerEnhance · Aria2 Next</h1>
  <p>小米下载管理增强 · 在原生界面使用 Aria2 Next</p>
  <p>多协议下载 · 分段并发 · 媒体合成 · 原生任务管理</p>
</div>

## 简介

**DLManagerEnhance** 是面向小米 HyperOS「下载管理」的 LSPosed 增强模块。Aria2 Next 版将 **aria2-next 3.1.3** 内嵌到系统下载服务中，保留小米下载管理的任务列表、详情和设置，也可以在原生设置中切回迅雷下载引擎。

| 核心能力 | 说明 |
| --- | --- |
| 多协议下载 | 支持 HTTP(S)、BT 种子、磁力链接、HLS、DASH、SFTP、eD2k 和 Metalink 4 |
| 下载控制 | 支持分段并发、断点续传、失败重试，以及全局和单任务限速 |
| 媒体下载 | 下载并合成 HLS / DASH，支持 MP4 / MKV、默认选轨和直播录制时长设置 |
| 原生界面增强 | 将「下载中」和「已下载」分成两页，在原生任务详情中显示分段或媒体进度 |

## 功能

### 下载协议

| 协议或任务类型 | 支持的功能 |
| --- | --- |
| HTTP / HTTPS | 多连接分段下载，可配置每服务器连接数、分段数、最小分段大小、超时与重试 |
| BitTorrent | 下载 `.torrent` 种子；支持 DHT、节点交换、局域网节点发现、Tracker 配置、TCP / uTP、连接加密、顺序下载和做种时长设置 |
| 磁力链接 | 获取种子元数据并导出 `.torrent` 文件 |
| HLS / DASH | 下载媒体分片并合成文件，支持设置输出格式、默认轨道及直播录制时长 |
| SFTP | 支持 `sftp://` 链接下载 |
| eD2k | 支持 `ed2k://` 文件链接；可配置 eD2k 服务器和 Kad 引导节点文件 |
| Metalink 4 | 支持从 HTTP(S) 获取清单并下载其中的多个文件；在同一个下载任务的详情中查看子文件，暂停、继续、重试、限速和取消按整组操作 |

### 下载与文件管理

- **Tracker 列表**：在「模块设置 → BitTorrent → 额外 Tracker」可手动编辑，或从 HTTP(S) 纯文本列表导入。导入框预填 [TrackersList 推荐列表](https://trackerslist.com/best.txt)，也可改用其他来源。导入会跳过 `ws://` 和 `wss://` WebTorrent 地址；只有读到有效列表才会替换原列表。

- **并发与续传**：可设置同时下载的任务数，超出上限的任务排队；支持暂停、继续和保存未完成的下载会话。
- **速度限制**：下载和上传都提供全局与单任务限速。上传限速适用于支持上传的任务。
- **网络设置**：可配置代理、代理排除域名、User-Agent、Referer 和禁用 HTTP 缓存。
- **文件设置**：可选择是否预分配空间、重名时自动加序号或允许覆盖同名文件。保存路径通过原生「新建下载存储目录」修改。

### 媒体下载

- 支持将媒体合成为 **MP4** 或 **MKV**。
- 默认视频轨、音轨和字幕均可选「最佳」「不使用」或「自定义」；自定义值填写语言或轨道 ID，可选轨道取决于媒体源。
- 可设置直播录制时长。原生任务详情会在有相应信息时显示媒体时长、下载进度及合成状态。

### 原生界面增强

- 支持将任务分为「下载中」和「已下载」两个页面，启用双页时用「已下载」替换原热榜页。
- 在原生任务详情中显示引擎任务的分段进度；Metalink 任务可展开查看组内文件。
- 模块设置集成在下载管理原有设置中，分类为「通用设置」「基础」「连接」「网络」「速度限制」「BitTorrent」「媒体」「文件」。
- 固定选项使用标题下方的 Miuix 分段按钮，可直接切换 BT 传输协议、连接加密、视频输出格式、轨道模式和文件分配方式。

## 兼容性

| 项目 | 要求 |
| --- | --- |
| 系统 | 小米 HyperOS，已安装原生下载管理及系统下载服务 |
| 下载管理 | 主要适配版本：`126.07.02.806006`；其他版本的兼容性可能不同 |
| 框架 | 支持现代 Xposed API 101 或以上的 LSPosed（模块使用 libxposed API 102 编译） |
| 架构 | `arm64-v8a`（内置 aria2-next 原生库的版本） |
| 前提 | 已配置可正常运行 LSPosed 的 Root 环境 |

## 安装与使用

1. 安装带原生 aria2-next 库的 Aria2 Next 版 APK。
2. 在 LSPosed 中启用模块，确认以下两个作用域已选中：

   | 包名 | 组件 |
   | --- | --- |
   | `com.android.providers.downloads.ui` | 下载管理界面 |
   | `com.android.providers.downloads` | 系统下载服务 |

3. 首次启用或更新模块后，重启设备，使下载管理界面和下载服务都加载新版本。
4. 打开「下载管理 → 设置 → 下载引擎选择」，选择 **Aria2 Next**。需要调整并发、限速等选项时，进入「模块设置」。

## 注意事项

- 非 HTTP(S) 协议需要 APK 内置的原生引擎成功加载。不带原生库的构建仅提供 Kotlin HTTP(S) 下载回退，其他协议仍由宿主原有逻辑处理。
- Metalink 子文件不是独立的宿主任务；删除清单任务不会同时删除已经下载完成的子文件。
- 没有显式来源的 eD2k 链接，可配置 eD2k 服务器或可信的 Kad `nodes.dat`；能否找到来源取决于网络和可用节点。
- 从早期 AB 版升级时，如果两个 APK 的签名不同，Android 不允许直接覆盖安装。卸载前请先备份需要保留的配置与任务信息。

## 问题反馈

请提供设备型号、HyperOS 版本、下载管理和模块版本、所选引擎、任务协议及复现步骤。如需附上截图、LSPosed 日志或「通用设置 → 调试日志」生成的 `dlmanager_enhance.log`，请先遮盖账号、令牌及私人链接。

## 技术与许可

模块通过 JNI 在系统下载服务进程内调用 [aria2-next](https://github.com/AnInsomniacy/aria2-next)，不启动独立 CLI，也不监听网络 JSON-RPC。构建和接入细节见 [ARIA2-NEXT.md](ARIA2-NEXT.md)。

感谢 aria2-next、LSPosed、[libxposed](https://github.com/libxposed/api)、[DexKit](https://github.com/LuckyPray/DexKit) 和 [Miuix](https://github.com/compose-miuix-ui/miuix) 等开源项目。项目许可见 [LICENSE](LICENSE)，aria2-next 相关代码的许可证见 [COPYING.aria2-next](COPYING.aria2-next)。
