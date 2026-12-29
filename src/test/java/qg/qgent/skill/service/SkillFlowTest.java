package qg.qgent.skill.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import qg.qgent.common.web.GlobalExceptionHandler;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.controller.SkillController;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.skill.tool.ActivateSkillTool;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SkillFlowTest {
    private static final String ROOT = "/api/v1/projects/1/skills";
    private static final String ORIGINAL = document("example");
    private final ObjectMapper json = new ObjectMapper();
    private final EventService events = mock(EventService.class);
    private final UserQueries userQueries = new UserQueries();
    private IsolatedMysql db;
    private MockMvc mvc;
    private SkillService service;
    @TempDir Path projectData;

    @BeforeEach
    void setUp() throws Exception {
        db = new IsolatedMysql();
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash,avatar_url) VALUES
                    (1,'admin@example.test','Admin','unused','admin.png'),
                    (2,'member@example.test','Member','unused','member.png'),
                    (3,'other@example.test','Other','unused',NULL);
                INSERT INTO projects(id,created_by,name,status) VALUES
                    (1,1,'Project','ACTIVE'),(2,1,'Other','ACTIVE'),(3,1,'Archived','ARCHIVED');
                INSERT INTO project_members(project_id,user_id,role) VALUES
                    (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER'),(3,2,'PROJECT_MEMBER');
                """);
        }
        var session = db.transactionalSession(SkillMapper.class, UserMapper.class,
            ProjectMapper.class, ProjectMemberMapper.class);
        session.getSqlSessionFactory().getConfiguration().addInterceptor(userQueries);
        var access = new ProjectAccessService(session.getMapper(ProjectMapper.class),
            session.getMapper(ProjectMemberMapper.class));
        var storage = new SkillStorage(new ProjectDirectoryService(projectData.toString(), projectData.toString()));
        service = new SkillService(session.getMapper(SkillMapper.class), access,
            new SkillViews(session.getMapper(UserMapper.class), storage), events, storage,
            new ProjectSkillLock(), db.transactions().getTransactionManager(), new SkillImportProperties());
        mvc = MockMvcBuilders.standaloneSetup(new SkillController(service))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler()).addFilters(new RequestIdFilter()).build();
        authenticate(2L);
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        if (db != null) db.close();
    }

    @Test
    void memberCanPreviewWithoutPersistingAndCreationPreservesDocument() throws Exception {
        mvc.perform(multipart(ROOT + "/preview").file(file("example")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.validCount").value(1))
            .andExpect(jsonPath("$.data.items[0].name").value("example"))
            .andExpect(jsonPath("$.data.items[0].description").value("测试用途"))
            .andExpect(jsonPath("$.data.items[0].fileCount").value(1));
        mvc.perform(get(ROOT)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        assertThat(projectData.resolve("1/skills")).doesNotExist();

        String id = create("example");
        assertThat(Files.readString(projectData.resolve("1/skills/example/SKILL.md"))).isEqualTo(ORIGINAL);
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.content").value(ORIGINAL))
            .andExpect(jsonPath("$.data.creator.id").value("2"))
            .andExpect(jsonPath("$.data.creator.displayName").value("Member"))
            .andExpect(jsonPath("$.data.creator.avatarUrl").value("member.png"));
        verify(events).publish(eq(1L), isNull(), eq("skill.created"), eq(id), any());

        mvc.perform(multipart(ROOT + "/preview").file(file("EXAMPLE")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.invalidCount").value(1))
            .andExpect(jsonPath("$.data.items[0].errorCode").value("SKILL_NAME_CONFLICT"));
    }

    @Test
    void archivePreviewDiscoversIndependentSkillsAndPreservesNestedFiles() throws Exception {
        var upload = zip(Map.of(
            "pack/guide/SKILL.md", ORIGINAL,
            "pack/guide/refs/SKILL.md", document("revised"),
            "pack/guide/refs/notes.txt", "notes",
            "pack/guide/.DS_Store", "junk",
            "pack/invalid/SKILL.md", "missing frontmatter",
            "__MACOSX/SKILL.md", ORIGINAL));
        mvc.perform(multipart(ROOT + "/preview").file(upload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.validCount").value(1))
            .andExpect(jsonPath("$.data.invalidCount").value(1))
            .andExpect(jsonPath("$.data.items[0].sourcePath").value("pack/guide"))
            .andExpect(jsonPath("$.data.items[0].fileCount").value(3))
            .andExpect(jsonPath("$.data.items[1].errorCode").value("INVALID_SKILL_DOCUMENT"));
        mvc.perform(get(ROOT)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        assertThat(projectData.resolve("1/skills")).doesNotExist();
    }

    @Test
    void memberImportsValidArchiveItemsToUniqueReadableDirectories() throws Exception {
        Files.createDirectories(projectData.resolve("1/skills/项目规范"));
        var upload = zip(Map.of(
            "a/SKILL.md", document("项目/规范"),
            "a/refs/readme.md", "# reference",
            "b/SKILL.md", document("项目/规范"),
            "c/SKILL.md", "bad",
            "d/SKILL.md", document("项目?规范")));
        mvc.perform(multipart(ROOT + "/preview").file(upload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.validCount").value(2))
            .andExpect(jsonPath("$.data.items[1].errorCode").value("SKILL_NAME_CONFLICT"));
        mvc.perform(multipart(ROOT).file(upload))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.succeededCount").value(2))
            .andExpect(jsonPath("$.data.failedCount").value(2))
            .andExpect(jsonPath("$.data.succeeded[0].directoryName").value("项目规范-2"))
            .andExpect(jsonPath("$.data.succeeded[0].fileCount").value(2))
            .andExpect(jsonPath("$.data.succeeded[1].directoryName").value("项目规范-3"))
            .andExpect(jsonPath("$.data.failed[0].sourcePath").value("b"))
            .andExpect(jsonPath("$.data.failed[0].code").value("SKILL_NAME_CONFLICT"))
            .andExpect(jsonPath("$.data.failed[1].code").value("INVALID_SKILL_DOCUMENT"));
        assertThat(Files.readString(projectData.resolve("1/skills/项目规范-2/refs/readme.md")))
            .isEqualTo("# reference");
        verify(events, times(2)).publish(eq(1L), isNull(), eq("skill.created"), anyString(), any());
    }

    @Test
    void invalidArchivesAreRejectedBeforeAnySkillIsWritten() throws Exception {
        var tooMany = new HashMap<String, String>();
        tooMany.put("SKILL.md", ORIGINAL);
        for (int i = 0; i < 100; i++) {
            tooMany.put("refs/" + i + ".txt", "");
        }
        var tooManyDirs = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(tooManyDirs)) {
            for (int i = 0; i < 501; i++) {
                zip.putArchiveEntry(new ZipArchiveEntry("dir-" + i + "/"));
                zip.closeArchiveEntry();
            }
        }
        for (var upload : List.of(
            zip(Map.of("guide/SKILL.md", ORIGINAL, "guide/../invalid.txt", "")),
            zip(Map.of("guide/SKILL.md", ORIGINAL, "guide/link", "SKILL.md"), "guide/link"),
            zip(Map.of("SKILL.md", ORIGINAL, "large.txt", "x".repeat(5 * 1024 * 1024))),
            zip(Map.of("SKILL.md", ORIGINAL, "oversized-file.txt", "x".repeat(1024 * 1024 + 1))),
            zip(tooMany),
            new MockMultipartFile("file", "many-dirs.zip", "application/zip", tooManyDirs.toByteArray()),
            zip(Map.of("README.md", "# No entrypoint")),
            new MockMultipartFile("file", "corrupt.zip", "application/zip", new byte[] {1, 2, 3}),
            new MockMultipartFile("file", "skill.md", "text/markdown", ORIGINAL.getBytes(StandardCharsets.UTF_8)),
            new MockMultipartFile("file", "path/SKILL.md", "text/markdown", ORIGINAL.getBytes(StandardCharsets.UTF_8)),
            new MockMultipartFile("file", "notes.txt", "text/plain", ORIGINAL.getBytes(StandardCharsets.UTF_8)))) {
            mvc.perform(multipart(ROOT).file(upload)).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("INVALID_SKILL_ARCHIVE"));
        }
        mvc.perform(get(ROOT)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        assertThat(projectData.resolve("1/skills")).doesNotExist();
        verifyNoInteractions(events);
    }

    @Test
    void macOsJunkEntriesDoNotCountAgainstArchiveFileLimit() throws Exception {
        var entries = new HashMap<String, String>();
        entries.put("pack/SKILL.md", ORIGINAL);
        for (int i = 0; i < 55; i++) {
            entries.put("pack/refs/" + i + ".txt", "ok");
            entries.put("__MACOSX/pack/refs/._" + i + ".txt", "junk");
        }
        mvc.perform(multipart(ROOT + "/preview").file(zip(entries)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.validCount").value(1))
            .andExpect(jsonPath("$.data.items[0].fileCount").value(56));
    }

    @Test
    void missingDiskDirectoryDoesNotBreakListTransitionOrDelete() throws Exception {
        String healthyId = create("healthy");
        String missingId = create("missing");
        Files.delete(projectData.resolve("1/skills/missing/SKILL.md"));
        Files.delete(projectData.resolve("1/skills/missing"));

        mvc.perform(get(ROOT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.length()").value(2))
            .andExpect(jsonPath("$.data[?(@.id == '" + missingId + "')].fileCount").value(is(List.of(0))))
            .andExpect(jsonPath("$.data[?(@.id == '" + healthyId + "')].fileCount").value(is(List.of(1))));
        action(missingId, "disable").andExpect(jsonPath("$.data.status").value("DISABLED"))
            .andExpect(jsonPath("$.data.fileCount").value(0));
        action(missingId, "enable").andExpect(jsonPath("$.data.status").value("ACTIVE"))
            .andExpect(jsonPath("$.data.fileCount").value(0));
        mvc.perform(get(ROOT + "/" + missingId)).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error.code").value("SKILL_FILE_NOT_FOUND"));
        assertThat(new ActivateSkillTool(service, 2L, 1L).activateSkill(missingId).errorCode())
            .isEqualTo("SKILL_FILE_NOT_FOUND");
        mvc.perform(delete(ROOT + "/" + missingId)).andExpect(status().isOk());
        mvc.perform(get(ROOT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(List.of(healthyId))));
    }

    @Test
    void controlCharactersInSkillDocumentAreRejectedAtImport() throws Exception {
        var upload = new MockMultipartFile("file", "SKILL.md", "text/markdown",
            (ORIGINAL + "\u001B[31mred").getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart(ROOT + "/preview").file(upload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.invalidCount").value(1))
            .andExpect(jsonPath("$.data.items[0].errorCode").value("INVALID_SKILL_DOCUMENT"));
        mvc.perform(multipart(ROOT).file(upload))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.succeededCount").value(0))
            .andExpect(jsonPath("$.data.failed[0].code").value("INVALID_SKILL_DOCUMENT"));
    }

    @Test
    void memberInspectsFilesWithStablePathsAndBoundedTextPreview() throws Exception {
        String id = importedId(mvc.perform(multipart(ROOT).file(zip(Map.of(
            "SKILL.md", ORIGINAL,
            "tools/run.sh", "#!/bin/sh\necho hello\n",
            "A.md", "# Supplement",
            "binary.dat", "\u0000\u0001",
            "large.txt", "x".repeat(256 * 1024 + 1))))));
        String skill = ROOT + "/" + id;
        mvc.perform(get(skill)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.content").value(ORIGINAL))
            .andExpect(jsonPath("$.data.files[*].path")
                .value(is(List.of("SKILL.md", "A.md", "binary.dat", "large.txt", "tools/run.sh"))));
        mvc.perform(get(skill + "/file").param("path", "tools/run.sh")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.path").value("tools/run.sh"))
            .andExpect(jsonPath("$.data.binary").value(false))
            .andExpect(jsonPath("$.data.content").value("#!/bin/sh\necho hello\n"));
        mvc.perform(get(skill + "/file").param("path", "A.md")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.content").value("# Supplement"));
        for (String path : List.of("binary.dat", "large.txt")) {
            mvc.perform(get(skill + "/file").param("path", path)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.binary").value(true))
                .andExpect(jsonPath("$.data.content").doesNotExist());
        }
        for (String path : List.of("tools", "tools/../SKILL.md", "/SKILL.md", "tools\\run.sh")) {
            mvc.perform(get(skill + "/file").param("path", path)).andExpect(status().isUnprocessableContent());
        }
    }

    @Test
    void membersAndAgentsUseActiveSkillsAndRepeatedTransitionsConflict() throws Exception {
        authenticate(1L);
        String id = create("example");
        authenticate(2L);
        var tool = new ActivateSkillTool(service, 2L, 1L);
        assertThat(tool.activateSkill(id).text()).endsWith("\nSKILL.md:\n" + ORIGINAL);
        mvc.perform(post(ROOT + "/" + id + "/enable")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.error.code").value("SKILL_STATE_CONFLICT"));
        action(id, "disable").andExpect(jsonPath("$.data.status").value("DISABLED"));
        verify(events).publish(eq(1L), isNull(), eq("skill.disabled"), eq(id), any());
        mvc.perform(post(ROOT + "/" + id + "/disable")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.error.code").value("SKILL_STATE_CONFLICT"));
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.status").value("DISABLED"));
        assertThat(tool.activateSkill(id).errorCode()).isEqualTo("SKILL_NOT_AVAILABLE");
        action(id, "enable").andExpect(jsonPath("$.data.status").value("ACTIVE"));
        verify(events).publish(eq(1L), isNull(), eq("skill.enabled"), eq(id), any());
        assertThat(tool.activateSkill(id).text()).endsWith("\nSKILL.md:\n" + ORIGINAL);
    }

    @Test
    void listsBothStatusesForMembersAndKeepsCatalogActiveAndIdOrdered() throws Exception {
        String first = create("first");
        String second = create("second");
        String third = create("third");
        action(first, "disable");
        action(third, "disable");
        authenticate(1L);
        String fourth = create("fourth");
        authenticate(2L);
        userQueries.count = 0;
        mvc.perform(get(ROOT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(List.of(fourth, third, first, second))))
            .andExpect(jsonPath("$.data[*].creator.id").value(is(List.of("1", "2", "2", "2"))))
            .andExpect(jsonPath("$.data[0].content").doesNotHaveJsonPath());
        assertThat(userQueries.count).isEqualTo(1);
        mvc.perform(get(ROOT).param("status", " DISABLED ")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data[*].id").value(is(List.of(third, first))));
        assertThat(service.publishedCatalog(2L, 1L)).extracting(ContextSkill::id)
            .containsExactly(Long.valueOf(second), Long.valueOf(fourth));
        assertThat(service.publishedCatalog(1L, 1L)).isEqualTo(service.publishedCatalog(2L, 1L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DISABLED"})
    void memberDeletesOnlyExactRegisteredDirectoryAndItsRow(String state) throws Exception {
        String id = importedId(mvc.perform(multipart(ROOT).file(zip(Map.of(
            "SKILL.md", ORIGINAL, "refs/helper.txt", "keep alongside")))));
        String other = create("example-2");
        if (state.equals("DISABLED")) action(id, "disable");
        mvc.perform(patch(ROOT + "/" + id)).andExpect(status().isMethodNotAllowed());
        mvc.perform(delete(ROOT + "/" + id)).andExpect(status().isOk());
        mvc.perform(get(ROOT + "/" + id)).andExpect(status().isNotFound());
        mvc.perform(get(ROOT + "/" + other)).andExpect(status().isOk());
        assertThat(projectData.resolve("1/skills/example")).doesNotExist();
        assertThat(projectData.resolve("1/skills/example-2/SKILL.md")).isRegularFile();
        verify(events).publish(eq(1L), isNull(), eq("skill.deleted"), eq(id), any());
        create("example");
        assertThat(projectData.resolve("1/skills/example/SKILL.md")).isRegularFile();
    }

    @Test
    void nonMembersAndArchivedProjectsCannotManageSkills() throws Exception {
        String id = create("example");
        for (Long project : List.of(2L, 3L)) {
            String root = "/api/v1/projects/" + project + "/skills";
            mvc.perform(multipart(root + "/preview").file(file("example"))).andExpect(status().isNotFound());
            mvc.perform(multipart(root).file(file("example"))).andExpect(status().isNotFound());
            mvc.perform(delete(root + "/" + id)).andExpect(status().isNotFound());
        }
        authenticate(3L);
        mvc.perform(get(ROOT)).andExpect(status().isNotFound());
        mvc.perform(get(ROOT + "/" + id + "/file").param("path", "SKILL.md"))
            .andExpect(status().isNotFound());
    }

    private String create(String name) throws Exception {
        return importedId(mvc.perform(multipart(ROOT).file(file(name))));
    }

    private String importedId(ResultActions request) throws Exception {
        var result = request.andExpect(status().isCreated()).andExpect(jsonPath("$.data.succeededCount").value(1))
            .andExpect(jsonPath("$.data.succeeded[0].status").value("ACTIVE")).andReturn();
        JsonNode data = json.readTree(result.getResponse().getContentAsString()).path("data");
        return data.path("succeeded").get(0).path("id").asText();
    }

    private ResultActions action(String id, String action) throws Exception {
        return mvc.perform(post(ROOT + "/" + id + "/" + action)).andExpect(status().isOk());
    }

    private MockMultipartFile file(String name) {
        return new MockMultipartFile("file", "SKILL.md", "text/markdown",
            document(name).getBytes(StandardCharsets.UTF_8));
    }

    private static String document(String name) {
        return "---\nname: " + name + "\ndescription: 测试用途\n---\n正文\n";
    }

    private MockMultipartFile zip(Map<String, String> files) throws Exception {
        return zip(files, null);
    }

    private MockMultipartFile zip(Map<String, String> files, String link) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(bytes)) {
            for (var file : files.entrySet()) {
                var entry = new ZipArchiveEntry(file.getKey());
                if (file.getKey().equals(link)) entry.setUnixMode(UnixStat.LINK_FLAG | 0777);
                zip.putArchiveEntry(entry);
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeArchiveEntry();
            }
        }
        return new MockMultipartFile("file", "skills.zip", "application/zip", bytes.toByteArray());
    }

    private void authenticate(long actor) {
        SecurityContextHolder.getContext().setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
    }

    @Intercepts(@Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class}))
    private static class UserQueries implements Interceptor {
        private int count;

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            var statement = (StatementHandler) invocation.getTarget();
            if (statement.getBoundSql().getSql().toLowerCase(Locale.ROOT).contains(" from users ")) count++;
            return invocation.proceed();
        }
    }
}
