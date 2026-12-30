---
title: Release Notes 编写与接入
linkTitle: Release Notes 规范
description: LiveTV 日期版本发布说明的双语结构、用户语言红线与双文件自动接入约定
weight: 90
params:
  doc_status: implemented
---

本页规定 LiveTV 面向用户的 Release Notes 写作格式、双语模板与双文件发版流程。发版工作流读取仓库根目录 `release-notes/` 下的两个文件，分别生成 GitHub Release 正文与应用内更新文案。

## 1. 适用范围

本规范同时约束以下两处用户可见文案：

| 位置 | 内容 | 文件 |
|---|---|---|
| GitHub Release 正文 | 完整中英文 Release Notes | `release-notes/<tag>.md` |
| `update.json` 的 `changelog` | 应用内更新弹窗的精简中文纯文本 | `release-notes/<tag>.update.txt` |

完整版与精简版共享同一批用户可感知变化。精简版是完整版的提炼，不单独编写一套事实。

## 2. 版本与标题规则

版本继续使用日期 Tag：`YYYY.MM.DD`。`versionName` 与 Tag 一致，`versionCode` 使用 `YYYYMMDD`。

GitHub Release 标题保持 `LiveTV YYYY.MM.DD`。主题说明写在正文开头的概括句，不写入标题。

## 3. 双文件发版约定

发版打 Tag **之前**，在仓库根目录提交以下两个文件：

- `release-notes/<tag>.md`：GitHub Release 完整双语 Markdown 正文。
- `release-notes/<tag>.update.txt`：应用内更新弹窗的中文纯文本，每行 1 条。

`<tag>` 与日期 Tag 完全一致。发布工作流检出的是 Tag 对应提交，文件必须进入该 Tag 的提交，不能等打完 Tag 再补。

`release-notes/<tag>.update.txt` 遵守以下约束：

- 使用 UTF-8 编码，一行一条，建议 2–4 条，单条不超过 30 字。
- 只写纯文本句子，不写 Markdown 标题、列表符、链接、代码块或其他 Markdown 语法；可选的整行 `【...】` 分组标题除外。
- 空行会被忽略；文件存在但全部为空行时，发布流程直接失败。
- 文件缺失时，工作流保留旧行为并将 `changelog` 写为 `[]`，兼容历史版本与应急发版。

## 4. 双语正文结构

### 4.1 视觉顺序

正文先中文、后英文：

1. 中文部分以 `## 本次更新` 开头，标题下先用 1 句概括本次核心变化。
2. 按动态分类列出中文条目。
3. 中文部分以固定尾部块结尾，包含下载与安装说明及完整变更链接。
4. 使用 `---` 分隔中英文。
5. 英文部分以 `## What's New` 开头，标题下先用 1 句概括本次核心变化。
6. 按对应英文分类列出条目，并以英文固定尾部块结尾。

### 4.2 动态分类裁剪

分类固定按以下顺序出现：

| 顺序 | 中文分类 | 英文分类 |
|---|---|---|
| 1 | 破坏性变更 | Breaking Changes |
| 2 | 新功能 | New Features |
| 3 | 体验优化 | Improvements |
| 4 | 问题修复 | Bug Fixes |
| 5 | 性能与稳定性 | Performance & Stability |

某个分类没有用户可感知内容时，连同标题和内容一起删除，不保留空标题，也不写“暂无”。纯文档、测试、内部重构和发布同步提交不进入正文。

### 4.3 固定尾部块

每个语言部分的正文末尾保留“下载与安装”与“完整变更”：

- 下载与安装必须写明只提供一个 `arm64-v8a` APK、适用于 Android 9（API 28）及以上、与当前签名一致时可覆盖安装并保留数据；不能写成多架构通用安装包。
- 完整变更使用上一版 Tag 到本版 Tag 的 GitHub 对比链接。

## 5. Release Notes 双语模板

下列模板中的 Emoji 只出现在分类标题中。复制使用时删除空分类及其标题，替换尖括号占位内容。

```markdown
## 本次更新

<用一句话概括本次核心变化。>

### ⚠️ 破坏性变更
- <需要用户调整操作的变化；没有则删除本分类>

### ✨ 新功能
- <新增的用户可见能力；没有则删除本分类>

### 🎨 体验优化
- <已有体验的改进；没有则删除本分类>

### 🛠️ 问题修复
- <修复的用户可见问题；没有则删除本分类>

### ⚡ 性能与稳定性
- <性能或稳定性变化；没有则删除本分类>

### 📦 下载与安装
- 下载：`livetv-<tag>-release.apk`。
- 本版本仅提供一个 arm64-v8a APK 资产，适用于 Android 9（API 28）及以上的 64 位 ARM 设备；不是支持多种 CPU 架构的通用安装包。
- 与当前发布签名一致的旧版本可覆盖安装并保留数据；Debug 构建或自行编译的安装包需先卸载后安装。

**完整变更**：https://github.com/arbaleast/livetv/compare/<previous-tag>...<tag>

---

## What's New

<One sentence summarizing the core changes in this release.>

### ⚠️ Breaking Changes
- <Breaking changes requiring user action; remove this section if empty>

### ✨ New Features
- <New user-visible features; remove this section if empty>

### 🎨 Improvements
- <Improvements to existing behavior; remove this section if empty>

### 🛠️ Bug Fixes
- <User-visible bugs fixed; remove this section if empty>

### ⚡ Performance & Stability
- <Performance or stability changes; remove this section if empty>

### 📦 Download & Installation
- Download: `livetv-<tag>-release.apk`.
- This release ships one arm64-v8a APK asset for 64-bit ARM devices running Android 9 (API 28) or later. It is not a universal package supporting multiple CPU architectures.
- You can install over an existing release with a matching signing key and keep your data. Debug builds or self-built packages must be uninstalled first.

**Full Changelog**: https://github.com/arbaleast/livetv/compare/<previous-tag>...<tag>
```

## 6. 用户语言与端侧真实性红线

Release Notes 只描述用户可感知的行为。以下内容禁止出现在 GitHub Release 正文和 `update.json` 的 `changelog` 中：

- 类名、文件名、行号、源码路径、内部编号或提交流水账。
- 源站名称、源站域名、播放地址、鉴权参数、请求头和 Cookie。
- `HLS`、`discontinuities`、`segments`、解析器、清洗器、阈值等内部实现词。
- 未经实测的绝对承诺，例如“全部广告 100% 去除”或“所有设备通用”。

端侧范围必须与实际入口一致。当前 TV 端未接入点播入口，点播相关变更不得写“TV 端适用”或“手机端与 TV 端均适用”。只写已经开放且经过验证的端侧；无法确认时省略端侧范围，不用猜测补齐。

推荐改写：

| 内部说法 | 用户语言 |
|---|---|
| 增强 HLS 广告片段过滤，减少残片 | 点播广告过滤更稳定，减少插播广告残留 |
| 修复直播 302 清头重试逻辑 | 直播起播失败和播放中断减少 |
| 优化 `ExoPlayer` 播放会话状态机 | 播放切换与恢复更稳定 |

## 7. 自动接入与回退行为

发版工作流按以下规则处理双文件：

| 文件状态 | GitHub Release 正文 | `update.json` 的 `changelog` |
|---|---|---|
| `release-notes/<tag>.md` 存在且非空 | 使用 `body_path` 注入自定义正文，关闭自动生成说明 | 不影响 |
| `release-notes/<tag>.md` 缺失或为空 | 回退为 GitHub 自动生成的 Release Notes | 不影响 |
| `release-notes/<tag>.update.txt` 存在且有效 | 不影响 | 按行写入字符串数组，分组标题与条目同处数组 |
| `release-notes/<tag>.update.txt` 含 Markdown 标题、列表或链接，或全为空行 | 发布失败，阻断脏文案 | 发布失败，阻断脏文案 |
| `release-notes/<tag>.update.txt` 缺失 | 不影响 | 回退为 `[]` |

`update.txt` 解析时会去除 UTF-8 BOM、首尾空白与空行，兼容 CRLF 和 LF 换行。校验失败时发布工作流在发布 Release 之前退出。

### 7.1 客户端结构化解析

- **解析入口**：客户端使用纯 Kotlin 的 `AppUpdateChangelogParser` 解析 `update.json` 的 `changelog` 文本，不引入 Markdown 或 HTML 解析库；输入由清单解析器把字符串数组按行拼接为文本。
- **分组语法**：整行匹配 `【...】` 且括号内为非空标题时作为分组标题，后续条目归入该分组，直到下一个分组标题；推荐使用 `【新增】`、`【优化】`、`【修复】`。分组标题行不计入条目，同名分组按首次出现顺序合并，空分组不进入展示。
- **条目处理**：空行与首尾空白忽略；条目行首的 `-`、`•`、`*` 符号在解析时剥离，统一渲染为圆点列表；括号形式不完整的行按普通条目处理。
- **旧版兼容**：全部条目都没有分组标题时，降级为单一无分组圆点列表；不支持分组标题的旧客户端把分组标题按普通文本行展示，条目不丢失。解析结果为空时，界面沿用 `update_dialog_changelog_empty` 的默认提示。
- **范围边界**：解析只作用于展示，不改变 `update.json` 的 `changelog` 字段类型、发布流水线校验与客户端清单解析模型。

## 相关文档

- [下载与版本说明]({{< relref "/docs/appendix/changelog" >}})
- [命令、日志与参数速查]({{< relref "/docs/reference/commands" >}})
- [第一次构建与运行]({{< relref "/docs/develop/quickstart" >}})
