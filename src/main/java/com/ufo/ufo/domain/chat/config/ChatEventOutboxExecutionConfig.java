package com.ufo.ufo.domain.chat.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
public class ChatEventOutboxExecutionConfig {

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler chatMetricsScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("chat-metrics-");
        return scheduler;
    }

    @Bean
    public ThreadPoolTaskExecutor chatEventOutboxExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("chat-outbox-");
        return executor;
    }
}
