package io.rulesassistant.bgra.worker

import com.fasterxml.jackson.databind.ObjectMapper
import io.rulesassistant.bgra.config.AuthProperties
import io.rulesassistant.bgra.config.WorkerProperties
import io.rulesassistant.bgra.service.RulebookIngestionService
import io.rulesassistant.bgra.service.SummaryAudioService
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.lambda.LambdaClient
import software.amazon.awssdk.services.lambda.model.InvocationType
import java.util.concurrent.Executors

/** Starts a [Job] outside the current request. */
interface WorkDispatcher {
    fun dispatch(job: Job)
}

/** Runs the work a [Job] names. Called by whichever dispatcher delivered it. */
@Service
class JobRunner(
    private val ingestion: RulebookIngestionService,
    private val narration: SummaryAudioService,
) {
    fun run(job: Job) = when (job.type) {
        JobType.INGEST -> ingestion.run(job)
        JobType.NARRATE -> narration.run(job)
    }
}

/**
 * Local development: one background thread, as before. Single-threaded on
 * purpose: Groq's free tier meters the whole account, so two rulebooks at once
 * would only make both collect rate-limit errors.
 */
@Component
@ConditionalOnProperty(prefix = "worker", name = ["mode"], havingValue = "local", matchIfMissing = true)
class LocalWorkDispatcher(private val runner: ObjectProvider<JobRunner>) : WorkDispatcher {
    private val log = LoggerFactory.getLogger(javaClass)
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "worker").apply { isDaemon = true } }

    override fun dispatch(job: Job) {
        executor.execute {
            try {
                runner.getObject().run(job)
            } catch (e: Exception) {
                log.error("Background job {} failed", job, e)
            }
        }
    }

    @PreDestroy
    fun shutdown() {
        executor.shutdownNow()
    }
}

/**
 * On AWS: an asynchronous invocation of this same function. Lambda freezes a
 * function as soon as it has answered a request, so work cannot simply carry
 * on in a thread after the response; it gets an invocation of its own instead,
 * which the Lambda Web Adapter delivers to `/events`.
 */
@Component
@ConditionalOnProperty(prefix = "worker", name = ["mode"], havingValue = "lambda")
class LambdaWorkDispatcher(
    @Lazy private val lambda: LambdaClient,
    private val properties: WorkerProperties,
    private val token: WorkerToken,
    private val json: ObjectMapper,
    auth: AuthProperties,
) : WorkDispatcher {
    private val log = LoggerFactory.getLogger(javaClass)

    private val functionName = properties.functionName.ifBlank { System.getenv("AWS_LAMBDA_FUNCTION_NAME").orEmpty() }

    init {
        // The worker token is derived from the password; without one, anybody
        // could post jobs to the public function URL.
        require(auth.enabled) { "APP_PASSWORD must be set when background work runs on Lambda" }
        require(functionName.isNotBlank()) { "worker.function-name is not set and AWS_LAMBDA_FUNCTION_NAME is missing" }
    }

    override fun dispatch(job: Job) {
        val payload = json.writeValueAsBytes(job.copy(token = token.value()))
        val response = lambda.invoke {
            it.functionName(functionName)
                .invocationType(InvocationType.EVENT)
                .payload(SdkBytes.fromByteArray(payload))
                .apply { if (properties.qualifier.isNotBlank()) qualifier(properties.qualifier) }
        }
        log.info("Queued {} run {} for game {} (HTTP {})", job.type, job.runId, job.gameId, response.statusCode())
    }
}
