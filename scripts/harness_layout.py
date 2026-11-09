#!/usr/bin/env python3
"""free-harness 数据布局解析（脚本侧单一真源，对齐 Java `data.DataLayout`）。

**为什么需要它**：2026-11-06~11-08 数据布局连改三版
（`store/sqlite/freeway.db` → `harness.db` → 拆库 → `<appDataDir>/market.db`），
补数脚本里硬编码的旧路径全部失效（`store/` 目录已不存在），跑起来直接
`unable to open database file`。凡是要读写行情库的脚本都应该走这里，别再写死路径。

解析顺序与 Java 侧一致（`DataLayout.appDataDir()` + `marketDb()`）：

1. `HARNESS_APP_DIR`（最高优先级，运维重定向；不再探查目录状态）
2. 安装/仓库目录自带 `data/market.db`（自包含部署）
3. `HARNESS_PUBLIC_DATA_DIR`（公共数据池显式落点）
4. 用户级固定池 `$HARNESS_DATA_DIR/data/market.db`（缺省 `~/.free-harness/data/market.db`）
5. 只读回退：旧库 `store/sqlite/{market,harness,freeway}.db`（存在才用，并打印告警）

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
    prop = os.environ.get("HARNESS_DATA_DIR_PROP")  # 供非 JVM 场景显式覆盖（脚本约定）
    root = prop or env
    return Path(root) if root else _DEFAULT_DATA_ROOT


def _install_data_dir() -> Path:
    """仓库/安装目录下的 `data/`（脚本位于 `<repo>/scripts/`，自包含部署在 `<install>/bin/`）。"""
    here = Path(__file__).resolve().parent
    return (here.parent / "data")


def app_data_dir() -> Path:
    """app 级数据目录（机器共享），解析顺序见模块文档。"""
    env = os.environ.get("HARNESS_APP_DIR")
    if env:
        return Path(env)

    install = _install_data_dir()
    if (install / "market.db").is_file():
        return install

    public = os.environ.get("HARNESS_PUBLIC_DATA_DIR")
    if public:
        return Path(public)

    pool = data_root() / "data"
    if (pool / "market.db").is_file():
        return pool

    # 全新环境（尚未建池）— 与 Java 侧一致：dev 态落到用户级固定池
    return pool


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
