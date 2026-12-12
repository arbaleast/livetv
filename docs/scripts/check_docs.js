#!/usr/bin/env node
/**
 * LiveTV 文档静态检查（零外部依赖，仅用 Node.js 标准库）。
 *
 * 校验项：
 *   1. docs/content/docs/*.md（不含 _index.md）具备 YAML Front Matter 且含 title、weight；
 *   2. docs/content/docs/ 递归下所有 md 正文（跳过 Front Matter 与代码围栏）无一级 `# ` 标题；
 *   3. docs/content/、README.md、AGENTS.md 无废弃的 guide/、dev/ 二级目录路径引用；
 *   4. 所有 relref 目标与 README.md 中的相对链接/图片均真实存在。
 *
 * 任何错误打印「文件:行号: 说明」并以非零退出码结束；全部通过输出汇总并退出 0。
 */

'use strict';

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..', '..');   // docs/scripts/check_docs.js -> 仓库根
const CONTENT = path.join(ROOT, 'docs', 'content');
const DOCROOT = path.join(CONTENT, 'docs');
const README = path.join(ROOT, 'README.md');
const ROOT_AGENTS = path.join(ROOT, 'AGENTS.md');

const DEPRECATED = ['docs/content/docs/guide/', 'docs/content/docs/dev/'];
const errors = [];

function fail(rel, line, msg) {
  errors.push(`${rel}:${line}: ${msg}`);
}

function rel(p) {
  return path.relative(ROOT, p).split(path.sep).join('/');
}

function readText(p) {
  return fs.readFileSync(p, 'utf8');
}

/** 返回 { fm, start }：fm 为 Front Matter 文本，start 为正文起始行下标；无则 { fm: null, start: 0 }。 */
function fmBlock(text) {
  const lines = text.split('\n');
  if (lines.length === 0 || lines[0].trim() !== '---') return { fm: null, start: 0 };
  for (let i = 1; i < lines.length; i++) {
    if (lines[i].trim() === '---') return { fm: lines.slice(1, i).join('\n'), start: i + 1 };
  }
  return { fm: null, start: 0 };
}

/** 遍历 content 下所有 md。 */
function walkMd(dir, acc) {
  acc = acc || [];
  if (!fs.existsSync(dir)) return acc;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walkMd(p, acc);
    else if (e.name.endsWith('.md')) acc.push(p);
  }
  return acc;
}

/** 产出正文行 [行号, 内容]，跳过 Front Matter 与 ``` 代码围栏。 */
function* bodyLines(text) {
  const lines = text.split('\n');
  const { start } = fmBlock(text);
  let fence = false;
  for (let i = start; i < lines.length; i++) {
    const line = lines[i];
    if (/^\s*```/.test(line)) { fence = !fence; continue; }
    if (!fence) yield [i + 1, line];
  }
}

function checkFrontMatter() {
  for (const p of fs.readdirSync(DOCROOT).filter(n => n.endsWith('.md')).sort().map(n => path.join(DOCROOT, n))) {
    if (path.basename(p) === '_index.md') continue;
    const { fm } = fmBlock(readText(p));
    if (fm === null) { fail(rel(p), 1, '缺少 YAML Front Matter（文件须以 --- 开头并闭合）'); continue; }
    if (!/^title:\s*\S/m.test(fm)) fail(rel(p), 1, 'Front Matter 缺少 title');
    if (!/^weight:\s*\S/m.test(fm)) fail(rel(p), 1, 'Front Matter 缺少 weight');
  }
}

function checkDuplicateH1() {
  for (const p of walkMd(DOCROOT)) {
    for (const [lineno, line] of bodyLines(readText(p))) {
      if (/^#\s/.test(line)) fail(rel(p), lineno, '正文出现一级 `# ` 标题（会与 Front Matter title 重复）');
    }
  }
}

function checkDeprecatedPaths() {
  const targets = walkMd(CONTENT).concat([README, ROOT_AGENTS]);
  for (const p of targets) {
    if (!fs.existsSync(p)) continue;
    readText(p).split('\n').forEach((line, i) => {
      for (const dep of DEPRECATED) {
        if (line.includes(dep)) fail(rel(p), i + 1, `残留废弃路径 ${dep}`);
      }
    });
  }
}

/** 把 content 下的 md 换算为 Hugo 页面路径。 */
function hugoPath(p) {
  let rp = path.relative(CONTENT, p).split(path.sep).join('/');
  if (rp === '_index.md') return '/';
  if (rp.endsWith('/_index.md')) return '/' + rp.slice(0, -'_index.md'.length).replace(/\/$/, '');
  return '/' + rp.slice(0, -3);
}

/** 可解析目标 = 物理页面路径 ∪ aliases（alias 也算合法 relref 目标）。 */
function collectResolvable() {
  const paths = new Set();
  for (const p of walkMd(CONTENT)) {
    paths.add(hugoPath(p));
    const { fm } = fmBlock(readText(p));
    if (fm) {
      const m = fm.match(/^aliases:\s*\[([^\]]*)\]/m);
      if (m) m[1].split(',').map(a => a.trim().replace(/^["']|["']$/g, '')).filter(Boolean).forEach(a => paths.add(a));
    }
  }
  return paths;
}

function checkRelrefs(resolvable) {
  const norm = s => s.replace(/\/+$/, '');
  const set = new Set([...resolvable].map(norm));
  for (const p of walkMd(CONTENT)) {
    readText(p).split('\n').forEach((line, i) => {
      for (const m of line.matchAll(/relref\s+["'](\/docs[^"']*)["']/g)) {
        if (!set.has(norm(m[1]))) fail(rel(p), i + 1, `relref 目标不存在: ${m[1]}`);
      }
    });
  }
}

function checkReadmeLinks() {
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
      fail('README.md', line || 1, `相对链接/图片不存在: ${raw}`);
    }
  }
}

function main() {
  checkFrontMatter();
  checkDuplicateH1();
  checkDeprecatedPaths();
  checkRelrefs(collectResolvable());
  checkReadmeLinks();

  if (errors.length) {
    console.log(`文档检查失败，共 ${errors.length} 处问题：`);
    for (const e of errors) console.log(`  - ${e}`);
    process.exit(1);
  }

  const nDocs = fs.readdirSync(DOCROOT).filter(n => n.endsWith('.md')).length;
  let nRelref = 0;
  for (const p of walkMd(CONTENT)) nRelref += (readText(p).match(/relref\s+/g) || []).length;
  console.log('文档检查通过：');
  console.log(`  - ${nDocs} 篇文档 Front Matter 合规（含 title / weight）`);
  console.log('  - 正文无一级 # 标题（已跳过代码围栏）');
  console.log('  - 无废弃 guide/ dev/ 路径残留');
  console.log(`  - ${nRelref} 处 relref 目标全部存在；README 相对链接/图片全部存在`);
  process.exit(0);
}

main();
