package io.rulesassistant.bgra.worker

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

/**
 * Where the Lambda Web Adapter delivers non-HTTP invocations, i.e. the
 * background runs this app queues for itself (its default pass-through path).
 *
 * The run happens inside this request: Lambda keeps the function alive until
 * the response is sent, and freezes it right after. Failures are recorded on
 * the game by the run itself, so this always answers 200 — an error status
 * would only make Lambda log the invocation as failed.
 */
@RestController
class EventController(
    private val runner: JobRunner,
    private val token: WorkerToken,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping("/events")
    fun onEvent(@RequestBody job: Job): ResponseEntity<Map<String, String>> {
        if (!token.matches(job.token)) {
            log.warn("Rejected a background job without a valid token")
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(mapOf("status" to "forbidden"))
        }
        log.info("Background {} run {} for game {} started", job.type, job.runId, job.gameId)
        try {
            runner.run(job)
        } catch (e: Exception) {
            log.error("Background job {} for game {} failed", job.type, job.gameId, e)
        }
        return ResponseEntity.ok(mapOf("status" to "done"))
    }
}
