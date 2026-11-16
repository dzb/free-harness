#!/usr/bin/env python3
"""新浪行情公共客户端 — 三个回填脚本的单一实现（轮次 2 重复治理）。

此前 backfill_cn_kline_sina.py / _week.py / _index_sina.py 各自复制
UA/Referer、fetch+重试、symbol 前缀逻辑，且前缀规则已漂移：
backfill_cn_kline_sina.py 缺 4/8→bj（北交所老代码），900 开头会错落 sz。

symbol 规则与 Java 单源 TickerNormalizer.marketPrefix 对齐（6→sh、
900/920/4/8→bj、其余→sz）。量纲（股→手，688 不换算）也在此收口，
与 Java DataUtils.lotsFromShares 同规则。
"""
import json
import time
import urllib.request

UA = {'User-Agent': 'Mozilla/5.0', 'Referer': 'https://finance.sina.com.cn/'}
KLINE_URL = ("https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/"
             "CN_MarketData.getKLineData")


def symbol(code):
    """新浪行情前缀 — 与 Java TickerNormalizer.marketPrefix 同规则。"""
    if code.startswith('6'):
        return 'sh' + code
    if code.startswith(('920', '4', '8')):
        return 'bj' + code
    return 'sz' + code


def lots_from_shares(code, shares):
    """股→手换算（688 科创板新浪与库内同为股级，不换算）— 同 Java DataUtils。"""
    return shares if code.startswith('688') else round(shares / 100.0)


def fetch_json(url, retries=3, timeout=15, backoff=1.5):
    """GET + JSON 解析 + 线性退避重试（新浪惩罚窗口敏感，重试间隔递增）。"""
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers=UA)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return json.load(r)
        except Exception:
            if attempt == retries - 1:
                raise
            time.sleep(backoff * (attempt + 1))


def kline(code, datalen=500, retries=3):
    """日线（raw 口径，volume 为股）— 与 Java SinaKLineClient 同接口。"""
    url = (f"{KLINE_URL}?symbol={symbol(code)}&scale=240&ma=no&datalen={datalen}")
    return fetch_json(url, retries=retries)
