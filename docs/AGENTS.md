# docs/AGENTS.md — LiveTV 文档设计与维护规范

> 作用域：`docs/` 及根目录 `README.md`。修改或新增文档前必读。

## 1. 目录与单一职责

- 现行文档保持扁平，统一放在 `docs/content/docs/` 下，通过 `weight` 串联「是什么 → 怎么用 → 为什么 → 怎么开发」；**禁止新建 `guide/`、`dev/` 等二级目录**。
- **用户文档**（`overview`/`install`/`tv`/`mobile`/`faq`）：只写可见行为与连续操作路径，**严禁出现类名、方法名、源码路径或内部阶段号**。
- **开发文档**（`design`/`architecture`/`media-pipeline`/`ui-routing`/`development`/`testing`/`roadmap`）：所有现行实现必须可追溯到源码路径或测试类；每套机制全站仅保留一个权威落点，其余页面用 `relref` 跳转。
- **历史档案**（`archive/`）：仅存放调研报告、GAP 分析与历史审计，顶部必须保留历史横幅，不承担解释现行功能的职责。

## 2. 维护红线

- **只覆写、不追加**：代码变更或功能删除时，直接覆写或删除现行文档的对应段落；禁止在正文中追加「阶段 X 新增」「注：原方案已废弃」等时间线废话。
- **事实必须现场核验**：严禁盲抄旧文档数字；涉及测试数、常量、依赖版本与能力边界时，必须直接从当前源码/测试复核，优先写验证命令而非在多处硬编码易变数字。
- **OINK 语法**：每篇必须包含 `title`、`linkTitle`、`weight` Front Matter；正文严禁出现与 `title` 重复的一级 `#` 标题；内部跳转统一使用 `relref`。

## 3. 交付检查

- 改动文档后，必须通过 `node docs/scripts/check_docs.js`（检查 Front Matter、重复 H1、废弃路径与断链），并确保 `README.md` 与 `AGENTS.md` 链接有效。
