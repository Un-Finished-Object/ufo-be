package com.ufo.ufo.global.observability;

import com.ufo.ufo.domain.credit.exception.InsufficientCreditException;
import com.ufo.ufo.domain.image.exception.ImageStorageUnavailableException;
import com.ufo.ufo.domain.pattern.exception.ChatRoomAlreadyPurchasedException;
import com.ufo.ufo.domain.referral.exception.ReferralCodeExpiredException;
import com.ufo.ufo.domain.referral.exception.SelfReferralCodeException;
import com.ufo.ufo.global.exception.ApiException;
import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Enumeration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.http.server.observation.ServerRequestObservationConvention;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;

@Configuration(proxyBeanMethods = false)
public class ApiHttpMetrics {

    private static final String OUTCOME = ApiHttpMetrics.class.getName() + ".outcome";
    private static final String AUTH_DB_FAILURE = ApiHttpMetrics.class.getName() + ".authDbFailure";
    private static final String HTTP_TIMER = "http.server.requests";
    private final String trustedProxy;

    public ApiHttpMetrics(@Value("${ufo.metrics.trusted-proxy:}") String trustedProxy) {
        this.trustedProxy = trustedProxy;
    }

    @Bean
    ServerRequestObservationConvention apiRequestConvention() {
        return new DefaultServerRequestObservationConvention() {
            @Override
            public KeyValues getLowCardinalityKeyValues(ServerRequestObservationContext context) {
                String route = context.getPathPattern();
                String uri = route != null && route.startsWith("/v1/") ? route : "other";
                if (!isApi(context.getCarrier())) {
                    uri = "non-api";
                }
                return KeyValues.of(method(context), status(context), KeyValue.of("uri", uri),
                        KeyValue.of("traffic", traffic(context.getCarrier())));
            }
        };
    }

    @Bean
    MeterFilter apiTimerFilter() {
        return new MeterFilter() {
            private final MeterFilter withoutError = MeterFilter.ignoreTags("error");

            @Override
            public Meter.Id map(Meter.Id id) {
                return HTTP_TIMER.equals(id.getName()) ? withoutError.map(id) : id;
            }

            @Override
            public MeterFilterReply accept(Meter.Id id) {
                return HTTP_TIMER.equals(id.getName()) && "non-api".equals(id.getTag("uri"))
                        ? MeterFilterReply.DENY : MeterFilterReply.NEUTRAL;
            }
        };
    }

    @Bean
    ObservationHandler<ServerRequestObservationContext> apiRequestCounter(MeterRegistry registry) {
        var operations = new OperationMetrics(registry);
        // 첫 오류가 발생하기 전에도 증가량의 기준이 되는 0 표본을 수집한다.
        var outcomes = List.of("success", "business_rejected", "validation_error", "system_error", "external_error");
        for (String traffic : List.of("user", "probe", "unknown")) {
            operations.initialize(traffic, outcomes);
            for (String outcome : outcomes) {
                registry.counter("ufo.api.requests", "traffic", traffic, "outcome", outcome);
            }
        }
        return new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ServerRequestObservationContext;
            }

            @Override
            public void onStart(ServerRequestObservationContext context) {
                operations.start(context);
            }

            @Override
            public void onStop(ServerRequestObservationContext context) {
                HttpServletRequest request = context.getCarrier();
                if (isApi(request)) {
                    String traffic = traffic(request);
                    String outcome = outcome(context);
                    registry.counter("ufo.api.requests", "traffic", traffic, "outcome", outcome).increment();
                    operations.finish(context, traffic, outcome);
                }
            }
        };
    }

    private boolean isApi(HttpServletRequest request) {
        return request.getRequestURI().startsWith(request.getContextPath() + "/v1/");
    }

    String traffic(HttpServletRequest request) {
        // Forwarded 헤더로 재작성되기 전의 실제 연결 상대만 신뢰한다.
        ServletRequest peer = request;
        while (peer instanceof ServletRequestWrapper wrapper) {
            peer = wrapper.getRequest();
        }
        if (trustedProxy.isBlank() || !trustedProxy.equals(peer.getRemoteAddr())) {
            return "unknown";
        }
        Enumeration<String> headers = request.getHeaders("X-UFO-Traffic");
        String value = headers.hasMoreElements() ? headers.nextElement() : "";
        if (headers.hasMoreElements()) {
            return "unknown";
        }
        return switch (value) {
            case "user" -> "user";
            case "probe" -> "probe";
            default -> "unknown";
        };
    }

    public static void recordAuthenticationDatabaseFailure(HttpServletRequest request) {
        request.setAttribute(AUTH_DB_FAILURE, true);
    }

    public static void recordLoginFailure(HttpServletRequest request, AuthenticationException error) {
        String result = "system_error";
        if (error instanceof OAuth2AuthenticationException oauth) {
            result = switch (oauth.getError().getErrorCode()) {
                case "access_denied" -> "business_rejected";
                case "invalid_token_response", "invalid_user_info_response", "server_error",
                        "temporarily_unavailable", "invalid_id_token" -> "external_error";
                default -> "validation_error";
            };
        }
        request.setAttribute(OUTCOME, result);
    }

    public static void recordFailure(HttpServletRequest request, ApiException error) {
        if (error instanceof ImageStorageUnavailableException) {
            request.setAttribute(OUTCOME, "external_error");
        } else if (error instanceof InsufficientCreditException || error instanceof ChatRoomAlreadyPurchasedException
                || error instanceof ReferralCodeExpiredException || error instanceof SelfReferralCodeException) {
            request.setAttribute(OUTCOME, "business_rejected");
        }
    }

    private String outcome(ServerRequestObservationContext context) {
        if (context.getCarrier().getAttribute(OUTCOME) instanceof String result) {
            return result;
        }
        int status = context.getResponse().getStatus();
        if (status >= 500 || context.getError() != null) {
            return "system_error";
        }
        if ((status == 401 || status == 403)
                && Boolean.TRUE.equals(context.getCarrier().getAttribute(AUTH_DB_FAILURE))) {
            return "system_error";
        }
        if (status == 401 || status == 403 || status == 409) {
            return "business_rejected";
        }
        return status >= 400 ? "validation_error" : "success";
    }
}
