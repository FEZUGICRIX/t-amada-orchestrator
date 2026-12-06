package com.tamada.travel.orchestrator.config;

import com.tamada.travel.orchestrator.observability.MdcTaskDecorator;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import com.tamada.travel.orchestrator.service.orchestration.DatabaseLeaseSagaLock;
import com.tamada.travel.orchestrator.service.orchestration.DistributedSagaLock;
import com.tamada.travel.orchestrator.service.orchestration.SagaExecutionLock;
import com.tamada.travel.orchestrator.service.orchestration.SagaLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.support.TaskExecutorAdapter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Конфигурация исполнителя для асинхронного выполнения саги (Saga TaskExecutor).
 * Использует Virtual Threads (Java 21 Project Loom) для неограниченной масштабируемости I/O,
 * исключает блокировку сервлетных потоков и обеспечивает проброс MDC контекста.
 */
@Configuration(proxyBeanMethods = false)
@EnableAsync
@EnableScheduling
@EnableConfigurationProperties(SagaExecutionProperties.class)
public class AsyncSagaConfiguration {

    @Bean(name = "sagaTaskExecutor")
    public VirtualThreadSagaExecutor sagaTaskExecutor() {
        var adapter = new VirtualThreadSagaExecutor();
        adapter.setTaskDecorator(new MdcTaskDecorator());
        return adapter;
    }

    public static final class VirtualThreadSagaExecutor extends TaskExecutorAdapter
            implements org.springframework.beans.factory.DisposableBean {
        private final java.util.concurrent.ExecutorService executorService;

        public VirtualThreadSagaExecutor() {
            this(Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("saga-vt-", 0).factory()));
        }

        private VirtualThreadSagaExecutor(java.util.concurrent.ExecutorService executorService) {
            super(executorService);
            this.executorService = executorService;
        }

        @Override
        public void destroy() {
            executorService.shutdown();
            try {
                if (!executorService.awaitTermination(30, TimeUnit.SECONDS)) {
                    executorService.shutdownNow();
                }
            } catch (InterruptedException e) {
                executorService.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public Clock systemClock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnMissingBean(SagaLock.class)
    public SagaLock sagaLock(
            JdbcTemplate jdbcTemplate,
            Clock clock,
            ObjectProvider<SagaMetrics> metricsProvider
    ) {
        return new DistributedSagaLock(
                new SagaExecutionLock(),
                new DatabaseLeaseSagaLock(
                        jdbcTemplate,
                        clock,
                        Duration.ofMinutes(5),
                        UUID.randomUUID().toString(),
                        metricsProvider.getIfAvailable()
                ),
                jdbcTemplate
        );
    }
}
