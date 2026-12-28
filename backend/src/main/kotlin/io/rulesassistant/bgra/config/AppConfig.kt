package io.rulesassistant.bgra.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import java.util.concurrent.Executor

@Configuration
class AppConfig {

    /**
     * Writes Groq summary notes for long rulebooks while their pages are still
     * being transcribed (only when Gemini is not configured). One thread is
     * enough: the per-minute token allowance, not concurrency, is the limit.
     * It works within a single background run; notes do not outlive the run.
     */
    @Bean("summaryExecutor")
    fun summaryExecutor(): Executor = ThreadPoolTaskExecutor().apply {
        corePoolSize = 1
        maxPoolSize = 1
        queueCapacity = 256
        setThreadNamePrefix("summary-")
        setWaitForTasksToCompleteOnShutdown(false)
        initialize()
    }
}
