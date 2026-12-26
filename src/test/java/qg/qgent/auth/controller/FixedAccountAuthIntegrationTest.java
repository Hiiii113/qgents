package qg.qgent.auth.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import qg.qgent.auth.dto.AuthTokensResponse;
import qg.qgent.auth.dto.LoginRequest;
import qg.qgent.auth.dto.RegisterRequest;
import qg.qgent.auth.service.VerificationCodeStore;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
        named = "QGENTS_INTEGRATION_TESTS",
        matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class FixedAccountAuthIntegrationTest {

    @LocalServerPort private int port;

    @Autowired private ObjectMapper objectMapper;

    @Autowired private VerificationCodeStore verificationCodes;

    @Test
    public void testFixedAccountAuthFlow() throws Exception {
        // 1. 设置固定测试账号
        String fixedEmail = "dev-fixed-user@example.com";
        String rawPassword = "qgents-integration-test-pw";

        HttpClient httpClient = HttpClient.newHttpClient();

        // 2. 尝试注册（如果已存在则忽略失败）
        // 注册需要邮箱验证码：直接向 Redis 写入一条已知验证码（模拟邮件已发送），再带码注册。
        String testCode = "123456";
        verificationCodes.save(
                VerificationCodeStore.Purpose.REGISTER,
                fixedEmail,
                testCode,
                Duration.ofMinutes(10));

        RegisterRequest registerReq = new RegisterRequest();
        registerReq.setEmail(fixedEmail);
        registerReq.setVerificationCode(testCode);
        registerReq.setDisplayName("Fixed Dev User");
        registerReq.setPassword(rawPassword);

        HttpRequest registerRequest =
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/auth/register"))
                        .header("Content-Type", "application/json")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        objectMapper.writeValueAsString(registerReq)))
                        .build();
        HttpResponse<String> registered =
                httpClient.send(registerRequest, HttpResponse.BodyHandlers.ofString());
        Assertions.assertTrue(
                registered.statusCode() == 201 || registered.statusCode() == 409,
                () -> "固定账号注册返回意外状态：" + registered.statusCode());

        // 3. 执行登录获取 Token
        LoginRequest loginReq = new LoginRequest();
        loginReq.setEmail(fixedEmail);
        loginReq.setPassword(rawPassword);

        HttpRequest loginRequest =
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        objectMapper.writeValueAsString(loginReq)))
                        .build();

        HttpResponse<String> loginResponse =
                httpClient.send(loginRequest, HttpResponse.BodyHandlers.ofString());
        Assertions.assertEquals(200, loginResponse.statusCode(), "固定账号登录失败");

        JsonNode loginRoot = objectMapper.readTree(loginResponse.body());
        AuthTokensResponse loginTokens =
                objectMapper.treeToValue(loginRoot.get("data"), AuthTokensResponse.class);

        // 4. refresh token 在 Redis 中轮换：旧令牌只能使用一次，退出后失效
        HttpResponse<String> rotated =
                httpClient.send(
                        refreshRequest(loginTokens.getRefreshToken()),
                        HttpResponse.BodyHandlers.ofString());
        Assertions.assertEquals(200, rotated.statusCode(), "refresh 应成功");
        String rotatedToken =
                objectMapper.readTree(rotated.body()).get("data").get("refreshToken").asText();
        Assertions.assertNotEquals(loginTokens.getRefreshToken(), rotatedToken, "refresh 应轮换令牌");

        HttpResponse<String> replay =
                httpClient.send(
                        refreshRequest(loginTokens.getRefreshToken()),
                        HttpResponse.BodyHandlers.ofString());
        Assertions.assertEquals(401, replay.statusCode(), "已消费的 refresh token 不能重放");

        HttpResponse<String> logoutResponse =
                httpClient.send(logoutRequest(rotatedToken), HttpResponse.BodyHandlers.ofString());
        Assertions.assertEquals(200, logoutResponse.statusCode(), "退出应成功");

        HttpResponse<String> afterLogout =
                httpClient.send(refreshRequest(rotatedToken), HttpResponse.BodyHandlers.ofString());
        Assertions.assertEquals(401, afterLogout.statusCode(), "退出后 refresh token 应失效");
    }

    private HttpRequest refreshRequest(String refreshToken) throws Exception {
        return HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/auth/refresh"))
                .header("Content-Type", "application/json")
                .POST(
                        HttpRequest.BodyPublishers.ofString(
                                objectMapper.writeValueAsString(
                                        java.util.Map.of("refreshToken", refreshToken))))
                .build();
    }

    private HttpRequest logoutRequest(String refreshToken) throws Exception {
        return HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/auth/logout"))
                .header("Content-Type", "application/json")
                .POST(
                        HttpRequest.BodyPublishers.ofString(
                                objectMapper.writeValueAsString(
                                        java.util.Map.of("refreshToken", refreshToken))))
                .build();
    }
}
