package com.jujin.agent.strategy;

/**
 * 客观因子枚举 — 单一事实源,三种投资哲学共享、各自带符号读取。
 *
 * <p>每个因子都被 {@link FactorEngine} 归一化为 0-100 的"强度"(intensity):
 * 强度越高 = 该因子本身越显著(如 PE 强度高=越贵、动量强度高=涨势越强、
 * ROE 强度高=盈利越强)。因子的"好/坏"完全由哲学在读取时通过符号决定,
 * 因子本身保持客观。
 */
public enum Factor {

    // ── 估值 (value reads +; momentum reads 0) ──
    PE,          // 市盈率(TTM) 强度: 越高越贵
    PB,          // 市净率 强度: 越高越贵
    PS,          // 市销率 强度: 越高越贵 (Infoway 才有)
    DIVIDEND,    // 股息率 强度: 越高越好 (暂缺数据源)

    // ── 质量 (value 轻+, garp +) ──
    ROE,         // 净资产收益率 强度: 越高越好
    GROSS_MARGIN,// 毛利率 强度
    NET_MARGIN,  // 净利率 强度
    STABILITY,   // 盈利稳定性 强度: 越高越稳

    // ── 成长 (garp +; value 0) ──
    EPS_GROWTH,  // 盈利增速 强度
    REV_GROWTH,  // 营收增速 强度

    // ── 财务健康 (value/garp +) ──
    DEBT,        // 负债率 强度: 越高越杠杆(越差)
    CURRENT_RATIO,// 流动比率 强度: 越高越安全

    // ── 价格/交易行为 (momentum +; value −) ──
    MOMENTUM,    // 价格动量(中期收益/趋势) 强度: 越高涨势越强
    PRICE52W,    // 52周价位 强度: 越高越接近52周高
    VOLUME,      // 量能趋势 强度: 越高越放量
    VOL_PRICE_DIV,// 量价背离 强度: 越高价量越反向(价涨量缩=衰竭,价跌量增=吸筹)

    // ── 情绪/资金/板块 (momentum/garp 轻+) ──
    SENTIMENT,   // 新闻情绪 强度: 越高越正面
    FLOW,        // 资金流 强度: 越高主力净流入越多 (数据待接通)
    SECTOR_HEAT, // 板块热度 强度: 越高越热

    // ── 艾古理论 (三种哲学均可+) ──
    REVERSAL,    // 反者道之动: |动量−50| 极值 → 反转概率 强度: 越高越可能反转
    ACCUMULATION,// 庄影吸筹: 缩量窄幅后放量突破 强度: 越高吸筹信号越强
    ROADMAP,     // 路线图阶段: 0=出货, 20=吸筹, 40=试盘, 60=洗盘, 80=主升 强度: 越高阶段越有利

    // ── 规模 (价值型偏好大公司=稳定性, 越大越好) ──
    REVENUE_SCALE,// 营收规模 log10 归一化 强度: 越高规模越大
    ASSET_SCALE,  // 净资产规模 log10 归一化 强度: 越高规模越大

    // ── 深度质量 (12字段补全后新增) ──
    CASH_QUALITY,    // 现金质量 opCFps/eps 强度: 越高利润现金含量越高
    ASSET_TURNOVER,  // 资产周转率 revenue/totalAssets 强度: 越高运营越高效
    EQUITY_MULTIPLIER,// 权益乘数 totalAssets/totalEquity 强度: 越高杠杆越大
    ROA,             // 总资产收益率 netProfit/totalAssets 强度: 越高越好(不被杠杆扭曲)
    TRUE_PROFIT,     // 真实盈利: min(CASH_QUALITY, ROE) 强度: 两高才算高
    SECTOR_EARNINGS, // 行业盈利增速: 个股revenueYoy作代理 强度: 越高行业越景俏

    // ── 动量增强 (momentum +) ──
    MOMENTUM_CONFIRMED,// 量价确认动量: MOMENTUM × (1 + (VOLUME-50)/100) 强度: 越高趋势越可靠
    MOMENTUM_ACCEL,    // 动量加速度: 20日动量−60日动量 强度: 越高趋势越加速
    MOMENTUM_LEADERSHIP,// 板块领导: MOMENTUM × SECTOR_HEAT/50 强度: 越高越是板块龙头

    // ── 艾古逆击信号 (momentum ++, garp +) ──
    COUNTER_STRIKE,    // 逆击信号: 阻击型/突击型逆击检测 强度: 越高逆击越明确
    SUPPLY_EXHAUST,    // 供应消耗: 缩量通过HVN(空头已消耗) 强度: 越高消耗越彻底

    // ── 板块 RS 加速度 (value +, 逆向择时) ──
    SECTOR_RS_ACCEL;   // 板块RS加速度(二阶导): 60→10天RS斜率变化, 越高=板块从冷转暖

    /** 因子强度缺省值(无数据时视为中性)。 */
    public static final double NEUTRAL = 50.0;
}
