/*
 * Copyright 2026 CodeMatters, Lda.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 */

package io.spine.delivery.server.grpc

import io.spine.delivery.storage.InboxStore
import io.spine.delivery.storage.ShardSessionStore
import io.spine.logging.WithLogging
import io.spine.server.delivery.ShardIndex
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.math.max
import kotlin.math.min

/**
 * Follows the changes of the shards, and passes the changed shards to a [ShardChangeReader].
 *
 * ## Where the changes come from
 *
 * The inbox and session stores report the index of every shard that changes, whichever
 * Delivery server sharing the stores made the change. They report nothing else, neither
 * the new number of messages nor the new session record. The feed records that the shard
 * changed, and later asks the reader to read the state of the shard from the stores.
 *
 * Recording a change takes constant time, so the code that changes the stores never waits
 * for the reader. The reader always runs on one thread, the feed thread, which the feed owns.
 *
 * ## Throttling
 *
 * A shard is passed to the reader at most once per interval, which starts when the reader
 * has handled the shard. So whatever the reader sends about the shard is at least an
 * interval apart, however long the reads take. When a shard changes, and no interval is in
 * progress, it is read at once. Otherwise, it is read when the interval ends, so all the
 * changes made in the meantime are read together. Each shard is throttled on its own: a
 * shard that changes often never delays the others.
 *
 * The reader can ask for a read that does not wait for the interval, see [readNow].
 *
 * ## Missed changes
 *
 * A store may report that it could have missed changes, for example after it connected to
 * its backend again. The feed then treats every shard that the reader knows as changed.
 *
 * ## Failures
 *
 * When the reader fails to read the stores, it is called again after a delay that grows with
 * each failure. All the reads wait for that delay, so a failing store is not loaded.
 * The delay counts from the failure, however long the failing read took.
 *
 * The reads that wait run in turn when the delay ends, in the order in which they began to
 * wait. A read that fails again waits behind the others, so it cannot keep them from being
 * tried.
 *
 * @param threadName The name of the feed thread.
 * @param inbox The store of the inbox messages.
 * @param sessions The store of the shard session records.
 * @param interval The shortest time between two reads of one shard. Zero turns
 *   the throttling off.
 * @param reader The reader of the changed shards.
 */
internal class ShardChangeFeed(
    private val threadName: String,
    inbox: InboxStore,
    sessions: ShardSessionStore,
    interval: Duration,
    private val reader: ShardChangeReader
) : AutoCloseable, WithLogging {

    /**
     * The throttling interval, in nanoseconds.
     */
    private val intervalNanos = interval.toNanos()

    /**
     * The delay before the first retry of a failed read, in nanoseconds.
     */
    private val minRetryNanos = max(MIN_RETRY_DELAY.toNanos(), intervalNanos)

    /**
     * The longest delay between two retries of a failed read, in nanoseconds.
     */
    private val maxRetryNanos = max(MAX_RETRY_DELAY.toNanos(), minRetryNanos)

    /**
     * Runs the reader on the feed thread.
     *
     * As there is only one thread, the properties accessed on it only need no synchronization.
     */
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, threadName).apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
    }

    /**
     * The task that runs [readReadyShards].
     */
    private val readReadyShardsTask = Runnable { logFailures { readReadyShards() } }

    /**
     * The throttling of each shard that has changed while the reader was interested.
     */
    private val throttles = ConcurrentHashMap<ShardIndex, ShardThrottle>()

    /**
     * The time, by [System.nanoTime], before which a failed read is not tried again.
     *
     * Meaningful only while [retryDelay] is not zero. Accessed on the feed thread only.
     */
    private var retryAt = 0L

    /**
     * The delay before the next retry of a failed read, in nanoseconds, or zero if the last
     * read succeeded.
     *
     * Doubles after each failure, up to [maxRetryNanos]. Accessed on the feed thread only.
     */
    private var retryDelay = 0L

    /**
     * The reads that wait for the delay after a failure, in the order in which they are to
     * be tried.
     *
     * Accessed on the feed thread only.
     */
    private val delayedReads = ArrayDeque<() -> Unit>()

    /**
     * Whether a run of [runDelayedReads] is scheduled.
     *
     * Accessed on the feed thread only.
     */
    private var delayedReadsScheduled = false

    /**
     * Whether [readReadyShards] is among the [delayedReads]. As it reads all the shards
     * that are ready, it needs to wait there only once.
     *
     * Accessed on the feed thread only.
     */
    private var shardReadDelayed = false

    /**
     * The subscriptions of the feed to the changes of the stores.
     *
     * Declared after all the other properties: subscribing passes the feed to the stores,
     * which may call it at once, so every other property must be initialized by then.
     */
    private val storeSubscriptions = listOf(
        inbox.subscribe { changed(it) },
        sessions.subscribe { changed(it) },
        inbox.subscribeToMissedChanges { onMissedChanges() },
        sessions.subscribeToMissedChanges { onMissedChanges() }
    )

    /**
     * Records that the shard changed, and schedules reading it when the throttling allows.
     *
     * The stores call it on the thread that made the change, or on a thread of their backend
     * client. Does nothing while the reader is not interested.
     */
    fun changed(shard: ShardIndex) {
        if (!reader.interested) {
            return
        }
        val throttle = throttles.computeIfAbsent(shard) { ShardThrottle() }
        val delay = throttle.recordChange(System.nanoTime(), intervalNanos)
        if (delay >= 0) {
            scheduleReading(delay)
        }
    }

    /**
     * Schedules reading the shard at once, even if its throttling interval is in progress.
     *
     * Meant for a shard whose state changes with time, so no store reports the change.
     * Does nothing while the reader is not interested.
     */
    fun readNow(shard: ShardIndex) {
        if (!reader.interested) {
            return
        }
        throttles.computeIfAbsent(shard) { ShardThrottle() }
            .makeReady(System.nanoTime())
        scheduleReading(0)
    }

    /**
     * Runs the action on the feed thread after the given delay, and logs its failure.
     *
     * @return The scheduled run, or `null` if the feed is closed, so the action never runs.
     */
    fun schedule(delayNanos: Long = 0, action: () -> Unit): Future<*>? =
        try {
            executor.schedule({ logFailures(action) }, delayNanos, NANOSECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }

    /**
     * Runs an action that reads the stores on the feed thread, and repeats it later if
     * it fails, until it succeeds.
     *
     * Does nothing once the feed is closed.
     *
     * @param subject What the action reads, for the log message about a failure.
     * @param action The action, which throws if it fails to read the stores. Returns `false` if
     *   there was no need to read them, which tells nothing about the state of the stores.
     */
    fun read(subject: String, action: () -> Boolean) {
        schedule { tryReading(subject, action) }
    }

    /**
     * Cancels the subscriptions to the stores, and stops the feed thread, waiting up to
     * [SHUTDOWN_TIMEOUT_SECONDS] for it.
     *
     * Closing the feed again does nothing.
     */
    override fun close() {
        try {
            storeSubscriptions.forEach { it.cancel() }
        } finally {
            stopThread()
        }
    }

    /**
     * Stops the feed thread.
     */
    private fun stopThread() {
        executor.shutdownNow()
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, SECONDS)) {
                logger.atWarning().log { "The thread `$threadName` did not stop in time." }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Arranges for every known shard to be treated as changed, after a store reported that
     * it could have missed changes.
     *
     * Does nothing while the reader is not interested.
     */
    private fun onMissedChanges() {
        if (reader.interested) {
            read("the known shards after missed changes") {
                // The interest may be gone by the time of the read, or of its next attempt.
                val interested = reader.interested
                if (interested) {
                    reader.readKnownShards().forEach(::changed)
                }
                interested
            }
        }
    }

    /**
     * Schedules a run of [readReadyShards] after the given delay.
     *
     * Does nothing once the feed is closed.
     */
    private fun scheduleReading(delayNanos: Long) {
        try {
            executor.schedule(readReadyShardsTask, delayNanos, NANOSECONDS)
        } catch (_: RejectedExecutionException) {
            // The feed is closed.
        }
    }

    /**
     * Passes all the shards whose time to be read has come to the reader, in one batch.
     *
     * If the read fails, the shards become pending again, and are retried after a delay that
     * grows with each failure. If the reader is no longer interested, the shards are dropped.
     */
    private fun readReadyShards() {
        val now = System.nanoTime()
        if (retryWait(now) > 0) {
            delayShardRead()
            return
        }
        val ready = ArrayList<ShardIndex>()
        for ((shard, throttle) in throttles) {
            if (throttle.takeIfReady(now)) {
                ready.add(shard)
            }
        }
        if (ready.isEmpty() || !reader.interested) {
            return
        }
        try {
            reader.readChanged(ready)
            readSucceeded()
            startIntervals(ready)
        } catch (e: RuntimeException) {
            logger.atWarning().withCause(e).log {
                "Reading the state of ${ready.size} shards failed. It will be read again."
            }
            ready.forEach { throttles.getValue(it).makeReady(now) }
            readFailed()
            delayShardRead()
        }
    }

    /**
     * Makes [readReadyShards] wait for the delay after a failure, unless it already waits.
     */
    private fun delayShardRead() {
        if (!shardReadDelayed) {
            shardReadDelayed = true
            delay {
                shardReadDelayed = false
                readReadyShards()
            }
        }
    }

    /**
     * Starts the throttling intervals of the shards that the reader has just handled, and
     * schedules reading those that changed in the meantime.
     */
    private fun startIntervals(shards: List<ShardIndex>) {
        val now = System.nanoTime()
        for (shard in shards) {
            val delay = throttles.getValue(shard).readEnded(now, intervalNanos)
            if (delay >= 0) {
                scheduleReading(delay)
            }
        }
    }

    /**
     * Runs the action that reads the stores, unless a failed read must still wait, and
     * schedules it again if it fails or has to wait.
     */
    private fun tryReading(subject: String, action: () -> Boolean) {
        if (retryWait(System.nanoTime()) > 0) {
            delay { tryReading(subject, action) }
            return
        }
        try {
            if (action()) {
                readSucceeded()
            }
        } catch (e: RuntimeException) {
            logger.atWarning().withCause(e).log {
                "Reading $subject failed. It will be repeated."
            }
            readFailed()
            delay { tryReading(subject, action) }
        }
    }

    /**
     * Adds the read to those that wait for the delay after a failure.
     */
    private fun delay(read: () -> Unit) {
        delayedReads.addLast(read)
        scheduleDelayedReads()
    }

    /**
     * Schedules a run of [runDelayedReads] for the end of the delay, unless one is
     * already scheduled.
     */
    private fun scheduleDelayedReads() {
        if (!delayedReadsScheduled) {
            delayedReadsScheduled = true
            schedule(retryWait(System.nanoTime())) { runDelayedReads() }
        }
    }

    /**
     * Runs the delayed reads in turn, until they all have run, or one of them fails and
     * the rest have to wait again.
     */
    private fun runDelayedReads() {
        delayedReadsScheduled = false
        while (delayedReads.isNotEmpty() && retryWait(System.nanoTime()) == 0L) {
            logFailures(delayedReads.removeFirst())
        }
        if (delayedReads.isNotEmpty()) {
            scheduleDelayedReads()
        }
    }

    /**
     * Returns how long a read must still wait after a failure, in nanoseconds, or zero if
     * it need not wait.
     */
    private fun retryWait(now: Long): Long =
        if (retryDelay == 0L) 0L else max(retryAt - now, 0L)

    /**
     * Records a failed read, after which the reads wait for the next delay.
     *
     * The delay counts from now, when the failure is known, so even a read that takes longer
     * than the delay to fail makes the next reads wait.
     */
    private fun readFailed() {
        retryDelay = if (retryDelay == 0L) minRetryNanos else min(retryDelay * 2, maxRetryNanos)
        retryAt = System.nanoTime() + retryDelay
    }

    /**
     * Records a successful read, after which reads need not wait.
     */
    private fun readSucceeded() {
        retryDelay = 0L
    }

    /**
     * Runs the action, and logs its failure instead of throwing it, so that a failure never
     * stops the feed thread.
     */
    @Suppress("TooGenericExceptionCaught") // Nothing must stop the feed thread.
    private fun logFailures(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            logger.atError().withCause(e).log { "A task of the thread `$threadName` failed." }
        }
    }
}

/**
 * Reads the shards that a [ShardChangeFeed] reports as changed.
 */
internal interface ShardChangeReader {

    /**
     * Whether anyone needs the changes. While it is `false`, the feed ignores them, and does
     * not call the other methods. Once it is `true` again, the changes ignored in the meantime
     * are not passed, so the reader must read all the shards it needs by itself.
     *
     * Called on any thread.
     */
    val interested: Boolean

    /**
     * Reads the state of the changed shards from the stores, and handles it.
     *
     * Called on the feed thread. An exception means that the read failed, so the same shards
     * are passed again later. A failure to handle the state that was read must not be thrown.
     */
    fun readChanged(shards: List<ShardIndex>)

    /**
     * Returns all the shards whose state may matter, which the feed treats as changed after
     * a store could have missed changes.
     *
     * Called on the feed thread. An exception means that the read failed, so the method is
     * called again later.
     */
    fun readKnownShards(): Collection<ShardIndex>
}

/**
 * How long [ShardChangeFeed.close] waits for the feed thread to stop.
 *
 * The same time that the server waits for its calls to complete when it shuts down.
 */
private const val SHUTDOWN_TIMEOUT_SECONDS = 5L

/**
 * The delay before the first retry of a failed read, unless the throttling interval
 * is longer.
 *
 * Short, so that a failure that passes at once delays the changes only a little.
 * Each next retry waits twice as long, up to [MAX_RETRY_DELAY].
 */
private val MIN_RETRY_DELAY: Duration = Duration.ofMillis(10)

/**
 * The longest delay between two retries of a failed read, unless the throttling interval
 * is longer.
 *
 * Long enough not to load a failing store with reads, and short enough that the changes are
 * read within about a second after the store recovers.
 */
private val MAX_RETRY_DELAY: Duration = Duration.ofSeconds(1)

/**
 * Decides when one shard may be read next.
 *
 * A change of the shard makes a read of it pending. The read may happen at once, unless
 * the shard was read less than the throttling interval ago. Then it may happen when that
 * interval ends. Changes made while the read is pending join it, and make no other read.
 *
 * The methods are synchronized, because changes are recorded on any thread, while
 * the pending reads are taken on the feed thread.
 */
private class ShardThrottle {

    /**
     * Whether the shard waits to be read.
     */
    private var pending = false

    /**
     * When the pending read may happen, by [System.nanoTime].
     */
    private var readAt = 0L

    /**
     * Whether the shard has ever been read.
     */
    private var readBefore = false

    /**
     * When the last read of the shard ended, or started if it has not ended yet,
     * by [System.nanoTime].
     */
    private var lastReadAt = 0L

    /**
     * Records a change of the shard.
     *
     * @return The delay in nanoseconds until the shard may be read, or -1 if a read was
     *   already pending, in which case it is already scheduled.
     */
    @Synchronized
    fun recordChange(now: Long, intervalNanos: Long): Long {
        if (pending) {
            return -1
        }
        pending = true
        readAt = if (readBefore && now - lastReadAt < intervalNanos) {
            lastReadAt + intervalNanos
        } else {
            now
        }
        return max(readAt - now, 0)
    }

    /**
     * Makes a read pending that may happen at once, whether or not the interval has ended.
     */
    @Synchronized
    fun makeReady(now: Long) {
        pending = true
        readAt = now
    }

    /**
     * Takes the pending read, if its time has come.
     *
     * A taken read is no longer pending, and its time is recorded.
     *
     * @return `true` if the read is taken.
     */
    @Synchronized
    fun takeIfReady(now: Long): Boolean {
        if (!pending || readAt - now > 0) {
            return false
        }
        pending = false
        readBefore = true
        lastReadAt = now
        return true
    }

    /**
     * Records that the taken read has ended, from which the throttling interval starts.
     *
     * If the shard changed during the read, the next read waits for the whole interval.
     *
     * @return The delay in nanoseconds until the next read, or -1 if none is pending.
     */
    @Synchronized
    fun readEnded(now: Long, intervalNanos: Long): Long {
        lastReadAt = now
        if (!pending) {
            return -1
        }
        readAt = now + intervalNanos
        return intervalNanos
    }
}
