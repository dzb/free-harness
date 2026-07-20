package com.jujin.agent.chat;

import java.lang.annotation.*;

/**
 * Marks a method as an AI Agent tool.
 *
 * <p>Tools are callable by the LLM during conversation to perform actions
 * like diagnosis, search, or data retrieval.
 *
 * <p>Example:
 * <pre>
 * &#64;Tool(
 *   name = "runDiagnosis",
 *   description = "对指定股票进行AI诊断分析",
 *   parameters = {
 *     &#64;ToolParam(name = "code", description = "股票代码", required = true),
 *     &#64;ToolParam(name = "market", description = "市场(CN/US/HK)", required = false)
 *   }
 * )
 * public String runDiagnosis(String code, String market) {
 *     // ...
 * }
 * </pre>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Tool {

    /**
     * Tool name (used by LLM).
     */
    String name();

    /**
     * Tool description (helps LLM decide when to use it).
     */
    String description();

    /**
     * Parameter definitions.
     */
    ToolParam[] parameters() default {};
}
