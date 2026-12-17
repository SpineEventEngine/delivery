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
import io.grpc.ConnectivityState
import io.grpc.Context
import io.grpc.ManagedChannel
import io.grpc.Status
import io.grpc.stub.StreamObserver
import io.spine.delivery.ShardObservingServiceGrpc
import io.spine.delivery.ShardedWorkAvailable
import io.spine.logging.WithLogging
import io.spine.server.delivery.ShardIndex
import java.time.Duration
import java.util.concurrent.CompletableFuture.delayedExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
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
 * A channel that is shut down waits for its open calls, so the stream is closed at once.
 *
 * @param channel The channel to the Delivery server.
 * @param onAvailable The listener of the available shards.
 * @param onClosed Called once, when the observation is closed or ends by itself.
 */
internal class ReconnectingObservation(
    private val channel: ManagedChannel,
    private val onAvailable: Consumer<ShardIndex>,
    private val onClosed: Consumer<ShardObservation>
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
     * Starts the observation.
     */
    fun open() {
        closeWithChannel()
        openStream()
    }

    /**
     * Closes the observation when the channel is shut down.
     *
     * The channel reports only the next change of its state, so the method passes itself
     * to the channel again after each change, until the observation is closed.
     */
    private fun closeWithChannel() {
        if (context.isCancelled) {
            return
        }
        val state = channel.getState(false)
        if (state == ConnectivityState.SHUTDOWN) {
            logger.atInfo().log {
                "The channel is shut down. The available shards are no longer observed."
            }
            close()
            return
        }
        channel.notifyWhenStateChanged(state, ::closeWithChannel)
    }

    private fun openStream() {
        context.run {
            service.observeAll(Empty.getDefaultInstance(), Notices())
        }
    }

    override fun close() {
        if (context.cancel(null)) {
            onClosed.accept(this)
        }
    }

    /**
     * Opens the stream again after the [delay], unless the observation cannot go on.
     */
    private fun onStreamEnded(status: Status) {
        if (context.isCancelled) {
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
                    " (${status.code}: ${status.description ?: "no details"})." +
                    " Opening it again in ${current.toMillis()} ms."
        }
        delayedExecutor(current.toMillis(), MILLISECONDS).execute(::reopen)
    }

    /**
     * Opens the next stream, unless the observation is closed.
     *
     * If the channel waits after a failure to connect, which may take minutes, asks it to connect
     * now. This stream still fails then, because connecting takes time, but the next one
     * finds the channel connected.
     */
    private fun reopen() {
        if (context.isCancelled) {
            return
        }
        channel.resetConnectBackoff()
        openStream()
    }

    /**
     * Receives the notices of one stream, until the stream ends.
     */
    private inner class Notices : StreamObserver<ShardedWorkAvailable> {

        private val openedAt = System.nanoTime()

        override fun onNext(notice: ShardedWorkAvailable) {
            delay = MIN_DELAY
            if (!context.isCancelled) {
                pass(notice.shard)
            }
        }

        override fun onError(t: Throwable) = onEnd(Status.fromThrowable(t))

        override fun onCompleted() = onEnd(Status.OK)

        private fun onEnd(status: Status) {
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
 * The delay before the first attempt to open the stream again.
 */
private val MIN_DELAY: Duration = Duration.ofMillis(100)

/**
 * The longest delay between two attempts to open the stream.
 */
private val MAX_DELAY: Duration = Duration.ofSeconds(30)
