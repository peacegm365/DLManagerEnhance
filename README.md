# DLManagerEnhance

适用于小米下载管理的 LSPosed 模块，增强下载管理界面，并提供基于 AB Download Manager 核心的可选下载引擎。

## 功能

- 将下载列表拆分为「下载中」和「已下载」两个页面。
- 隐藏主界面工具栏的迅雷图标。
- 优化任务详情，在原有卡片内显示 AB 引擎任务的分段进度与线程信息。
- 提供 AB 下载引擎选项，以及线程数、并发数、最小分段大小、限速和重试次数等设置。
- 改善部分重定向链接的文件名识别与列表显示。
- 点击「新建下载存储目录」可以更改下载保存的路径
- 第三方应用拉起下载弹窗UI优化
- 当数据网络下载限制设置为无限制时不再自动停止下载

AB 引擎接入了官方核心代码，但模块还包含宿主兼容和桥接代码；不同设备、链接及服务器上的性能和行为可能不同，不保证与官方应用完全一致。BT、磁力及电驴链接仍走迅雷原有处理流程。

## 安装与启用

1. 安装模块 APK，包名为 `io.github.peacegm365.dlmanagerenhance`。
2. 在支持现代 Xposed API 的 LSPosed 环境中启用模块。
3. 确保作用域包含：
   - `com.android.providers.downloads.ui`（下载管理界面）
   - `com.android.providers.downloads`（下载服务）
4. 停止并重新启动上述宿主，然后打开下载管理测试。

最低 Android 版本为 API 26。模块依赖宿主的内部类、资源和布局；目前适配针对的下载管理版本为 `126.07.02.806006`，其他版本可能需要调整。

## 构建

使用 JDK 17 或更高版本、Android SDK（compileSdk 37）及项目的 Gradle Wrapper：

```sh
./gradlew assembleDebug
```

生成的调试 APK 位于 `app/build/outputs/apk/debug/`。项目构建配置中引用了本地调试签名文件；在其他环境构建 release 版本前，请自行配置签名。


## 鸣谢

本模块建立在以下开源项目之上，感谢作者与贡献者：

- [AB Download Manager](https://github.com/amir1376/ab-download-manager) —— AB 下载引擎核心，本模块内嵌移植了其 `ir.amirab.*` 下载管理代码。
- [DexKit](https://github.com/LuckyPray/DexKit) —— 运行时解析宿主混淆类与方法，是模块能跨下载管理版本工作的关键。
- [Miuix](https://github.com/compose-miuix-ui/miuix) —— HyperOS 风格 Compose 组件库，界面样式对齐它的实现。
- [libxposed API](https://github.com/libxposed/api) —— 现代 Xposed 模块接口。

同时感谢以下依赖库：OkHttp、Okio、kotlinx.coroutines、kotlinx.serialization、kotlinx-datetime、Arrow、Kermit、m3u8-parser。

以及提交反馈和建议的用户，问题报告帮助我定位了不少只在特定设备上出现的问题。

## 许可

项目许可见 [LICENSE](LICENSE)。内嵌的第三方代码及依赖另遵循各自的许可证。