package qg.qgent.harness.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 把工具实例上带 {@link Tool} 的方法登记成工具表；注册顺序就是模型看到的工具顺序。
 * 重名或参数类型不支持时注册即失败。
 */
public final class ToolRegistry {

    private final ObjectMapper json;
    private final Map<String, ToolCallback> callbacks = new LinkedHashMap<>();

    public ToolRegistry(ObjectMapper json) {
        this.json = json;
    }

    public void register(Object... instances) {
        for (Object instance : instances) add(instance);
    }

    public List<ToolCallback> callbacks() {
        return List.copyOf(callbacks.values());
    }

    private void add(Object instance) {
        for (Method method : instance.getClass().getDeclaredMethods()) {
            Tool tool = method.getAnnotation(Tool.class);
            if (tool == null) continue;
            method.trySetAccessible();
            ToolCallback callback =
                ToolCallback.of(
                    tool.name(),
                    tool.description(),
                    schema(method),
                    parallelWhen(method),
                    arguments -> invoke(json, method, instance, arguments));
            if (callbacks.putIfAbsent(tool.name(), callback) != null)
                throw new IllegalStateException("重复的工具名：" + tool.name());
        }
    }

    // 只有 type、properties、required（无参数时为空数组）、additionalProperties；模型不需要 $schema 声明。
    private String schema(Method method) {
        ObjectNode schema = json.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = schema.putArray("required");
        for (Parameter parameter : method.getParameters()) {
            parameterSchema(
                properties.putObject(parameter.getName()),
                parameter.getParameterizedType(),
                parameter.getAnnotation(ToolParam.class),
                required,
                parameter.getName());
        }
        schema.put("additionalProperties", false);
        return schema.toString();
    }

    private void parameterSchema(
        ObjectNode property, Type type, ToolParam toolParam, ArrayNode required, String name) {
        propertyType(property, type);
        if (toolParam == null || toolParam.required()) required.add(name);
        if (toolParam != null && !toolParam.description().isBlank())
            property.put("description", toolParam.description());
    }

    private void propertyType(ObjectNode property, Type type) {
        if (type == String.class) property.put("type", "string");
        else if (type == Integer.class || type == int.class || type == Long.class || type == long.class)
            property.put("type", "integer");
        else if (type == Boolean.class || type == boolean.class) property.put("type", "boolean");
        else if (type instanceof ParameterizedType generic && generic.getRawType() == List.class) {
            property.put("type", "array");
            propertyType(property.putObject("items"), generic.getActualTypeArguments()[0]);
        } else if (type instanceof ParameterizedType generic && generic.getRawType() == Map.class) {
            property.put("type", "object");
        } else if (type instanceof Class<?> nested && nested.isRecord()) {
            objectSchema(property, nested);
        } else throw new IllegalArgumentException("不支持的参数类型：" + type.getTypeName());
    }

    private void objectSchema(ObjectNode schema, Class<?> record) {
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = schema.putArray("required");
        for (RecordComponent component : record.getRecordComponents()) {
            parameterSchema(
                properties.putObject(component.getName()),
                component.getGenericType(),
                component.getAnnotation(ToolParam.class),
                required,
                component.getName());
        }
        schema.put("additionalProperties", false);
    }

    /**
     * 标记了 {@link ParallelTool} 的方法默认可并行；声明了 argument 时只有该字符串参数取匹配值才放行，
     * 缺失或类型不符一律保持顺序屏障。
     */
    private Predicate<String> parallelWhen(Method method) {
        ParallelTool parallel = method.getAnnotation(ParallelTool.class);
        if (parallel == null) return arguments -> false;
        if (parallel.argument().isBlank()) return arguments -> true;
        if (parallel.value().isBlank())
            throw new IllegalStateException("并行工具条件缺少参数取值：" + method.getName());
        String argument = parallel.argument();
        String value = parallel.value();
        return arguments -> argumentMatches(arguments, argument, value);
    }

    private boolean argumentMatches(String arguments, String argument, String value) {
        if (arguments == null) return false;
        try {
            JsonNode input = json.readTree(arguments);
            JsonNode actual = input == null ? null : input.get(argument);
            return actual != null && actual.isTextual() && value.equalsIgnoreCase(actual.textValue().strip());
        } catch (JsonProcessingException exception) {
            return false;
        }
    }

    private static ToolOutput invoke(ObjectMapper json, Method method, Object target, String arguments) {
        Object[] values = argumentValues(json, method, arguments);
        Object result;
        try {
            result = method.invoke(target, values);
        } catch (InvocationTargetException exception) {
            // 业务异常原样抛出，调用方才能按错误码处置
            throw rethrow(exception.getCause());
        } catch (IllegalAccessException exception) {
            throw new IllegalStateException("无法调用工具 " + method.getName(), exception);
        }
        if (result instanceof ToolOutput output) {
            return output;
        }
        String encoded;
        try {
            encoded = json.writeValueAsString(result);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法编码工具结果 " + method.getName(), exception);
        }
        if (result instanceof ToolResult legacy) {
            return fromLegacyResult(legacy, encoded);
        }
        return ToolOutput.done(encoded);
    }

    private static ToolOutput fromLegacyResult(ToolResult legacy, String encoded) {
        Object ok = legacy.get("ok");
        if (Boolean.TRUE.equals(ok)) {
            return ToolOutput.ok(encoded);
        }
        if (Boolean.FALSE.equals(ok)) {
            Object code = legacy.get("errorCode");
            return ToolOutput.errorRaw(code instanceof String s ? s : null, encoded);
        }
        return ToolOutput.done(encoded);
    }

    private static Object[] argumentValues(ObjectMapper json, Method method, String arguments) {
        Map<String, Object> input;
        try {
            input = json.readValue(arguments, new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException(
                "Tool arguments must be a JSON object: " + method.getName(), exception);
        }
        if (input == null)
            throw new IllegalArgumentException(
                "Tool arguments must be a JSON object: " + method.getName());
        Parameter[] parameters = method.getParameters();
        Object[] values = new Object[parameters.length];
        for (int index = 0; index < parameters.length; index++) {
            Object value = input.get(parameters[index].getName());
            values[index] =
                value == null
                    ? null
                    : json.convertValue(
                        value,
                        json.getTypeFactory().constructType(parameters[index].getParameterizedType()));
        }
        return values;
    }

    private static RuntimeException rethrow(Throwable cause) {
        if (cause instanceof RuntimeException exception) return exception;
        if (cause instanceof Error error) throw error;
        return new IllegalStateException(cause.getMessage(), cause);
    }
}
