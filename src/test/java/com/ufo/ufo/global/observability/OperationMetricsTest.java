package com.ufo.ufo.global.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ufo.ufo.domain.credit.application.CreditService;
import com.ufo.ufo.domain.credit.dao.CreditTransactionRepository;
import com.ufo.ufo.domain.credit.dao.UnlockRepository;
import com.ufo.ufo.domain.credit.domain.Unlock;
import com.ufo.ufo.domain.credit.domain.UnlockType;
import com.ufo.ufo.domain.pattern.exception.ChatRoomAlreadyPurchasedException;
import com.ufo.ufo.domain.user.application.UserService;
import com.ufo.ufo.support.fixture.UserFixture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@DisplayName("핵심 기능 처리 결과 계측")
class OperationMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ApiHttpMetrics metrics = new ApiHttpMetrics("127.0.0.1");
    private final TransactionTemplate transaction = new TransactionTemplate(
            new DataSourceTransactionManager(new DriverManagerDataSource("jdbc:h2:mem:operations")));
    private final UserService users = mock(UserService.class);
    private final UnlockRepository unlocks = mock(UnlockRepository.class);
    private final CreditService credits = new CreditService(users, mock(CreditTransactionRepository.class), unlocks);

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
        registry.close();
    }

    private void observe(String method, String path, String route, int status, Runnable action) {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        request.addHeader("X-UFO-Traffic", "user");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var response = new MockHttpServletResponse();
        var context = new ServerRequestObservationContext(request, response);
        var handler = metrics.apiRequestCounter(registry);
        handler.onStart(context);
        context.setPathPattern(route);
        action.run();
        response.setStatus(status);
        handler.onStop(context);
    }

    private double count(String operation, String outcome) {
        return registry.get("ufo.operation").tags("operation", operation, "outcome", outcome,
                "provider", "none", "traffic", "user").counter().count();
    }

    @Test
    @DisplayName("MVC 경로가 없을 때 구매 상태 조회와 유사 경로는 기능 실패에 포함하지 않는다")
    void ignoresUnrelatedRejectedPaths() {
        observe("GET", "/v1/patterns/42/purchase", null, 401, () -> {});
        observe("POST", "/v1/patterns/abc/purchase", null, 401, () -> {});
        observe("GET", "/v1/yarns/alternatives/42/extra", null, 401, () -> {});
        observe("GET", "/v1/yarns/alternatives/42", "/v1/other", 401, () -> {});
        assertThat(count("purchase", "business_rejected")).isZero();
        assertThat(count("alternative_yarn", "business_rejected")).isZero();
    }

    @Test
    @DisplayName("구매 요청에서 차감을 커밋한 뒤 재요청과 상태 조회를 중복 집계하지 않는다")
    void countsCommittedPurchaseOnce() {
        var user = UserFixture.createUserWithId(1L);
        user.addCredits(10);
        when(users.getUserByIdForUpdate(1L)).thenReturn(user);
        String path = "/v1/patterns/2/purchase";
        String route = "/v1/patterns/{patternId}/purchase";
        Runnable buy = () -> transaction.executeWithoutResult(status ->
                credits.purchaseUnlock(user, 2L, UnlockType.YARN_INFO));
        observe("POST", path, route, 200, buy);
        when(unlocks.findByUser_IdAndPatternIdAndType(1L, 2L, UnlockType.YARN_INFO))
                .thenReturn(java.util.Optional.of(mock(Unlock.class)));
        observe("POST", path, route, 200, buy);
        observe("GET", path, route, 200, () -> {});
        assertThat(count("purchase", "success")).isEqualTo(1);
        assertThat(count("credit_spend", "success")).isEqualTo(1);
        assertThat(registry.get("ufo.operation.duration").tag("operation", "purchase").timer().count()).isOne();
    }

    @Test
    @DisplayName("이미 구매한 채팅방의 거절은 차감 시도로 집계하지 않는다")
    void duplicateChatPurchaseDoesNotAttemptSpend() {
        var user = UserFixture.createUserWithId(1L);
        when(users.getUserByIdForUpdate(1L)).thenReturn(user);
        when(unlocks.findByUser_IdAndPatternIdAndType(1L, 2L, UnlockType.CHAT))
                .thenReturn(java.util.Optional.of(mock(Unlock.class)));
        observe("POST", "/v1/patterns/2/purchase", "/v1/patterns/{patternId}/purchase", 400, () -> {
            assertThat(credits.purchaseUnlock(user, 2L, UnlockType.CHAT)).isFalse();
            var attributes = (ServletRequestAttributes) RequestContextHolder.currentRequestAttributes();
            ApiHttpMetrics.recordFailure(attributes.getRequest(), new ChatRoomAlreadyPurchasedException());
        });
        assertThat(count("purchase", "business_rejected")).isOne();
        assertThat(count("credit_spend", "business_rejected")).isZero();
    }

    @Test
    @DisplayName("상위 거래가 롤백되면 구매와 차감 성공을 기록하지 않는다")
    void ignoresRolledBackSpend() {
        var user = UserFixture.createUserWithId(1L);
        user.addCredits(10);
        when(users.getUserByIdForUpdate(1L)).thenReturn(user);
        observe("POST", "/v1/patterns/2/purchase", "/v1/patterns/{patternId}/purchase", 500, () ->
                transaction.executeWithoutResult(status -> {
                    credits.purchaseUnlock(user, 2L, UnlockType.YARN_INFO);
                    status.setRollbackOnly();
                }));
        assertThat(count("purchase", "success")).isZero();
        assertThat(count("credit_spend", "success")).isZero();
        assertThat(count("purchase", "system_error")).isOne();
    }

    @Test
    @DisplayName("적립 거래는 커밋한 건수만 기록한다")
    void countsEarnings() {
        var user = UserFixture.createUserWithId(1L);
        when(users.getUserByIdForUpdate(1L)).thenReturn(user);
        observe("POST", "/v1/referral", "/v1/referral", 200, () ->
                transaction.executeWithoutResult(status -> credits.awardReferralBonus(user, 10)));
        assertThat(count("credit_earn", "success")).isOne();
    }

    @Test
    @DisplayName("미해금 대체 실 조회는 거절과 응답 시간을 기록한다")
    void recordsYarnRejection() {
        observe("GET", "/v1/yarns/alternatives/3", "/v1/yarns/alternatives/{originalYarnSetId}", 403, () -> {});
        assertThat(count("alternative_yarn", "business_rejected")).isOne();
        assertThat(registry.get("ufo.operation.duration").tag("operation", "alternative_yarn").timer().count()).isOne();
    }

    @Test
    @DisplayName("외부 제공자 오류는 콜백 경로의 임의 값을 라벨에 넣지 않는다")
    void classifiesProviderFailure() {
        observe("GET", "/v1/auth/oauth/unlisted/callback", null, 302, () -> {
            var attributes = (ServletRequestAttributes) RequestContextHolder.currentRequestAttributes();
            ApiHttpMetrics.recordLoginFailure(attributes.getRequest(),
                    new OAuth2AuthenticationException("invalid_user_info_response"));
        });
        assertThat(registry.get("ufo.operation").tags("operation", "login", "outcome", "external_error",
                "provider", "other", "traffic", "user").counter().count()).isOne();
    }
}
