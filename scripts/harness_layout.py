#!/usr/bin/env python3
"""free-harness 数据布局解析（脚本侧单一真源，对齐 Java `kernel.DataLayout`）。

**为什么需要它**：2026-11-06~11-08 数据布局连改三版
（`store/sqlite/freeway.db` → `harness.db` → 拆库 → `<appDataDir>/market.db`），
补数脚本里硬编码的旧路径全部失效（`store/` 目录已不存在），跑起来直接
`unable to open database file`。凡是要读写行情库的脚本都应该走这里，别再写死路径。

落点语义与 Java 侧一致（`kernel.DataLayout.appDataDir()` + `marketDb()`），**按顺序命中即停**：

1. `HARNESS_APP_DIR`（最高优先级，运维重定向；压过以下全部）
2. 部署态（Java 侧；`<install>` = jar 所在 `bin/` 的父目录）：安装目录 `data/market.db` 已有 → 用它；
   否则用户池 `$HARNESS_DATA_DIR/data/market.db` 已有 → 用它；两处都没库（首启）→ 安装目录
   `data/` 可写则自包含，否则落用户池
3. 开发态（无 JAR / `target|build` 下 / `.m2` 依赖）→ 恒 `$HARNESS_DATA_DIR/data`
   （缺省 `~/.free-harness/data`）。本脚本恒住仓库内 = 开发态，因此只走这一支，不模拟部署态两支
4. 只读回退：旧库 `store/sqlite/{market,harness,freeway}.db`（存在才用，并打印告警）——仅脚本侧有此分支，Java 无

用法：

    from harness_layout import market_db
    DB = str(market_db())
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

_DEFAULT_DATA_ROOT = Path.home() / ".free-harness"


def data_root() -> Path:
    """用户级数据根（per-OS-user 私有）：`HARNESS_DATA_DIR` / 系统属性 > `~/.free-harness`。"""
    env = os.environ.get("HARNESS_DATA_DIR")
    prop = os.environ.get("HARNESS_DATA_DIR_PROP")  # 对齐 Java harness.data.dir sysprop（脚本约定）
    root = prop or env
    return Path(root) if root else _DEFAULT_DATA_ROOT


def app_data_dir() -> Path:
    """app 级数据目录，落点见模块文档（显式覆盖 > 部署态自包含 > 开发态固定池）。"""
    env = os.environ.get("HARNESS_APP_DIR") or os.environ.get("HARNESS_APP_DIR_PROP")
    if env and env.strip():
        return Path(env)

    # 脚本恒住仓库内 = 开发态 → 恒用户级固定池
    # （部署态自包含分支不模拟：那是 jar 所在 bin/ 的父目录，由 Java isDeployCodeSource 判定）
    return data_root() / "data"


def market_db() -> Path:
    """行情/因子/财务/事件库（1.9GB，机器共享一份）。"""
    db = app_data_dir() / "market.db"
    if db.is_file():
        return db
    # 旧布局只读回退 — 迁移完成前的老机器仍能跑，但要显式提示
    for legacy in ("market.db", "harness.db", "freeway.db"):
        old = data_root() / "store" / "sqlite" / legacy
        if old.is_file():
            print(f"[harness_layout] 使用旧布局库 {old} — 建议启动一次应用完成迁移",
                  file=sys.stderr)
            return old
    return db  # 不存在也返回规范路径，让调用方报出准确路径


def experiments_db() -> Path:
    return app_data_dir() / "experiments.db"


def runtime_dir() -> Path:
    return data_root() / "runtime"


def outputs_dir() -> Path:
    return data_root() / "outputs"


if __name__ == "__main__":
    print(f"data_root      = {data_root()}")
    print(f"app_data_dir   = {app_data_dir()}")
    print(f"market_db      = {market_db()}  exists={market_db().is_file()}")
    print(f"experiments_db = {experiments_db()}  exists={experiments_db().is_file()}")
