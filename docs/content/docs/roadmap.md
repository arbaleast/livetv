---
title: "路线图 — 当前阶段与产品方向"
linkTitle: "路线图"
description: "LiveTV 的产品方向、三阶段演进、双端能力现状与范围边界"
weight: 120
aliases: ["/docs/dev/roadmap"]
---

<style>
.rm-hero{margin:0 0 2.1rem}
.rm-kicker{font-size:.72rem;letter-spacing:.18em;text-transform:uppercase;opacity:.62;margin:0}
.rm-period{font-size:.72rem;letter-spacing:.18em;text-transform:uppercase;opacity:.4;margin:.2rem 0 1.15rem}
.rm-slogan{font-size:1.9rem;font-weight:600;letter-spacing:-.01em;line-height:1.25;margin:0 0 .7rem}
.rm-lead{margin:0;max-width:34rem;opacity:.75;line-height:1.7}
.rm-index{display:flex;flex-wrap:wrap;border-top:1px solid rgba(128,128,128,.22);border-bottom:1px solid rgba(128,128,128,.22);margin:0 0 2.2rem}
.rm-cell{flex:1 1 0;min-width:10.5rem;padding:.9rem 1rem .9rem 0}
.rm-cell + .rm-cell{padding-left:1.05rem;border-left:1px solid rgba(128,128,128,.22)}
.rm-num{font-variant-numeric:tabular-nums;font-size:.72rem;opacity:.4;letter-spacing:.1em}
.rm-code{display:block;font-size:.84rem;font-weight:600;letter-spacing:.12em;margin:.18rem 0 .12rem}
.rm-cn{font-size:.8rem;opacity:.7}
.rm-tag{display:inline-block;font-size:.68rem;line-height:1.55;padding:0 .45rem;border-radius:2px;letter-spacing:.04em;margin-top:.5rem;white-space:nowrap}
.rm-green{color:#2f7d52;background:rgba(47,125,82,.12)}
.rm-blue{color:#3b82f6;background:rgba(59,130,246,.12)}
.rm-gray{color:rgba(128,128,128,.95);background:rgba(128,128,128,.14)}
.rm-focus{border-left:2px solid #3b82f6;padding-left:1.15rem;margin-left:-1.15rem}
.rm-stage{font-size:.72rem;letter-spacing:.18em;text-transform:uppercase;opacity:.48;margin:0 0 .3rem}
.rm-pillars{display:flex;flex-wrap:wrap;gap:1.5rem 2rem;margin:1rem 0 0}
.rm-pillar{flex:1 1 12rem;min-width:11rem}
.rm-pillar-num{font-size:.7rem;opacity:.38;letter-spacing:.12em}
.rm-pillar-title{font-weight:600;margin:.12rem 0 .3rem}
.rm-pillar-desc{font-size:.85rem;opacity:.7;line-height:1.65;margin:0}
@media (prefers-color-scheme: dark){
.rm-green{color:#61c08d}
.rm-blue{color:#7fb0ff}
}
</style>

<div class="rm-hero">
<p class="rm-kicker">LiveTV / Product Roadmap</p>
<p class="rm-period">2026 — Beyond</p>
<p class="rm-slogan">从可用，到好用。</p>
<p class="rm-lead">面向 Android TV 与移动设备的轻量直播播放器，围绕播放体验、跨端交互与长期可维护性持续演进。</p>
</div>

<div class="rm-index">
<div class="rm-cell"><span class="rm-num">01</span><span class="rm-code">CORE</span><span class="rm-cn">核心能力</span><br><span class="rm-tag rm-green">已建立</span></div>
<div class="rm-cell"><span class="rm-num">02</span><span class="rm-code">REFINE</span><span class="rm-cn">体验完善</span><br><span class="rm-tag rm-blue">进行重点</span></div>
<div class="rm-cell"><span class="rm-num">03</span><span class="rm-code">EXPAND</span><span class="rm-cn">能力扩展</span><br><span class="rm-tag rm-gray">探索方向</span></div>
</div>

## 01 / Core — Foundation

建立双端运行与基础观看体验：一个安装包按设备形态分流，MGTV 走原生播放，CCTV 在移动端由网页播放器承载，并补齐移动端的频道检索与收藏。

---

<div class="rm-focus">

## 02 / Refine — Current Focus

<p class="rm-stage">当前重点</p>

当前阶段的重心不是继续堆砌功能，而是消除日常使用中的摩擦：让播放更可靠、两端交互更一致、找台更快。

<div class="rm-pillars">
<div class="rm-pillar">
<div class="rm-pillar-num">01</div>
<div class="rm-pillar-title">播放可靠性</div>
<p class="rm-pillar-desc">弱网恢复、切台反馈与异常处理，减少黑屏与卡顿带来的中断感。</p>
</div>
<div class="rm-pillar">
<div class="rm-pillar-num">02</div>
<div class="rm-pillar-title">跨端交互</div>
<p class="rm-pillar-desc">遥控器焦点、触控操作与状态提示的一致性，降低跨设备切换的割裂感。</p>
</div>
<div class="rm-pillar">
<div class="rm-pillar-num">03</div>
<div class="rm-pillar-title">频道体验</div>
<p class="rm-pillar-desc">检索、收藏与浏览效率，让想看的频道更快被找到。</p>
</div>
</div>

</div>

---

## 03 / Expand — Future Directions

核心体验稳定后，再逐步拓展信息密度与工程能力：

| 方向 | 内容 |
|---|---|
| EPG | 节目与播放信息 |
| Quality | 多清晰度选择 |
| Localization | 多语言支持 |
| Quality Assurance | 自动化回归验证 |

## 能力矩阵

| 能力 | 手机 / 平板 | Android TV |
|---|---|---|
| MGTV 播放 | 已支持 | 已支持 |
| CCTV 播放 | 已支持 | 未支持 |
| 画面增强（超分） | 已支持 | 未支持 |
| 画中画 | 已支持 | 未支持 |
| 收藏 | 已支持 | 待支持 |
| 搜索 | 已支持 | 未支持 |

Android TV 端当前仅提供 MGTV 频道播放；CCTV 频道在该端不展示播放入口，遇 CCTV 频道时以提示告知暂不支持。收藏项在两端可见，但 TV 端仅作展示分组，暂不提供收藏操作与搜索入口。画面增强只作用于 MGTV 频道。

## 范围边界

- 不做云端账号与跨设备状态同步。
- 不建直播源聚合与爬虫后台。
- 不引入重型依赖框架，不拆分多模块。

设计取舍见[设计取舍]({{< relref "/docs/design" >}})，系统结构见[架构与数据流]({{< relref "/docs/architecture" >}})，测试基线与回归边界见[测试策略]({{< relref "/docs/testing" >}})。
