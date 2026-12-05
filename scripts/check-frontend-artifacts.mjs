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

// dist 与 resources 的 build-info 必须描述同一份源码，不只是一边自洽。
const distInfoPath = path.join(DIST, 'build-info.json')
if (!fs.existsSync(distInfoPath)) fail('缺少 dist/build-info.json——请先运行 npm run build')
const distInfo = JSON.parse(fs.readFileSync(distInfoPath, 'utf8'))
if (distInfo.version !== packed.version || distInfo.sourceHash !== expected) {
  fail(`dist build-info 与 resources 不一致：dist=${distInfo.version}/${distInfo.sourceHash} `
    + `resources=${packed.version}/${packed.sourceHash}`)
}

// index.html 引用的每个本地资源必须真实存在（不只 /assets/，public 根文件也要覆盖）。
const html = fs.readFileSync(path.join(RES, 'index.html'), 'utf8')
for (const m of html.matchAll(/(?:src|href)="([^"]+)"/g)) {
  const ref = m[1]
  if (/^(?:https?:|data:|#|\/\/)/i.test(ref)) continue
  const rel = ref.replace(/^\//, '').split('?')[0]
  if (!rel) continue
  if (!fs.existsSync(path.join(RES, rel))) fail(`index.html 引用了不存在的资源: ${ref}`)
}
if (!/<\/html>\s*$/i.test(html)) fail('resources/index.html 不完整（缺少 </html>）')

// public 根文件（favicon 等）也必须随 dist 一起进入 resources。
const rootFiles = (dir) => fs.readdirSync(dir, { withFileTypes: true })
  .filter((e) => e.isFile() && e.name !== 'index.html' && e.name !== 'build-info.json')
  .map((e) => e.name).sort()
const distRoot = rootFiles(DIST)
const resRoot = rootFiles(RES)
if (JSON.stringify(distRoot) !== JSON.stringify(resRoot)) {
  fail(`dist/resources 根文件集合不一致：dist=${distRoot} resources=${resRoot}`)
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
