package com.ufo.ufo.global.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.http.server.observation.ServerRequestObservationContext;

final class OperationMetrics {

    private static final Pattern CALLBACK = Pattern.compile("/v1/auth/oauth/([^/]+)/callback");
    private static final Pattern PURCHASE = Pattern.compile("/v1/patterns/[0-9]+/purchase");
    private static final Pattern ALTERNATIVES = Pattern.compile("/v1/yarns/alternatives/[0-9]+");
    private static final List<String> PROVIDERS = List.of("google", "kakao", "naver");
    private static final String START = OperationMetrics.class.getName() + ".start";
    private final MeterRegistry registry;

    OperationMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    void initialize(String traffic, List<String> outcomes) {
        for (String outcome : outcomes) {
            for (String provider : PROVIDERS) {
                counter("login", traffic, provider, outcome);
            }
            counter("login", traffic, "other", outcome);
            for (String operation : List.of("purchase", "alternative_yarn", "credit_earn", "credit_spend")) {
                counter(operation, traffic, "none", outcome);
            }
        }
        timer("purchase", traffic);
        timer("alternative_yarn", traffic);
    }

    private Counter counter(String operation, String traffic, String provider, String outcome) {
        return registry.counter("ufo.operation", "operation", operation, "traffic", traffic,
                "provider", provider, "outcome", outcome);
    }

    void start(ServerRequestObservationContext context) {
        context.put(START, System.nanoTime());
    }

    void finish(ServerRequestObservationContext context, String traffic, String outcome) {
        HttpServletRequest request = context.getCarrier();
        String route = operationRoute(context);
        String method = request.getMethod();
        if ("POST".equals(method) && "/v1/patterns/{patternId}/purchase".equals(route)) {
            // 이미 해금한 대체 실의 재요청은 HTTP 200이지만 새로운 구매가 아니다.
            if (!"success".equals(outcome) || CreditMetrics.SPEND.committed(request) > 0) {
                timed(context, "purchase", traffic, outcome);
            }
        } else if ("GET".equals(method) && "/v1/yarns/alternatives/{originalYarnSetId}".equals(route)) {
            timed(context, "alternative_yarn", traffic, outcome);
        } else {
            var callback = CALLBACK.matcher(request.getServletPath());
            if (callback.matches()) {
                String id = callback.group(1);
                counter("login", traffic, PROVIDERS.contains(id) ? id : "other", outcome).increment();
            }
        }
        for (CreditMetrics credit : CreditMetrics.values()) {
            int committed = credit.committed(request);
            if (committed > 0) {
                counter(credit.operation(), traffic, "none", "success").increment(committed);
            } else if (committed == 0 && !"success".equals(outcome)) {
                counter(credit.operation(), traffic, "none", outcome).increment();
            }
        }
    }

    private String operationRoute(ServerRequestObservationContext context) {
        // Spring Security에서 거부된 요청에는 MVC 경로 템플릿이 없다.
        if (context.getPathPattern() != null || context.getResponse().getStatus() < 400) {
            return context.getPathPattern();
        }
        String path = context.getCarrier().getServletPath();
        if (PURCHASE.matcher(path).matches()) {
            return "/v1/patterns/{patternId}/purchase";
        }
        if (ALTERNATIVES.matcher(path).matches()) {
            return "/v1/yarns/alternatives/{originalYarnSetId}";
        }
        return null;
    }

    private void timed(ServerRequestObservationContext context, String operation, String traffic, String outcome) {
        counter(operation, traffic, "none", outcome).increment();
        long start = context.getRequired(START);
        timer(operation, traffic).record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
    }

    private Timer timer(String operation, String traffic) {
        return Timer.builder("ufo.operation.duration")
                .tags("operation", operation, "traffic", traffic)
                .serviceLevelObjectives(Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250),
                        Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5))
                .register(registry);
    }
}
