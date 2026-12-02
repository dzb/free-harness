#!/usr/bin/env python3
"""给 jar 补齐目录条目（不改内容、不改顺序）。

背景：jeno uber jar 不写目录条目（jar 里只有文件、没有 `db/migration/` 这类
directory entry）。Freeway 的迁移扫描用
`ClassLoader.getResources("db/migration/")`，没有目录条目时返回空，导致
已应用迁移被判定为“文件从 classpath 消失”，启动直接失败。

用法: python3 scripts/normalize-jar.py path/to/app.jar
幂等：已有目录条目时只重写一次，不重复添加。
"""
import os
import sys
import zipfile

JAR_DATE = (1980, 2, 1, 0, 0, 0)


def missing_dir_entries(names):
    dirs = set()
    for name in names:
        if name.endswith("/"):
            continue
        parts = name.split("/")[:-1]
        for i in range(1, len(parts) + 1):
            dirs.add("/".join(parts[:i]) + "/")
    return sorted(dirs - set(names))


def main(path):
    with zipfile.ZipFile(path) as zin:
        infos = zin.infolist()
        missing = missing_dir_entries([i.filename for i in infos])
        if not missing:
            print(f"normalize-jar: {path} already has directory entries")
            return 0
        tmp = path + ".normalize.tmp"
        try:
            with zipfile.ZipFile(tmp, "w") as zout:
                for info in infos:
                    zout.writestr(info, zin.read(info))
                for name in missing:
                    zi = zipfile.ZipInfo(name, date_time=JAR_DATE)
                    zi.external_attr = (0o40755 << 16) | 0x10  # drwxr-xr-x + MS-DOS dir
                    zi.compress_type = zipfile.ZIP_STORED
                    zout.writestr(zi, b"")
            os.chmod(tmp, os.stat(path).st_mode)
            os.replace(tmp, path)
        finally:
            if os.path.exists(tmp):
                os.remove(tmp)
    print(f"normalize-jar: {path} added {len(missing)} directory entries")
    return 0


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print("usage: normalize-jar.py <jar>", file=sys.stderr)
        sys.exit(2)
    sys.exit(main(sys.argv[1]))
