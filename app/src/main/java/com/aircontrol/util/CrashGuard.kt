package com.aircontrol.util

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

/**
 * Crash isolation for the always-on parts of the app.
 *
 * The accessibility service, the camera service and the action dispatcher all
 * run long-lived collectors on scopes that had no [CoroutineExceptionHandler].
 * A single exception raised inside one of those collectors — an OEM WindowManager
 * quirk, a corrupt preference file, an unexpected null on a foldable — reaches
 * the thread's default uncaught handler and **kills the whole process**. That is
 * exactly the reported failure: "I turn on accessibility and the app crashes and
 * bounces me back; with it off the app opens but nothing works", because the
 * service never stays alive long enough to do anything.
 *
 * Every runtime collector now goes through [launchGuarded] (optionally
 * self-restarting) and consumes flows through [collectGuarded], so a failure is
 * logged, counted and surfaced instead of terminating the process.
 */
object CrashGuard {

    private val failureCount = AtomicInteger(0)
    private val recent = java.util.concurrent.ConcurrentLinkedDeque<String>()

    /** Number of pipeline failures swallowed since process start (debug screen). */
    val failures: Int get() = failureCount.get()

    /**
     * The last few failures as "context: ExceptionClass: message", newest first.
     *
     * A swallowed failure is deliberately silent for the user - that is the point - but it
     * must not be silent for whoever is asked "why is my cursor laggy on a Redmi 10". This is
     * what the debug screen shows, so an isolated collector is diagnosable from the device.
     */
    val recentFailures: List<String> get() = recent.toList()

    /** Invoked when a collector dies for good, for user-visible surfacing. */
    @Volatile
    var onFatalLoop: ((String, Throwable) -> Unit)? = null

    fun report(context: String, error: Throwable) {
        failureCount.incrementAndGet()
        recent.addFirst("$context: ${error.javaClass.simpleName}: ${error.message}")
        while (recent.size > RECENT_LIMIT) recent.pollLast()
        Timber.e(error, "Pipeline failure in %s (total=%d)", context, failureCount.get())
    }

    internal fun noteGiveUp(context: String, error: Throwable, attempts: Int) {
        onFatalLoop?.invoke(context, error)
        Timber.e(error, "Collector '%s' gave up after %d attempts", context, attempts)
    }

    internal val handler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, error ->
        report("uncaught", error)
    }
}

/**
 * Launch [block] on this scope with crash isolation.
 *
 * @param restart when true, an exception thrown by the block re-runs it with
 *   exponential backoff (1s, 2s, 4s … capped at 30s) instead of leaving the
 *   pipeline permanently dead. After [MAX_RESTARTS] consecutive failures the
 *   collector reports and stops, so a hard failure cannot burn the CPU.
 */
fun CoroutineScope.launchGuarded(
    context: String,
    restart: Boolean = false,
    block: suspend CoroutineScope.() -> Unit,
): Job = launch(CrashGuard.handler) {
    var attempt = 0
    while (isActive) {
        val startedAtNs = System.nanoTime()
        try {
            block()
            return@launch
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            CrashGuard.report(context, e)
            if (!restart) return@launch
            if (System.nanoTime() - startedAtNs >= HEALTHY_UPTIME_NS) {
                attempt = 0
            }
            attempt++
            if (attempt > MAX_RESTARTS) {
                CrashGuard.noteGiveUp(context, e, attempt)
                return@launch
            }
            val shift = (attempt - 1).coerceAtMost(5)
            val delayMs = (RESTART_BASE_MS shl shift).coerceAtMost(MAX_RESTART_DELAY_MS)
            delay(delayMs)
        }
    }
}

/**
 * [Flow.collect] whose failures cannot escape: neither a throwing upstream nor a
 * throwing action reaches the uncaught handler. Cancellation propagates so
 * structured concurrency keeps working.
 */
suspend fun <T> Flow<T>.collectGuarded(
    context: String,
    action: suspend (T) -> Unit,
) {
    try {
        collect { value ->
            try {
                action(value)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                CrashGuard.report("$context (emission)", e)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        CrashGuard.report("$context (flow)", e)
    }
}

private const val RECENT_LIMIT = 8
private const val MAX_RESTARTS = 6
private const val RESTART_BASE_MS = 1_000L
private const val MAX_RESTART_DELAY_MS = 30_000L
private const val HEALTHY_UPTIME_NS = 60_000_000_000L
