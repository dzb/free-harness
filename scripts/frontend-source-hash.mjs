import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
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

export function buildInfo() {
  let commit = 'unknown'
  try {
    commit = execFileSync('git', ['rev-parse', '--short', 'HEAD'], {
      cwd: ROOT, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'],
    }).trim()
  } catch {
    // 无 git 的打包环境：commit 仅作诊断，不参与一致性判定
  }
  return { version: packageVersion(), sourceHash: sourceHash(), commit }
}
