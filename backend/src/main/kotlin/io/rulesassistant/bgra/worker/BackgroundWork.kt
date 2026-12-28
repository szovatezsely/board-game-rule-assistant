package io.rulesassistant.bgra.worker

import io.rulesassistant.bgra.domain.GameStatus
import io.rulesassistant.bgra.repository.GameRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

/** Hands ingestion and narration to a background run. */
@Service
class BackgroundWork(
    private val games: GameRepository,
    private val dispatcher: WorkDispatcher,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Starts (or continues) ingesting a game in a new run. The game is told
     * the run's id first, so the run is the only one allowed to work on it.
     */
    fun startIngestion(gameId: UUID, inferTitle: Boolean) {
        val runId = newRunId()
        games.assignRun(gameId, runId)
        try {
            dispatcher.dispatch(Job(JobType.INGEST, gameId, runId, inferTitle))
        } catch (e: Exception) {
            log.error("Could not start a background run for game {}", gameId, e)
            games.clearRun(gameId)
            games.updateStatus(
                gameId, GameStatus.FAILED, null,
                "A háttérfeldolgozás nem indult el. Próbáld újra.",
            )
        }
    }

    fun startNarration(gameId: UUID, runId: String) {
        dispatcher.dispatch(Job(JobType.NARRATE, gameId, runId))
    }
}
