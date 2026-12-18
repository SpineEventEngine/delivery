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

package io.spine.delivery.client

import com.google.protobuf.Empty
import io.grpc.Context
import io.grpc.ManagedChannel
import io.grpc.Status
import io.grpc.stub.StreamObserver
import io.spine.delivery.ShardObservingServiceGrpc
import io.spine.delivery.ShardedWorkAvailable
import io.spine.logging.WithLogging
import io.spine.server.delivery.ShardIndex
import java.time.Duration
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/**
 * An observation that opens its stream again each time the stream ends.
 *
 * The server sends every available shard to each new stream, so nothing that happened while
 * the node was disconnected needs to be recovered.
 *
 * The delay before opening the stream doubles after each attempt, from [MIN_DELAY] to
 * [MAX_DELAY]. It starts over once the server sends a notice, or keeps the stream open for
 * longer than [MAX_DELAY].
 *
 * The observation ends by itself in two cases: if the server does not provide the service,
 * and if the channel is shut down. Opening the stream again would not help in either of them.
 * A channel that is shut down waits for its open calls, so the observation closes the stream
 * within [CHANNEL_CHECK_INTERVAL].
 *
 * A channel may also refuse to make a call by throwing an exception. This counts as a stream
 * that has ended, except for the very first call, whose failure is thrown to the caller.
 *
 * @param channel The channel to the Delivery server.
 * @param onAvailable The listener of the available shards.
 * @param onClosed Called once, when the observation is closed or ends by itself.
 * @param scheduler Runs the checks of the channel and opens the streams again. Its tasks
 *   must not wait for other work, or the checks would be late.
 */
internal class ReconnectingObservation @JvmOverloads constructor(
    private val channel: ManagedChannel,
    private val onAvailable: Consumer<ShardIndex>,
    private val onClosed: Consumer<ShardObservation>,
    private val scheduler: ScheduledExecutorService = SCHEDULER
) : ShardObservation, WithLogging {

    /**
     * The context in which all the streams are opened. Cancelling it closes the current
     * stream, and makes a stream opened later close at once.
     *
     * Derived from the root context, so that the observation outlives the gRPC call
     * during which it may be started.
     */
    private val context = Context.ROOT.withCancellation()

    private val service = ShardObservingServiceGrpc.newStub(channel)

    /**
     * The delay before opening the next stream.
     *
     * At most one stream is open at a time, so the writes never compete. They may happen on
     * different threads, though.
     */
    @Volatile
    private var delay = MIN_DELAY

    /**
     * The checks of the channel, or `null` before they are scheduled.
     */
    @Volatile
    private var channelChecks: Future<*>? = null

    /**
     * Starts the observation.
     *
     * If the channel refuses to make the call, closes the observation, and throws what
     * the channel has thrown.
     */
    fun open() {
        try {
            openStream(Notices())
        } catch (e: RuntimeException) {
            close()
            throw e
        }
        watchChannel()
    }

    /**
     * Checks every [CHANNEL_CHECK_INTERVAL] whether the channel is shut down, until
     * the observation ends.
     *
     * The channel could report the changes of its state instead. But not every channel supports
     * that, and the channel would keep a closed observation until its state changes.
     */
    private fun watchChannel() {
        val interval = CHANNEL_CHECK_INTERVAL.toMillis()
        channelChecks = scheduler.scheduleWithFixedDelay(
            ::checkChannel, interval, interval, MILLISECONDS
        )
        // The observation may have ended before the checks were scheduled.
        if (context.isCancelled) {
            stopChecks()
        }
    }

    /**
     * Ends the observation if the channel is shut down, and stops the checks once
     * the observation has ended.
     */
    private fun checkChannel() {
        if (hasEnded()) {
            stopChecks()
        }
    }

    /**
     * Cancels the checks of the channel, if they are scheduled.
     */
    private fun stopChecks() {
        channelChecks?.cancel(false)
    }

    /**
     * Tells whether the observation is closed. Closes it first if the channel is shut down.
     */
    private fun hasEnded(): Boolean {
        if (!context.isCancelled && channel.isShutdown) {
            logger.atInfo().log {
                "The channel is shut down. The available shards are no longer observed."
            }
            close()
        }
        return context.isCancelled
    }

    private fun openStream(notices: Notices) {
        context.run {
            service.observeAll(Empty.getDefaultInstance(), notices)
        }
    }

    override fun close() {
        if (context.cancel(null)) {
            stopChecks()
            onClosed.accept(this)
        }
    }

    /**
     * Opens the stream again after the [delay], unless the observation cannot go on.
     */
    private fun onStreamEnded(status: Status) {
        if (hasEnded()) {
            return
        }
        if (status.code == Status.Code.UNIMPLEMENTED) {
            logger.atError().log {
                "The Delivery server does not provide" +
                        " `${ShardObservingServiceGrpc.SERVICE_NAME}`." +
                        " The available shards are not observed."
            }
            close()
            return
        }
        val current = delay
        delay = minOf(current.multipliedBy(2), MAX_DELAY)
        logger.atInfo().log {
            "The stream of the available shards ended" +
                    " (${status.code}: ${status.details()})." +
                    " Opening it again in ${current.toMillis()} ms."
        }
        scheduler.schedule(::reopen, current.toMillis(), MILLISECONDS)
    }

    /**
     * Opens the next stream, unless the observation has ended.
     *
     * If the channel waits after a failure to connect, which may take minutes, asks it to connect
     * now. This stream still fails then, because connecting takes time, but the next one
     * finds the channel connected.
     */
    private fun reopen() {
        if (hasEnded()) {
            return
        }
        val notices = Notices()
        try {
            channel.resetConnectBackoff()
            openStream(notices)
        } catch (e: RuntimeException) {
            notices.onError(e)
        }
    }

    /**
     * Receives the notices of one stream, until the stream ends.
     */
    private inner class Notices : StreamObserver<ShardedWorkAvailable> {

        private val openedAt = System.nanoTime()

        /**
         * Whether the end of the stream is handled.
         *
         * A call that throws an exception when it is made may also report its end here.
         * Only the first of the two opens the next stream.
         */
        private val ended = AtomicBoolean()

        override fun onNext(notice: ShardedWorkAvailable) {
            delay = MIN_DELAY
            if (!context.isCancelled) {
                pass(notice.shard)
            }
        }

        override fun onError(t: Throwable) = onEnd(Status.fromThrowable(t))

        override fun onCompleted() = onEnd(Status.OK)

        private fun onEnd(status: Status) {
            if (!ended.compareAndSet(false, true)) {
                return
            }
            if (System.nanoTime() - openedAt > MAX_DELAY.toNanos()) {
                delay = MIN_DELAY
            }
            onStreamEnded(status)
        }

        /**
         * Passes the shard to the listener, and logs its failure, which must not close
         * the stream.
         *
         * Runs the listener outside the [context], so that closing the observation does not
         * cancel the gRPC calls that the listener makes.
         */
        @Suppress("TooGenericExceptionCaught") // The listener may throw anything.
        private fun pass(shard: ShardIndex) {
            try {
                Context.ROOT.run { onAvailable.accept(shard) }
            } catch (e: Exception) {
                logger.atError().withCause(e).log {
                    "The listener of the available shards failed to handle" +
                            " the shard ${shard.index} of ${shard.ofTotal}."
                }
            }
        }
    }
}

/**
 * Returns what is known about the reason of the status, for a log message.
 */
private fun Status.details(): String =
    description ?: cause?.toString() ?: "no details"

/**
 * Runs the tasks of all the observations that use no scheduler of their own.
 *
 * None of the tasks waits for other work, so a busy application cannot delay
 * the checks of the channels, as it could delay the tasks of a shared pool.
 * The thread stops when it has had nothing to do for a while.
 */
private val SCHEDULER: ScheduledExecutorService =
    ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "delivery-shard-observations").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(SCHEDULER_KEEP_ALIVE_SECONDS, SECONDS)
        allowCoreThreadTimeOut(true)
    }

/**
 * How long the thread of the [SCHEDULER] waits for a task before it stops.
 */
private const val SCHEDULER_KEEP_ALIVE_SECONDS = 10L

/**
 * The time between two checks of whether the channel is shut down.
 *
 * Short enough for an application that shuts down its channel and waits for it.
 */
private val CHANNEL_CHECK_INTERVAL: Duration = Duration.ofSeconds(1)

/**
 * The delay before the first attempt to open the stream again.
 */
private val MIN_DELAY: Duration = Duration.ofMillis(100)

/**
 * The longest delay between two attempts to open the stream.
 */
private val MAX_DELAY: Duration = Duration.ofSeconds(30)
