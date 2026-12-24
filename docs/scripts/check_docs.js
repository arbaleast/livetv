#!/usr/bin/env node
/**
 * LiveTV 文档静态检查 + 构建产物校验（零外部依赖，仅用 Node.js 标准库）。
 *
 * 三种运行模式：
 *   1. node docs/scripts/check_docs.js
 *      → 全量静态门禁（Front Matter / 正文 H1 / 废弃路径 / relref / README 链接 /
 *        逐级 symlink / 目录白名单 / 三层互斥符号 / Mermaid 放行 / 词法职责边界 /
 *        archive 历史横幅）。本机无 hugo 且未传 --check-public 时打印 HUGO_VERIFICATION: SKIPPED。
 *   2. node docs/scripts/check_docs.js --self-test
 *      → 运行全部内置正向 / 负向单元测试（node:assert/strict）。
 *   3. node docs/scripts/check_docs.js --check-public <publicDir> [--base-url <url>] [--base-path <path>]
 *      → Hugo 构建产物 HTML / 资源 / 重定向校验（供 CI 调用）。
 *        --base-url 用于推导站点自身 origin（同源绝对重定向走完整内部校验）；
 *        未传时从 docs/hugo.yml 的 baseURL 推导。--base-path 未传时由 base-url 的 pathname 推导。
 *
 * 任何错误打印「文件:行号: 规则名: 说明」并以非零退出码结束；全部通过输出汇总并退出 0。
 * 内部校验函数经 module.exports 导出，便于 --self-test 复用同一实现（避免测试与实现漂移）。
 */
'use strict';

const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const os = require('node:os');

const ROOT = path.resolve(__dirname, '..', '..');
const CONTENT = path.join(ROOT, 'docs', 'content');
const DOCROOT = path.join(CONTENT, 'docs');
const README = path.join(ROOT, 'README.md');
const ROOT_AGENTS = path.join(ROOT, 'AGENTS.md');
const DOCS_AGENTS = path.join(ROOT, 'docs', 'AGENTS.md');
const DEPRECATED = ['docs/content/docs/dev/', 'docs/content/docs/develop/cctv/', 'docs/content/docs/design/'];
const REQUIRED_KEY_DOCS = [
  'docs/content/docs/develop/ui/design-system.md',
  'docs/content/docs/archive/tv-cinematic-broadcast-redesign.md',
  'docs/content/docs/archive/vod-p5-ui-and-interaction.md',
];
const ALLOWED_DOCS_SUBDIRS = new Set(['guide', 'develop', 'reference', 'appendix', 'archive']);
const ALLOWED_DEVELOP_SUBDIRS = new Set(['data', 'player', 'ui', 'testing']);

// ============================================================
// 三层互斥符号定义（与 Phase 0b 同口径；☑ U+2611 仅归层 1）
// ============================================================
const ALLOW_TEXT_PRESENTATION_EP = new Set([
  '©', '®', '™', '↔', '↕', '↖', '↗', '↘', '↙', '↩', '↪', '▪', '▫', '▶', '◀'
]);

const BLOCK_UNICODE_EMOJI_RE = new RegExp(
  [
    '\\p{Regional_Indicator}{2}',
    '[0-9#*]\\uFE0F?\\u20E3',
    '\\p{Extended_Pictographic}(?:\\uFE0F|\\p{Emoji_Modifier}|[\\u{E0020}-\\u{E007E}]+\\u{E007F})?(?:\\u200D\\p{Extended_Pictographic}(?:\\uFE0F|\\p{Emoji_Modifier})?)*',
    '\\p{Regional_Indicator}',
    '\\p{Emoji_Modifier}',
    '[\\uFE0F\\u200D\\u20E3\\u{E0020}-\\u{E007F}]'
  ].join('|'),
  'gu'
);
const BLOCK_STATUS_GLYPH_RE = /[\u2713\u2715\u2717\u2718\u2610\u2612]/gu; // ✓ ✕ ✗ ✘ ☐ ☒
const BLOCK_DECORATIVE_SYMBOL_RE = /[★☆●○◆◇■□▲△▼▽➤➢➣➔➜➝➞➟➠❖✦✧✪✩✫✬✭✮✯✰]/gu;

function codePoint(token) {
  const cps = [...token].map(c => c.codePointAt(0).toString(16).toUpperCase().padStart(4, '0'));
  return 'U+' + cps.join(' U+');
}

/** 扫描一段文本里的三层符号命中；白名单单码位文本符号豁免。 */
function scanSymbols(text) {
  const hits = [];
  for (const m of text.matchAll(BLOCK_UNICODE_EMOJI_RE)) {
    if (ALLOW_TEXT_PRESENTATION_EP.has(m[0])) continue;
    hits.push({ layer: 'BLOCK_UNICODE_EMOJI', token: m[0], index: m.index });
  }
  for (const m of text.matchAll(BLOCK_STATUS_GLYPH_RE)) hits.push({ layer: 'BLOCK_STATUS_GLYPH', token: m[0], index: m.index });
  for (const m of text.matchAll(BLOCK_DECORATIVE_SYMBOL_RE)) hits.push({ layer: 'BLOCK_DECORATIVE_SYMBOL', token: m[0], index: m.index });
  return hits;
}

// ============================================================
// 通用工具
// ============================================================
function rel(p, base = ROOT) {
  return path.relative(base, p).split(path.sep).join('/');
}
function readText(p) { return fs.readFileSync(p, 'utf8'); }
function fmBlock(text) {
  const lines = text.split('\n');
  if (lines.length === 0 || lines[0].trim() !== '---') return { fm: null, start: 0 };
  for (let i = 1; i < lines.length; i++) {
    if (lines[i].trim() === '---') return { fm: lines.slice(1, i).join('\n'), start: i + 1 };
  }
  return { fm: null, start: 0 };
}
function walkMd(dir, acc = []) {
  if (!fs.existsSync(dir)) return acc;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walkMd(p, acc);
    else if (e.isFile() && e.name.endsWith('.md')) acc.push(p);
  }
  return acc;
}
function walkAll(dir, acc = []) {
  if (!fs.existsSync(dir)) return acc;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walkAll(p, acc);
    else if (e.isFile()) acc.push(p);
  }
  return acc;
}
/** 正文行 [行号, 内容]，跳过 Front Matter 与 ``` / ~~~ 代码围栏。 */
function* bodyLines(text) {
  const lines = text.split('\n');
  const { start } = fmBlock(text);
  let fence = null;
  for (let i = start; i < lines.length; i++) {
    const line = lines[i];
    const fm = line.match(/^\s*(`{3,}|~{3,})/);
    if (fm) {
      if (fence === null) fence = fm[1][0].repeat(fm[1].length);
      else if (fm[1][0] === fence[0] && fm[1].length >= fence.length) fence = null;
      continue;
    }
    if (fence === null) yield [i + 1, line];
  }
}
function hugoPath(p, contentRoot = CONTENT) {
  let rp = rel(p, contentRoot);
  if (rp === '_index.md') return '/';
  if (rp.endsWith('/_index.md')) return '/' + rp.slice(0, -'_index.md'.length).replace(/\/$/, '');
  return '/' + rp.slice(0, -3);
}
function collectResolvable(contentRoot = CONTENT) {
  const paths = new Set();
  for (const p of walkMd(contentRoot)) paths.add(hugoPath(p, contentRoot));
  return paths;
}
/** 路径包含判定：用 path.relative，不用裸 startsWith。 */
function isUnder(parent, child) {
  const r = path.relative(parent, child);
  return r === '' || (!r.startsWith('..' + path.sep) && r !== '..' && !path.isAbsolute(r));
}
/** 去掉行内反引号跨度（用于裸 HTML / 短代码检测，避免误报行内示例）。 */
function stripInlineCode(line) {
  return line.replace(/`[^`]*`/g, '');
}
/** 行内反引号跨度 [[start,end), ...]，兼容单反引号与多反引号围栏。 */
function inlineCodeSpans(line) {
  const spans = [];
  let i = 0;
  while (i < line.length) {
    if (line[i] !== '`') { i++; continue; }
    const open = i;
    let n = 0;
    while (i + n < line.length && line[i + n] === '`') n++;
    let j = i + n, close = -1;
    while (j < line.length) {
      if (line[j] === '`') {
        let m = 0;
        while (j + m < line.length && line[j + m] === '`') m++;
        if (m === n) { close = j; break; }
        j += m;
      } else j++;
    }
    if (close >= 0) { spans.push([open, close + n]); i = close + n; }
    else i = open + n;
  }
  return spans;
}

// ============================================================
// A1. 现有 4 项基线（Front Matter / 无正文 H1 / 废弃路径 / relref + README 链接）
// ============================================================
function checkFrontMatter(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  for (const p of walkMd(DOCROOT).sort()) {
    const { fm } = fmBlock(readText(p));
    if (fm === null) { push(rel(p), 1, 'FRONTMATTER_MISSING: 缺少 YAML Front Matter'); continue; }
    if (!/^title:\s*\S/m.test(fm)) push(rel(p), 1, 'FRONTMATTER_NO_TITLE: 缺少 title');
    if (!/^weight:\s*\S/m.test(fm)) push(rel(p), 1, 'FRONTMATTER_NO_WEIGHT: 缺少 weight');
  }
}
function checkHomeData(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  const yml = path.join(ROOT, 'docs', 'data', 'home.yaml');
  const alt = path.join(ROOT, 'docs', 'data', 'home.yml');
  const p = fs.existsSync(yml) ? yml : (fs.existsSync(alt) ? alt : null);
  if (!p) { push('docs/data/home.yaml', 1, 'HOME_DATA_MISSING: 缺少 OINK 首页数据文件，会导致站点根首页空白'); return; }
  const text = readText(p);
  if (!/^sections:\s*$/m.test(text) && !/^sections:\s*\[/m.test(text)) {
    push(rel(p), 1, 'HOME_DATA_NO_SECTIONS: 缺少 sections 列表');
  }
}
function checkDuplicateH1(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  for (const p of walkMd(DOCROOT)) {
    for (const [lineno, line] of bodyLines(readText(p))) {
      if (/^#\s/.test(line)) push(rel(p), lineno, 'DUPLICATE_H1: 正文出现一级 # 标题');
    }
  }
}
function checkDeprecatedPaths(errors, errorsPush, repoRoot = ROOT) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  const contentRoot = path.join(repoRoot, 'docs', 'content');
  const extras = [
    path.join(repoRoot, 'README.md'),
    path.join(repoRoot, 'AGENTS.md'),
    path.join(repoRoot, 'docs', 'AGENTS.md'),
    path.join(repoRoot, 'docs', 'data', 'home.yaml'),
    path.join(repoRoot, 'docs', 'data', 'home.yml'),
  ];
  const targets = walkMd(contentRoot).concat(extras);
  for (const p of targets) {
    if (!fs.existsSync(p)) continue;
    const r = rel(p, repoRoot);
    // archive/ 历史正文豁免物理旧路径检查（checkRelrefs 仍校验 archive/ 内所有 relref）。
    if (isArchive(r)) continue;
    readText(p).split('\n').forEach((line, i) => {
      for (const dep of DEPRECATED) if (line.includes(dep)) push(r, i + 1, `DEPRECATED_PATH: 残留 ${dep}`);
    });
  }
}
function checkRequiredKeyDocs(errors, errorsPush, repoRoot = ROOT) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  for (const relDoc of REQUIRED_KEY_DOCS) {
    const abs = path.join(repoRoot, relDoc);
    if (!fs.existsSync(abs) || !fs.statSync(abs).isFile()) {
      push(relDoc, 1, 'REQUIRED_DOC_MISSING: 关键设计或归档文档缺失');
    }
  }
}
function checkRelrefs(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  const norm = s => s.split('#')[0].replace(/\/+$/, '');
  const set = new Set([...collectResolvable()].map(norm));
  for (const p of walkMd(CONTENT)) {
    readText(p).split('\n').forEach((line, i) => {
      for (const m of line.matchAll(/relref\s+["'](\/docs[^"']*)["']/g)) {
        if (!set.has(norm(m[1]))) push(rel(p), i + 1, `RELREF_NOT_FOUND: ${m[1]}`);
      }
    });
  }
}
// A9. params.doc_status 枚举、顶部状态 Callout 与跨状态引用门禁
const DOC_STATUS_VALUES = new Set(['implemented', 'partial', 'planned', 'archived']);
const STATUS_CALLOUT_PREFIX = {
  planned: '> [!IMPORTANT] 规划中',
  partial: '> [!WARNING] 部分实现',
  archived: '> [!NOTE] 已归档'
};
const IMPLEMENTED_FORBIDDEN_CALLOUT_RE = /^>\s*\[!(?:IMPORTANT|WARNING|NOTE)\][+-]?\s*(?:规划中|尚未实现|已归档)/;
const STATUS_BANNER_START_RE = /^>\s*\[!(?:NOTE|WARNING|IMPORTANT)\][+-]?\s*(?:已归档|历史档案)/;

function docStatusOf(text) {
  const { fm } = fmBlock(text);
  if (!fm) return null;
  const m = fm.match(/^params:[\s\S]*?^\s*doc_status:\s*(\S+)/m);
  return m ? m[1] : null;
}
function docStatusFindings(p, text) {
  const out = [];
  const r = rel(p);
  const status = docStatusOf(text);
  const isArchivePage = isArchive(r);
  const isDevelopPage = r.startsWith('docs/content/docs/develop/');
  if (!isArchivePage && !isDevelopPage) return out;
  if (r.endsWith('/_index.md')) return out;
  if (!status) {
    out.push({ line: 1, message: 'DOC_STATUS_MISSING: 缺少 params.doc_status' });
    return out;
  }
  if (!DOC_STATUS_VALUES.has(status)) {
    out.push({ line: 1, message: `DOC_STATUS_INVALID: ${status}` });
    return out;
  }
  if (isArchivePage && status !== 'archived') {
    out.push({ line: 1, message: `DOC_STATUS_ARCHIVE_MISMATCH: archive/ 正文页必须为 archived，实际为 ${status}` });
  }
  const h2Line = firstH2Line(text);
  const prefix = STATUS_CALLOUT_PREFIX[status];
  const topStatusCallouts = [...bodyLines(text)].filter(([ln, line]) =>
    ln < h2Line && (Object.values(STATUS_CALLOUT_PREFIX).some(p => line.startsWith(p)) || STATUS_BANNER_START_RE.test(line.trim()))
  );
  if (topStatusCallouts.length > 1) {
    out.push({ line: topStatusCallouts[1][0], message: `DOC_STATUS_DOUBLE_BANNER: 首个 ## 前出现 ${topStatusCallouts.length} 个状态/历史横幅，须合并为单个` });
  }
  if (prefix) {
    const hasCallout = bodyLines(text).some(([ln, line]) => ln < h2Line && line.startsWith(prefix));
    if (!hasCallout) {
      out.push({ line: 1, message: `DOC_STATUS_CALLOUT_MISSING: 首个 ## 前缺少 "${prefix}" 开头的状态提示块` });
    }
  } else if (status === 'implemented') {
    for (const [ln, line] of bodyLines(text)) {
      if (ln >= h2Line) break;
      if (IMPLEMENTED_FORBIDDEN_CALLOUT_RE.test(line.trim())) {
        out.push({ line: ln, message: 'DOC_STATUS_IMPLEMENTED_LEAK: implemented 页面首节前残留规划/未实现/已归档状态提示块' });
      }
    }
  }
  return out;
}
function firstH2Line(text) {
  for (const [ln, line] of bodyLines(text)) if (/^##\s/.test(line)) return ln;
  return Infinity;
}
function collectAnchors(contentRoot = CONTENT) {
  const map = new Map();
  for (const p of walkMd(contentRoot)) {
    const set = new Set();
    for (const [, line] of bodyLines(readText(p))) {
      for (const m of line.matchAll(/\{#([A-Za-z0-9_:.-]+)/g)) set.add(m[1]);
      const h = line.match(/^#{2,6}\s+(.+?)\s*$/);
      if (!h) continue;
      const clean = h[1].replace(/\{#[^}]*\}/g, '').replace(/\s+\.\w+/g, '')
        .replace(/[.,:;!?，。：；！？、/\\()（）\[\]【】《》"'`]/g, '')
        .trim().replace(/\s+/g, '-').toLowerCase();
      if (clean) set.add(clean);
    }
    map.set(hugoPath(p, contentRoot), set);
  }
  return map;
}
function checkRelrefAnchors(errors, errorsPush, contentRoot = CONTENT) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  const anchors = collectAnchors(contentRoot);
  for (const p of walkMd(contentRoot)) {
    readText(p).split('\n').forEach((line, i) => {
      for (const m of line.matchAll(/relref\s+["'](\/docs[^"']*)["']/g)) {
        const idx = m[1].indexOf('#');
        if (idx < 0) continue;
        const target = m[1].slice(0, idx).replace(/\/+$/, '');
        const anchor = m[1].slice(idx + 1);
        const set = anchors.get(target);
        if (!set || !set.has(anchor)) push(rel(p), i + 1, `RELREF_ANCHOR_NOT_FOUND: ${m[1]}`);
      }
    });
  }
}
function checkCrossStatusRefs(errors, errorsPush, contentRoot = CONTENT) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  const statusMap = new Map();
  for (const p of walkMd(contentRoot)) statusMap.set(hugoPath(p, contentRoot), docStatusOf(readText(p)));
  for (const p of walkMd(contentRoot)) {
    const r = rel(p);
    const text = readText(p);
    if (docStatusOf(text) !== 'implemented') continue;
    const lines = text.split('\n');
    let section = '';
    lines.forEach((line, i) => {
      if (/^#{2,4}\s/.test(line)) section = line;
      for (const m of line.matchAll(/relref\s+["'](\/docs[^"']*)["']/g)) {
        const target = m[1].split('#')[0].replace(/\/+$/, '');
        if (statusMap.get(target) !== 'planned') continue;
        const ctx = section + ' ' + line;
        if (!/规划|未实现|尚未实现|暂缓|长期探索|待.{0,20}实施|实施待排期/.test(ctx)) {
          push(r, i + 1, `DOC_STATUS_CROSS_REF: implemented 页面引用 planned 页面 ${m[1]}，须置于明确标注规划的上下文中`);
        }
      }
    });
  }
}
function checkDocStatus(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  for (const p of walkMd(CONTENT)) {
    for (const f of docStatusFindings(p, readText(p))) push(rel(p), f.line, f.message);
  }
  checkCrossStatusRefs(errors, push);
}
function docStatusCounts(contentRoot = CONTENT) {
  const counts = { implemented: 0, partial: 0, planned: 0, archived: 0 };
  let total = 0;
  for (const p of walkMd(contentRoot)) {
    const r = rel(p, contentRoot);
    if (!r.startsWith('docs/develop/') && !r.startsWith('docs/archive/')) continue;
    if (r.endsWith('/_index.md')) continue;
    const status = docStatusOf(readText(p));
    if (status && Object.hasOwn(counts, status)) counts[status]++;
    total++;
  }
  return { ...counts, total };
}
function checkReadmeLinks(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  if (!fs.existsSync(README)) return;
  const text = readText(README);
  const candidates = [];
  for (const m of text.matchAll(/\]\(([^)]+)\)/g)) candidates.push(m[1].split('#')[0].trim());
  for (const m of text.matchAll(/<img[^>]*\bsrc=["']([^"']+)["']/g)) candidates.push(m[1].split('#')[0].trim());
  for (const raw of candidates) {
    if (!raw || /^(http:\/\/|https:\/\/|mailto:|\/\/|data:)/.test(raw)) continue;
    if (!fs.existsSync(path.resolve(ROOT, raw))) {
      const lines = text.split('\n');
      const line = lines.findIndex(l => l.includes(raw)) + 1;
      push('README.md', line || 1, `README_LINK_MISSING: ${raw}`);
    }
  }
}

// ============================================================
// A2. 逐级路径链 symlink 拦截（无论指向仓库内外一律拒绝）
// ============================================================
function checkSymlinks(errors, errorsPush, root = CONTENT, repoRoot = ROOT) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  const realRepoRoot = fs.realpathSync(repoRoot);
  const realContent = fs.realpathSync(root);
  function inspect(abs) {
    let cur = realRepoRoot;
    const segs = path.relative(realRepoRoot, abs).split(path.sep).filter(Boolean);
    for (const seg of segs) {
      cur = path.join(cur, seg);
      if (!fs.existsSync(cur)) break;
      const st = fs.lstatSync(cur);
      if (st.isSymbolicLink()) {
        push(rel(abs, realRepoRoot), 1, `SYMLINK_FORBIDDEN_AT_SEGMENT: ${rel(cur, realRepoRoot)}`);
        return;
      }
    }
    const rp = fs.realpathSync(abs);
    if (!isUnder(realRepoRoot, rp)) {
      push(rel(abs, realRepoRoot), 1, `SYMLINK_ESCAPE_REPO: ${rel(abs, realRepoRoot)} -> ${rp}`);
    }
  }
  // 逐级检查每个目录与文件组件
  (function walk(dir) {
    inspect(dir);
    for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
      const p = path.join(dir, e.name);
      inspect(p);
      if (e.isDirectory() && !e.isSymbolicLink()) walk(p);
    }
  })(realContent);
}

// ============================================================
// A3. 目录白名单：docs/content/docs/ 下仅允许五个指定分区目录
// ============================================================
function findUnexpectedDocsSubdirs(docsRoot = DOCROOT) {
  const bad = [];
  for (const e of fs.readdirSync(docsRoot, { withFileTypes: true })) {
    if (e.isDirectory() && !ALLOWED_DOCS_SUBDIRS.has(e.name)) bad.push(rel(path.join(docsRoot, e.name)));
  }
  return bad;
}
function checkDirWhitelist(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  for (const d of findUnexpectedDocsSubdirs()) push(d, 1, 'UNEXPECTED_DOCS_SUBDIR: 不在允许的分区白名单内');
}
function findUnexpectedDevelopSubdirs(developRoot = path.join(DOCROOT, 'develop')) {
  const bad = [];
  if (!fs.existsSync(developRoot)) return bad;
  for (const e of fs.readdirSync(developRoot, { withFileTypes: true })) {
    if (e.isDirectory() && !ALLOWED_DEVELOP_SUBDIRS.has(e.name)) bad.push(rel(path.join(developRoot, e.name)));
  }
  return bad;
}
function checkDevelopDirWhitelist(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  for (const d of findUnexpectedDevelopSubdirs()) push(d, 1, 'UNEXPECTED_DEVELOP_SUBDIR: develop/ 下仅允许 data / player / ui / testing');
}

// ============================================================
// A4 / A5 / A6 / A7 的规则判定（纯函数，供 self-test 复用）
// ============================================================
function isArchive(relPath) { return relPath.startsWith('docs/content/docs/archive/'); }
// 构建产物路径（相对 publicDir 的 POSIX 路径）判定 archive：精确匹配 docs/archive 或其子路径。
// 注意：不与 isArchive() 混用，也不把 _print/ 归入此类。
function isPublicArchivePath(rel) { return rel === 'docs/archive' || rel.startsWith('docs/archive/'); }
function symbolTarget(relPath) {
  if (isArchive(relPath)) return false;
  return relPath === 'README.md' || (relPath.startsWith('docs/content/') && relPath.endsWith('.md'));
}
const USER_LIKE = new Set([
  'docs/content/_index.md',
  'docs/content/docs/introduction.md',
  'docs/content/docs/appendix/changelog.md',
  'docs/content/docs/appendix/feedback.md',
  'docs/content/docs/appendix/troubleshooting.md',
  'docs/content/docs/develop/roadmap.md'
]);
function isUserLike(relPath) {
  return USER_LIKE.has(relPath) || relPath.startsWith('docs/content/docs/guide/');
}
function boundaryLeaks(relPath, text) {
  if (!isUserLike(relPath)) return [];
  const re = /\b[A-Za-z0-9_]+\.(?:kt|kts|java|xml)\b|app\/src\/|\.\/gradlew|gradlew\.bat|\badb\s+(?:connect|devices|install|shell|logcat)\b/g;
  return [...text.matchAll(re)].map(m => m[0]);
}
const SOURCE_LINE_COORD_RE = /\b[A-Za-z0-9_.-]+\.(?:kt|kts|java|xml|json|gradle):\d+(?:[-–]\d+)?\b/g;
const PAREN_LINE_COORD_RE = /[（(]:\d+(?:[-–]\d+)?[）)]/g;
function sourceCoordLeaks(relPath, text) {
  if (isArchive(relPath)) return [];
  const out = [];
  for (const m of text.matchAll(SOURCE_LINE_COORD_RE)) out.push(m[0]);
  for (const m of text.matchAll(PAREN_LINE_COORD_RE)) out.push(m[0]);
  return out;
}
function internalIdLeaks(relPath, text) {
  if (relPath === 'README.md' || isArchive(relPath)) return [];
  return [...text.matchAll(/\b(?:P[0-3]-\d+|B\d{1,2}|D\d)\b|阶段\s*\d+(?:\.\d+)?/g)].map(m => m[0]);
}
const ARCHIVE_BANNER_RE = /(历史档案|历史文档|历史记录|归档|已过时|仅作历史参考)/;
function archiveBannerPresent(text) {
  const head = text.split(/\r?\n/).slice(0, 20).join('\n');
  return ARCHIVE_BANNER_RE.test(head);
}

// A8. BARE_OR_CODE_RELREF：relref 短代码必须包裹在可读 Markdown 链接中，
// 禁止裸写或用行内反引号包成代码文本。作用范围为全站现行文档（不含 README / archive）。
const RELREF_SHORTCODE_RE = /\{\{[<%</][-\s]*(?!\*?\/?\*)relref\b[^}]*?[%>]\}\}/gi;
function relrefTarget(relPath) {
  return !isArchive(relPath) && relPath.startsWith('docs/content/') && relPath.endsWith('.md');
}
function bareOrCodeRelrefFindings(relPath, text) {
  if (!relrefTarget(relPath)) return [];
  const out = [];
  // bodyLines 已跳过 Front Matter 与 ``` / ~~~ 代码围栏。
  for (const [ln, line] of bodyLines(text)) {
    const spans = inlineCodeSpans(line);
    for (const m of line.matchAll(RELREF_SHORTCODE_RE)) {
      const before = line.slice(0, m.index);
      const after = line.slice(m.index + m[0].length);
      const inCode = spans.some(([s, e]) => m.index >= s && m.index < e);
      const inLink = /\]\($/.test(before) && /^\)/.test(after);
      if (!inCode && inLink) continue; // 合法：]({{< relref ... >}})
      out.push({ line: ln, token: m[0], kind: inCode ? 'CODE' : 'BARE' });
    }
  }
  return out;
}

/** Mermaid 围栏识别器（信息用途，非门禁）：返回命中描述数组。Mermaid 已放开，调用方不再据此报错。 */
function mermaidStaticFindings(relPath, text) {
  if (isArchive(relPath)) return [];
  const out = [];
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    const raw = lines[i];
    const fm = raw.match(/^\s{0,3}([`~]{3,})\s*mermaid\b/i);
    if (fm) { out.push({ line: i + 1, kind: 'MERMAID_FENCE', token: raw.trim() }); continue; }
    const code = stripInlineCode(raw);
    // 未注释转义的短代码：排除 {{</* ... */>}}
    const sc = code.match(/\{\{[<%</][-\s]*(?!\*?\/?\*)mermaid\s*[%>]>\}/i);
    if (sc && !/\{\{<\/?\*/.test(sc[0])) out.push({ line: i + 1, kind: 'MERMAID_SHORTCODE', token: sc[0] });
    // 裸 HTML 容器（非围栏正文）：class 含独立词 mermaid
    if (!fm) {
      const html = code.match(/<(div|pre|figure)\b[^>]*\bclass=["']?[^"'>]*\bmermaid\b[^"'>]*["']?[^>]*>/i);
      if (html) out.push({ line: i + 1, kind: 'MERMAID_RAW_HTML', token: html[0].trim() });
    }
  }
  return out;
}

const HEADING_NUMBER_EXEMPT = new Set(['相关文档', '参考']);

/**
 * 检查 develop/ 文档的 H2/H3 编号连续性。
 * H2 使用 "## N. 标题"，H3 使用 "### N.M 标题"；#### 不编号；
 * 文末 "## 相关文档" / "## 参考" 豁免。
 */
function headingNumberFindings(text) {
  const out = [];
  let expectedH2 = 1;
  let currentH2 = null;
  let expectedH3 = 1;
  let inExempt = false;
  for (const [ln, line] of bodyLines(text)) {
    const h2 = line.match(/^##\s+(.+?)\s*$/);
    if (h2) {
      const title = h2[1];
      if (HEADING_NUMBER_EXEMPT.has(title)) {
        inExempt = true;
        currentH2 = null;
        expectedH3 = 1;
        continue;
      }
      if (inExempt) {
        out.push({ line: ln, message: 'HEADING_NUMBER_SEQUENCE: 豁免章节应位于文末，其后不应再有一级章节' });
      }
      inExempt = false;
      const m = title.match(/^(\d+)\.\s+(.+)$/);
      if (!m) {
        out.push({ line: ln, message: 'HEADING_NUMBER_FORMAT: 一级章节必须写成 "## N. 标题"' });
        currentH2 = null;
        expectedH3 = 1;
        continue;
      }
      const n = Number(m[1]);
      if (n !== expectedH2) {
        out.push({ line: ln, message: `HEADING_NUMBER_SEQUENCE: 一级章节编号应为 ${expectedH2}，实际为 ${n}` });
      }
      expectedH2 = n + 1;
      currentH2 = n;
      expectedH3 = 1;
      continue;
    }
    const h3 = line.match(/^###\s+(.+?)\s*$/);
    if (!h3 || inExempt) continue;
    const title = h3[1];
    const m = title.match(/^(\d+)\.(\d+)\s+(.+)$/);
    if (!m) {
      out.push({ line: ln, message: 'HEADING_NUMBER_FORMAT: 二级章节必须写成 "### N.M 标题"' });
      continue;
    }
    if (currentH2 === null) {
      out.push({ line: ln, message: 'HEADING_NUMBER_SEQUENCE: 二级章节缺少有效的一级章节编号' });
      continue;
    }
    const major = Number(m[1]);
    const minor = Number(m[2]);
    if (major !== currentH2 || minor !== expectedH3) {
      out.push({ line: ln, message: `HEADING_NUMBER_SEQUENCE: 二级章节编号应为 ${currentH2}.${expectedH3}，实际为 ${major}.${minor}` });
    }
    expectedH3 = minor + 1;
  }
  return out;
}

function checkDevelopHeadingNumbers(errors, errorsPush, developRoot = path.join(DOCROOT, 'develop')) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  for (const p of walkMd(developRoot).sort()) {
    if (path.basename(p) === '_index.md') continue;
    const r = rel(p);
    for (const f of headingNumberFindings(readText(p))) push(r, f.line, f.message);
  }
}

function checkStaticRules(errors, errorsPush) {
  const push = errorsPush || ((r, l, m) => errors.push(`${r}:${l}: ${m}`));
  for (const p of walkMd(CONTENT)) {
    const r = rel(p);
    const text = readText(p);
    // A4 三层符号（跳过 Front Matter 与代码围栏）
    if (symbolTarget(r)) {
      for (const [ln, line] of bodyLines(text)) {
        for (const h of scanSymbols(line)) {
          push(r, ln, `THREE_LAYER_SYMBOL[${h.layer}] ${codePoint(h.token)}: ${h.token}`);
        }
      }
    }
    // A5 Mermaid：围栏已放开，识别器仅作信息用途，不再作为错误门禁。
    // A6 词法职责边界（bodyLines 跳过 Front Matter 与代码围栏，Mermaid 节点 ID 不误报）
    for (const [ln, line] of bodyLines(text)) {
      for (const x of boundaryLeaks(r, line)) push(r, ln, `USER_BOUNDARY_LEAK: ${x}`);
      for (const x of sourceCoordLeaks(r, line)) push(r, ln, `SOURCE_LINE_COORD: ${x}`);
      for (const x of internalIdLeaks(r, line)) push(r, ln, `INTERNAL_TASK_OR_STAGE_ID: ${x}`);
    }
    // A8 BARE_OR_CODE_RELREF（裸写 / 反引号包裹短代码回归拦截）
    for (const f of bareOrCodeRelrefFindings(r, text)) push(r, f.line, `BARE_OR_CODE_RELREF[${f.kind}]: ${f.token}`);
    // A7 archive 历史横幅
    if (isArchive(r) && !r.endsWith('/_index.md') && !archiveBannerPresent(text)) {
      push(r, 1, 'ARCHIVE_BANNER_MISSING: 前 20 行缺少历史档案提示');
    }
  }
  // README 三层符号（正文，跳过围栏）
  if (fs.existsSync(README)) {
    const rtext = readText(README);
    for (const [ln, line] of bodyLines(rtext)) {
      for (const h of scanSymbols(line)) push('README.md', ln, `THREE_LAYER_SYMBOL[${h.layer}] ${codePoint(h.token)}: ${h.token}`);
    }
    // Mermaid 已放开：README 中的 mermaid 围栏同样放行。
  }
}

// ============================================================
// 静态门禁入口
// ============================================================
function runStatic() {
  const errors = [];
  checkFrontMatter(errors);
  checkHomeData(errors);
  checkDuplicateH1(errors);
  checkDeprecatedPaths(errors);
  checkRequiredKeyDocs(errors);
  checkRelrefs(errors);
  checkReadmeLinks(errors);
  checkSymlinks(errors);
  checkDirWhitelist(errors);
  checkDevelopDirWhitelist(errors);
  checkDevelopHeadingNumbers(errors);
  checkRelrefAnchors(errors);
  checkDocStatus(errors);
  checkStaticRules(errors);
  if (errors.length) {
    console.log(`文档检查失败，共 ${errors.length} 处问题：`);
    for (const e of errors) console.log(`  - ${e}`);
    process.exitCode = 1;
    return errors;
  }
  const nDocs = walkMd(DOCROOT).length;
  let nRelref = 0;
  for (const p of walkMd(CONTENT)) nRelref += (readText(p).match(/relref\s+/g) || []).length;
  console.log('文档静态检查通过：');
  console.log(`  - ${nDocs} 篇文档 Front Matter 合规（含 title / weight）`);
  console.log('  - OINK 根首页数据文件（docs/data/home.yaml）存在且包含 sections');
  console.log('  - 正文无一级 # 标题（已跳过代码围栏）');
  console.log('  - 无废弃 dev/、develop/cctv/ 与 design/ 路径残留');
  console.log(`  - 关键设计文档存在性守卫：${REQUIRED_KEY_DOCS.length}/${REQUIRED_KEY_DOCS.length} 存在`);
  console.log(`  - ${nRelref} 处 relref 目标全部存在；README 相对链接/图片全部存在`);
  console.log('  - 带 #anchor 的 relref 目标锚点全部存在');
  const statusCounts = docStatusCounts();
  const statusSum = DOC_STATUS_VALUES.size === Object.keys(statusCounts).length - 1
    && [...DOC_STATUS_VALUES].every(v => statusCounts[v] >= 0)
    && [...DOC_STATUS_VALUES].reduce((n, v) => n + statusCounts[v], 0) === statusCounts.total;
  if (!statusSum) errors.push('docs/scripts/check_docs.js: DOC_STATUS_COUNT_MISMATCH: 四态计数不等于受控页面总数');
  console.log(`  - params.doc_status 枚举/顶部 Callout/跨状态引用门禁：${DOC_STATUS_VALUES.size} 态合规`);
  console.log(`  - params.doc_status 四态计数：implemented=${statusCounts.implemented} / partial=${statusCounts.partial} / planned=${statusCounts.planned} / archived=${statusCounts.archived}，合计 ${statusCounts.total}（恒等式${statusSum ? '成立' : '不成立'}）`);
  console.log('  - 逐级 symlink 拦截：无符号链接');
  console.log('  - 目录白名单：docs/content/docs/ 分区目录、develop/ 子目录全部合法');
  console.log('  - develop/ 标题编号（## N. / ### N.M）：连续编号，文末相关文档/参考豁免');
  console.log('  - 三层互斥符号：0（archive 豁免）');
  console.log('  - Mermaid 围栏：放行（静态识别器仅作信息用途，OINK 原生渲染）');
  console.log('  - 词法职责边界与源码行号坐标：0（archive 豁免）');
  console.log('  - relref 写法（BARE_OR_CODE_RELREF）：0（裸写 / 反引号包裹已拦截，archive 豁免）');
  console.log('  - archive 历史横幅：全部存在');
  console.log('MERMAID_STATIC_NOTE: Mermaid 已放行，静态识别器与 DOM 识别器仅作信息用途，不再报错');
  if (!hasHugo() || !process.argv.includes('--check-public')) {
    console.log('HUGO_VERIFICATION: SKIPPED (use --check-public <dir> after hugo build)');
  }
  return errors;
}
function hasHugo() {
  try { const cp = require('node:child_process'); cp.execFileSync('hugo', ['version'], { stdio: 'ignore' }); return true; }
  catch { return false; }
}

module.exports = {
  ROOT, CONTENT, DOCROOT, README, ROOT_AGENTS, DOCS_AGENTS, DEPRECATED, REQUIRED_KEY_DOCS,
  ALLOW_TEXT_PRESENTATION_EP, BLOCK_UNICODE_EMOJI_RE, BLOCK_STATUS_GLYPH_RE, BLOCK_DECORATIVE_SYMBOL_RE,
  scanSymbols, codePoint, fmBlock, walkMd, walkAll, bodyLines, hugoPath, collectResolvable, isUnder, stripInlineCode,
  checkFrontMatter, checkDuplicateH1, checkDeprecatedPaths, checkRequiredKeyDocs, checkRelrefs, checkReadmeLinks,
  checkSymlinks, findUnexpectedDocsSubdirs, checkDirWhitelist, findUnexpectedDevelopSubdirs, checkDevelopDirWhitelist,
  headingNumberFindings, checkDevelopHeadingNumbers,
  isArchive, symbolTarget, USER_LIKE, boundaryLeaks, sourceCoordLeaks, internalIdLeaks,
  relrefTarget, inlineCodeSpans, bareOrCodeRelrefFindings,
  DOC_STATUS_VALUES, STATUS_CALLOUT_PREFIX, docStatusOf, docStatusFindings, docStatusCounts, firstH2Line,
  collectAnchors, checkRelrefAnchors, checkDocStatus, checkCrossStatusRefs,
  archiveBannerPresent, mermaidStaticFindings, checkStaticRules, hasHugo
};

// CLI 分发置于文件末尾（check-public / self-test 在后续段落追加）
function main() {
  const args = process.argv.slice(2);
  if (args[0] === '--self-test') return runSelfTest();
  if (args[0] === '--check-public') return runCheckPublic(args);
  return runStatic();
}

// ============================================================
// B2. 零依赖 HTML 词法扫描器
// 目标：跳过注释 / script / style / textarea / title 原始文本；
//      属性支持 "..." / '...' / 无引号；标签栈跟踪嵌套（不得用贪心正则截断 div）。
// 返回一个扁平 token 数组：{type:'open'|'close'|'void'|'text', tag, attrs, raw, line}
// ============================================================
const RAW_TEXT_TAGS = new Set(['script', 'style', 'textarea', 'title']);
const VOID_TAGS = new Set(['area','base','br','col','embed','hr','img','input','link','meta','param','source','track','wbr']);

function parseAttrs(s) {
  const attrs = {};
  const re = /([^\s=/>]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/g;
  let m;
  while ((m = re.exec(s)) !== null) {
    const key = m[1].toLowerCase();
    const val = m[2] !== undefined ? m[2] : (m[3] !== undefined ? m[3] : (m[4] !== undefined ? m[4] : ''));
    attrs[key] = val;
  }
  return attrs;
}

/** 词法扫描 HTML 为 token 流（不构建 DOM，纯状态机）。 */
function tokenizeHtml(html) {
  const tokens = [];
  let i = 0;
  let line = 1;
  const n = html.length;
  const pushText = (s) => { if (s) tokens.push({ type: 'text', value: s, line }); line += (s.match(/\n/g) || []).length; };
  while (i < n) {
    if (html[i] !== '<') {
      const j = html.indexOf('<', i);
      const end = j === -1 ? n : j;
      pushText(html.slice(i, end));
      i = end;
      continue;
    }
    // 注释
    if (html.startsWith('<!--', i)) {
      const j = html.indexOf('-->', i + 4);
      const end = j === -1 ? n : j + 3;
      const raw = html.slice(i, end);
      tokens.push({ type: 'comment', raw, line });
      line += (raw.match(/\n/g) || []).length;
      i = end;
      continue;
    }
    // doctype / 声明
    if (html.startsWith('<!', i)) {
      const j = html.indexOf('>', i + 2);
      const end = j === -1 ? n : j + 1;
      const raw = html.slice(i, end);
      tokens.push({ type: 'decl', raw, line });
      line += (raw.match(/\n/g) || []).length;
      i = end;
      continue;
    }
    // 结束标签
    const closeMatch = /^<\/([a-zA-Z][a-zA-Z0-9-]*)\s*>/.exec(html.slice(i));
    if (closeMatch) {
      const raw = closeMatch[0];
      tokens.push({ type: 'close', tag: closeMatch[1].toLowerCase(), raw, line });
      i += raw.length;
      continue;
    }
    // 开始标签：手动找到与引号无关的 '>'
    if (/^<[a-zA-Z]/.test(html.slice(i))) {
      let j = i + 1;
      let quote = null;
      for (; j < n; j++) {
        const c = html[j];
        if (quote) { if (c === quote) quote = null; }
        else if (c === '"' || c === "'") quote = c;
        else if (c === '>') break;
      }
      if (j >= n) { pushText(html.slice(i)); i = n; continue; }
      const raw = html.slice(i, j + 1);
      const inner = html.slice(i + 1, j);
      const nameMatch = /^([a-zA-Z][a-zA-Z0-9-]*)/.exec(inner);
      const tag = nameMatch ? nameMatch[1].toLowerCase() : '';
      const attrsRaw = nameMatch ? inner.slice(nameMatch[1].length) : '';
      const selfClose = /\/\s*$/.test(attrsRaw.trim());
      const type = (selfClose || VOID_TAGS.has(tag)) ? 'void' : 'open';
      tokens.push({ type, tag, attrs: parseAttrs(attrsRaw), raw, line });
      line += (raw.match(/\n/g) || []).length;
      i = j + 1;
      // raw text 元素：吞掉原始文本直到对应结束标签（大小写不敏感）
      if (type === 'open' && RAW_TEXT_TAGS.has(tag)) {
        const rest = html.slice(i);
        const re = new RegExp('</' + tag + '\\s*>', 'i');
        const cm = re.exec(rest);
        const rawEnd = cm ? i + cm.index : n;
        const rawText = html.slice(i, rawEnd);
        tokens.push({ type: 'rawtext', tag, value: rawText, line });
        line += (rawText.match(/\n/g) || []).length;
        i = rawEnd;
        if (cm) {
          const closeRaw = cm[0];
          tokens.push({ type: 'close', tag, raw: closeRaw, line });
          i += closeRaw.length;
        }
      }
      continue;
    }
    // 裸 '<'：作为文本
    pushText('<');
    i += 1;
  }
  return tokens;
}

/** 从 token 流还原可见正文文本（排除 rawtext/comment/decl 与所有标签）。 */
function visibleText(tokens) {
  let out = '';
  for (const t of tokens) {
    if (t.type === 'text') out += t.value;
  }
  return out;
}

/** 标签栈：扫描所有 open/close/void，报告未闭合或错配（返回 {balanced, errors}）。 */
function checkTagBalance(tokens) {
  const stack = [];
  const errors = [];
  for (const t of tokens) {
    if (t.type === 'open') stack.push(t);
    else if (t.type === 'close') {
      if (stack.length === 0) errors.push({ line: t.line, msg: `UNEXPECTED_CLOSE: </${t.tag}>` });
      else {
        const top = stack[stack.length - 1];
        if (top.tag === t.tag) stack.pop();
        else {
          const idx = stack.map(x => x.tag).lastIndexOf(t.tag);
          if (idx === -1) errors.push({ line: t.line, msg: `UNMATCHED_CLOSE: </${t.tag}>` });
          else {
            for (let k = stack.length - 1; k > idx; k--) errors.push({ line: stack[k].line, msg: `UNCLOSED: <${stack[k].tag}>` });
            stack.length = idx;
          }
        }
      }
    }
  }
  for (const t of stack) errors.push({ line: t.line, msg: `UNCLOSED_EOF: <${t.tag}>` });
  return { balanced: errors.length === 0, errors };
}

/** 定位正文容器 div.td-content 的 token 区间 [openIdx, closeIdx)；未找到返回 null。 */
function locateContentRegion(tokens) {
  let openIdx = -1;
  let depth = 0;
  for (let i = 0; i < tokens.length; i++) {
    const t = tokens[i];
    if (t.type === 'open' && t.tag === 'div' && /(^|\s)td-content(\s|$)/.test(t.attrs.class || '')) {
      if (openIdx === -1) openIdx = i;
    }
    if (openIdx !== -1 && i >= openIdx) {
      if (t.type === 'open' && t.tag === 'div') depth++;
      else if (t.type === 'close' && t.tag === 'div') {
        depth--;
        if (depth === 0) return { openIdx, closeIdx: i, tokens: tokens.slice(openIdx + 1, i) };
      }
    }
  }
  return null;
}

function hasClass(attrs, cls) {
  return /(^|\s)/.test(attrs.class || '') && new RegExp(`(^|\\s)${cls}(\\s|$)`).test(attrs.class || '');
}

/** 判定页面是否为重定向页：<meta http-equiv="refresh" ...> */
function isRedirectPage(tokens) {
  return tokens.some(t => (t.type === 'void' && t.tag === 'meta') &&
    (t.attrs['http-equiv'] || '').toLowerCase() === 'refresh' && /\burl\s*=/i.test(t.attrs.content || ''));
}

/** 提取重定向目标原始字符串（未解码），无则返回 null。 */
function redirectTargetRaw(tokens) {
  for (const t of tokens) {
    if (t.type === 'void' && t.tag === 'meta' && (t.attrs['http-equiv'] || '').toLowerCase() === 'refresh') {
      const m = /\burl\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/i.exec(t.attrs.content || '');
      if (m) return m[1] !== undefined ? m[1] : (m[2] !== undefined ? m[2] : m[3]);
    }
  }
  return null;
}

// ============================================================
// B3. Mermaid 渲染节点识别（基于 token，信息用途，非门禁）
// ============================================================
// Mermaid 已放开：渲染节点合法，识别器只用于自测验证识别能力，不再作为错误来源。
// isPrintMermaidExempt 保留为兼容导出；B5 资源子路径、B6 重定向校验对 _print/ 照常执行。
function isPrintMermaidExempt(rel) { return rel === '_print' || rel.startsWith('_print/'); }
function detectMermaidNodes(tokens, relPath) {
  if (isArchive(relPath) || isRedirectPage(tokens)) return [];
  const hits = [];
  for (const t of tokens) {
    if (t.type !== 'open' && t.type !== 'void') continue;
    const cls = t.attrs.class || '';
    if (hasClass(t.attrs, 'td-diagram--mermaid')) hits.push({ line: t.line, kind: 'TD_DIAGRAM_MERMAID', raw: t.raw });
    else if (['div', 'pre', 'figure'].includes(t.tag) && hasClass(t.attrs, 'mermaid')) hits.push({ line: t.line, kind: 'MERMAID_CONTAINER', raw: t.raw });
    else if (t.tag === 'code' && hasClass(t.attrs, 'language-mermaid')) hits.push({ line: t.line, kind: 'LANGUAGE_MERMAID', raw: t.raw });
    else if (t.tag === 'svg' && (t.attrs.id || '').startsWith('mermaid-')) hits.push({ line: t.line, kind: 'MERMAID_SVG', raw: t.raw });
  }
  return hits;
}

// ============================================================
// B5. 资源子路径与编码穿越校验
// ============================================================
function assetSrcs(tokens) {
  const out = [];
  for (const t of tokens) {
    if (t.type !== 'open' && t.type !== 'void') continue;
    if (t.tag === 'img' && t.attrs.src) out.push({ kind: 'img', url: t.attrs.src, line: t.line, inBody: true });
    else if (t.tag === 'link' && /stylesheet/i.test(t.attrs.rel || '') && t.attrs.href) out.push({ kind: 'css', url: t.attrs.href, line: t.line, inBody: false });
    else if (t.tag === 'script' && t.attrs.src) out.push({ kind: 'js', url: t.attrs.src, line: t.line, inBody: false });
  }
  return out;
}

/** 检测路径穿越：反斜杠 / NUL / %00 / 解码至多 2 轮后的 %2e %2f %5c / 目录栈上跳。 */
function encodedTraversal(url, decodedRounds = 2) {
  if (/\\|\0|%00/i.test(url)) return true;
  let s = url;
  for (let k = 0; k < decodedRounds; k++) {
    let next;
    try { next = decodeURIComponent(s); } catch { return true; }
    if (next === s) break;
    s = next;
    if (/%2e|%2f|%5c/i.test(s)) return true;
  }
  // 目录栈上跳：把 '..' 视为逃逸（含未编码）
  if (/(^|\/)\.\.(\/|$)/.test(s)) return true;
  return false;
}

function normalizeBasePath(bp) {
  if (!bp) bp = '/livetv/';
  bp = bp.replace(/\/+$/, '');
  return bp;
}

/** 校验单个资源 URL；返回错误描述数组。 */
function checkAssetUrl(url, kind, line, basePath, publicDir, skipDataImg) {
  const errors = [];
  const bp = normalizeBasePath(basePath);
  // data: 仅在正文 <img> 中拦截；主题 chrome 的 data:image/svg+xml 跳过
  if (/^data:/i.test(url)) {
    if (kind === 'img' && !skipDataImg) errors.push(`L${line}: DATA_URI_IMG: 正文 img 使用 data: URI`);
    return errors;
  }
  // 外链（http/https/protocol-relative）不校验本地落点，但仍拒绝编码穿越特征
  const external = /^(https?:)?\/\//i.test(url);
  if (encodedTraversal(url)) { errors.push(`L${line}: PATH_TRAVERSAL: ${url}`); return errors; }
  if (external) return errors;
  if (!url.startsWith(bp + '/') && url !== bp) {
    errors.push(`L${line}: MISSING_SUBPATH_PREFIX: ${url}（应位于 ${bp}/ 下）`);
    return errors;
  }
  let relPath = url.slice(bp.length).replace(/^\/+/, '').split(/[?#]/)[0];
  if (!relPath) { errors.push(`L${line}: EMPTY_ASSET_PATH: ${url}`); return errors; }
  const abs = path.resolve(publicDir, relPath);
  let realAbs;
  try { realAbs = fs.realpathSync(abs); }
  catch { errors.push(`L${line}: ASSET_MISSING: ${url}`); return errors; }
  const realPublic = fs.realpathSync(publicDir);
  if (!isUnder(realPublic, realAbs)) { errors.push(`L${line}: ASSET_OUTSIDE_PUBLIC: ${url}`); return errors; }
  try {
    const st = fs.statSync(realAbs);
    if (!st.isFile() || st.size === 0) errors.push(`L${line}: ASSET_NOT_FILE_OR_EMPTY: ${url}`);
  } catch {
    errors.push(`L${line}: ASSET_MISSING: ${url}`);
  }
  return errors;
}

// ============================================================
// B 构建产物校验入口
// ============================================================
function checkPublicDir(publicDir, basePath = '/livetv/', selfOrigin = null) {
  const out = [];
  if (!fs.existsSync(publicDir) || !fs.statSync(publicDir).isDirectory()) {
    out.push(`PUBLIC_DIR_MISSING: ${publicDir}`);
    return out;
  }
  const htmlFiles = walkAll(publicDir).filter(p => p.toLowerCase().endsWith('.html')).sort();
  // 构建完整性：首页与 404 存在且非空
  for (const must of ['index.html', '404.html']) {
    const p = path.join(publicDir, must);
    if (!fs.existsSync(p) || fs.statSync(p).size === 0) out.push(`BUILD_INCOMPLETE: 缺少或空文件 ${must}`);
  }
  // sitemap / 搜索索引可解析
  for (const name of ['sitemap.xml', 'index.xml']) {
    const p = path.join(publicDir, name);
    if (fs.existsSync(p)) {
      const t = readText(p);
      if (!/^\s*<\?xml/i.test(t) && !/^\s*<urlset/i.test(t) && !/^\s*<rss/i.test(t) && !/^\s*<feed/i.test(t)) {
        out.push(`XML_ROOT_INVALID: ${name}`);
      }
    }
  }
  for (const p of walkAll(publicDir).filter(x => /(^|\/)(offline-search-index[^/]*|search-index[^/]*)\.json$/i.test(rel(x, publicDir)))) {
    // 严格 JSON.parse：不因 OINK/Hugo 输出损坏而弱化；报错附带原始 e.message 便于 CI 定位位置。
    try { const j = JSON.parse(readText(p)); if (!j || (Array.isArray(j) && j.length === 0)) out.push(`JSON_EMPTY: ${rel(p, publicDir)}`); }
    catch (e) { out.push(`JSON_PARSE_ERROR: ${rel(p, publicDir)}: ${e && e.message ? e.message : String(e)}`); }
  }

  const pageInfos = [];
  for (const p of htmlFiles) {
    const r = rel(p, publicDir).split(path.sep).join('/');
    const tokens = tokenizeHtml(readText(p));
    pageInfos.push({ p, r, tokens, isRedirect: isRedirectPage(tokens) });
    // B3 Mermaid 真实节点：Mermaid 已放开，渲染节点合法放行，不再计入错误。
    // detectMermaidNodes 保留作信息识别用途；B5/B6 资源与重定向校验照常执行。
    // B4 正文非空（跳过重定向页与 404）
    if (!isRedirectPage(tokens) && r !== '404.html') {
      const region = locateContentRegion(tokens);
      const isLanding = /^index\.html$/.test(r) && tokens.some(t => (t.type === 'open' || t.type === 'void') && t.tag === 'div' && hasClass(t.attrs, 'td-landing-landing'));
      const isIndex = /(^|\/)index\.html$/.test(r);
      let bodyOk = false;
      if (isLanding) bodyOk = true; // OINK landing 首页静态容器可为空，属正常形态
      else if (region) {
        const txt = visibleText(region.tokens).replace(/\s+/g, ' ').trim();
        // 索引页：正文非空 或 至少 1 个子页卡片 / 有效子页 <a href>
        const cards = region.tokens.filter(t => t.type === 'open' && (hasClass(t.attrs, 'td-content-card') || hasClass(t.attrs, 'td-section-index__card'))).length;
        const childLinks = region.tokens.filter(t => t.type === 'open' && t.tag === 'a' && /^\/livetv\/docs\//.test(t.attrs.href || '')).length;
        bodyOk = txt.length >= 10 || cards >= 1 || childLinks >= 1;
        if (isIndex && !bodyOk) {
          // 索引页回退：整页范围内查找有效子页链接
          const allLinks = tokens.filter(t => t.type === 'open' && t.tag === 'a' && /^\/livetv\/docs\//.test(t.attrs.href || '')).length;
          bodyOk = allLinks >= 1;
        }
      }
      if (!bodyOk) out.push(`${r}: EMPTY_BODY: 未找到非空正文容器或有效子页卡片/链接`);
    }
    // B5 资源子路径
    const skipDataImg = false;
    for (const a of assetSrcs(tokens)) {
      for (const e of checkAssetUrl(a.url, a.kind, a.line, basePath, publicDir, skipDataImg || !a.inBody)) out.push(`${r}: ${e}`);
    }
  }

  // B6 重定向归一化 + 三色 DFS 环检测
  const graph = new Map(); // r -> 归一化目标 r
  const bp = normalizeBasePath(basePath);
  // 站内绝对路径 → 磁盘候选；同源绝对 URL 剥离 origin 后复用同一管线，绝不盲目放行。
  const resolveInternalTarget = (r, target, rawForMsg) => {
    if (!(target.startsWith(bp + '/') || target === bp)) {
      out.push(`${r}: REDIRECT_BASEPATH_MISMATCH: ${rawForMsg}`); return null;
    }
    let targetPath = target.split(/[?#]/)[0].replace(/\/+$/, '');
    if (!targetPath) targetPath = bp + '/';
    // Pretty URL：无扩展名 → <path>/index.html；末尾 / → index.html
    let candidate;
    if (/\.[a-zA-Z0-9]+$/.test(targetPath)) candidate = targetPath.slice(bp.length).replace(/^\/+/, '');
    else candidate = targetPath.slice(bp.length).replace(/^\/+/, '') + '/index.html';
    const abs = path.resolve(publicDir, candidate);
    if (!fs.existsSync(abs) || fs.statSync(abs).size === 0) { out.push(`${r}: REDIRECT_TARGET_MISSING: ${rawForMsg} -> ${candidate}`); return null; }
    let realAbs;
    try { realAbs = fs.realpathSync(abs); }
    catch { out.push(`${r}: REDIRECT_TARGET_MISSING: ${rawForMsg} -> ${candidate}`); return null; }
    if (!isUnder(fs.realpathSync(publicDir), realAbs)) { out.push(`${r}: REDIRECT_OUTSIDE_PUBLIC: ${rawForMsg}`); return null; }
    return candidate;
  };
  for (const { r, tokens } of pageInfos) {
    const rawTarget = redirectTargetRaw(tokens);
    if (rawTarget === null) continue;
    // 编码穿越校验先于 new URL() 对原始串执行（拒绝 \ / NUL / %00 / 2 轮解码后的 %2e %2f %5c / 目录上跳）
    if (encodedTraversal(rawTarget)) { out.push(`${r}: REDIRECT_TRAVERSAL: ${rawTarget}`); continue; }
    let internalTarget = rawTarget;
    const absUrl = /^(https?:)\/\//i.test(rawTarget);
    const protoRel = /^\/\//.test(rawTarget);
    if (absUrl || protoRel) {
      let parsed;
      try { parsed = new URL(absUrl ? rawTarget : (selfOrigin ? selfOrigin + rawTarget.slice(1) : rawTarget)); }
      catch { out.push(`${r}: REDIRECT_EXTERNAL_UNVERIFIED: ${rawTarget}`); continue; }
      // 仅当确知 selfOrigin 且目标同源时剥离 origin；否则记「待核」，绝不直接放行。
      if (!selfOrigin || parsed.origin !== selfOrigin) { out.push(`${r}: REDIRECT_EXTERNAL_UNVERIFIED: ${rawTarget}`); continue; }
      const bpNorm = normalizeBasePath(basePath);
      if (!(parsed.pathname.startsWith(bpNorm + '/') || parsed.pathname === bpNorm)) {
        out.push(`${r}: REDIRECT_MISSING_SUBPATH_PREFIX: ${rawTarget}`); continue;
      }
      internalTarget = parsed.pathname + parsed.search + parsed.hash;
      if (encodedTraversal(internalTarget)) { out.push(`${r}: REDIRECT_TRAVERSAL: ${rawTarget}`); continue; }
    }
    const candidate = resolveInternalTarget(r, internalTarget, rawTarget);
    if (candidate === null) continue;
    graph.set(r, candidate);
  }
  const color = new Map();
  const stackArr = [];
  let cycleFound = false;
  function dfs(node) {
    color.set(node, 1);
    stackArr.push(node);
    const nxt = graph.get(node);
    if (nxt && graph.has(nxt)) {
      if (color.get(nxt) === 1) {
        const at = stackArr.indexOf(nxt);
        out.push(`REDIRECT_CYCLE: ${stackArr.slice(at).concat(nxt).join(' -> ')}`);
        cycleFound = true;
      } else if (!color.get(nxt)) dfs(nxt);
    }
    stackArr.pop();
    color.set(node, 2);
  }
  for (const k of graph.keys()) if (!color.get(k)) dfs(k);
  // 链长上限 5
  for (const k of graph.keys()) {
    let cur = k, hops = 0, seen = new Set();
    while (graph.has(cur) && !seen.has(cur)) { seen.add(cur); cur = graph.get(cur); hops++; }
    if (graph.has(cur) && hops > 5) { out.push(`REDIRECT_CHAIN_TOO_LONG: ${k} (>5 hops)`); break; }
  }
  return out;
}

// ============================================================
// C. --self-test 内置测试套件（node:assert/strict）
// ============================================================
function runSelfTest() {
  const results = [];
  const group = (name, fn) => {
    const before = results.length;
    try { fn(); results.push(`[PASS] ${name}`); }
    catch (e) { results.push(`[FAIL] ${name}: ${e && e.message ? e.message : String(e)}`); process.exitCode = 1; }
    return results.length > before;
  };
  // 临时目录工具（仅写 os.tmpdir()）
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'livetv-checkdocs-'));
  try {
    group('C1 runtime & standard-library-only', () => {
      assert.equal(typeof process.version, 'string');
      assert.ok(/^v\d+/.test(process.version));
      const src = readText(__filename);
      assert.ok(!/require\(['"](?!node:)[a-zA-Z][^'"]*['"]\)/.test(src.replace(/require\(['"]\.\/[^'"]+['"]\)/g, '')), '出现非 node: 内置依赖');
    });

    group('C2 Emoji 三层互斥（9 组正/负向）', () => {
      // ✅ U+2705 属层1（Extended_Pictographic）
      assert.ok(scanSymbols('✅').some(h => h.layer === 'BLOCK_UNICODE_EMOJI'));
      // ⚠️ = U+26A0 + FE0F
      assert.ok(scanSymbols('⚠️').some(h => h.layer === 'BLOCK_UNICODE_EMOJI'));
      // ☑ U+2611 仅命中层1，不得进层2
      const tickBox = scanSymbols('☑');
      assert.ok(tickBox.every(h => h.layer === 'BLOCK_UNICODE_EMOJI'));
      assert.ok(!tickBox.some(h => h.layer === 'BLOCK_STATUS_GLYPH'));
      // ✓ U+2713 / ☐ U+2610 层2
      assert.ok(scanSymbols('✓').some(h => h.layer === 'BLOCK_STATUS_GLYPH'));
      assert.ok(scanSymbols('☐').some(h => h.layer === 'BLOCK_STATUS_GLYPH'));
      // ★ U+2605 层3
      assert.ok(scanSymbols('★').some(h => h.layer === 'BLOCK_DECORATIVE_SYMBOL'));
      // 白名单单码位文本符号
      for (const s of ['©', '®', '™', '↔', '↕', '▶', '◀', '▪', '▫']) assert.equal(scanSymbols(s).length, 0, `${s} 应豁免`);
      // 区域指示符成对 / 单码位均命中层1
      assert.ok(scanSymbols('🇨🇳').length > 0);
      assert.ok(scanSymbols('🇺').length > 0);
      // VS16 单独命中
      assert.ok(scanSymbols('\uFE0F').some(h => h.layer === 'BLOCK_UNICODE_EMOJI'));
      // 三层互不重复：同一 token 不落两层
      for (const s of ['✅', '⚠️', '☑', '✓', '★', '🇨🇳']) {
        const layers = new Set(scanSymbols(s).map(h => h.layer));
        const rules = [layers.has('BLOCK_UNICODE_EMOJI'), layers.has('BLOCK_STATUS_GLYPH'), layers.has('BLOCK_DECORATIVE_SYMBOL')].filter(Boolean).length;
        assert.ok(rules <= 1, `${s} 同时命中多层`);
      }
    });

    group('C3 symlink 拦截（含内部父目录绕过复现）', () => {
      const outside = path.join(tmpRoot, 'outside.md');
      fs.writeFileSync(outside, '# 外部\n');
      const repo = path.join(tmpRoot, 'repo');
      const sub = path.join(repo, 'docs', 'content', 'docs', 'deep');
      fs.mkdirSync(sub, { recursive: true });
      fs.writeFileSync(path.join(sub, 'a.md'), '---\ntitle: A\nweight: 1\n---\n');
      const linkPath = path.join(sub, 'link.md');
      fs.symlinkSync(outside, linkPath);
      const errs = [];
      checkSymlinks(errs, (r, l, m) => errs.push(`${r}:${l}:${m}`), path.join(repo, 'docs', 'content'), repo);
      assert.ok(errs.some(e => /SYMLINK/.test(e)), '未检出符号链接');
    });

    group('C4 静态规则矩阵（目录白名单/职责边界/横幅/内部编号）', () => {
      assert.deepEqual(findUnexpectedDocsSubdirs(DOCROOT), []);
      // develop/ 子目录白名单：真实仓库仅 data / player / ui / testing；合成目录下多余子目录被检出。
      assert.ok(ALLOWED_DEVELOP_SUBDIRS.has('testing'), 'testing 未列入 develop 子目录白名单');
      assert.deepEqual(findUnexpectedDevelopSubdirs(), [], '真实 develop/ 含越界子目录');
      const synthDev = path.join(tmpRoot, 'develop-wl');
      fs.mkdirSync(path.join(synthDev, 'data'), { recursive: true });
      fs.mkdirSync(path.join(synthDev, 'bogus'), { recursive: true });
      const synthBad = findUnexpectedDevelopSubdirs(synthDev);
      assert.equal(synthBad.length, 1, '越界 develop 子目录未检出');
      assert.ok(synthBad[0].endsWith('develop-wl/bogus'), '检出的不是越界子目录');
      // 废弃路径真实文件自测：拦截 docs/AGENTS.md、home.yaml、develop/ 残留物理路径；放行 archive/ 正文与 YAML aliases。
      assert.ok(DEPRECATED.includes('docs/content/docs/dev/'));
      assert.ok(DEPRECATED.includes('docs/content/docs/develop/cctv/'));
      assert.ok(DEPRECATED.includes('docs/content/docs/design/'));
      const synthDep = path.join(tmpRoot, 'dep-repo');
      const writeDep = (rr, ss) => { const p = path.join(synthDep, rr); fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, ss); };
      writeDep('docs/AGENTS.md', '旧路径 docs/content/docs/design/foo.md\n');
      writeDep('docs/data/home.yaml', 'note: "docs/content/docs/design/bar.md"\n');
      writeDep('docs/content/docs/develop/bad.md', '---\ntitle: B\nweight: 1\n---\n残留 docs/content/docs/design/baz.md\n');
      writeDep('docs/content/docs/archive/hist.md', '---\ntitle: H\nweight: 1\n---\n> 历史档案\n提及 docs/content/docs/design/old.md\n');
      writeDep('docs/content/docs/develop/roadmap.md', '---\ntitle: R\nweight: 1\naliases: ["/docs/design", "/docs/design/epg"]\n---\n正文合规\n');
      const depErrs = [];
      checkDeprecatedPaths(depErrs, null, synthDep);
      assert.ok(depErrs.some(e => e.startsWith('docs/AGENTS.md:')), 'docs/AGENTS.md 残留物理路径未拦截');
      assert.ok(depErrs.some(e => e.startsWith('docs/data/home.yaml:')), 'docs/data/home.yaml 残留物理路径未拦截');
      assert.ok(depErrs.some(e => e.startsWith('docs/content/docs/develop/bad.md:')), 'develop/ 残留物理路径未拦截');
      assert.ok(!depErrs.some(e => e.startsWith('docs/content/docs/archive/hist.md:')), 'archive/ 正文历史路径不应误报');
      assert.ok(!depErrs.some(e => e.startsWith('docs/content/docs/develop/roadmap.md:')), '合法 /docs/design alias 不应触发废弃目录检查');
      assert.ok(boundaryLeaks('docs/content/docs/introduction.md', '见 TvPlayerActivity.kt 与 app/src/main').length >= 2);
      assert.equal(boundaryLeaks('docs/content/docs/archive/old.md', 'TvPlayerActivity.kt').length, 0);
      assert.ok(sourceCoordLeaks('docs/content/docs/develop/architecture.md', '见 Foo.kt:12 与 Bar.kt:20-25').length >= 2);
      assert.ok(sourceCoordLeaks('docs/content/docs/develop/roadmap.md', '见 Zoom.gradle:7').length >= 1);
      assert.ok(sourceCoordLeaks('docs/content/docs/introduction.md', '位于（:58）').length >= 1);
      assert.equal(sourceCoordLeaks('docs/content/docs/archive/old.md', '见 Foo.kt:12（:58）').length, 0);
      assert.ok(internalIdLeaks('docs/content/docs/introduction.md', 'P1-8 与 B12 与 阶段 5.5').length >= 3);
      assert.ok(archiveBannerPresent('---\ntitle: X\nweight: 1\n---\n\n> 历史档案，仅作参考'));
      assert.ok(!archiveBannerPresent('---\ntitle: X\nweight: 1\n---\n\n正文'));
      // BARE_OR_CODE_RELREF：合法可读链接放行；裸写 / 反引号包裹拦截；围栏与 archive 豁免。
      const rp = 'docs/content/docs/guide/installation.md';
      assert.equal(bareOrCodeRelrefFindings(rp, '见[安装]({{< relref "/docs/install" >}})一页。').length, 0, '合法链接被误报');
      assert.ok(bareOrCodeRelrefFindings(rp, '见 {{< relref "/docs/install" >}} 一页。').some(f => f.kind === 'BARE'), '裸写未拦截');
      assert.ok(bareOrCodeRelrefFindings(rp, '见 `{{< relref "/docs/install" >}}` 一页。').some(f => f.kind === 'CODE'), '反引号包裹未拦截');
      assert.ok(bareOrCodeRelrefFindings(rp, '见 {{% relref "/docs/install" %}} 一页。').some(f => f.kind === 'BARE'), '百分号短代码裸写未拦截');
      assert.equal(bareOrCodeRelrefFindings(rp, '```md\n{{< relref "/docs/install" >}}\n```').length, 0, '代码围栏未豁免');
      assert.equal(bareOrCodeRelrefFindings('docs/content/docs/archive/old.md', '{{< relref "/docs/install" >}}').length, 0, 'archive 未豁免');
      assert.equal(bareOrCodeRelrefFindings('README.md', '{{< relref "/docs/install" >}}').length, 0, 'README 不在门禁范围');
      // 注释短代码 {{</* ... */>}} 不被识别为 relref。
      assert.equal(bareOrCodeRelrefFindings(rp, '{{</* relref "/docs/install" */>}}').length, 0, '注释短代码被误报');
      // develop/ 标题编号：H2/H3 连续编号，文末相关文档/参考豁免。
      const goodHeadings = '## 1. 总览\n### 1.1 细节\n### 1.2 细节\n## 2. 收尾\n## 相关文档\n';
      assert.equal(headingNumberFindings(goodHeadings).length, 0, '合法标题编号被误报');
      const badHeadings = '## 1. 总览\n### 1.2 跳号\n## 3. 跨号\n';
      const badHeadingHits = headingNumberFindings(badHeadings);
      assert.ok(badHeadingHits.some(f => /HEADING_NUMBER_SEQUENCE/.test(f.message)), '标题编号跳号未拦截');
      assert.ok(headingNumberFindings('## 1. 总览\n### 1.1.1 细节\n').some(f => /HEADING_NUMBER_FORMAT/.test(f.message)), 'H3 编号格式错误未拦截');
      assert.ok(headingNumberFindings('## 1. 总览\n### 1.1 细节\n## 参考\n## 2. 多余章节\n').some(f => /豁免章节应位于文末/.test(f.message)), '豁免章节后仍有章节未拦截');
      // params.doc_status 门禁：四态枚举、顶部 Callout、archive 一致性、跨状态引用上下文。
      const okImplemented = '---\ntitle: A\nweight: 1\nparams:\n  doc_status: implemented\n---\n\n## 1. 现状\n正文\n';
      const okPlanned = '---\ntitle: B\nweight: 1\nparams:\n  doc_status: planned\n---\n\n> [!IMPORTANT] 规划中\n>\n> 尚未实现\n\n## 1. 设计\n正文\n';
      const okArchived = '---\ntitle: C\nweight: 1\nparams:\n  doc_status: archived\n---\n\n> [!NOTE] 已归档\n>\n> 历史档案\n\n## 1. 记录\n正文\n';
      assert.equal(docStatusFindings('docs/content/docs/develop/a.md', okImplemented).length, 0, 'implemented 合规页被误报');
      assert.equal(docStatusFindings('docs/content/docs/develop/b.md', okPlanned).length, 0, 'planned 合规页被误报');
      assert.equal(docStatusFindings('docs/content/docs/archive/c.md', okArchived).length, 0, 'archive 合规页被误报');
      assert.ok(docStatusFindings('docs/content/docs/develop/missing.md', '---\ntitle: D\nweight: 1\n---\n\n## 1. 现状\n').some(f => /DOC_STATUS_MISSING/.test(f.message)), '缺失状态未拦截');
      assert.ok(docStatusFindings('docs/content/docs/develop/bad.md', okPlanned.replace('planned', 'unknown')).some(f => /DOC_STATUS_INVALID/.test(f.message)), '非法状态未拦截');
      assert.ok(docStatusFindings('docs/content/docs/develop/no-callout.md', okPlanned.replace('> [!IMPORTANT] 规划中\n>\n> 尚未实现\n', '')).some(f => /DOC_STATUS_CALLOUT_MISSING/.test(f.message)), '缺失顶部状态 Callout 未拦截');
      assert.ok(docStatusFindings('docs/content/docs/archive/mismatch.md', okImplemented).some(f => /DOC_STATUS_ARCHIVE_MISMATCH/.test(f.message)), 'archive 状态错配未拦截');
      assert.ok(docStatusFindings('docs/content/docs/develop/leak.md', okImplemented.replace('## 1. 现状', '> [!IMPORTANT] 规划中\n>\n> 尚未实现\n\n## 1. 现状')).some(f => /DOC_STATUS_IMPLEMENTED_LEAK/.test(f.message)), 'implemented 页面残留规划 Callout 未拦截');
      const synthStatusRoot = path.join(tmpRoot, 'status-ref');
      const writeStatus = (rr, ss) => { const p = path.join(synthStatusRoot, rr); fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, ss); };
      writeStatus('docs/content/docs/develop/main.md', okImplemented.replace('## 1. 现状', '见[弹幕设计]({{< relref "/docs/develop/ui/danmaku" >}})。\n\n## 1. 现状'));
      writeStatus('docs/content/docs/develop/ui/danmaku.md', okPlanned);
      const crossErrs = [];
      checkCrossStatusRefs(crossErrs, null, path.join(synthStatusRoot, 'docs/content'));
      assert.equal(crossErrs.length, 1, 'implemented 直引 planned 未拦截');
      const okPartial = '---\ntitle: P\nweight: 1\nparams:\n  doc_status: partial\n---\n\n> [!WARNING] 部分实现\n>\n> 仅部分落地\n\n## 1. 现状\n正文\n';
      assert.equal(docStatusFindings('docs/content/docs/develop/p.md', okPartial).length, 0, 'partial 合规页被误报');
      assert.ok(docStatusFindings('docs/content/docs/develop/p2.md', okPartial.replace('> [!WARNING] 部分实现\n', '')).some(f => /DOC_STATUS_CALLOUT_MISSING/.test(f.message)), 'partial 缺失顶部状态 Callout 未拦截');
      assert.ok(docStatusFindings('docs/content/docs/develop/leak2.md', okImplemented.replace('## 1. 现状', '> [!NOTE] 已归档\n>\n> 历史档案\n\n## 1. 现状')).some(f => /DOC_STATUS_IMPLEMENTED_LEAK/.test(f.message)), 'implemented 残留已归档 Callout 未拦截');
      const doubleBanner = okArchived.replace('> [!NOTE] 已归档\n>\n> 历史档案\n\n', '> [!NOTE] 已归档\n>\n> 历史档案\n\n> [!WARNING]+ 历史档案\n> 另一份横幅\n\n');
      assert.ok(docStatusFindings('docs/content/docs/archive/double.md', doubleBanner).some(f => /DOC_STATUS_DOUBLE_BANNER/.test(f.message)), '顶部双横幅未拦截');
      const counts = docStatusCounts(path.join(synthStatusRoot, 'docs/content'));
      assert.equal(counts.implemented, 1, 'implemented 计数错误');
      assert.equal(counts.planned, 1, 'planned 计数错误');
      assert.equal(counts.partial, 0, 'partial 计数错误');
      assert.equal(counts.archived, 0, 'archived 计数错误');
      assert.equal(counts.total, 2, '受控页面总数错误');
      assert.equal(['implemented', 'partial', 'planned', 'archived'].reduce((n, k) => n + counts[k], 0), counts.total, '四态计数恒等式不成立');
      writeStatus('docs/content/docs/develop/context-ok.md', okImplemented.replace('## 1. 现状', '规划中的[弹幕设计]({{< relref "/docs/develop/ui/danmaku" >}})尚待实施。\n\n## 1. 现状'));
      const ctxErrs = [];
      checkCrossStatusRefs(ctxErrs, null, path.join(synthStatusRoot, 'docs/content'));
      assert.equal(ctxErrs.filter(e => e.includes('context-ok.md')).length, 0, '含明确规划上下文的 implemented 引用被误报');
      assert.equal(docStatusOf(okPlanned), 'planned', 'docStatusOf 解析失败');
      assert.equal(firstH2Line(okPlanned), 12, 'firstH2Line 行号错误');
      assert.ok(collectAnchors(path.join(synthStatusRoot, 'docs/content')).size === 3, '锚点采集数量错误');
    });

    group('C5 check-public 合成产物（Mermaid 放行/PrettyURL/环/嵌套 div/严格JSON/archive/_print/同源绝对重定向）', () => {
      const pub = path.join(tmpRoot, 'public');
      const bp = '/livetv/';
      fs.mkdirSync(path.join(pub, 'docs', 'sub'), { recursive: true });
      const write = (r, s) => { const p = path.join(pub, r); fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, s); };
      write('index.html', '<html><body><div class=td-landing-landing data-td-landing></div></body></html>');
      write('404.html', '<div class=td-content>404 页面不存在。</div>');
      // 干净内容页：嵌套 div + 有效正文
      write('docs/ok/index.html', '<div class=td-content><div class=inner><p>这是一段足够长度的正文内容用于非空判定。</p></div></div>');
      // Mermaid 真实节点（无引号属性）
      write('docs/diagram/index.html', '<div class=td-content><p>正文内容足够长用于非空判定通过。</p><figure class=td-diagram--mermaid data-td-diagram></figure></div>');
      // 注释与 script 内的伪 mermaid 不应命中
      write('docs/comment/index.html', '<div class=td-content><!-- <div class=mermaid> --><p>正文内容足够长用于非空判定通过。</p><script>var x="<code class=language-mermaid>";</script></div>');
      // 重定向 3 节点环：A -> B -> C -> A（Pretty URL）
      write('docs/ra/index.html', '<meta http-equiv=refresh content="0; url=/livetv/docs/rb/">');
      write('docs/rb/index.html', '<meta http-equiv=refresh content="0; url=/livetv/docs/rc/">');
      write('docs/rc/index.html', '<meta http-equiv=refresh content="0; url=/livetv/docs/ra/">');
      const errs = checkPublicDir(pub, bp);
      assert.ok(!errs.some(e => /MERMAID_RENDER_NODE/.test(e)), 'Mermaid 渲染节点已放行，不应报错');
      assert.ok(detectMermaidNodes(tokenizeHtml('<figure class=td-diagram--mermaid data-td-diagram></figure>'), 'docs/x/index.html').some(h => h.kind === 'TD_DIAGRAM_MERMAID'), '识别器仍应识别 Mermaid 节点');
      assert.ok(!errs.some(e => /^index\.html: EMPTY_BODY/.test(e)), 'landing 首页被误判为空');
      assert.ok(!errs.some(e => /docs\/comment.*MERMAID/.test(e)), '注释/script 内伪 Mermaid 不应误报');
      assert.ok(!errs.some(e => /docs\/ok.*EMPTY_BODY/.test(e)), '嵌套 div 正文被误判为空');
      assert.ok(errs.some(e => /REDIRECT_CYCLE/.test(e)), '未检出 3 节点重定向环');
      // 编码穿越资源
      write('docs/trav/index.html', '<div class=td-content><p>正文内容足够长用于非空判定通过。</p><img src="/livetv/%2e%2e/%2e%2e/etc/passwd"></div>');
      const errs2 = checkPublicDir(pub, bp);
      assert.ok(errs2.some(e => /docs\/trav.*PATH_TRAVERSAL/.test(e)), '未检出编码穿越资源');
      // 缺子路径前缀
      write('docs/noprefix/index.html', '<div class=td-content><p>正文内容足够长用于非空判定通过。</p><img src="/a.png"></div>');
      const errs3 = checkPublicDir(pub, bp);
      assert.ok(errs3.some(e => /docs\/noprefix.*MISSING_SUBPATH_PREFIX/.test(e)), '未检出缺前缀资源');

      // 测试 A：严格 JSON 防回归——损坏的 offline-search-index 必须报 JSON_PARSE_ERROR 且附带原始错误。
      const pubA = path.join(tmpRoot, 'public-badjson');
      const writeA = (rr, ss) => { const p = path.join(pubA, rr); fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, ss); };
      writeA('index.html', '<div class=td-landing-landing data-td-landing></div>');
      writeA('404.html', '<div class=td-content>404 页面不存在。</div>');
      writeA('offline-search-index.zh-cn.bad.json', '{"broken": '); // 截断 + 非法引号的 JSON
      const errsA = checkPublicDir(pubA, bp);
      assert.ok(errsA.some(e => /JSON_PARSE_ERROR: offline-search-index\.zh-cn\.bad\.json:/.test(e)), 'A: 损坏索引未报 JSON_PARSE_ERROR');
      assert.ok(errsA.some(e => /JSON_PARSE_ERROR: offline-search-index\.zh-cn\.bad\.json: .+/.test(e)), 'A: 报错未附带原始 e.message');

      // 测试 B：真实 docs/archive/ 路径格式防回归——archive 精确豁免，非 archive 精确报错。
      const pubB = path.join(tmpRoot, 'public-archive');
      const writeB = (rr, ss) => { const p = path.join(pubB, rr); fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, ss); };
      const mermaidHtml = '<div class=td-content><p>这是足够长度的正文内容用于非空判定通过测试。</p><figure class=td-diagram--mermaid data-td-diagram></figure></div>';
      writeB('index.html', '<div class=td-landing-landing data-td-landing></div>');
      writeB('404.html', '<div class=td-content>404 页面不存在。</div>');
      writeB('docs/archive/mgtv-gap-report/index.html', mermaidHtml);
      writeB('docs/architecture/index.html', mermaidHtml);
      const errsB = checkPublicDir(pubB, bp);
      assert.ok(!errsB.some(e => /MERMAID_RENDER_NODE/.test(e)), 'B: Mermaid 渲染节点在 archive 与非 archive 均放行');

      // 测试 C：_print/ 窄豁免边界——B3 Mermaid 豁免，但 B5 资源子路径校验照常执行。
      const pubC = path.join(tmpRoot, 'public-print');
      const writeC = (rr, ss) => { const p = path.join(pubC, rr); fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, ss); };
      writeC('index.html', '<div class=td-landing-landing data-td-landing></div>');
      writeC('404.html', '<div class=td-content>404 页面不存在。</div>');
      writeC('_print/docs/index.html', '<div class=td-content><p>这是足够长度的正文内容用于非空判定通过测试。</p><figure class=td-diagram--mermaid data-td-diagram></figure><img src="/bad.png"></div>');
      const errsC = checkPublicDir(pubC, bp);
      assert.ok(!errsC.some(e => /_print\/docs\/index.*MERMAID_RENDER_NODE/.test(e)), 'C: _print 打印页 Mermaid 放行');
      assert.ok(errsC.some(e => /_print\/docs\/index.*MISSING_SUBPATH_PREFIX/.test(e)), 'C: _print 页 B5 资源校验仍照常执行');

      // 测试 D：同源绝对重定向完整内部验证（--base-url + --base-path）。
      const baseUrl = 'https://arbaleast.github.io/livetv/';
      const selfOriginD = new URL(baseUrl).origin;
      const pubD = path.join(tmpRoot, 'public-redirect');
      const writeD = (rr, ss) => { const p = path.join(pubD, rr); fs.mkdirSync(path.dirname(p), { recursive: true }); fs.writeFileSync(p, ss); };
      const bodyHtml = '<div class=td-content><p>这是足够长度的正文内容用于非空判定通过测试。</p></div>';
      writeD('index.html', '<div class=td-landing-landing data-td-landing></div>');
      writeD('404.html', '<div class=td-content>404 页面不存在。</div>');
      writeD('docs/roadmap/index.html', bodyHtml);
      // D1 同源绝对 alias 指向存在的目标 → 该页不产生任何错误（近似 0 错误）。
      writeD('docs/okalias/index.html', '<meta http-equiv="refresh" content="0; url=https://arbaleast.github.io/livetv/docs/roadmap/">');
      const errsD1 = checkPublicDir(pubD, bp, selfOriginD);
      assert.ok(!errsD1.some(e => /docs\/okalias\/index\.html/.test(e)), 'D1: 同源绝对 alias 合法目标被误报');
      // D2 同源绝对指向不存在目标 → 报目标缺失（证明未盲目放行）。
      writeD('docs/ghostalias/index.html', '<meta http-equiv="refresh" content="0; url=https://arbaleast.github.io/livetv/docs/ghost/">');
      const errsD2 = checkPublicDir(pubD, bp, selfOriginD);
      assert.ok(errsD2.some(e => /docs\/ghostalias\/index\.html.*REDIRECT_TARGET_MISSING/.test(e)), 'D2: 同源绝对不存在目标未报缺失');
      // D3 三节点同源绝对 URL 环 → 检出 REDIRECT_CYCLE。
      writeD('docs/ca/index.html', '<meta http-equiv="refresh" content="0; url=https://arbaleast.github.io/livetv/docs/cb/">');
      writeD('docs/cb/index.html', '<meta http-equiv="refresh" content="0; url=https://arbaleast.github.io/livetv/docs/cc/">');
      writeD('docs/cc/index.html', '<meta http-equiv="refresh" content="0; url=https://arbaleast.github.io/livetv/docs/ca/">');
      const errsD3 = checkPublicDir(pubD, bp, selfOriginD);
      assert.ok(errsD3.some(e => /REDIRECT_CYCLE/.test(e)), 'D3: 同源绝对 3 节点重定向环未检出');
      // D4 真正外域 → REDIRECT_EXTERNAL_UNVERIFIED。
      writeD('docs/ext/index.html', '<meta http-equiv="refresh" content="0; url=https://example.com/other">');
      const errsD4 = checkPublicDir(pubD, bp, selfOriginD);
      assert.ok(errsD4.some(e => /docs\/ext\/index\.html.*REDIRECT_EXTERNAL_UNVERIFIED/.test(e)), 'D4: 外域重定向未记待核');
    });
  } finally {
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
  console.log('RUNTIME: node=' + process.version + ' unicode=ok');
  for (const r of results) console.log(r);
  const failed = results.filter(r => r.startsWith('[FAIL]')).length;
  console.log(`SELFTEST: ${results.length - failed}/${results.length} groups passed`);
  if (failed) process.exitCode = 1;
  return results;
}

/** 从 docs/hugo.yml 的 baseURL: 行推导站点 origin；读取/解析失败返回 null。 */
function selfOriginFromHugo() {
  try {
    const t = readText(path.join(ROOT, 'docs', 'hugo.yml'));
    const m = /^\s*baseURL\s*:\s*(\S+)/m.exec(t);
    if (!m) return null;
    return new URL(m[1].replace(/^['"]|['"]$/g, '')).origin;
  } catch { return null; }
}

function runCheckPublic(args) {
  const dirIdx = args.indexOf('--check-public');
  const bpIdx = args.indexOf('--base-path');
  const buIdx = args.indexOf('--base-url');
  const publicDir = dirIdx >= 0 ? args[dirIdx + 1] : null;
  if (!publicDir) { console.error('用法：node check_docs.js --check-public <publicDir> [--base-url <url>] [--base-path <path>]'); process.exitCode = 1; return []; }

  // --base-url 推导 origin；未显式传 --base-path 时用其 pathname，否则沿用默认 /livetv/。
  let selfOrigin = null;
  let pathFromUrl = null;
  if (buIdx >= 0 && args[buIdx + 1]) {
    try { const u = new URL(args[buIdx + 1]); selfOrigin = u.origin; pathFromUrl = u.pathname; }
    catch { /* 无效 base-url：忽略，回退到 hugo.yml */ }
  }
  if (selfOrigin === null) selfOrigin = selfOriginFromHugo();
  const basePath = bpIdx >= 0 ? args[bpIdx + 1] : (pathFromUrl || '/livetv/');

  const errors = checkPublicDir(path.resolve(publicDir), basePath, selfOrigin);
  if (errors.length) {
    console.log(`构建产物校验失败，共 ${errors.length} 处问题：`);
    for (const e of errors) console.log(`  - ${e}`);
    process.exitCode = 1;
  } else {
    console.log(`构建产物校验通过：${publicDir}（base-path=${basePath}，self-origin=${selfOrigin || 'unknown'}）`);
    console.log('  - 首页 / 404 完整，sitemap / 搜索索引可解析（严格 JSON.parse）');
    console.log('  - Mermaid 渲染节点：放行（OINK 原生渲染，识别器仅作信息用途）');
    console.log('  - 正文非空、资源子路径、同源绝对重定向内部验证与环检测：全部通过');
  }
  return errors;
}

module.exports = {
  ...module.exports,
  tokenizeHtml, parseAttrs, visibleText, checkTagBalance, locateContentRegion, hasClass,
  isRedirectPage, redirectTargetRaw, detectMermaidNodes, assetSrcs, encodedTraversal,
  normalizeBasePath, checkAssetUrl, checkPublicDir, runSelfTest, runCheckPublic,
  isPublicArchivePath, isPrintMermaidExempt, readText
};

if (require.main === module) main();
