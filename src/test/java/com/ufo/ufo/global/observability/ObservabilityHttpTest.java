package com.ufo.ufo.global.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import com.ufo.ufo.domain.auth.application.AuthSessionService;
import com.ufo.ufo.domain.credit.exception.InsufficientCreditException;
import com.ufo.ufo.domain.image.exception.ImageStorageUnavailableException;
import com.ufo.ufo.global.config.JacksonConfig;
import com.ufo.ufo.global.config.WebMvcConfig;
import com.ufo.ufo.global.exception.GlobalExceptionHandler;
import com.ufo.ufo.global.security.config.SecurityConfig;
import com.ufo.ufo.global.security.handler.OAuth2SuccessHandler;
import com.ufo.ufo.global.security.handler.RestSecurityExceptionHandler;
import com.ufo.ufo.global.security.jwt.JwtTokenProvider;
import com.ufo.ufo.global.security.oauth.CookieOAuth2AuthorizationRequestRepository;
import com.ufo.ufo.global.security.oauth.CustomOAuth2UserService;
import com.ufo.ufo.global.security.oauth.CustomOidcUserService;
import com.ufo.ufo.global.security.resolver.LoginUserArgumentResolver;
import com.ufo.ufo.support.logging.LogCapture;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;

@SpringBootTest(classes = ObservabilityHttpTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.jwt.access-token-expire=60000",
                "spring.jwt.refresh-token-expire=120000",
                "management.server.port=0",
                "ufo.metrics.trusted-proxy=127.0.0.1",
                "management.endpoint.health.group.readiness.include=readinessState"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@DisplayName("요청 식별자와 관리 엔드포인트 HTTP 테스트")
class ObservabilityHttpTest {

    @LocalServerPort
    private int port;
    @Autowired
    private Environment environment;
    @Autowired
    private JwtTokenProvider tokenProvider;
    @MockitoBean
    private AuthSessionService authSessionService;

    @MockitoBean
    private CustomOAuth2UserService oauth2UserService;
    @MockitoBean
    private CustomOidcUserService oidcUserService;
    @MockitoBean
    private OAuth2SuccessHandler successHandler;
    @MockitoBean
    private CookieOAuth2AuthorizationRequestRepository cookieRepository;
    @MockitoBean
    private ClientRegistrationRepository clientRegistrations;
    @MockitoBean
    private LoginUserArgumentResolver loginUserArgumentResolver;

    private final HttpClient client = HttpClient.newHttpClient();

    @AfterEach
    void closeClient() {
        client.shutdownNow();
    }

    @Test
    @DisplayName("요청 식별자가 없으면 응답에 새 식별자를 반환해야 한다")
    void createsRequestId() throws Exception {
        var response = get(port, "/v1/patterns", null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Request-ID")).isPresent();
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).matches("[A-Za-z0-9_-]{1,64}");
    }

    @Test
    @DisplayName("유효한 요청 식별자는 응답에 그대로 반환해야 한다")
    void preservesValidRequestId() throws Exception {
        var response = get(port, "/v1/patterns", "request-123", null);
        assertThat(response.headers().firstValue("X-Request-ID")).contains("request-123");
    }

    @Test
    @DisplayName("허용된 프런트엔드에서 응답의 요청 식별자 헤더를 읽을 수 있어야 한다")
    void exposesRequestIdThroughCors() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/patterns"))
                .header("Origin", "http://localhost:3000").GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Access-Control-Expose-Headers")).contains("X-Request-ID");
    }

    @Test
    @DisplayName("허용하지 않은 문자나 지나치게 긴 요청 식별자는 교체해야 한다")
    void replacesUnsafeRequestId() throws Exception {
        for (String input : new String[] {"user@example.com", "x".repeat(65), "token.part.signature"}) {
            var response = get(port, "/v1/patterns", input, null);
            assertThat(response.headers().firstValue("X-Request-ID")).isPresent();
            assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).isNotEqualTo(input)
                    .matches("[A-Za-z0-9_-]{1,64}");
        }
    }

    @Test
    @DisplayName("인증이 거부된 요청에도 식별자를 반환하고 기존 접근 제한을 유지해야 한다")
    void includesRequestIdOnAuthenticationFailure() throws Exception {
        var response = get(port, "/v1/users/me", "denied-123", null);
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("X-Request-ID")).contains("denied-123");
    }

    @ParameterizedTest
    @ValueSource(strings = {"runtime", "servlet", "io"})
    @DisplayName("필터 처리 실패는 요청 식별자를 유지하고 Tomcat 로그에도 예외 원문을 남기지 않아야 한다")
    void hidesFilterFailureFromContainerLogs(String failureType) throws Exception {
        try (var applicationLogs = new LogCapture(RequestIdFilter.class);
                var containerLogs = new LogCapture("org.apache.catalina.core.ContainerBase")) {
            var response = get(port, "/v1/patterns?filterFailure=" + failureType, "failed-123", null);
            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.headers().firstValue("X-Request-ID")).contains("failed-123");
            assertThat(response.body()).doesNotContain("exception-secret", "cause-secret", "suppressed-secret");
            assertThat(applicationLogs.events()).hasSize(1);
            assertThat(applicationLogs.events().getFirst().getFormattedMessage()).contains("failed-123");
            var errors = Stream.of(applicationLogs, containerLogs).flatMap(logs -> logs.events().stream())
                    .filter(event -> event.getLevel() == Level.ERROR).toList();
            assertThat(errors).isNotEmpty().allSatisfy(event -> {
                String trace = event.getThrowableProxy() == null
                        ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy());
                assertThat(event.getFormattedMessage() + trace)
                        .doesNotContain("exception-secret", "cause-secret", "suppressed-secret");
            });
        }
    }

    @ParameterizedTest
    @CsvSource({"400,false", "413,false", "400,true", "413,true"})
    @DisplayName("잘못된 요청 매개변수 오류는 ERROR 로그 없이 상태 코드와 요청 식별자를 유지해야 한다")
    void preservesInvalidParameterHttpStatus(int status, boolean wrapped) throws Exception {
        String failureType = (wrapped ? "wrapped-" : "bad-") + status;
        try (var applicationLogs = new LogCapture(RequestIdFilter.class);
                var containerLogs = new LogCapture("org.apache.catalina.core.ContainerBase")) {
            var response = get(port, "/v1/patterns?filterFailure=" + failureType, "bad-request-123", null);
            assertThat(response.statusCode()).isEqualTo(status);
            assertThat(response.headers().firstValue("X-Request-ID")).contains("bad-request-123");
            assertThat(response.body()).doesNotContain("exception-secret", "cause-secret", "suppressed-secret");
            var errors = Stream.of(applicationLogs, containerLogs).flatMap(logs -> logs.events().stream())
                    .filter(event -> event.getLevel() == Level.ERROR).toList();
            assertThat(errors).isEmpty();
        }
    }

    @Test
    @DisplayName("상태 확인은 관리 포트에서만 허용하고 내부 상세 정보를 숨겨야 한다")
    void exposesHealthOnlyOnManagementPort() throws Exception {
        Mockito.when(authSessionService.authenticateAccessToken(ArgumentMatchers.anyString()))
                .thenAnswer(call -> tokenProvider.getAuthentication(call.getArgument(0)));
        int managementPort = environment.getProperty("local.management.port", Integer.class, port);
        assertThat(managementPort).isNotEqualTo(port);
        for (String path : new String[] {"/actuator/health/liveness", "/actuator/health/readiness"}) {
            var response = get(managementPort, path, null, null);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
            var mainResponse = get(port, path, null, tokenProvider.createAccessToken("user@example.com", "ROLE_USER"));
            assertThat(mainResponse.statusCode()).isIn(403, 404);
        }
    }

    @Test
    @DisplayName("관리 포트에서 HTTP 요청과 JVM, HikariCP 지표를 Prometheus 형식으로 읽을 수 있다")
    void scrapesPrometheusMetrics(@Autowired HikariDataSource pool) throws Exception {
        int managementPort = environment.getRequiredProperty("local.management.port", Integer.class);
        assertThat(get(port, "/v1/patterns/search?query=private-search", "private-request-id", null).statusCode())
                .isEqualTo(200);
        try (var connection = pool.getConnection()) {
            var response = get(managementPort, "/actuator/prometheus", null, null);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/plain");
            assertThat(response.body())
                    .containsPattern("(?m)^jvm_memory_used_bytes\\{")
                    .containsPattern("(?m)^jvm_threads_live_threads(\\{| )")
                    .containsPattern("(?m)^hikaricp_connections_active\\{[^}]*} 1(\\.0)?$")
                    .doesNotContain("private-search", "private-request-id");
            var searches = response.body().lines()
                    .filter(line -> line.startsWith("http_server_requests_seconds_count{"))
                    .filter(line -> line.contains("uri=\"/v1/patterns/search\""))
                    .toList();
            assertThat(searches).singleElement().asString()
                    .contains("method=\"GET\"", "status=\"200\"", "traffic=\"unknown\"")
                    .doesNotContain("error=", "exception=", "outcome=")
                    .containsPattern("} 1(\\.0)?$");
        }
    }

    @Test
    @DisplayName("API 포트에서는 로그인한 사용자도 지표를 조회할 수 없다")
    void deniesPrometheusOnApplicationPort() throws Exception {
        Mockito.when(authSessionService.authenticateAccessToken(ArgumentMatchers.anyString()))
                .thenAnswer(call -> tokenProvider.getAuthentication(call.getArgument(0)));
        String token = tokenProvider.createAccessToken("user@example.com", "ROLE_USER");
        assertThat(get(port, "/actuator/prometheus", null, null).statusCode()).isIn(401, 403, 404);
        assertThat(get(port, "/actuator/prometheus", null, token).statusCode()).isIn(403, 404);
    }

    @Test
    @DisplayName("관리 포트에서 지표 쓰기와 다른 관리 엔드포인트 조회를 차단한다")
    void restrictsManagementEndpoints() throws Exception {
        int managementPort = environment.getRequiredProperty("local.management.port", Integer.class);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + "/actuator/prometheus"))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        assertThat(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isIn(403, 405);
        for (String path : new String[] {"/actuator", "/actuator/env", "/actuator/metrics"}) {
            assertThat(get(managementPort, path, null, null).statusCode()).isIn(401, 403, 404);
        }
    }

    @Test
    @DisplayName("사용자 요청의 처리 결과를 한 번씩 세고 점검 요청과 분리한다")
    void separatesApiOutcomesAndProbes() throws Exception {
        int managementPort = environment.getRequiredProperty("local.management.port", Integer.class);
        String before = get(managementPort, "/actuator/prometheus", null, null).body();
        assertThat(before.lines().filter(line -> line.startsWith("ufo_api_requests_total{")
                && line.contains("traffic=\"user\"")).toList())
                .hasSize(5).allMatch(line -> line.matches(".*} 0(\\.0)?"));
        int[] statuses = {200, 400, 400, 500, 503};
        for (int index = 0; index < statuses.length; index++) {
            assertThat(classifiedGet("/v1/patterns/" + (index + 1), "user")).isEqualTo(statuses[index]);
        }
        assertThat(classifiedGet("/v1/patterns", "probe")).isEqualTo(200);
        assertThat(classifiedGet("/v1/patterns", "invalid-traffic")).isEqualTo(200);
        String metrics = get(managementPort, "/actuator/prometheus", null, null).body();
        for (String outcome : new String[] {"success", "business_rejected", "validation_error",
                "system_error", "external_error"}) {
            assertThat(metrics).containsPattern("(?m)^ufo_api_requests_total\\{outcome=\"" + outcome
                    + "\",traffic=\"user\"} 1(\\.0)?$");
        }
        assertThat(metrics)
                .containsPattern("(?m)^ufo_api_requests_total\\{outcome=\"success\",traffic=\"probe\"} 1(\\.0)?$")
                .containsPattern("(?m)^ufo_api_requests_total\\{outcome=\"success\",traffic=\"unknown\"}")
                .containsPattern("(?m)^http_server_requests_seconds_bucket\\{[^\\n]*traffic=\"user\""
                        + "[^\\n]*uri=\"/v1/patterns/\\{patternId}\"")
                .doesNotContain("invalid-traffic", "/v1/patterns/1\"");
    }

    @Test
    @DisplayName("인증 DB 장애로 거부된 요청만 내부 오류로 집계한다")
    void countsAuthenticationDatabaseFailure() throws Exception {
        Mockito.when(authSessionService.authenticateAccessToken("db-error"))
                .thenThrow(new DataAccessResourceFailureException("test"));
        int managementPort = environment.getRequiredProperty("local.management.port", Integer.class);
        double before = unknownSystemErrors(managementPort);
        assertThat(get(port, "/v1/users/me", null, "db-error").statusCode()).isEqualTo(401);
        assertThat(get(port, "/v1/patterns", null, "db-error").statusCode()).isEqualTo(200);
        assertThat(unknownSystemErrors(managementPort)).isEqualTo(before + 1);
    }

    @ParameterizedTest
    @CsvSource({
            "POST, /v1/patterns/42/purchase, purchase",
            "GET, /v1/yarns/alternatives/42, alternative_yarn"
    })
    @DisplayName("MVC 진입 전 인증 DB 오류와 미인증 거절도 기능별 결과와 처리 시간에 반영한다")
    void countsRejectedOperations(String method, String path, String operation,
                                  @Autowired MeterRegistry registry) throws Exception {
        Mockito.when(authSessionService.authenticateAccessToken("db-error"))
                .thenThrow(new DataAccessResourceFailureException("test"));
        var counters = registry.get("ufo.operation").tags("operation", operation, "traffic", "unknown");
        var errors = counters.tag("outcome", "system_error").counter();
        var rejected = registry.get("ufo.operation").tags("operation", operation, "traffic", "unknown",
                "outcome", "business_rejected").counter();
        var timer = registry.get("ufo.operation.duration").tags("operation", operation, "traffic", "unknown").timer();
        double initialErrors = errors.count();
        double initialRejected = rejected.count();
        long initialDurationCount = timer.count();

        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        assertThat(client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        request.header("Authorization", "Bearer db-error");
        assertThat(client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);

        // 401 응답이 클라이언트에 도착한 뒤 서버의 onStop에서 지표가 기록될 수 있다.
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(errors.count()).isEqualTo(initialErrors + 1);
            assertThat(rejected.count()).isEqualTo(initialRejected + 1);
            assertThat(timer.count()).isEqualTo(initialDurationCount + 2);
        });
    }

    private double unknownSystemErrors(int managementPort) throws Exception {
        String prefix = "ufo_api_requests_total{outcome=\"system_error\",traffic=\"unknown\"} ";
        return get(managementPort, "/actuator/prometheus", null, null).body().lines()
                .filter(line -> line.startsWith(prefix))
                .mapToDouble(line -> Double.parseDouble(line.substring(prefix.length())))
                .findFirst().orElse(0);
    }

    @Test
    @DisplayName("분류 헤더는 지정된 프록시가 하나만 전달한 경우에 신뢰한다")
    void ignoresUntrustedOrAmbiguousHeaders() {
        var metrics = new ApiHttpMetrics("192.0.2.1");
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.2");
        request.addHeader("X-Forwarded-For", "192.0.2.1");
        request.addHeader("X-UFO-Traffic", "probe");
        assertThat(metrics.traffic(request)).isEqualTo("unknown");
        request.setRemoteAddr("192.0.2.1");
        assertThat(new ApiHttpMetrics("").traffic(request)).isEqualTo("unknown");
        assertThat(metrics.traffic(request)).isEqualTo("probe");
        request.addHeader("X-UFO-Traffic", "user");
        assertThat(metrics.traffic(request)).isEqualTo("unknown");
    }

    @Test
    @DisplayName("OAuth 콜백 실패는 로그인 시작 요청과 구분하고 리다이렉트를 성공으로 세지 않는다")
    void countsOAuthCallbackFailure() throws Exception {
        int managementPort = environment.getRequiredProperty("local.management.port", Integer.class);
        var response = get(port, "/v1/auth/oauth/google/callback?code=test&state=test", null, null);
        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(response.headers().firstValue("Location").orElseThrow()).endsWith("/login?error");
        String metrics = get(managementPort, "/actuator/prometheus", null, null).body();
        assertThat(metrics.lines().filter(line -> line.startsWith("ufo_operation_total{"))
                .filter(line -> line.contains("operation=\"login\"") && line.contains("provider=\"google\""))
                .filter(line -> line.matches(".*} 1(\\.0)?")).toList())
                .singleElement().asString().contains("outcome=\"validation_error\"", "traffic=\"unknown\"");
    }

    private int classifiedGet(String path, String traffic) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-UFO-Traffic", traffic)
                .header("X-Forwarded-For", "192.0.2.1")
                .GET().build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private HttpResponse<String> get(int targetPort, String path, String requestId, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + targetPort + path)).GET();
        if (requestId != null) {
            request.header("X-Request-ID", requestId);
        }
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            DataJpaRepositoriesAutoConfiguration.class})
    @Import({SecurityConfig.class, RestSecurityExceptionHandler.class, JacksonConfig.class,
            WebMvcConfig.class, GlobalExceptionHandler.class, RequestIdFilter.class,
            ManagementSecurityConfig.class, ApiHttpMetrics.class, PublicController.class})
    static class TestApplication {

        @Bean
        HikariDataSource dataSource() {
            var pool = new HikariDataSource();
            pool.setJdbcUrl("jdbc:h2:mem:observability");
            pool.setMaximumPoolSize(2);
            return pool;
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE + 1)
        OncePerRequestFilter failingFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                        FilterChain chain) throws ServletException, IOException {
                    String failureType = request.getParameter("filterFailure");
                    if (failureType != null) {
                        var cause = new IllegalStateException("cause-secret");
                        if (failureType.startsWith("bad-") || failureType.startsWith("wrapped-")) {
                            int status = failureType.endsWith("413") ? 413 : 400;
                            var failure = new InvalidParameterException(
                                    new IllegalStateException("exception-secret", cause), status);
                            failure.addSuppressed(new IllegalArgumentException("suppressed-secret"));
                            if (failureType.startsWith("wrapped-")) {
                                throw new ServletException("exception-secret", failure);
                            }
                            throw failure;
                        }
                        Exception failure = switch (failureType) {
                            case "servlet" -> new ServletException("exception-secret", cause);
                            case "io" -> new IOException("exception-secret", cause);
                            default -> new IllegalStateException("exception-secret", cause);
                        };
                        failure.addSuppressed(new IllegalArgumentException("suppressed-secret"));
                        switch (failure) {
                            case ServletException exception -> throw exception;
                            case IOException exception -> throw exception;
                            case RuntimeException exception -> throw exception;
                            default -> throw new IllegalStateException(failure);
                        }
                    }
                    chain.doFilter(request, response);
                }
            };
        }

        @Bean
        @Order(-1)
        SecurityFilterChain errorDispatchFilterChain(HttpSecurity http) throws Exception {
            // 컨테이너가 정한 오류 상태를 확인하도록 오류 응답만 인증 검사에서 제외한다.
            return http.securityMatcher("/error")
                    .authorizeHttpRequests(requests -> requests.anyRequest().permitAll()).build();
        }

        @Bean
        JwtTokenProvider tokenProvider() {
            var provider = new JwtTokenProvider("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");
            ReflectionTestUtils.setField(provider, "accessTokenExpireTime", 60_000L);
            return provider;
        }
    }

    @RestController
    static class PublicController {

        @GetMapping("/v1/patterns/{patternId}")
        String pattern(@PathVariable long patternId) {
            return switch ((int) patternId) {
                case 2 -> throw new InsufficientCreditException();
                case 3 -> throw new IllegalArgumentException();
                case 4 -> throw new IllegalStateException();
                case 5 -> throw new ImageStorageUnavailableException(new IOException());
                default -> "ok";
            };
        }

        @GetMapping({"/v1/patterns", "/v1/patterns/search"})
        String patterns() {
            return "[]";
        }
    }
}
