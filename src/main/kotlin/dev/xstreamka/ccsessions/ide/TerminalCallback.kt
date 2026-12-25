package dev.xstreamka.ccsessions.ide

import kotlinx.coroutines.Job
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Подписка принадлежит плагину. Отмена [owner] снимает её, не отменяя Job терминала. */
internal class TerminalCallback(owner: Job, private val action: () -> Unit) : Runnable {
    private val pending = Job(owner)

    override fun run() {
        // Только первый вызов выполняет действие. Завершившийся Job сам отсоединяется от owner.
        if (pending.complete()) action()
    }

    fun onCompletion(terminal: Job) = observe(terminal, ::run)

    fun afterClose(terminal: Job, scheduler: ScheduledExecutorService, graceMs: Long, timeoutMs: Long) {
        fun schedule(delayMs: Long) {
            val timer = scheduler.schedule(this, delayMs, TimeUnit.MILLISECONDS)
            pending.invokeOnCompletion { timer.cancel(false) }
        }
        observe(terminal) { schedule(graceMs) }
        schedule(timeoutMs)
    }

    private fun observe(terminal: Job, onExit: () -> Unit) {
        val handle = terminal.invokeOnCompletion { if (pending.isActive) onExit() }
        // Если вкладка завершилась синхронно или началась выгрузка, отписка произойдёт сразу.
        pending.invokeOnCompletion { handle.dispose() }
    }
}
