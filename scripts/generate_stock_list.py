#!/usr/bin/env python3
"""
生成A股股票列表

依赖: pip install akshare
"""

import akshare as ak
from datetime import datetime

def generate_cn_stocks():
    """生成A股股票列表"""
    print("Fetching A-share stock list from AKShare...")

    try:
        # 获取A股实时行情
        df = ak.stock_zh_a_spot_em()
        codes = df['代码'].tolist()

        # 按代码排序
        codes = sorted(codes)

        # 写入文件
        output_file = 'stocks-cn.txt'
        with open(output_file, 'w', encoding='utf-8') as f:
            f.write("# A股股票列表\n")
            f.write(f"# 生成时间: {datetime.now().strftime('%Y-%m-%d %H:%M:%S')}\n")
            f.write(f"# 总数: {len(codes)}\n")
            f.write("# 数据来源: AKShare (东方财富)\n")
            f.write("\n")

            # 按类型分组
            sh_main = [c for c in codes if c.startswith('6')]
            sz_main = [c for c in codes if c.startswith('0') and not c.startswith('00')]
            sz_sme = [c for c in codes if c.startswith('00')]
            gem = [c for c in codes if c.startswith('3')]
            star = [c for c in codes if c.startswith('688')]

            f.write(f"# 上证主板 (6xxxxx): {len(sh_main)}\n")
            for code in sh_main:
                f.write(f"{code}\n")

            f.write(f"\n# 深证主板 (0xxxxx): {len(sz_main)}\n")
            for code in sz_main:
                f.write(f"{code}\n")

            f.write(f"\n# 深证中小板 (00xxxx): {len(sz_sme)}\n")
            for code in sz_sme:
                f.write(f"{code}\n")

            f.write(f"\n# 创业板 (3xxxxx): {len(gem)}\n")
            for code in gem:
                f.write(f"{code}\n")

            f.write(f"\n# 科创板 (688xxx): {len(star)}\n")
            for code in star:
                f.write(f"{code}\n")

        print(f"✓ Successfully generated {output_file}")
        print(f"✓ Total stocks: {len(codes)}")
        print(f"  - 上证主板: {len(sh_main)}")
        print(f"  - 深证主板: {len(sz_main)}")
        print(f"  - 深证中小板: {len(sz_sme)}")
        print(f"  - 创业板: {len(gem)}")
        print(f"  - 科创板: {len(star)}")

        return codes

    except Exception as e:
        print(f"✗ Error: {e}")
        print("Please install akshare: pip install akshare")
        return []

if __name__ == "__main__":
    codes = generate_cn_stocks()
    if codes:
        print(f"\n✓ Stock list saved to stocks-cn.txt")
        print(f"✓ You can copy it to ~/.freeway-agent/stocks-cn.txt")
