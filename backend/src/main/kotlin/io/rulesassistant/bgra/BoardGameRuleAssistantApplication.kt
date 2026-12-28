package io.rulesassistant.bgra

import io.rulesassistant.bgra.config.AuthProperties
import io.rulesassistant.bgra.config.GeminiProperties
import io.rulesassistant.bgra.config.GroqProperties
import io.rulesassistant.bgra.config.IngestionProperties
import io.rulesassistant.bgra.config.StorageProperties
import io.rulesassistant.bgra.config.TtsProperties
import io.rulesassistant.bgra.config.WorkerProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication

@SpringBootApplication
@EnableConfigurationProperties(
    GroqProperties::class, GeminiProperties::class, TtsProperties::class, IngestionProperties::class,
    StorageProperties::class, WorkerProperties::class, AuthProperties::class,
)
class BoardGameRuleAssistantApplication

fun main(args: Array<String>) {
    runApplication<BoardGameRuleAssistantApplication>(*args)
}
