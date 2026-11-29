package qg.qgent.harness.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 允许同一步中的调用并行；工具自身必须支持并发，且不改变共享工作环境。
 * 混有读写语义的工具用 {@link #argument()} 把并行限定到特定参数取值，其他取值仍形成顺序屏障。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ParallelTool {
    /** 需要判定的参数名；留空表示任意参数下都可并行。 */
    String argument() default "";

    /** 参数取该值（忽略大小写）时可并行，与 {@link #argument()} 成对出现。 */
    String value() default "";
}
