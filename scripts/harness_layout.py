#!/usr/bin/env python3
"""free-harness 数据布局解析（脚本侧单一真源，对齐 Java `kernel.DataLayout`）。

三段模型（与 Java 侧完全同口径）：

  HOME     = ~/.free-harness                        固定（用户级：accounts/sessions/diagnosis/
                                                    outputs/factors/config/logs/runtime …）
  APP_DIR  = 探测（不可配置）                        开发态=仓库主根（git worktree 解析回主仓库根）；
                                                    发行包=安装根（本文件位于 <app>/scripts/）
  DATA_DIR = $HARNESS_DATA_DIR 或 <APP_DIR>/data     市场类数据目录本体：market.db / experiments.db /
                                                    memory/ / cache/ / analytics/

说明：
- `HARNESS_DATA_DIR`（env）或 `HARNESS_DATA_DIR_PROP`（脚本测试沙箱，对应 Java -Dharness.data.dir）
  显式覆盖 DATA_DIR——它就是目录本体（market.db 直接在里面）。
- `HARNESS_HOME`（脚本测试沙箱，对应 Java -Dharness.home）显式覆盖 HOME；运行期不需要设置。
- 旧库只读回退：<HOME>/store/sqlite/{market,harness,freeway}.db（存在才用，并打印告警）。

用法：

    from harness_layout import market_db
    DB = str(market_db())
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

# 与 Java FactorPanelStore.PANEL_VERSION 同步。
FACTOR_PANEL_VERSION = "v9"


def _app_dir() -> Path:
    """APP_DIR 探测：本文件在 <app>/scripts/harness_layout.py → <app> = 上上级目录。

    开发态是仓库根（git worktree 的 `.git` 是文件，解析 `gitdir:` 指回主仓库根，
    与主仓共用数据池）；发行包是安装根（无 `.git`，原样返回）。
    """
    app = Path(__file__).resolve().parent.parent
    git = app / ".git"
    if git.is_file():
        try:
            for line in git.read_text(encoding="utf-8").splitlines():
                if line.lower().startswith("gitdir:"):
                    gd = Path(line.split(":", 1)[1].strip())
                    if not gd.is_absolute():
                        gd = (app / gd).resolve()
                    for p in (gd, *gd.parents):
                        if p.name == ".git":
                            return p.parent
                    break
        except OSError:
            pass
    return app


def home_dir() -> Path:
    """HOME = ~/.free-harness（固定）。脚本沙箱可用 HARNESS_HOME 覆盖（Java: -Dharness.home）。"""
    override = os.environ.get("HARNESS_HOME")
    if override and override.strip():
        return Path(override)
    return Path.home() / ".free-harness"


def data_root() -> Path:
    """兼容旧名：用户级数据根 = HOME。"""
    return home_dir()


def data_dir() -> Path:
    """DATA_DIR — 市场类数据目录本体（market.db 直接在里面）。"""
    prop = os.environ.get("HARNESS_DATA_DIR_PROP")  # 对齐 Java -Dharness.data.dir（脚本测试约定）
    env = os.environ.get("HARNESS_DATA_DIR")
    explicit = (prop or env or "").strip()
    if explicit:
        return Path(explicit)
    return _app_dir() / "data"


def app_data_dir() -> Path:
    """兼容旧名：DATA_DIR（市场类数据目录本体）。"""
    return data_dir()


def port_file_candidates() -> list[Path]:
    """http.port：固定在 HOME/runtime/http.port。"""
    return [runtime_dir() / "http.port"]


def factor_panel_dir() -> Path:
    """默认读取与 Java 写入版本、lag90 及当前数据修订一致的面板。"""
    root = outputs_dir() / "factor-panel" / FACTOR_PANEL_VERSION
    revision_file = runtime_dir() / "factor-panel.revision"
    try:
        revision = revision_file.read_text(encoding="utf-8").strip() or "r0"
    except OSError:
        revision = "r0"
    panel = root / "lag90" / revision
    if not panel.is_dir():
        raise FileNotFoundError(f"请先构建当前版本的因子面板：{panel}")
    return panel


def cache_dir() -> Path:
    """公共缓存目录（stock_info/sectors/news 等）。"""
    return data_dir() / "cache"


def market_db() -> Path:
    """行情/因子/财务/事件库（DATA_DIR 本体，机器共享一份）。"""
    db = data_dir() / "market.db"
    if db.is_file():
        return db
    # 旧布局只读回退 — 迁移完成前的老机器仍能跑，但要显式提示
    for legacy in ("market.db", "harness.db", "freeway.db"):
        old = home_dir() / "store" / "sqlite" / legacy
        if old.is_file():
            print(f"[harness_layout] 使用旧布局库 {old} — 建议启动一次应用完成迁移",
                  file=sys.stderr)
            return old
    return db  # 不存在也返回规范路径，让调用方报出准确路径


def experiments_db() -> Path:
    return data_dir() / "experiments.db"


def runtime_dir() -> Path:
    return home_dir() / "runtime"


def outputs_dir() -> Path:
    return home_dir() / "outputs"


def factors_dir() -> Path:
    return home_dir() / "factors"


def analytics_dir() -> Path:
    """DuckDB 分析层（Parquet 分区 + manifest），对齐 Java DataLayout.analyticsDir()。"""
    override = os.environ.get("HARNESS_ANALYTICS_DIR") or os.environ.get("ANALYTICS_DUCKDB_DIR")
    if override and override.strip():
        return Path(override)
    return data_dir() / "analytics" / "v1"


if __name__ == "__main__":
    print(f"home_dir       = {home_dir()}")
    print(f"app_dir        = {_app_dir()}")
    print(f"data_dir       = {data_dir()}")
    print(f"market_db      = {market_db()}  exists={market_db().is_file()}")
    print(f"experiments_db = {experiments_db()}  exists={experiments_db().is_file()}")
