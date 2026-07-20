package com.jujin.agent.chat;

import java.lang.annotation.*;

/**
 * Defines a tool parameter.
 */
@Target({})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ToolParam {

    /**
     * Parameter name.
     */
    String name();

    /**
     * Parameter description.
     */
    String description();

    /**
     * Parameter type (string/number/boolean).
     */
    String type() default "string";

    /**
     * Whether this parameter is required.
     */
    boolean required() default false;

    /**
     * Enum values (if type is enum).
     */
    String[] enumValues() default {};
}
