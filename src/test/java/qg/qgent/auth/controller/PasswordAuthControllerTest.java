package qg.qgent.auth.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import qg.qgent.auth.mail.VerificationCodeMailer;
import qg.qgent.auth.service.AuthService;
import qg.qgent.auth.service.RateLimiter;
import qg.qgent.auth.service.RefreshTokenStore;
import qg.qgent.auth.service.TokenService;
import qg.qgent.auth.service.VerificationCodeStore;
import qg.qgent.common.web.GlobalExceptionHandler;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(OutputCaptureExtension.class)
class PasswordAuthControllerTest {
    private static final String PASSWORD = UUID.randomUUID().toString();
    private final UserMapper users = mock(UserMapper.class);
    private final VerificationCodeStore codes = mock(VerificationCodeStore.class);
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(4);
    private final RateLimiter limiter = mock(RateLimiter.class);
    private final TokenService tokens =
        new TokenService("01234567890123456789012345678901", 15, 30, 30);
    private final AuthService service = new AuthService(users, mock(RefreshTokenStore.class),
        codes, passwords, tokens, mock(VerificationCodeMailer.class), limiter);
    private final MockMvc mvc =
        MockMvcBuilders.standaloneSetup(new AuthController(service))
            .setControllerAdvice(new GlobalExceptionHandler())
            .addFilters(new RequestIdFilter()).build();

    @Test
    void emailRegistrationAndLoginUsePlaintextPasswords() throws Exception {
        when(limiter.allow(anyString(), anyString(), anyInt(), any())).thenReturn(true);
        when(codes.consume(VerificationCodeStore.Purpose.REGISTER, "alice@example.test", "123456"))
            .thenReturn(true);
        var stored = new AtomicReference<UserEntity>();
        when(users.insert(any(UserEntity.class))).thenAnswer(call -> {
            UserEntity user = call.getArgument(0);
            user.setId(42L);
            stored.set(user);
            return 1;
        });
        when(users.selectByEmail("alice@example.test")).thenAnswer(call -> stored.get());

        mvc.perform(post("/api/v1/auth/register").contentType("application/json").content("""
                {"email":"Alice@example.test","verificationCode":"123456",
                 "password":"%s","displayName":"Alice"}
                """.formatted(PASSWORD)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.data.user.email").value("alice@example.test"))
            .andExpect(jsonPath("$.data.accessToken").isNotEmpty());
        assertThat(stored.get().getPasswordHash()).isNotEqualTo(PASSWORD);
        assertThat(passwords.matches(PASSWORD, stored.get().getPasswordHash())).isTrue();

        mvc.perform(post("/api/v1/auth/login").contentType("application/json").content("""
                {"email":"alice@example.test","password":"%s"}
                """.formatted(PASSWORD)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.user.id").value("42"))
            .andExpect(jsonPath("$.data.accessToken").isNotEmpty());
        mvc.perform(post("/api/v1/auth/login").contentType("application/json").content("""
                {"email":"alice@example.test","password":"%s"}
                """.formatted("different password")))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void invalidPasswordJsonDoesNotLogTheSubmittedValue(CapturedOutput output) throws Exception {
        String unquotedPassword = "invalid" + UUID.randomUUID().toString().replace("-", "");
        mvc.perform(post("/api/v1/auth/login").contentType("application/json").content("""
                {"email":"alice@example.test","password":%s}
                """.formatted(unquotedPassword)))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"));

        assertThat(output.getAll()).doesNotContain(unquotedPassword);
    }
}
