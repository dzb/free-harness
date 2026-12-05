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
    'vite.config.ts', 'tsconfig.json', 'tsconfig.app.json', 'tsconfig.node.json']) add(rel)
  return out.sort()
}

/** 跨平台稳定：路径 + LF 归一化后的内容。 */
export function sourceHash() {
  const h = createHash('sha256')
  for (const rel of buildInputs()) {
    const text = fs.readFileSync(path.join(FRONTEND, rel), 'utf8').replaceAll('\r\n', '\n')
    h.update(rel).update('\0').update(text).update('\0')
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
