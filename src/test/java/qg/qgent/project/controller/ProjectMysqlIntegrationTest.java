package qg.qgent.project.controller;

import qg.qgent.chat.service.ConversationState;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.chat.mapper.*;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.GlobalExceptionHandler;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.service.ProjectDeletionService;
import qg.qgent.project.service.ProjectService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.controller.UserController;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;
import qg.qgent.user.service.AvatarService;
import qg.qgent.user.service.UserService;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ProjectMysqlIntegrationTest {
    private static final String AVATAR = "https://cdn.example.test/bob.png";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void authenticatedUsersCreateProjectsAndManageMembersByEmail() throws Exception {
        try (var db = new IsolatedMysql(UserMapper.class, ProjectMapper.class, ProjectMemberMapper.class,
                 AgentMapper.class, TopicMapper.class, TopicAgentMapper.class, TopicUserMapper.class,
                 MessageMapper.class, TopicReadStateMapper.class, UserTopicPreferenceMapper.class);
             var context = new AnnotationConfigApplicationContext()) {
            var users = db.mapper(UserMapper.class);
            var projects = db.mapper(ProjectMapper.class);
            var members = db.mapper(ProjectMemberMapper.class);
            var access = new ProjectAccessService(projects, members);
            var agents = new AgentService(db.mapper(AgentMapper.class));
            var events = mock(EventService.class);
            var avatars = mock(AvatarStorageService.class);
            var topics = new TopicService(db.mapper(TopicMapper.class), members,
                db.mapper(TopicUserMapper.class), db.mapper(MessageMapper.class),
                new ConversationState(db.mapper(MessageMapper.class), db.mapper(TopicReadStateMapper.class)), db.mapper(UserTopicPreferenceMapper.class),
                access, events, db.mapper(TopicAgentMapper.class), agents);
            context.registerBean(TopicService.class, () -> topics);
            context.refresh();
            var projectService = new ProjectService(projects, members, users, access, context,
                mock(NotificationService.class), events, avatars, agents,
                mock(qg.qgent.sandbox.service.SandboxSessionManager.class), mock(ProjectDeletionService.class));
            var mvc = MockMvcBuilders.standaloneSetup(new ProjectController(projectService),
                    new UserController(new UserService(users, projects, avatars), mock(AvatarService.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .addFilters(new RequestIdFilter())
                .build();
            String alice = createUser(users, "alice@example.test", "Alice", null);
            String bob = createUser(users, "bob@example.test", "Bob", AVATAR);
            String carol = createUser(users, "carol@example.test", "Carol", null);

            authenticate(alice);
            String projectId = createProject(mvc, "Compiler");
            String secondProject = createProject(mvc, "Editor");
            var topic = topics.list(Long.valueOf(alice), Long.valueOf(projectId)).getFirst();
            assertThat(topic.defaultTopic()).isTrue();
            assertThat(topics.members(Long.valueOf(alice), Long.valueOf(projectId), Long.valueOf(topic.id())))
                .anySatisfy(member -> {
                    assertThat(member.memberType()).isEqualTo("AGENT");
                    assertThat(member.displayName()).isEqualTo("Qgent");
                });

            var page = mvc.perform(get("/api/v1/projects").param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(projectId))
                .andExpect(jsonPath("$.page.hasMore").value(true))
                .andReturn();
            String next = json.readTree(page.getResponse().getContentAsString()).at("/page/nextCursor").asText();
            mvc.perform(get("/api/v1/projects").param("limit", "1").param("cursor", next))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(secondProject))
                .andExpect(jsonPath("$.page.hasMore").value(false));

            String memberPath = "/api/v1/projects/" + projectId + "/members";
            mvc.perform(post(memberPath).contentType("application/json").content("""
                    {"email":"BOB@example.test"}
                    """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.userId").value(bob))
                .andExpect(jsonPath("$.data.role").value("PROJECT_MEMBER"));
            mvc.perform(post(memberPath).contentType("application/json").content("""
                    {"email":"carol@example.test","role":"PROJECT_ADMIN"}
                    """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.userId").value(carol))
                .andExpect(jsonPath("$.data.role").value("PROJECT_ADMIN"));
            mvc.perform(get(memberPath))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].userId").value(bob))
                .andExpect(jsonPath("$.data[1].displayName").value("Bob"))
                .andExpect(jsonPath("$.data[1].email").value("bob@example.test"))
                .andExpect(jsonPath("$.data[1].avatarUrl").value(AVATAR))
                .andExpect(jsonPath("$.data[1].role").value("PROJECT_MEMBER"));
            mvc.perform(post(memberPath).contentType("application/json").content("""
                    {"email":"bob@example.test"}
                    """))
                .andExpect(status().isConflict());
            mvc.perform(post(memberPath).contentType("application/json").content("""
                    {"email":"missing@example.test"}
                    """))
                .andExpect(status().isNotFound());
            mvc.perform(post(memberPath).contentType("application/json").content("""
                    {"email":"bob@example.test","role":"OWNER"}
                    """))
                .andExpect(status().isUnprocessableEntity());
            mvc.perform(patch(memberPath + "/" + carol).contentType("application/json").content("""
                    {"role":"PROJECT_MEMBER"}
                    """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("PROJECT_MEMBER"));
            mvc.perform(delete(memberPath + "/" + carol))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(carol));
            mvc.perform(post(memberPath).contentType("application/json").content("""
                    {"email":"carol@example.test","role":"PROJECT_ADMIN"}
                    """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.role").value("PROJECT_ADMIN"));

            authenticate(bob);
            mvc.perform(get("/api/v1/projects"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(projectId));
            mvc.perform(get("/api/v1/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.id").value(bob))
                .andExpect(jsonPath("$.data.projects[0].id").value(projectId))
                .andExpect(jsonPath("$.data.projects[0].memberCount").value(3))
                .andExpect(jsonPath("$.data.teams").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.currentTeamId").doesNotHaveJsonPath());
            mvc.perform(post(memberPath).contentType("application/json").content("""
                    {"email":"missing@example.test"}
                    """))
                .andExpect(status().isForbidden());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String createProject(MockMvc mvc, String name) throws Exception {
        var result = mvc.perform(post("/api/v1/projects").contentType("application/json")
                .content(json.writeValueAsString(Map.of("name", name))))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.role").value("PROJECT_ADMIN"))
            .andExpect(jsonPath("$.data.memberCount").value(1))
            .andExpect(jsonPath("$.data.teamId").doesNotHaveJsonPath())
            .andReturn();
        return json.readTree(result.getResponse().getContentAsString()).at("/data/id").asText();
    }

    private String createUser(UserMapper users, String email, String name, String avatar) {
        var user = new UserEntity();
        user.setEmail(email);
        user.setDisplayName(name);
        user.setAvatarUrl(avatar);
        user.setPasswordHash("unused");
        users.insert(user);
        return user.getId().toString();
    }

    private void authenticate(String userId) {
        SecurityContextHolder.getContext().setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(Long.valueOf(userId), null, List.of()));
    }
}
