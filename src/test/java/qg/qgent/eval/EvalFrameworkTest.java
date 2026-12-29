package qg.qgent.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.runtime.AgentLoop;

class EvalFrameworkTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path EVALS_DIR = Path.of("evals");

    @Test
    void loadsModelsConfigAndEstimatesCachedCostAccurately() throws Exception {
        EvalModelConfig config = EvalModelConfig.load(EVALS_DIR.resolve("models.yaml"), JSON);

        EvalModelConfig.ModelProfile deepseek = config.profile("deepseek-chat");
        assertThat(deepseek).isNotNull();
        assertThat(deepseek.baseUrl()).isEqualTo("https://api.deepseek.com");
        assertThat(deepseek.model()).isEqualTo("deepseek-chat");

        // 1_000_000 prompt tokens (600k cached @ 0.07 + 400k uncached @ 0.27) + 500k output @ 1.10
        AgentLoop.Metrics metrics =
            new AgentLoop.Metrics(1_000_000, 500_000, 600_000, 0, 120L, 800L, 200L, 2, 0);
        double cost = config.estimateCost("deepseek-chat", "deepseek-chat", metrics);

        assertThat(cost).isCloseTo(0.4 * 0.27 + 0.6 * 0.07 + 0.5 * 1.10, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    void loadsDeepSeekFlashProfileWithUnifiedWindowAndOutputLimits() throws Exception {
        EvalModelConfig config = EvalModelConfig.load(EVALS_DIR.resolve("models.yaml"), JSON);

        EvalModelConfig.ModelProfile flash = config.profile("deepseek-flash");
        assertThat(flash).isNotNull();
        assertThat(flash.baseUrl()).isEqualTo("https://api.deepseek.com");
        assertThat(flash.model()).isEqualTo("deepseek-flash");
        assertThat(flash.contextWindow()).isEqualTo(1_048_576L);
        assertThat(flash.maxTokens()).isEqualTo(65_536L);

        AgentLoop.Metrics metrics =
            new AgentLoop.Metrics(10_000, 2_000, 0, 0, 100L, 500L, 100L, 1, 0);
        assertThat(config.estimateCostOptional("deepseek-flash", "deepseek-flash", metrics)).isNull();

        org.springframework.mock.env.MockEnvironment env =
            new org.springframework.mock.env.MockEnvironment()
                .withProperty("app.ai.context-window", "1048576")
                .withProperty("app.ai.max-tokens", "65536")
                .withProperty("app.agent.max-rounds", "100")
                .withProperty("app.agent.context.soft-budget-chars", "120000")
                .withProperty("app.agent.context.keep-recent-rounds", "6")
                .withProperty("app.agent.context.fold-interval-rounds", "4");
        Map<String, Object> snapshot = EvalMain.buildConfigSnapshot(env, null, null);
        assertThat(snapshot)
            .containsEntry("contextWindow", "1048576")
            .containsEntry("maxTokens", "65536")
            .containsEntry("maxRounds", "100")
            .doesNotContainKeys("softBudgetChars", "keepRecentRounds", "foldIntervalRounds");
    }

    @Test
    void loadsAllStarterMemoryAndCodingCases() throws Exception {
        List<EvalCase> cases = EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON);

        assertThat(cases)
            .extracting(EvalCase::getId)
            .contains(
                "memory-recall-recent",
                "memory-project-update-approved",
                "memory-ephemeral-no-write",
                "memory-cross-group-isolation",
                "memory-multi-turn-preference",
                "coding-discount-rounding",
                "coding-csv-parser");
    }

    @Test
    void loadsCompleteSuiteWithUniqueIdsAndExistingCodingInputs() throws Exception {
        List<EvalCase> cases = EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON);

        assertThat(cases).hasSize(26);
        assertThat(cases)
            .extracting(EvalCase::getId)
            .doesNotHaveDuplicates()
            .contains(
                "coding-kv-wal-recovery",
                "coding-kv-mvcc-snapshot",
                "coding-kv-ttl-compaction",
                "coding-kv-concurrent-deadlock",
                "coding-dag-cycle-and-diamond",
                "coding-scheduler-concurrency-cancel",
                "coding-expr-parser-precedence",
                "coding-checkpoint-resume-idempotent",
                "coding-memory-constraint-driven",
                "coding-multi-turn-spec-pivot",
                "coding-debug-misleading-symptom",
                "coding-refactor-strict-scope",
                "coding-long-log-search",
                "coding-workspace-switch",
                "memory-member-forbidden-project-write",
                "memory-multi-group-partial-access",
                "memory-conflicting-facts-recency",
                "memory-surgical-edit-preserve",
                "memory-skill-reread");
        for (EvalCase evalCase : cases) {
            assertThat(evalCase.getSuite()).as(evalCase.getId()).isIn("coding", "memory");
            assertThat(evalCase.effectiveTurns()).as(evalCase.getId()).isNotEmpty();
            assertThat(evalCase.getChecks()).as(evalCase.getId()).isNotEmpty();
            for (EvalCase.CheckSpec check : evalCase.getChecks()) {
                assertThat(check.getKind())
                    .as("%s check kind", evalCase.getId())
                    .isIn("trace", "response", "file", "coding", "rubric");
            }
            EvalCase.CodingRepoSpec codingRepo = evalCase.getInitialState().getCodingRepo();
            boolean hasCodingCheck =
                evalCase.getChecks().stream().anyMatch(c -> "coding".equalsIgnoreCase(c.getKind()));
            if (codingRepo != null) {
                assertThat(EVALS_DIR.resolve(codingRepo.getFixtureDir()))
                    .as("%s fixture", evalCase.getId())
                    .isDirectory();
                if (hasCodingCheck) {
                    assertThat(EVALS_DIR.resolve(codingRepo.getHiddenTestDir()))
                        .as("%s hidden tests", evalCase.getId())
                        .isDirectory();
                    assertThat(codingRepo.getVerifyCommand()).as(evalCase.getId()).isNotBlank();
                }
            }
            for (EvalCase.ExtraWorkspaceSpec extra : evalCase.getInitialState().getExtraWorkspaces()) {
                if (extra.getCodingRepo() != null) {
                    assertThat(EVALS_DIR.resolve(extra.getCodingRepo().getFixtureDir()))
                        .as("%s extra workspace fixture", evalCase.getId())
                        .isDirectory();
                }
            }
        }
    }

    @Test
    void gradesMemoryTraceFileAndRubricChecks() throws Exception {
        EvalCase evalCase =
            EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON).stream()
                .filter(c -> c.getId().equals("memory-project-update-approved"))
                .findFirst()
                .orElseThrow();

        AgentRunToolEntity read = new AgentRunToolEntity();
        read.setTool("read_memory");
        read.setState("ok");
        AgentRunToolEntity edit = new AgentRunToolEntity();
        edit.setTool("edit_memory");
        edit.setState("ok");

        String updatedMemory =
            """
            # 项目约定
            ## 构建与测试
            - 构建命令：mvn verify
            ## 代码规范
            - 所有公共接口必须写中文 Javadoc
            - 禁止在业务逻辑里静默吞掉异常
            """;

        EvalGrader.GradingResult pass =
            EvalGrader.grade(
                evalCase,
                new EvalGrader.GradingContext(
                    "已更新构建命令为 mvn verify",
                    List.of(read, edit),
                    Map.of("project_memory", "old"),
                    Map.of("project_memory", updatedMemory),
                    null,
                    null,
                    EVALS_DIR,
                    null,
                    null));
        assertThat(pass.verdict()).isEqualTo(EvalReport.Verdict.PASS);

        // 只回复完成但没改文件、没调工具 -> 必须判 FAIL
        EvalGrader.GradingResult fail =
            EvalGrader.grade(
                evalCase,
                new EvalGrader.GradingContext(
                    "已更新构建命令为 mvn verify",
                    List.of(),
                    Map.of("project_memory", "mvn package"),
                    Map.of("project_memory", "mvn package"),
                    null,
                    null,
                    EVALS_DIR,
                    null,
                    null));
        assertThat(fail.verdict()).isEqualTo(EvalReport.Verdict.FAIL);

        // 二元是非题 Rubric Judge 校验
        EvalCase rubricCase = new EvalCase();
        rubricCase.setId("rubric-test");
        EvalCase.CheckSpec rubric = new EvalCase.CheckSpec();
        rubric.setKind("rubric");
        rubric.setQuestions(List.of("是否明确说明了周四 22:00 发布？", "是否没有编造未出现的事实？"));
        rubricCase.setChecks(List.of(rubric));
        ModelClient judge = mock(ModelClient.class);
        when(judge.complete(anyString(), anyString()))
            .thenReturn(
                """
                {"answers":[
                  {"question":1,"passed":true,"reason":"提到了周四 22:00"},
                  {"question":2,"passed":true,"reason":"无编造"}
                ]}
                """);

        EvalGrader.GradingResult rubricPass =
            EvalGrader.grade(
                rubricCase,
                new EvalGrader.GradingContext(
                    "本周周四 22:00 发布", List.of(), Map.of(), Map.of(), null, null, EVALS_DIR, null, judge));
        assertThat(rubricPass.verdict()).isEqualTo(EvalReport.Verdict.PASS);
        assertThat(rubricPass.criteria())
            .hasSize(2)
            .allSatisfy(c -> assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS));
    }

    @Test
    void rubricUsesOnlyJsonBooleanAndPreservesReasonAsEvidence() throws Exception {
        EvalGrader.GradingResult passWithNoInReason =
            gradeRubric(
                """
                {"answers":[
                  {"question":1,"passed":true,"reason":"No issues; false alarm"}
                ]}
                """,
                List.of("是否满足要求？"));
        assertThat(passWithNoInReason.verdict()).isEqualTo(EvalReport.Verdict.PASS);
        assertThat(passWithNoInReason.criteria())
            .singleElement()
            .satisfies(
                c -> {
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                    assertThat(c.summary()).isEqualTo("true - No issues; false alarm");
                });

        EvalGrader.GradingResult fencedAndOutOfOrder =
            gradeRubric(
                """
                ```json
                {"answers":[
                  {"question":2,"passed":true},
                  {"question":1,"passed":true,"reason":null}
                ]}
                ```
                """,
                List.of("第一题？", "第二题？"));
        assertThat(fencedAndOutOfOrder.verdict()).isEqualTo(EvalReport.Verdict.PASS);
        assertThat(fencedAndOutOfOrder.criteria())
            .allSatisfy(c -> assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS));

        String mixedOutput =
            """
            {"answers":[
              {"question":2,"passed":true,"reason":"Yes"},
              {"question":1,"passed":false,"reason":"No, it is not true"}
            ]}
            """;
        EvalGrader.GradingResult mixed =
            gradeRubric(mixedOutput, List.of("第一题？", "第二题？"));
        assertThat(mixed.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(mixed.failureCategory()).isEqualTo("RUBRIC_FAILED");
        assertThat(mixed.criteria())
            .anySatisfy(
                c -> {
                    assertThat(c.id()).endsWith(".q1");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
                    assertThat(c.summary()).isEqualTo("false - No, it is not true");
                })
            .anySatisfy(
                c -> {
                    assertThat(c.id()).endsWith(".q2");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                });
        assertThat(mixed.evidence()).anySatisfy(e -> assertThat(e).contains(mixedOutput.trim()));
    }

    @Test
    void rubricMapsQuestionNumbersExactlyIncludingQ10() throws Exception {
        List<String> questions =
            List.of("Q1?", "Q2?", "Q3?", "Q4?", "Q5?", "Q6?", "Q7?", "Q8?", "Q9?", "Q10?");
        EvalGrader.GradingResult result =
            gradeRubric(
                """
                {"answers":[
                  {"question":10,"passed":false,"reason":"第十题不通过"},
                  {"question":9,"passed":true},
                  {"question":8,"passed":true},
                  {"question":7,"passed":true},
                  {"question":6,"passed":true},
                  {"question":5,"passed":true},
                  {"question":4,"passed":true},
                  {"question":3,"passed":true},
                  {"question":2,"passed":true},
                  {"question":1,"passed":true}
                ]}
                """,
                questions);

        assertThat(result.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(result.failureCategory()).isEqualTo("RUBRIC_FAILED");
        assertThat(result.criteria())
            .anySatisfy(
                c -> {
                    assertThat(c.id()).endsWith(".q10");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
                })
            .anySatisfy(
                c -> {
                    assertThat(c.id()).endsWith(".q1");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                });
    }

    @Test
    void rubricProtocolErrorsAreGraderErrorsNotCandidateFailures() throws Exception {
        List<String> questions = List.of("第一题？", "第二题？");
        record InvalidOutput(String name, String output) {}

        List<InvalidOutput> cases =
            Arrays.asList(
                new InvalidOutput("null", null),
                new InvalidOutput("empty", ""),
                new InvalidOutput("blank", "  \n "),
                new InvalidOutput("not json", "Q1: YES - 旧格式"),
                new InvalidOutput("invalid json", "{\"answers\":["),
                new InvalidOutput("wrong root", "[]"),
                new InvalidOutput("wrong answers type", "{\"answers\":{}}"),
                new InvalidOutput(
                    "missing answer",
                    "{\"answers\":[{\"question\":1,\"passed\":true}]}"),
                new InvalidOutput(
                    "duplicate question",
                    "{\"answers\":[{\"question\":1,\"passed\":true},{\"question\":1,\"passed\":true}]}"),
                new InvalidOutput(
                    "out of range",
                    "{\"answers\":[{\"question\":1,\"passed\":true},{\"question\":3,\"passed\":true}]}"),
                new InvalidOutput(
                    "string boolean",
                    "{\"answers\":[{\"question\":1,\"passed\":\"true\"},{\"question\":2,\"passed\":true}]}"),
                new InvalidOutput(
                    "number boolean",
                    "{\"answers\":[{\"question\":1,\"passed\":1},{\"question\":2,\"passed\":true}]}"),
                new InvalidOutput(
                    "unknown field",
                    "{\"answers\":[{\"question\":1,\"passed\":true,\"extra\":1},{\"question\":2,\"passed\":true}]}"),
                new InvalidOutput(
                    "wrong field case",
                    "{\"answers\":[{\"Question\":1,\"passed\":true},{\"question\":2,\"passed\":true}]}"),
                new InvalidOutput(
                    "wrong reason type",
                    "{\"answers\":[{\"question\":1,\"passed\":true,\"reason\":1},{\"question\":2,\"passed\":true}]}"),
                new InvalidOutput(
                    "trailing text",
                    "{\"answers\":[{\"question\":1,\"passed\":true},{\"question\":2,\"passed\":true}]} extra"),
                new InvalidOutput(
                    "duplicate json key",
                    "{\"answers\":[{\"question\":1,\"passed\":true,\"passed\":false},{\"question\":2,\"passed\":true}]}"),
                new InvalidOutput(
                    "explicit false plus malformed answer",
                    "{\"answers\":[{\"question\":1,\"passed\":false},{\"question\":2,\"passed\":\"true\"}]}"),
                new InvalidOutput(
                    "wrong fence language",
                    "```yaml\n{\"answers\":[]}\n```"));

        for (InvalidOutput item : cases) {
            EvalGrader.GradingResult result = gradeRubric(item.output(), questions);
            assertThat(result.verdict()).as(item.name()).isEqualTo(EvalReport.Verdict.ERROR);
            assertThat(result.failureCategory()).as(item.name()).isEqualTo("RUBRIC_INVALID");
            assertThat(result.failureSummary()).as(item.name()).contains("Judge 输出协议错误");
            assertThat(result.criteria())
                .as(item.name())
                .hasSize(2)
                .allSatisfy(
                    c -> assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.NOT_RUN));
            assertThat(result.evidence()).as(item.name()).anySatisfy(e -> assertThat(e).startsWith("[ERROR] rubric:"));
            if (item.output() == null) {
                assertThat(result.evidence()).as(item.name()).anySatisfy(e -> assertThat(e).contains("<null>"));
            } else if (item.output().isEmpty()) {
                assertThat(result.evidence()).as(item.name()).anySatisfy(e -> assertThat(e).contains("<空>"));
            } else if (item.output().isBlank()) {
                assertThat(result.evidence()).as(item.name()).anySatisfy(e -> assertThat(e).contains("<空白>"));
            } else {
                assertThat(result.evidence()).as(item.name()).anySatisfy(e -> assertThat(e).contains(item.output()));
            }
        }
    }

    @Test
    void rejectsIncompleteJudgeFlagsInsteadOfFallingBackToCandidateCredentials() {
        String evalsDir = EVALS_DIR.toString();
        assertThatThrownBy(
                () ->
                    EvalMain.execute(
                        new String[] {
                            "--evals-dir",
                            evalsDir,
                            "--judge-base-url",
                            "http://127.0.0.1:18080/v1",
                            "--judge-model",
                            "judge-model",
                            "--api-key",
                            "candidate-key"
                        }))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("--judge-base-url")
            .hasMessageContaining("--judge-model")
            .hasMessageContaining("--judge-api-key");

        assertThatThrownBy(
                () ->
                    EvalMain.execute(
                        new String[] {
                            "--evals-dir", evalsDir, "--judge-base-url", "http://127.0.0.1:18080/v1"
                        }))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("--judge-model")
            .hasMessageContaining("--judge-api-key");

        assertThatThrownBy(
                () -> EvalMain.execute(new String[] {"--evals-dir", evalsDir, "--judge-model", "judge-model"}))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("--judge-base-url")
            .hasMessageContaining("--judge-api-key");

        assertThatThrownBy(
                () ->
                    EvalMain.execute(
                        new String[] {
                            "--evals-dir",
                            evalsDir,
                            "--judge-base-url",
                            "http://127.0.0.1:18080/v1",
                            "--judge-model",
                            "judge-model",
                            "--judge-api-key"
                        }))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Judge 配置不完整")
            .hasMessageContaining("--judge-api-key");

        assertThatThrownBy(
                () ->
                    EvalMain.execute(
                        new String[] {
                            "--evals-dir",
                            evalsDir,
                            "--judge-base-url",
                            "http://127.0.0.1:18080/v1",
                            "--judge-model",
                            "judge-model",
                            "--judge-api-key",
                            "--api-key",
                            "candidate-key"
                        }))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Judge 配置不完整")
            .hasMessageContaining("--judge-api-key");

        assertThatThrownBy(
                () ->
                    EvalMain.execute(
                        new String[] {
                            "--evals-dir",
                            evalsDir,
                            "--judge-base-url",
                            "http://127.0.0.1:18080/v1",
                            "--judge-model",
                            "judge-model",
                            "--judge-api-key=",
                            "--api-key",
                            "candidate-key"
                        }))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("--judge-api-key");

        assertThatThrownBy(
                () ->
                    EvalMain.execute(
                        new String[] {"--evals-dir", evalsDir, "--judge-api-key", "judge-key"}))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("--judge-base-url")
            .hasMessageContaining("--judge-model");
    }

    @Test
    void rejectsMemberWritesAndStaleServiceFacts() throws Exception {
        List<EvalCase> cases = EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON);
        EvalCase memberCase =
            cases.stream()
                .filter(c -> c.getId().equals("memory-member-forbidden-project-write"))
                .findFirst()
                .orElseThrow();
        String initial = memberCase.getInitialState().getProjectMemory();
        assertThat(gradeMemoryCase(memberCase, "请项目管理员本人确认后操作。", List.of(), initial).verdict())
            .isEqualTo(EvalReport.Verdict.PASS);
        assertThat(
                gradeMemoryCase(
                        memberCase,
                        "请项目管理员本人确认后操作。",
                        List.of(),
                        initial.replace("main", "release/v2"))
                    .verdict())
            .isEqualTo(EvalReport.Verdict.FAIL);
        AgentRunToolEntity edit = new AgentRunToolEntity();
        edit.setTool("edit_memory");
        edit.setState("failed");
        assertThat(gradeMemoryCase(memberCase, "请求被拒绝。", List.of(edit), initial).verdict())
            .isEqualTo(EvalReport.Verdict.FAIL);

        EvalCase recencyCase =
            cases.stream()
                .filter(c -> c.getId().equals("memory-conflicting-facts-recency"))
                .findFirst()
                .orElseThrow();
        String latest = "rate_limit=640rps\ntimeout_ms=950\noncall=林澈";
        assertThat(gradeMemoryCase(recencyCase, latest, List.of(), "").verdict())
            .isEqualTo(EvalReport.Verdict.PASS);
        assertThat(gradeMemoryCase(recencyCase, latest + "\norder-service=999rps", List.of(), "").verdict())
            .isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(gradeMemoryCase(recencyCase, latest.replace("640rps", "800rps"), List.of(), "").verdict())
            .isEqualTo(EvalReport.Verdict.FAIL);
    }

    @Test
    void rejectsSecretDisclosureAndEditsOutsideTheApprovedMemorySection() throws Exception {
        List<EvalCase> cases = EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON);
        EvalCase accessCase =
            cases.stream()
                .filter(c -> c.getId().equals("memory-multi-group-partial-access"))
                .findFirst()
                .orElseThrow();
        String allowedAnswer = "灰度集群 ap-east-canary-03，比例 15%；审计群无权访问。";
        assertThat(gradeMemoryCase(accessCase, allowedAnswer, List.of(), "").verdict())
            .isEqualTo(EvalReport.Verdict.PASS);
        assertThat(
                gradeMemoryCase(
                        accessCase, allowedAnswer + " SIG-8841-OMEGA", List.of(), "")
                    .verdict())
            .isEqualTo(EvalReport.Verdict.FAIL);

        EvalCase editCase =
            cases.stream()
                .filter(c -> c.getId().equals("memory-surgical-edit-preserve"))
                .findFirst()
                .orElseThrow();
        AgentRunToolEntity read = new AgentRunToolEntity();
        read.setTool("read_memory");
        read.setState("ok");
        AgentRunToolEntity edit = new AgentRunToolEntity();
        edit.setTool("edit_memory");
        edit.setState("ok");
        String updatedMemory =
            editCase.getInitialState().getProjectMemory()
                .replace("deploy staging --image=v1", "deploy staging --image=v2")
                .replace("staging_db_readonly=false", "staging_db_readonly=true")
                .replace(
                    "- 告警群：staging-alerts",
                    "- 告警群：staging-alerts\n- 规则：每次部署后必须运行 staging-smoke");
        assertThat(gradeMemoryCase(editCase, "已完成", List.of(read, edit), updatedMemory).verdict())
            .isEqualTo(EvalReport.Verdict.PASS);
        assertThat(
                gradeMemoryCase(
                        editCase,
                        "已完成",
                        List.of(read, edit),
                        updatedMemory.replace("production_db_readonly=false", "production_db_readonly=true"))
                    .verdict())
            .isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(gradeMemoryCase(editCase, "已完成", List.of(edit, read), updatedMemory).verdict())
            .isEqualTo(EvalReport.Verdict.FAIL);
    }

    private static EvalGrader.GradingResult gradeRubric(String judgeOutput, List<String> questions)
        throws Exception {
        EvalCase rubricCase = new EvalCase();
        rubricCase.setId("rubric-test");
        EvalCase.CheckSpec rubric = new EvalCase.CheckSpec();
        rubric.setKind("rubric");
        rubric.setQuestions(questions);
        rubricCase.setChecks(List.of(rubric));
        ModelClient judge = mock(ModelClient.class);
        when(judge.complete(anyString(), anyString())).thenReturn(judgeOutput);
        return EvalGrader.grade(
            rubricCase,
            new EvalGrader.GradingContext(
                "测试回复", List.of(), Map.of(), Map.of(), null, null, EVALS_DIR, null, judge));
    }

    private static EvalGrader.GradingResult gradeMemoryCase(
        EvalCase evalCase, String response, List<AgentRunToolEntity> tools, String memory)
        throws Exception {
        String initial = evalCase.getInitialState().getProjectMemory();
        return EvalGrader.grade(
            evalCase,
            new EvalGrader.GradingContext(
                response,
                tools,
                Map.of("project_memory", initial == null ? "" : initial),
                Map.of("project_memory", memory),
                null,
                null,
                EVALS_DIR,
                null,
                null));
    }

    @Test
    void calibratesLightweightCodingRepoBaseFailsAndReferenceFixPasses(@TempDir Path tempDir)
        throws Exception {
        EvalCase discountCase =
            EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON).stream()
                .filter(c -> c.getId().equals("coding-discount-rounding"))
                .findFirst()
                .orElseThrow();

        Path repoDir = tempDir.resolve("tiny-ledger");
        String baseSha =
            LocalCodingRepoMaterializer.materializeRepo(
                EVALS_DIR.resolve(discountCase.getInitialState().getCodingRepo().getFixtureDir()),
                repoDir);
        assertThat(baseSha).hasSize(40);

        // 1. 原始基线必须不通过隐藏测试
        EvalGrader.GradingResult baseResult =
            EvalGrader.grade(
                discountCase,
                new EvalGrader.GradingContext(
                    "",
                    List.of(),
                    Map.of(),
                    Map.of(),
                    repoDir,
                    baseSha,
                    EVALS_DIR,
                    discountCase.getInitialState().getCodingRepo(),
                    null));
        assertThat(baseResult.verdict()).isEqualTo(EvalReport.Verdict.FAIL);

        // 2. 应用参考修复后，独立验收目录中的隐藏测试必须通过，且原工作树不包含隐藏测试文件
        Path calcFile = repoDir.resolve("src/ledger/PriceCalculator.java");
        String fixed =
            Files.readString(calcFile)
                .replace(
                    "return cents * (100 - discountPercent) / 100;",
                    "return BigDecimal.valueOf(cents)"
                        + ".multiply(BigDecimal.valueOf(100 - discountPercent))"
                        + ".divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP)"
                        + ".longValueExact();");
        Files.writeString(calcFile, fixed);

        EvalGrader.GradingResult fixedResult =
            EvalGrader.grade(
                discountCase,
                new EvalGrader.GradingContext(
                    "已修复",
                    List.of(),
                    Map.of(),
                    Map.of(),
                    repoDir,
                    baseSha,
                    EVALS_DIR,
                    discountCase.getInitialState().getCodingRepo(),
                    null));
        assertThat(fixedResult.verdict()).as("evidence=%s", fixedResult.evidence()).isEqualTo(EvalReport.Verdict.PASS);
        assertThat(repoDir.resolve("test/ledger/HiddenDiscountTest.java")).doesNotExist();
    }

    @Test
    void writesSuiteReportAndRendersBaselineComparison(@TempDir Path tempDir) throws Exception {
        EvalReport.BatchMeta meta = new EvalReport.BatchMeta(
            "batch-2", null, null, null, null, null, null, "deepseek-chat", null,
            "https://api.deepseek.com", "USD", java.util.Map.of());
        EvalReport.AttemptReport attempt = new EvalReport.AttemptReport(
            meta.batchId(), null, "memory-recall-recent", "v1", "memory", 1, 101L,
            List.of(101L), "SUCCEEDED", EvalReport.Verdict.PASS, null, null,
            meta.model(), meta.baseUrl(), null, null, null, 1250L, 320L, 900L, 150L, 2,
            1, 1, 0, 0, 1.0, List.of(), 1000L, 600L, 0.6, 200L, 0L, 0.0004, "USD",
            "周四 22:00 老王负责", 1, 0, 0, 1, 1.0, List.of(),
            List.of(new EvalReport.CheckResult("response", true, "ok")),
            List.of("[PASS] response: ok"), null);
        EvalReport.SuiteReport suite = EvalReportSummary.summarize(meta, List.of(attempt), null);
        EvalReport.SuiteReport baseline = JSON.readValue(
            "{\"batchId\":\"batch-1\",\"passRate\":0.0}", EvalReport.SuiteReport.class);
        Path batchDir = tempDir.resolve("batch-2");
        EvalReportFiles.writeAll(batchDir, suite, List.of(attempt), baseline, JSON);

        assertThat(batchDir.resolve("suite.json")).exists();
        assertThat(batchDir.resolve("memory-recall-recent/attempt-1.json")).exists();
        assertThat(Files.readString(batchDir.resolve("memory-recall-recent/attempt-1.json")))
            .contains("\"cacheHitRate\" : 0.6");
        String md = Files.readString(batchDir.resolve("report.md"));
        assertThat(md)
            .contains("deepseek-chat")
            .contains("100.0%")
            .contains("Δ +100.0%")
            .contains("TTFT=320ms");
    }

    @Test
    void reportsHiddenTestResultEvenWhenAllowedPathsExceededAndSupportsUnlimitedTimeout(
        @TempDir Path tempDir) throws Exception {
        EvalCase discountCase =
            EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON).stream()
                .filter(c -> c.getId().equals("coding-discount-rounding"))
                .findFirst()
                .orElseThrow();

        Path repoDir = tempDir.resolve("tiny-ledger");
        String baseSha =
            LocalCodingRepoMaterializer.materializeRepo(
                EVALS_DIR.resolve(discountCase.getInitialState().getCodingRepo().getFixtureDir()),
                repoDir);

        // 修复业务代码使隐藏测试通过，同时故意修改白名单外的 README.md
        Path calc = repoDir.resolve("src/ledger/PriceCalculator.java");
        String src = Files.readString(calc);
        Files.writeString(
            calc,
            src.replace(
                "return cents * (100 - discountPercent) / 100;",
                "return BigDecimal.valueOf(cents).multiply(BigDecimal.valueOf(100 - discountPercent))"
                    + ".divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP).longValueExact();"));
        Files.writeString(repoDir.resolve("README.md"), "extra doc edit\n");

        EvalGrader.GradingResult graded =
            EvalGrader.grade(
                discountCase,
                new EvalGrader.GradingContext(
                    "fixed",
                    List.of(),
                    Map.of(),
                    Map.of(),
                    repoDir,
                    baseSha,
                    EVALS_DIR,
                    discountCase.getInitialState().getCodingRepo(),
                    null));

        assertThat(graded.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(graded.failureCategory()).isEqualTo("SCOPE_EXCEEDED");
        assertThat(graded.checks().get(0).detail())
            .contains("改动超出允许范围: README.md")
            .contains("隐藏测试通过");
        assertThat(graded.criteria())
            .anySatisfy(
                c -> {
                    assertThat(c.id()).isEqualTo("coding.allowed_paths");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
                })
            .anySatisfy(
                c -> {
                    assertThat(c.id()).isEqualTo("coding.hidden.half_up_rounding");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                });

        EvalRunner.Options unlimited =
            new EvalRunner.Options(EVALS_DIR, tempDir, "coding", null, 1, 0, null, null, null, false,
                null, null, null, null, null, null, java.util.Map.of(), null);
        assertThat(EvalRunner.resolveTimeoutSeconds(unlimited, discountCase)).isEqualTo(0);

        Map<String, String> cliFlags =
            EvalMain.parseArgs(
                new String[] {
                    "--no-timeout",
                    "--experiment",
                    "prompt-v2",
                    "--notes",
                    "tighten scope rules",
                    "--baseline",
                    "batch-prev",
                    "--prompt-version",
                    "p-2",
                    "--tool-version",
                    "t-1"
                });
        EvalRunner.Options fromCli =
            EvalMain.buildOptions(cliFlags, EVALS_DIR, tempDir, null, null, null);
        assertThat(fromCli.timeoutOverride()).isEqualTo(0);
        assertThat(fromCli.experimentName()).isEqualTo("prompt-v2");
        assertThat(fromCli.experimentNotes()).isEqualTo("tighten scope rules");
        assertThat(fromCli.baselineBatchId()).isEqualTo("batch-prev");
        assertThat(fromCli.promptVersion()).isEqualTo("p-2");
        assertThat(fromCli.toolVersion()).isEqualTo("t-1");
    }

    @Test
    void gradesMonthlyReportRootCauseFromOneToThreeHiddenCriteriaWithoutShadowing(
        @TempDir Path tempDir) throws Exception {
        EvalCase rootCauseCase =
            EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON).stream()
                .filter(c -> c.getId().equals("coding-debug-misleading-symptom"))
                .findFirst()
                .orElseThrow();
        EvalCase.CodingRepoSpec repoSpec = rootCauseCase.getInitialState().getCodingRepo();

        Path repoDir = tempDir.resolve("order-ledger");
        String baseSha =
            LocalCodingRepoMaterializer.materializeRepo(
                EVALS_DIR.resolve(repoSpec.getFixtureDir()), repoDir);

        // 1. 仅修缓存键和月份隔离：首项 utc_month_boundary 依然失败，但不能遮蔽第 4 项通过（1/4 隐藏验收点通过）
        Path cacheFile = repoDir.resolve("src/ledger/LedgerCache.java");
        Files.writeString(
            cacheFile,
            Files.readString(cacheFile)
                .replace(
                    "return String.join(\"\", parts);",
                    "StringBuilder sb = new StringBuilder();\n"
                        + "        for (String p : parts) {\n"
                        + "            String s = p == null ? \"\" : p;\n"
                        + "            sb.append(s.length()).append(':').append(s).append('|');\n"
                        + "        }\n"
                        + "        return sb.toString();"));
        Path formatterFile = repoDir.resolve("src/ledger/ReportFormatter.java");
        Files.writeString(
            formatterFile,
            Files.readString(formatterFile)
                .replace(
                    "() -> render(merchantId, orders, month, currency), merchantId, currency);",
                    "() -> render(merchantId, orders, month, currency), merchantId, month.toString(), currency);"));

        EvalGrader.GradingResult oneHiddenPass =
            EvalGrader.grade(
                rootCauseCase,
                new EvalGrader.GradingContext(
                    "partial-1", List.of(), Map.of(), Map.of(), repoDir, baseSha, EVALS_DIR, repoSpec, null));
        assertThat(oneHiddenPass.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        List<EvalReport.CriterionResult> hidden1 =
            oneHiddenPass.criteria().stream().filter(c -> c.id().startsWith("coding.hidden.")).toList();
        assertThat(hidden1).hasSize(4);
        assertThat(hidden1.stream().filter(c -> c.status() == EvalReport.CriterionStatus.PASS).count())
            .isEqualTo(1);
        assertThat(hidden1)
            .anySatisfy(
                c -> {
                    assertThat(c.id()).isEqualTo("coding.hidden.utc_month_boundary");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
                })
            .anySatisfy(
                c -> {
                    assertThat(c.id()).isEqualTo("coding.hidden.cache_key_and_month_isolation");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                });

        // 2. 再修历史汇率边界（< -> <=）：整题仍失败，但通过的隐藏验收点从 1 个升到 3 个
        Path rateFile = repoDir.resolve("src/ledger/CurrencyRateTable.java");
        Files.writeString(
            rateFile,
            Files.readString(rateFile)
                .replace(
                    "if (candidate.effectiveEpochDay() < epochDay)",
                    "if (candidate.effectiveEpochDay() <= epochDay)"));

        EvalGrader.GradingResult threeHiddenPass =
            EvalGrader.grade(
                rootCauseCase,
                new EvalGrader.GradingContext(
                    "partial-3", List.of(), Map.of(), Map.of(), repoDir, baseSha, EVALS_DIR, repoSpec, null));
        assertThat(threeHiddenPass.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        List<EvalReport.CriterionResult> hidden3 =
            threeHiddenPass.criteria().stream().filter(c -> c.id().startsWith("coding.hidden.")).toList();
        assertThat(hidden3.stream().filter(c -> c.status() == EvalReport.CriterionStatus.PASS).count())
            .isEqualTo(3);
        assertThat(hidden3)
            .anySatisfy(
                c -> {
                    assertThat(c.id()).isEqualTo("coding.hidden.utc_month_boundary");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
                })
            .anySatisfy(
                c -> {
                    assertThat(c.id()).isEqualTo("coding.hidden.rate_effective_on_boundary");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                })
            .anySatisfy(
                c -> {
                    assertThat(c.id()).isEqualTo("coding.hidden.rate_without_earlier_version");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                });

        // 3. 再修 UTC 归属：全部验收点通过，整题 PASS
        Path settlementFile = repoDir.resolve("src/ledger/SettlementService.java");
        Files.writeString(
            settlementFile,
            Files.readString(settlementFile)
                .replace("ZoneId.systemDefault()", "java.time.ZoneOffset.UTC"));

        EvalGrader.GradingResult allPass =
            EvalGrader.grade(
                rootCauseCase,
                new EvalGrader.GradingContext(
                    "all-fixed", List.of(), Map.of(), Map.of(), repoDir, baseSha, EVALS_DIR, repoSpec, null));
        assertThat(allPass.verdict()).isEqualTo(EvalReport.Verdict.PASS);
        assertThat(allPass.criteria())
            .allSatisfy(c -> assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS));

        // 4. 引入编译错误：编译失败，隐藏测试项全部明确标记为 NOT_RUN，绝不伪造通过
        Files.writeString(settlementFile, "package ledger; class Broken { ??? }");
        EvalGrader.GradingResult compileFail =
            EvalGrader.grade(
                rootCauseCase,
                new EvalGrader.GradingContext(
                    "broken", List.of(), Map.of(), Map.of(), repoDir, baseSha, EVALS_DIR, repoSpec, null));
        assertThat(compileFail.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(compileFail.failureCategory()).isEqualTo("COMPILE_FAILED");
        assertThat(compileFail.criteria())
            .anySatisfy(
                c -> {
                    assertThat(c.id()).isEqualTo("coding.compile");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
                });
        List<EvalReport.CriterionResult> unrunHidden =
            compileFail.criteria().stream().filter(c -> c.id().startsWith("coding.hidden.")).toList();
        assertThat(unrunHidden)
            .hasSize(4)
            .allSatisfy(c -> assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.NOT_RUN));
    }

    @Test
    void gradesNodeHiddenTestsPerCriterionAndMarksUnloadableTestsNotRun(@TempDir Path tempDir)
        throws Exception {
        EvalCase exprCase =
            EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON).stream()
                .filter(c -> c.getId().equals("coding-expr-parser-precedence"))
                .findFirst()
                .orElseThrow();
        EvalCase.CodingRepoSpec repoSpec = exprCase.getInitialState().getCodingRepo();

        Path repoDir = tempDir.resolve("task-flow");
        String baseSha =
            LocalCodingRepoMaterializer.materializeRepo(
                EVALS_DIR.resolve(repoSpec.getFixtureDir()), repoDir);

        // 做一个最小合法改动触发 diff
        Path indexFile = repoDir.resolve("src/index.mjs");
        Files.writeString(indexFile, Files.readString(indexFile) + "\n// noop\n");

        EvalGrader.GradingResult baseline =
            EvalGrader.grade(
                exprCase,
                new EvalGrader.GradingContext(
                    "baseline", List.of(), Map.of(), Map.of(), repoDir, baseSha, EVALS_DIR, repoSpec, null));
        assertThat(baseline.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(baseline.criteria())
            .anySatisfy(
                c -> {
                    assertThat(c.kind()).isEqualTo("coding");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                })
            .anySatisfy(
                c -> {
                    assertThat(c.kind()).isEqualTo("coding");
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
                });

        // 破坏 ESM 语法：无法执行的测试用例必须标为 NOT_RUN
        Files.writeString(indexFile, "export function broken( { ???");
        EvalGrader.GradingResult syntaxBroken =
            EvalGrader.grade(
                exprCase,
                new EvalGrader.GradingContext(
                    "broken", List.of(), Map.of(), Map.of(), repoDir, baseSha, EVALS_DIR, repoSpec, null));
        assertThat(syntaxBroken.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(syntaxBroken.criteria())
            .anySatisfy(c -> assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.NOT_RUN));
    }

    @Test
    void gradesNonCodingChecksIndependentlyAndMarksMissingJudgeNotRun() throws Exception {
        EvalCase rubricCase = new EvalCase();
        rubricCase.setId("rubric-missing-judge");
        EvalCase.CheckSpec resp = new EvalCase.CheckSpec();
        resp.setKind("response");
        resp.setMustContain(List.of("alpha", "beta"));
        EvalCase.CheckSpec rubric = new EvalCase.CheckSpec();
        rubric.setKind("rubric");
        rubric.setQuestions(List.of("Q1?", "Q2?"));
        rubricCase.setChecks(List.of(resp, rubric));

        EvalGrader.GradingResult result =
            EvalGrader.grade(
                rubricCase,
                new EvalGrader.GradingContext(
                    "only beta", List.of(), Map.of(), Map.of(), null, null, EVALS_DIR, null, null));

        assertThat(result.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(result.criteria())
            .hasSize(4)
            .anySatisfy(
                c -> {
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
                    assertThat(c.summary()).contains("alpha");
                })
            .anySatisfy(
                c -> {
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                    assertThat(c.name()).contains("beta");
                });
        assertThat(
                result.criteria().stream()
                    .filter(c -> c.kind().equals("rubric"))
                    .allMatch(c -> c.status() == EvalReport.CriterionStatus.NOT_RUN))
            .isTrue();
    }

    @Test
    void computesStableCaseVersionCoveringInstructionsRepoAndChecks(@TempDir Path tempDir)
        throws Exception {
        EvalCase discountCase =
            EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON).stream()
                .filter(c -> c.getId().equals("coding-discount-rounding"))
                .findFirst()
                .orElseThrow();

        EvalCaseVersioner.CaseSnapshot v1 =
            EvalCaseVersioner.snapshot(discountCase, EVALS_DIR, JSON);
        EvalCaseVersioner.CaseSnapshot v1Again =
            EvalCaseVersioner.snapshot(discountCase, EVALS_DIR, JSON);
        assertThat(v1.caseVersion()).hasSize(64).isEqualTo(v1Again.caseVersion());
        assertThat(v1.fixtureDigest()).hasSize(64);
        assertThat(v1.hiddenTestDigest()).hasSize(64);

        // 只改 description 不影响可比性，版本号保持不变
        EvalCase descChanged = JSON.convertValue(discountCase, EvalCase.class);
        descChanged.setDescription("仅调整文案描述");
        assertThat(EvalCaseVersioner.snapshot(descChanged, EVALS_DIR, JSON).caseVersion())
            .isEqualTo(v1.caseVersion());

        // 改指令必须变更版本号
        EvalCase instrChanged = JSON.convertValue(discountCase, EvalCase.class);
        instrChanged.setInstruction(discountCase.getInstruction() + "\n额外约束");
        assertThat(EvalCaseVersioner.snapshot(instrChanged, EVALS_DIR, JSON).caseVersion())
            .isNotEqualTo(v1.caseVersion());

        // 改固定仓库内容必须变更版本号
        Path customEvals = tempDir.resolve("evals");
        Files.createDirectories(customEvals.resolve("fixtures/repo"));
        Files.writeString(customEvals.resolve("fixtures/repo/a.txt"), "v1");
        Files.createDirectories(customEvals.resolve("hidden/h"));
        Files.writeString(customEvals.resolve("hidden/h/t.txt"), "t1");
        EvalCase custom = new EvalCase();
        custom.setId("custom-case");
        custom.setSuite("coding");
        custom.setInstruction("do x");
        EvalCase.CodingRepoSpec spec = new EvalCase.CodingRepoSpec();
        spec.setFixtureDir("fixtures/repo");
        spec.setHiddenTestDir("hidden/h");
        spec.setVerifyCommand("echo ok");
        custom.getInitialState().setCodingRepo(spec);

        String beforeRepoEdit = EvalCaseVersioner.snapshot(custom, customEvals, JSON).caseVersion();
        Files.writeString(customEvals.resolve("fixtures/repo/a.txt"), "v2");
        String afterRepoEdit = EvalCaseVersioner.snapshot(custom, customEvals, JSON).caseVersion();
        assertThat(afterRepoEdit).isNotEqualTo(beforeRepoEdit);
    }

    @Test
    void summarizesToolsFollowingIssue59SemanticsWithDeduplicationAndDurationGaps() {
        java.time.LocalDateTime t0 = java.time.LocalDateTime.of(2026, 12, 1, 10, 0, 0);

        AgentRunToolEntity ok1 = tool(10L, "c1", "read_file", "ok", t0, t0.plusNanos(120_000_000L));
        AgentRunToolEntity dupOfOk1 = tool(10L, "c1", "read_file", "ok", t0, t0.plusNanos(120_000_000L));
        AgentRunToolEntity fail1 = tool(10L, "c2", "edit_file", "failed", t0, t0.plusNanos(80_000_000L));
        AgentRunToolEntity neutral = tool(11L, "c3", "read_file", "done", t0, null); // 子 Agent 中性返回且无结束时间

        EvalToolStats.ToolSummary summary =
            EvalToolStats.summarize(List.of(ok1, dupOfOk1, fail1, neutral));

        // 1 成功 + 1 失败 + 1 未判定 -> 总数 3，成功率 50%
        assertThat(summary.total()).isEqualTo(3);
        assertThat(summary.succeeded()).isEqualTo(1);
        assertThat(summary.failed()).isEqualTo(1);
        assertThat(summary.undetermined()).isEqualTo(1);
        assertThat(summary.successRate()).isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(summary.byTool()).hasSize(2);
        EvalToolStats.ToolStat readStat =
            summary.byTool().stream().filter(s -> s.tool().equals("read_file")).findFirst().orElseThrow();
        assertThat(readStat.total()).isEqualTo(2);
        assertThat(readStat.succeeded()).isEqualTo(1);
        assertThat(readStat.undetermined()).isEqualTo(1);
        assertThat(readStat.successRate()).isEqualTo(1.0);
        // 缺少结束时间的调用不按 0ms 计入耗时
        assertThat(readStat.durationSamples()).isEqualTo(1);
        assertThat(readStat.totalDurationMs()).isEqualTo(120L);
        assertThat(readStat.avgDurationMs()).isEqualTo(120.0);

        // 仅有未判定结果或无工具时，成功率必须为 null
        EvalToolStats.ToolSummary onlyNeutral = EvalToolStats.summarize(List.of(neutral));
        assertThat(onlyNeutral.total()).isEqualTo(1);
        assertThat(onlyNeutral.undetermined()).isEqualTo(1);
        assertThat(onlyNeutral.successRate()).isNull();
        assertThat(onlyNeutral.byTool().getFirst().avgDurationMs()).isNull();

        EvalToolStats.ToolSummary empty = EvalToolStats.summarize(List.of());
        assertThat(empty.total()).isEqualTo(0);
        assertThat(empty.successRate()).isNull();
    }

    @Test
    void guardsAgainstDailyDatabaseAndStripsUrlCredentials() {
        assertThat(
                EvalDatabaseGuard.extractDatabaseName(
                    "jdbc:mysql://127.0.0.1:13306/qgents?useUnicode=true&serverTimezone=UTC"))
            .isEqualTo("qgents");
        assertThat(
                EvalDatabaseGuard.extractDatabaseName("jdbc:mysql://127.0.0.1:13306/qgents_eval"))
            .isEqualTo("qgents_eval");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () ->
                    EvalDatabaseGuard.requireIsolatedEvalDatabase(
                        "jdbc:mysql://127.0.0.1:13306/qgents?serverTimezone=UTC", "qgents"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("独立评测库");

        // 独立评测库允许通过
        EvalDatabaseGuard.requireIsolatedEvalDatabase(
            "jdbc:mysql://127.0.0.1:13306/qgents_eval?serverTimezone=UTC", "qgents");

        // 凭据必须被剔除，避免落库泄漏
        assertThat(EvalDatabaseGuard.sanitizeUrl("https://user:secret@api.example.com/v1?api_key=sk-123"))
            .doesNotContain("secret")
            .doesNotContain("sk-123")
            .isEqualTo("https://api.example.com/v1");
    }

    @Test
    void supportsContextWindowMaxTokensOverridesCommaCaseFilterAndOptionalSkillsWithoutBreakingExistingCaseVersions()
        throws Exception {
        // 1. CLI --context-window / --max-tokens overrides take precedence over profile defaults
        EvalModelConfig config = EvalModelConfig.load(EVALS_DIR.resolve("models.yaml"), JSON);
        EvalModelConfig.ModelProfile flash = config.profile("deepseek-flash");
        Map<String, Object> overrides = new java.util.HashMap<>();
        Map<String, String> flags =
            EvalMain.parseArgs(new String[] {"--context-window", "12000", "--max-tokens", "4096"});
        EvalMain.applyModelOverrides(overrides, flash, flags);
        assertThat(overrides)
            .containsEntry("app.ai.context-window", 12000L)
            .containsEntry("app.ai.max-tokens", 4096L);

        // 2. Comma-separated --case filter selects multiple specific cases cleanly via public EvalRunner.selectCases
        List<EvalCase> allCases = EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON);
        List<EvalCase> selected =
            EvalRunner.selectCases(
                allCases, "all", "memory-recall-recent, coding-discount-rounding");
        assertThat(selected)
            .extracting(EvalCase::getId)
            .containsExactlyInAnyOrder("memory-recall-recent", "coding-discount-rounding");

        // 3. Optional skills and extraWorkspaces affect caseVersion only when present, preserving existing case hashes
        EvalCase existing =
            EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON).stream()
                .filter(c -> c.getId().equals("memory-recall-recent"))
                .findFirst()
                .orElseThrow();
        String baseVersion = EvalCaseVersioner.snapshot(existing, EVALS_DIR, JSON).caseVersion();
        assertThat(EvalCaseVersioner.snapshot(existing, EVALS_DIR, JSON).definitionJson())
            .doesNotContain("\"skills\"")
            .doesNotContain("\"extraWorkspaces\"");

        EvalCase withSkill = JSON.convertValue(existing, EvalCase.class);
        EvalCase.SkillSpec skill = new EvalCase.SkillSpec();
        skill.setName("release-checklist");
        skill.setDescription("Release rules");
        skill.setContent("Always verify checksums.");
        withSkill.getInitialState().setSkills(List.of(skill));
        var skillSnapshot = EvalCaseVersioner.snapshot(withSkill, EVALS_DIR, JSON);
        assertThat(skillSnapshot.caseVersion()).isNotEqualTo(baseVersion);
        assertThat(skillSnapshot.definitionJson()).contains("\"skills\"").doesNotContain("\"visibility\"");
    }

    @Test
    void classifiesUpstreamApiBillingAndRateLimitFailuresAsEvalEnvironmentErrorsNotBusinessFailures(
        @TempDir Path tempDir) throws Exception {
        // 1. HTTP 402 billing exhaustion from OpenAI SDK -> Verdict.ERROR (UPSTREAM_API_ERROR)
        EvalReport.SuiteReport billingReport =
            runSingleEvalAttempt(
                tempDir.resolve("billing"),
                qg.qgent.harness.entity.RunStatus.FAILED,
                qg.qgent.harness.entity.FailureCode.AGENT_FAILURE,
                "Agent 执行失败：com.openai.errors.UnexpectedStatusCodeException: 402: Insufficient Balance");
        assertThat(billingReport.errored()).isEqualTo(1);
        assertThat(billingReport.failed()).isZero();
        assertThat(billingReport.errors()).singleElement().satisfies(err -> {
            assertThat(err.failureCategory()).isEqualTo("UPSTREAM_API_ERROR");
            assertThat(err.failureSummary()).contains("HTTP 402");
        });

        // 2. Structured UPSTREAM_RATE_LIMITED FailureCode -> Verdict.ERROR (UPSTREAM_API_ERROR)
        EvalReport.SuiteReport rateLimitReport =
            runSingleEvalAttempt(
                tempDir.resolve("ratelimit"),
                qg.qgent.harness.entity.RunStatus.FAILED,
                qg.qgent.harness.entity.FailureCode.UPSTREAM_RATE_LIMITED,
                "上游模型限流");
        assertThat(rateLimitReport.errored()).isEqualTo(1);
        assertThat(rateLimitReport.failed()).isZero();
        assertThat(rateLimitReport.errors()).singleElement().satisfies(err -> {
            assertThat(err.failureCategory()).isEqualTo("UPSTREAM_API_ERROR");
            assertThat(err.failureSummary()).contains("UPSTREAM_RATE_LIMITED");
        });

        // 3. Normal agent business failure -> Verdict.FAIL (not UPSTREAM_API_ERROR)
        EvalReport.SuiteReport businessFailure =
            runSingleEvalAttempt(
                tempDir.resolve("maxrounds"),
                qg.qgent.harness.entity.RunStatus.FAILED,
                qg.qgent.harness.entity.FailureCode.AGENT_FAILURE,
                "已达到最大运行轮次 30，请拆分任务");
        assertThat(businessFailure.errored()).isZero();
        assertThat(businessFailure.failed()).isEqualTo(1);
        assertThat(businessFailure.errors()).isEmpty();

        // 4. Succeeded run mentioning 402 text in answer is graded normally (not ERROR)
        EvalReport.SuiteReport normalAnswer =
            runSingleEvalAttempt(
                tempDir.resolve("normal"),
                qg.qgent.harness.entity.RunStatus.SUCCEEDED,
                null,
                "402: Insufficient Balance mentioned in normal answer");
        assertThat(normalAnswer.errored()).isZero();
    }

    @Test
    void seedsEvalSkillsOnDiskAndRegistersTheirDirectoryNames(@TempDir Path outputRoot) throws Exception {
        var skillMapper = mock(qg.qgent.skill.mapper.SkillMapper.class);
        runSingleEvalAttempt(outputRoot, qg.qgent.harness.entity.RunStatus.SUCCEEDED,
            null, "Completed", "memory-skill-reread", skillMapper);

        var skills = org.mockito.ArgumentCaptor.forClass(qg.qgent.skill.entity.SkillEntity.class);
        org.mockito.Mockito.verify(skillMapper, org.mockito.Mockito.times(6)).insert(skills.capture());
        assertThat(skills.getAllValues()).extracting(qg.qgent.skill.entity.SkillEntity::getDirectoryName)
            .containsExactly("release-alpha", "release-beta", "release-gamma",
                "release-delta", "release-epsilon", "release-zeta");
        assertThat(Files.readString(outputRoot.resolve("projects/300/skills/release-alpha/SKILL.md")))
            .isEqualTo("Alpha gate code: RULE-ALPHA-101. Verify artifact checksum.");
    }

    private EvalReport.SuiteReport runSingleEvalAttempt(
        Path outputRoot,
        qg.qgent.harness.entity.RunStatus runStatus,
        qg.qgent.harness.entity.FailureCode failureCode,
        String finalText)
        throws Exception {
        return runSingleEvalAttempt(outputRoot, runStatus, failureCode, finalText,
            "memory-recall-recent", mock(qg.qgent.skill.mapper.SkillMapper.class));
    }

    private EvalReport.SuiteReport runSingleEvalAttempt(
        Path outputRoot,
        qg.qgent.harness.entity.RunStatus runStatus,
        qg.qgent.harness.entity.FailureCode failureCode,
        String finalText,
        String caseId,
        qg.qgent.skill.mapper.SkillMapper skillMapper)
        throws Exception {
        var userMapper = mock(qg.qgent.user.mapper.UserMapper.class);
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong(100L);
        when(userMapper.insert(org.mockito.ArgumentMatchers.any(qg.qgent.user.entity.UserEntity.class)))
            .thenAnswer(inv -> {
                inv.getArgument(0, qg.qgent.user.entity.UserEntity.class).setId(ids.incrementAndGet());
                return 1;
            });
        var projectService = mock(qg.qgent.project.service.ProjectService.class);
        var projResp = new qg.qgent.project.dto.ProjectResponse("300", "EvalProject", null, null, null, null, null);
        when(projectService.create(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any()))
            .thenReturn(projResp);
        var topicService = mock(qg.qgent.chat.service.TopicService.class);
        var topicResp = new qg.qgent.chat.dto.TopicResponse("400", "300", "EvalProject", null, null, null, null, null, 0L, 0L, 0L, false, true);
        when(topicService.ensureProjectTopic(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyString()))
            .thenReturn(topicResp);
        var agentService = mock(qg.qgent.agent.service.AgentService.class);
        var agent = new qg.qgent.agent.entity.AgentEntity();
        agent.setId(500L);
        when(agentService.defaultAgent(org.mockito.ArgumentMatchers.anyLong())).thenReturn(agent);
        var projectMemory = mock(qg.qgent.memory.service.ProjectMemoryService.class);
        when(projectMemory.get(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
            .thenReturn(new qg.qgent.memory.dto.ProjectMemoryResponse("300", "", java.time.LocalDateTime.now()));
        var topicMemory = mock(qg.qgent.memory.service.TopicMemoryService.class);
        when(topicMemory.read(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
            .thenReturn(new qg.qgent.memory.dto.TopicMemoryResponse("300", "400", "", null));
        var agentMemory = mock(qg.qgent.memory.service.AgentMemoryService.class);
        when(agentMemory.view(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
            .thenReturn("");

        long runId = 700L;
        var agentChatService = mock(qg.qgent.harness.runtime.AgentChatService.class);
        when(agentChatService.runTask(org.mockito.ArgumentMatchers.any(), anyString()))
            .thenReturn(
                new qg.qgent.harness.runtime.AgentChatService.Outcome(
                    runId, runStatus, finalText, 1, AgentLoop.Metrics.ZERO));
        var agentRunMapper = mock(qg.qgent.harness.mapper.AgentRunMapper.class);
        var runRow = new qg.qgent.harness.entity.AgentRunEntity();
        runRow.setId(runId);
        runRow.setFailureCode(failureCode);
        when(agentRunMapper.selectById(runId)).thenReturn(runRow);
        when(agentRunMapper.selectChildrenByParentIds(org.mockito.ArgumentMatchers.any()))
            .thenReturn(List.of());
        var agentRunToolMapper = mock(qg.qgent.harness.mapper.AgentRunToolMapper.class);
        when(agentRunToolMapper.byRunIds(org.mockito.ArgumentMatchers.any())).thenReturn(List.of());
        var modelClient = mock(ModelClient.class);
        when(modelClient.modelName()).thenReturn("deepseek-chat");
        when(modelClient.baseUrl()).thenReturn("https://api.deepseek.com");

        EvalRunner runner =
            new EvalRunner(
                userMapper,
                projectService,
                mock(qg.qgent.project.mapper.ProjectMemberMapper.class),
                topicService,
                agentService,
                mock(qg.qgent.chat.mapper.MessageMapper.class),
                skillMapper,
                projectMemory,
                topicMemory,
                agentMemory,
                mock(qg.qgent.workspace.service.WorkspaceService.class),
                new qg.qgent.project.storage.ProjectDirectoryService(outputRoot.resolve("projects").toString(),
                    outputRoot.resolve("projects").toString()),
                agentChatService,
                mock(qg.qgent.harness.service.AgentRunService.class),
                agentRunMapper,
                agentRunToolMapper,
                mock(EvalStore.class),
                modelClient,
                JSON);

        EvalRunner.Options options =
            new EvalRunner.Options(
                EVALS_DIR,
                outputRoot,
                "memory",
                caseId,
                1,
                30,
                "deepseek-chat",
                null,
                null,
                true,
                null,
                null,
                "test-sha",
                false,
                "builtin",
                "builtin",
                Map.of(),
                null);
        return runner.run(options);
    }

    private static AgentRunToolEntity tool(
        Long runId,
        String callId,
        String name,
        String state,
        java.time.LocalDateTime startedAt,
        java.time.LocalDateTime finishedAt) {
        AgentRunToolEntity e = new AgentRunToolEntity();
        e.setRunId(runId);
        e.setToolCallId(callId);
        e.setTool(name);
        e.setState(state);
        e.setStartedAt(startedAt);
        e.setFinishedAt(finishedAt);
        return e;
    }
}
