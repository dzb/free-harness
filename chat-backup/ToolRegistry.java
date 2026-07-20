package com.jujin.agent.chat;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.lang.reflect.Method;
import java.util.*;

/**
 * Tool registry - discovers and manages tools via reflection.
 */
public class ToolRegistry {

    private final Map<String, ToolDefinition> tools = new LinkedHashMap<>();

    /**
     * Register tools from an object by scanning for @Tool annotations.
     */
    public void register(Object toolProvider) {
        Class<?> clazz = toolProvider.getClass();
        for (Method method : clazz.getDeclaredMethods()) {
            Tool tool = method.getAnnotation(Tool.class);
            if (tool != null) {
                var def = new ToolDefinition(
                    tool.name(),
                    tool.description(),
                    tool.parameters(),
                    toolProvider,
                    method
                );
                tools.put(tool.name(), def);
            }
        }
    }

    /**
     * Get all registered tools.
     */
    public Collection<ToolDefinition> getAll() {
        return tools.values();
    }

    /**
     * Get tool by name.
     */
    public ToolDefinition get(String name) {
        return tools.get(name);
    }

    /**
     * Invoke a tool by name with arguments.
     */
    public String invoke(String name, Map<String, Object> args) throws Exception {
        var tool = tools.get(name);
        if (tool == null) {
            throw new IllegalArgumentException("Unknown tool: " + name);
        }
        return tool.invoke(args);
    }

    /**
     * Generate OpenAI-compatible tool definitions for LLM.
     */
    public JsonArray toOpenAIFormat() {
        var array = new JsonArray();
        for (var tool : tools.values()) {
            array.add(tool.toOpenAIFormat());
        }
        return array;
    }

    /**
     * Tool definition holder.
     */
    public static class ToolDefinition {
        private final String name;
        private final String description;
        private final ToolParam[] parameters;
        private final Object provider;
        private final Method method;

        public ToolDefinition(String name, String description, ToolParam[] parameters,
                             Object provider, Method method) {
            this.name = name;
            this.description = description;
            this.parameters = parameters;
            this.provider = provider;
            this.method = method;
        }

        public String name() {
            return name;
        }

        public String description() {
            return description;
        }

        /**
         * Invoke the tool with given arguments.
         */
        public String invoke(Map<String, Object> args) throws Exception {
            // Convert args map to method parameters
            var paramTypes = method.getParameterTypes();
            var paramValues = new Object[paramTypes.length];

            int i = 0;
            for (var param : parameters) {
                Object value = args.get(param.name());

                // Type conversion
                if (value != null && paramTypes[i] == Integer.class) {
                    value = ((Number) value).intValue();
                }

                paramValues[i++] = value;
            }

            // Invoke method
            method.setAccessible(true);
            return (String) method.invoke(provider, paramValues);
        }

        /**
         * Convert to OpenAI function calling format.
         */
        public JsonObject toOpenAIFormat() {
            var func = new JsonObject();
            func.put("type", "function");

            var funcDef = new JsonObject();
            funcDef.put("name", name);
            funcDef.put("description", description);

            var params = new JsonObject();
            params.put("type", "object");

            var props = new JsonObject();
            var required = new JsonArray();

            for (var param : parameters) {
                var propDef = new JsonObject();
                propDef.put("type", param.type());
                propDef.put("description", param.description());

                if (param.enumValues().length > 0) {
                    var enumArray = new JsonArray();
                    for (String enumVal : param.enumValues()) {
                        enumArray.add(enumVal);
                    }
                    propDef.put("enum", enumArray);
                }

                props.put(param.name(), propDef);

                if (param.required()) {
                    required.add(param.name());
                }
            }

            params.put("properties", props);
            if (required.size() > 0) {
                params.put("required", required);
            }

            funcDef.put("parameters", params);
            func.put("function", funcDef);

            return func;
        }
    }
}
