package qg.qgent.harness.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 工具参数在 JSON Schema 中的描述与是否必填；record 参数写在组件上，生成嵌套对象的 items.properties。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
public @interface ToolParam {
    boolean required() default true;

    String description() default "";
}
