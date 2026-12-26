package qg.qgent.common.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 公开接口文档只做路径过滤和分组，不再按 URL 猜测摘要。 */
class FrontendOpenApiConfigurationTest {

    @Test
    void keepsOnlyPublicPathsAndTopicsThemWithoutInventingSummaries() {
        OpenAPI openApi =
                new OpenAPI()
                        .paths(
                                new Paths()
                                        .addPathItem(
                                                "/api/v1/projects/{projectId}/topics/{topicId}/messages",
                                                new PathItem().post(new Operation()))
                                        .addPathItem(
                                                "/api/v1/projects/{projectId}/direct-messages/{conversationId}/messages",
                                                new PathItem().post(new Operation()))
                                        .addPathItem(
                                                "/api/v1/projects/{projectId}/mcp",
                                                new PathItem().get(new Operation()))
                                        .addPathItem(
                                                "/api/v1/projects/{projectId}/agents",
                                                new PathItem().get(new Operation()))
                                        .addPathItem(
                                                "/api/v1/projects/{projectId}/memory",
                                                new PathItem().get(new Operation()))
                                        .addPathItem(
                                                "/api/v1/projects/{projectId}",
                                                new PathItem().get(new Operation().summary("查询项目")))
                                        .addPathItem(
                                                "/internal/metrics",
                                                new PathItem().get(new Operation())));

        new FrontendOpenApiConfiguration().frontendApiChineseDocumentation().customise(openApi);

        assertEquals(
                List.of(
                        "/api/v1/projects/{projectId}/topics/{topicId}/messages",
                        "/api/v1/projects/{projectId}/direct-messages/{conversationId}/messages",
                        "/api/v1/projects/{projectId}/mcp",
                        "/api/v1/projects/{projectId}/agents",
                        "/api/v1/projects/{projectId}/memory",
                        "/api/v1/projects/{projectId}"),
                List.copyOf(openApi.getPaths().keySet()));
        Operation sendMessage =
                openApi.getPaths()
                        .get("/api/v1/projects/{projectId}/topics/{topicId}/messages")
                        .getPost();
        assertEquals(List.of("Topic 与消息"), sendMessage.getTags());
        assertNull(sendMessage.getSummary());
        assertEquals(
                List.of("Topic 与消息"),
                openApi.getPaths()
                        .get("/api/v1/projects/{projectId}/direct-messages/{conversationId}/messages")
                        .getPost()
                        .getTags());
        assertEquals(
                List.of("MCP 连接"),
                openApi.getPaths().get("/api/v1/projects/{projectId}/mcp").getGet().getTags());
        assertEquals(
                List.of("Agent 与运行"),
                openApi.getPaths().get("/api/v1/projects/{projectId}/agents").getGet().getTags());
        assertEquals(
                List.of("共享 Memory"),
                openApi.getPaths().get("/api/v1/projects/{projectId}/memory").getGet().getTags());
        assertEquals(
                List.of("项目与项目成员"),
                openApi.getPaths().get("/api/v1/projects/{projectId}").getGet().getTags());
        assertEquals(
                "查询项目", openApi.getPaths().get("/api/v1/projects/{projectId}").getGet().getSummary());
    }
}
