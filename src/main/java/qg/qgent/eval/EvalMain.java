package qg.qgent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import qg.qgent.QgentsApplication;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.OpenAiModelClient;

/**
 * 独立评测命令行入口（不启动 Tomcat Web 服务、不运行定时任务）。
 * <p>
 * 遵循 ADR-0004：强制要求连接独立评测库，拒绝写入日常库；
 * 支持指定实验名、代码/提示词/工具版本标识、基线批次、不限时运行及任意 OpenAI 兼容端点。
 */
public final class EvalMain {

    private static final Set<String> BOOLEAN_FLAGS = Set.of("help", "no-timeout", "no-baseline");

    private EvalMain() {}

    public static void main(String[] args) throws Exception {
        int exitCode = execute(args);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    public static int execute(String[] args) throws Exception {
        Map<String, String> flags = parseArgs(args);
        if (flags.containsKey("help")) {
            printUsage();
            return 0;
        }
        Path evalsDir = Path.of(flags.getOrDefault("evals-dir", "evals"));
        Path outputRoot = Path.of(flags.getOrDefault("output", "data/evals"));
        String profileName = flags.get("profile");

        ObjectMapper mapper = new ObjectMapper();
        EvalModelConfig modelConfig =
            EvalModelConfig.load(evalsDir.resolve("models.yaml"), mapper);
        EvalModelConfig.ModelProfile profile = modelConfig.profile(profileName);

        Map<String, Object> overrides = new HashMap<>();
        overrides.put("spring.task.scheduling.enabled", "false");
        applyDatabaseOverrides(overrides, flags);
        applyModelOverrides(overrides, profile, flags);

        String dailyDbName = System.getenv("EVAL_DAILY_DB_NAME");
        Object explicitDbUrl = overrides.get("spring.datasource.url");
        if (explicitDbUrl instanceof String urlStr && !urlStr.isBlank()) {
            EvalDatabaseGuard.requireIsolatedEvalDatabase(urlStr, dailyDbName);
        }

        OpenAiModelClient judge = createJudgeClient(flags, mapper);
        try (ConfigurableApplicationContext ctx =
                new SpringApplicationBuilder(QgentsApplication.class)
                    .web(WebApplicationType.NONE)
                    .initializers(
                        applicationContext -> {
                            applicationContext
                                .getEnvironment()
                                .getPropertySources()
                                .addFirst(new MapPropertySource("evalCliOverrides", overrides));
                            String effectiveUrl =
                                applicationContext.getEnvironment().getProperty("spring.datasource.url");
                            EvalDatabaseGuard.requireIsolatedEvalDatabase(effectiveUrl, dailyDbName);
                        })
                    .run()) {
            EvalRunner runner = ctx.getBean(EvalRunner.class);
            ModelClient effectiveJudge = judge != null ? judge : ctx.getBean(ModelClient.class);
            EvalRunner.Options options =
                buildOptions(flags, evalsDir, outputRoot, profileName, ctx.getEnvironment(), effectiveJudge);
            EvalReport.SuiteReport report = runner.run(options);
            return exitCodeFor(report);
        } finally {
            if (judge != null) judge.destroy();
        }
    }

    static int exitCodeFor(EvalReport.SuiteReport report) {
        return report != null && report.errored() > 0 ? 1 : 0;
    }

    static EvalRunner.Options buildOptions(
        Map<String, String> flags,
        Path evalsDir,
        Path outputRoot,
        String profileName,
        Environment env,
        ModelClient effectiveJudge) {
        Integer timeoutOverride =
            flags.containsKey("no-timeout") ? Integer.valueOf(0) : parseInt(flags.get("timeout"));
        Integer repeatOverride = parseInt(flags.get("repeat"));
        Map<String, Object> configSnapshot = buildConfigSnapshot(env, timeoutOverride, repeatOverride);

        return new EvalRunner.Options(
            evalsDir,
            outputRoot,
            flags.getOrDefault("suite", "all"),
            flags.get("case"),
            repeatOverride,
            timeoutOverride,
            profileName,
            flags.containsKey("compare") ? Path.of(flags.get("compare")) : null,
            flags.get("baseline"),
            flags.containsKey("no-baseline"),
            flags.get("experiment"),
            flags.get("notes"),
            flags.get("code-version"),
            null,
            flags.get("prompt-version"),
            flags.get("tool-version"),
            configSnapshot,
            effectiveJudge);
    }

    static Map<String, Object> buildConfigSnapshot(
        Environment env, Integer timeoutOverride, Integer repeatOverride) {
        Map<String, Object> config = new LinkedHashMap<>();
        if (env != null) {
            putIfPresent(config, "temperature", env.getProperty("app.ai.temperature"));
            putIfPresent(config, "contextWindow", env.getProperty("app.ai.context-window"));
            putIfPresent(config, "maxTokens", env.getProperty("app.ai.max-tokens"));
            putIfPresent(config, "maxRounds", env.getProperty("app.agent.max-rounds"));
            putIfPresent(
                config, "maxParallelToolCalls", env.getProperty("app.agent.max-parallel-tool-calls"));
            putIfPresent(config, "maxSubagents", env.getProperty("app.agent.max-subagents"));
        }
        if (timeoutOverride != null) {
            config.put("timeoutOverride", timeoutOverride);
        }
        if (repeatOverride != null) {
            config.put("repeatOverride", repeatOverride);
        }
        return config;
    }

    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    static void applyDatabaseOverrides(Map<String, Object> overrides, Map<String, String> flags) {
        String dbUrl = flags.getOrDefault("db-url", System.getenv("EVAL_DB_URL"));
        if (dbUrl != null && !dbUrl.isBlank()) {
            overrides.put("spring.datasource.url", dbUrl);
        }
        String dbUser = flags.getOrDefault("db-username", System.getenv("EVAL_DB_USERNAME"));
        if (dbUser != null && !dbUser.isBlank()) {
            overrides.put("spring.datasource.username", dbUser);
        }
        String dbPass = flags.getOrDefault("db-password", System.getenv("EVAL_DB_PASSWORD"));
        if (dbPass != null && !dbPass.isBlank()) {
            overrides.put("spring.datasource.password", dbPass);
        }
    }

    static void applyModelOverrides(
        Map<String, Object> overrides,
        EvalModelConfig.ModelProfile profile,
        Map<String, String> flags) {
        if (profile != null) {
            if (profile.baseUrl() != null && !profile.baseUrl().isBlank()) {
                overrides.put("app.ai.base-url", profile.baseUrl());
            }
            if (profile.model() != null && !profile.model().isBlank()) {
                overrides.put("app.ai.model", profile.model());
            }
            String key = profile.resolveApiKey();
            if (key != null) {
                overrides.put("app.ai.api-key", key);
            }
            if (profile.temperature() != null) {
                overrides.put("app.ai.temperature", profile.temperature());
            }
            if (profile.contextWindow() != null) {
                overrides.put("app.ai.context-window", profile.contextWindow());
            }
            if (profile.maxTokens() != null) {
                overrides.put("app.ai.max-tokens", profile.maxTokens());
            }
        }
        if (flags.containsKey("base-url")) {
            overrides.put("app.ai.base-url", flags.get("base-url"));
        }
        if (flags.containsKey("model")) {
            overrides.put("app.ai.model", flags.get("model"));
        }
        if (flags.containsKey("api-key")) {
            overrides.put("app.ai.api-key", flags.get("api-key"));
        }
        if (flags.containsKey("context-window")) {
            overrides.put("app.ai.context-window", Long.parseLong(flags.get("context-window")));
        }
        if (flags.containsKey("max-tokens")) {
            overrides.put("app.ai.max-tokens", Long.parseLong(flags.get("max-tokens")));
        }
    }

    private static OpenAiModelClient createJudgeClient(
        Map<String, String> flags, ObjectMapper mapper) {
        boolean judgeConfigured =
            flags.containsKey("judge-base-url")
                || flags.containsKey("judge-model")
                || flags.containsKey("judge-api-key");
        if (!judgeConfigured) return null;
        String judgeUrl = flags.get("judge-base-url");
        String judgeModel = flags.get("judge-model");
        String judgeKey = flags.get("judge-api-key");
        if (isBlank(judgeUrl) || isBlank(judgeModel) || isBlank(judgeKey)) {
            throw new IllegalArgumentException(
                "Judge 配置不完整：--judge-base-url、--judge-model、--judge-api-key 必须同时提供");
        }
        return OpenAiModelClient.forEndpoint(judgeUrl, judgeKey, judgeModel, 0.0, 1024, mapper);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> flags = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) continue;
            String raw = arg.substring(2);
            int eq = raw.indexOf('=');
            if (eq > 0) {
                flags.put(raw.substring(0, eq), raw.substring(eq + 1));
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                flags.put(raw, args[++i]);
            } else {
                flags.put(raw, BOOLEAN_FLAGS.contains(raw) ? "true" : "");
            }
        }
        return flags;
    }

    private static Integer parseInt(String value) {
        return value == null || value.isBlank() ? null : Integer.parseInt(value);
    }

    private static void printUsage() {
        System.out.println(
            """
            Qgents Agent Eval CLI
              --base-url <url>          OpenAI 兼容接口地址（覆盖配置）
              --model <model-id>        模型 ID（覆盖配置）
              --api-key <key>           API Key（覆盖配置）
              --profile <name>          从 evals/models.yaml 加载模型与单价档案
              --suite <memory|coding|all>  运行指定套件（默认 all）
              --case <case-id[,id2]>    只运行指定用例（支持逗号分隔多条）
              --context-window <tokens> 覆盖模型上下文窗口 Token 数
              --max-tokens <tokens>     覆盖单次模型最大输出 Token 数
              --repeat <n>              覆盖每条用例重复次数
              --timeout <seconds>       覆盖单次运行时限（传 0 表示不限时）
              --no-timeout              关闭单次运行时限（等价于 --timeout 0）
              --experiment <name>       实验名（用于区分同一提交下的不同实验）
              --notes <text>            实验改动说明
              --code-version <sha>      覆盖代码版本标识（默认读取当前 git commit）
              --prompt-version <ver>    提示词版本标识
              --tool-version <ver>      工具版本标识
              --baseline <batch-id>     显式指定评测库中的基线批次 ID
              --compare <dir|batch-id>  与指定历史批次目录或批次 ID 对比
              --no-baseline             跳过自动基线对比
              --db-url <jdbc-url>       独立评测库 JDBC 地址（也可通过 EVAL_DB_URL 指定，禁止使用日常库）
              --evals-dir <dir>         评测配置与用例目录（默认 evals）
              --output <dir>            报告输出根目录（默认 data/evals）
              --judge-base-url <url>    可选：Rubric Judge 接口地址（三项须同时提供）
              --judge-model <id>        可选：Rubric Judge 模型 ID
              --judge-api-key <key>     可选：Rubric Judge API Key（不回退候选模型凭据）
            """);
    }
}
