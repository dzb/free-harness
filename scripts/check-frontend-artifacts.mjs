import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { sourceHash, packageVersion } from './frontend-source-hash.mjs'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const DIST = path.join(ROOT, 'free-harness-frontend', 'dist')
const RES = path.join(ROOT, 'free-harness-app', 'src', 'main', 'resources', 'frontend')
const fail = (msg) => {
  console.error(`::error::${msg}`)
  process.exit(1)
}

const infoPath = path.join(RES, 'build-info.json')
if (!fs.existsSync(infoPath)) fail(`缺少 ${path.relative(ROOT, infoPath)}——请运行 ./scripts/build-frontend.sh 并提交`)
let packed
try {
  packed = JSON.parse(fs.readFileSync(infoPath, 'utf8'))
} catch (e) {
  fail(`build-info.json 无法解析: ${e.message}`)
}
if (packed.version !== packageVersion()) {
  fail(`前端资源版本 ${packed.version} != package.json ${packageVersion()}`)
}
const expected = sourceHash()
if (packed.sourceHash !== expected) {
  fail(`前端资源与源码不一致（sourceHash ${packed.sourceHash} != ${expected}）——请运行 ./scripts/build-frontend.sh 并提交`)
}

// index.html 引用的每个本地 asset 必须真实存在（防止入口指向已删除的 chunk）。
const html = fs.readFileSync(path.join(RES, 'index.html'), 'utf8')
for (const m of html.matchAll(/(?:src|href)="(\/assets\/[^"]+)"/g)) {
  const rel = m[1].replace(/^\//, '')
  if (!fs.existsSync(path.join(RES, rel))) fail(`index.html 引用了不存在的资源: ${m[1]}`)
}

// 逻辑 chunk 集合一致：忽略内容哈希差异，但不能少/多一个入口或懒加载页。
const logical = (dir) => {
  if (!fs.existsSync(dir)) return []
  return fs.readdirSync(dir).filter((n) => n !== 'build-info.json').map((n) =>
    n.replace(/-[A-Za-z0-9_-]{8,}\.([a-z0-9]+)$/i, '.$1')).sort()
}
const a = logical(path.join(DIST, 'assets'))
const b = logical(path.join(RES, 'assets'))
if (JSON.stringify(a) !== JSON.stringify(b)) {
  fail(`dist 与 resources 的逻辑 chunk 集合不一致：dist-only=${a.filter((x) => !b.includes(x))} resources-only=${b.filter((x) => !a.includes(x))}`)
}
console.log(`✅ frontend 资源与源码一致（${packed.version}, ${expected.slice(0, 12)}…）；逻辑 chunk ${a.length} 个`)
