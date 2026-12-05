import { createHash } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const FRONTEND = path.join(ROOT, 'free-harness-frontend')

/** 影响构建产物的文件集合（spec 不改产物，排除）。 */
function buildInputs() {
  const out = []
  const add = (rel) => {
    const abs = path.join(FRONTEND, rel)
    if (!fs.existsSync(abs)) return
    const st = fs.statSync(abs)
    if (st.isDirectory()) {
      for (const name of fs.readdirSync(abs).sort()) add(path.join(rel, name))
    } else if (!rel.endsWith('.spec.ts')) {
      out.push(rel.replaceAll('\\', '/'))
    }
  }
  add('src')
  add('public')
  for (const rel of ['index.html', 'package.json', 'package-lock.json',
    'vite.config.ts', 'postcss.config.js', 'postcss.config.mjs',
    'tsconfig.json', 'tsconfig.app.json', 'tsconfig.node.json']) add(rel)
  // .env* 会影响 Vite 的 import.meta.env，不能漏出哈希
  for (const name of fs.readdirSync(FRONTEND).sort()) {
    if (name.startsWith('.env')) add(name)
  }
  return out.sort()
}

/** 文本扩展名 → LF 归一化；其余按原始字节（避免二进制被 UTF-8 替换字符抹平差异）。 */
function normalizedBytes(rel, abs) {
  const raw = fs.readFileSync(abs)
  if (!/\.(ts|tsx|js|mjs|cjs|vue|css|html|json|md|txt|xml|yml|yaml|svg)$/i.test(rel)) {
    return raw
  }
  return Buffer.from(raw.toString('utf8').replaceAll('\r\n', '\n'), 'utf8')
}

/** 跨平台稳定：路径 + 文本 LF 归一化/二进制原始字节。 */
export function sourceHash() {
  const h = createHash('sha256')
  for (const rel of buildInputs()) {
    h.update(rel).update('\0')
      .update(normalizedBytes(rel, path.join(FRONTEND, rel)))
      .update('\0')
  }
  return h.digest('hex')
}

export function packageVersion() {
  return JSON.parse(fs.readFileSync(path.join(FRONTEND, 'package.json'), 'utf8')).version
}

/**
 * 前端产物元数据。故意不含 commit：提交进 repo 的 build-info.json 天生指向
 * 生成它的父提交，放进产物只会给出误导性的来源标记；后端 build-info 才带 commit。
 */
export function buildInfo() {
  return { version: packageVersion(), sourceHash: sourceHash() }
}
