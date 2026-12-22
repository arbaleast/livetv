# LiveTV

面向 **Android TV** 与 **Android 手机 / 平板** 的开源双端媒体播放器客户端，基于单 `app` 模块与纯原生 Kotlin / AndroidX Media3 技术栈构建。

- 文档站：[LiveTV 文档站](https://arbaleast.github.io/livetv/) · [文档总览](docs/content/docs/_index.md)
- 发布包：[GitHub Releases](https://github.com/arbaleast/livetv/releases)

## 界面预览

| 手机竖屏首页 | 手机横屏双栏首页 |
| :---: | :---: |
| <img src="docs/static/images/home-portrait.png" alt="手机竖屏首页" width="220" /> | <img src="docs/static/images/home-landscape.png" alt="手机横屏双栏首页" width="480" /> |

| 播放页控制浮层 |
| :---: |
| <img src="docs/static/images/player-overlay.jpg" alt="播放页控制浮层" width="640" /> |

## 核心特性

- **单包双端自适应**：启动时按设备形态自动切换 Android TV 遥控器横向浏览界面或手机 / 平板触控界面。
- **双端原生 Media3 播放**：支持 HLS 直播播放、断流退避重试、亮度 / 音量手势、画中画（PiP）、选台抽屉与视频信息面板。
- **电子节目单（EPG）**：观看 CCTV 1–17 频道时展示当前与下一档节目及进度，手机端支持展开今日节目单抽屉。
- **端侧画面与音频增强**：手机端原生播放集成三档实时超分辨率；双端 MGTV 原生播放支持端侧离线广告语音自动静音。
- **网页容器兜底与本地体验**：手机端内置隔离 WebView 容器承载 CCTV-4K 轮播与原生异常兜底；支持本地收藏、搜索与应用内更新检查。

## 环境与构建

支持 **Android 9（API 28）及以上** 的 **64 位（`arm64-v8a`）** 设备；源码构建需 **JDK 17** 与 **Android SDK 34**（通过 `local.properties` 指定 `sdk.dir`，模板见 `local.properties.example`）。

```bash
# 本地全量校验与 Debug 构建（产物：app/build/outputs/apk/debug/app-arm64-v8a-debug.apk）
./gradlew lintDebug testDebugUnitTest assembleDebug --console=plain --no-daemon
```

完整构建、签名发版与 ADB 调试命令见[第一次构建与运行](docs/content/docs/develop/quickstart.md)和[命令与日志速查](docs/content/docs/reference/commands.md)。

## 文档入口

| 入口 | 说明 |
|---|---|
| [产品简介](docs/content/docs/introduction.md) | 支持平台、双端功能范围与使用边界 |
| [入门篇（使用指南）](docs/content/docs/guide/_index.md) | 环境准备、安装步骤、播放选项与双端操作 |
| [进阶篇（开发指南）](docs/content/docs/develop/_index.md) | 代码地图、数据与播控架构、界面路由与测试体系 |
| [参考手册](docs/content/docs/reference/_index.md) | 构建与调试命令、工具链版本基线与运行期阈值 |
| [反馈与免责声明](docs/content/docs/appendix/feedback.md) | 问题反馈、第三方服务关系与合规边界说明 |

## 使用与合规边界

本项目仅提供开源客户端播放器软件，不运营流媒体服务、不内置播放流地址或私有凭据；频道与媒体内容的实际可用性随第三方网络服务状态变化。使用者应自行遵守当地法律法规及各相关平台条款，详见[反馈与免责声明](docs/content/docs/appendix/feedback.md)。
