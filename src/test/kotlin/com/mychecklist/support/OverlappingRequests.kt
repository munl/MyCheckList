package com.mychecklist.support

import org.springframework.boot.test.context.TestComponent
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Connection
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** Runs requests at the same moment, in a fixed order. Add it with `@Import(OverlappingRequests::class)`. */
@TestComponent
class OverlappingRequests(private val dataSource: DataSource, private val jdbc: JdbcTemplate) {

    /**
     * Runs [request] while another request is part-way through: [otherWrite] runs on its own
     * connection and holds its locks until [request] is waiting on them (or has finished
     * without waiting), then commits. [request] carries on with the rows as they are now.
     */
    fun <T> whileAnotherRequestRuns(otherWrite: (Connection) -> Unit, request: () -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { other ->
                other.autoCommit = false
                try {
                    otherWrite(other)
                    val pending = executor.submit<T> { request() }
                    waitUntilWaitingOrDone(pending)
                    other.commit()
                    return pending.get(10, TimeUnit.SECONDS)
                } finally {
                    other.rollback() // does nothing after the commit
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    /** Returns once [pending] has finished, or [waiting] requests are waiting on a database lock. */
    fun waitUntilWaitingOrDone(pending: Future<*>, waiting: Long = 1) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (pending.isDone) return
            val now = jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND pid <> pg_backend_pid()",
                Long::class.java,
            )
            if (now!! >= waiting) return
            Thread.sleep(20)
        }
        error("the request neither finished nor waited on the other request's locks")
    }
}
