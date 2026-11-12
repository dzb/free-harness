package com.jujin.harness.market.memory;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 记忆系统 — cindy 四分类 + solon-ai TTL by importance 的融合设计。
 * 身份域见 isAccountScoped（§2.1：user/feedback per-account，其余 harness 共享）。
 *
 * <p>记忆本体是**共享的**（不挂 account_id）——"茅台批价 1800" 不因哪个账户提问而改变。
 * 风格差异通过 {@code styleTag} 标注（不是隔离键），跨风格检索反而能发现盲点。
 *
 * <p>五种类型，不同 TTL 和注入策略：
 * <pre>
 *   user      用户偏好/角色         永久     每次注入（策展索引）
 *   feedback  纠错/教训（带 Why）   永久     每次注入（策展索引）
 *   stock     个股认知             30 天    按 ticker 注入 + 按需搜索
 *   pattern   跨票模式             30 天    按需搜索
 *   digest    诊断摘要（内部）      7 天     只搜索（不注入策展索引）
 * </pre>
 */
public final class MemoryTypes {

    /** 策展类型（注入策展索引，LLM 可写）。 */
    public static final List<String> CURATED = List.of("user", "feedback", "stock", "pattern");
    /** 全部类型（含内部 digest）。 */
    public static final List<String> ALL = List.of("user", "feedback", "stock", "pattern", "digest");

    /** 各类型 TTL（天）；-1 = 永久。 */
    public static long ttlDays(String type) {
        return switch (type) {
            case "user", "feedback" -> -1;       // 永久
            case "stock", "pattern" -> 30;
            case "digest" -> 7;
            default -> 30;
        };
    }

    /** 是否注入策展索引（digest 不注入——内部摘要不污染策展空间）。 */
    public static boolean isCurated(String type) {
        return CURATED.contains(type);
    }

    /**
     * 身份域（memory-design §2.1）：user/feedback 天然 per-account（偏好/纠错属于人），
     * 其余类型是 harness 的市场经验（跨账户共享）。MemoryStore.write 按此强制落桶——
     * 身份域是架构保证，不是调用方约定。
     */
    public static boolean isAccountScoped(String type) {
        return "user".equals(type) || "feedback".equals(type);
    }

    /** 读路径排序的时效半衰期（天）——TTL 是硬过期，衰减是软排序（§2.2）。 */
    public static int halfLifeDays(String type) {
        return switch (type) {
            case "user", "feedback" -> 180;
            case "pattern" -> 60;
            case "stock" -> 30;
            case "digest" -> 7;
            default -> 30;
        };
    }

    /** 计算过期时间；-1 = 永久（返回 null）。 */
    public static Instant expiresAt(String type, Instant now) {
        return expiresAt(type, 0, now);
    }

    /** 计算过期时间（importance 感知——memory_write 契约"≥7 永久"的实现，审计 P1）。 */
    public static Instant expiresAt(String type, int importance, Instant now) {
        long days = importance >= 7 ? -1 : ttlDays(type);
        return days < 0 ? null : now.plus(days, ChronoUnit.DAYS);
    }

    /** 校验类型合法性。 */
    public static boolean isValid(String type) {
        return ALL.contains(type);
    }
}
