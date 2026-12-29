package com.ufo.ufo.global.observability;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

public enum CreditMetrics {
    EARN("credit_earn"),
    SPEND("credit_spend");

    private final String operation;
    private final String key;

    CreditMetrics(String operation) {
        this.operation = operation;
        this.key = CreditMetrics.class.getName() + "." + operation;
    }

    String operation() {
        return operation;
    }

    public void attempted() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var request = attributes.getRequest();
            if (request.getAttribute(key) == null) {
                request.setAttribute(key, 0);
            }
        }
    }

    public void saved() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            var request = attributes.getRequest();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    request.setAttribute(key, committed(request) + 1);
                }
            });
        }
    }

    // 시도 자체가 없는 요청과 시도 후 롤백된 요청을 구분한다.
    int committed(HttpServletRequest request) {
        return request.getAttribute(key) instanceof Integer count ? count : -1;
    }
}
