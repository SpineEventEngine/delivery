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

package io.spine.delivery.server.given

import io.grpc.stub.ServerCallStreamObserver
import io.kotest.matchers.nulls.shouldBeNull
import io.spine.delivery.ShardedWorkAvailable
import io.spine.server.delivery.ShardIndex
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.fail

/**
 * The server side of a stream of available shards, recording what the server sends.
 *
 * @param failing Whether sending a notice to this subscriber fails.
 * @param ready Whether the stream is ready for data from the start.
 */
internal class NoticeObserver(
    private val failing: Boolean = false,
    ready: Boolean = true
) : ServerCallStreamObserver<ShardedWorkAvailable>() {

    /**
     * The received notices, in the order they were sent.
     */
    private val notices = LinkedBlockingQueue<Notice>()

    /**
     * Opens when the server completes the stream, or closes it with an error.
     */
    private val closed = CountDownLatch(1)

    /**
     * How many times the server closed the stream, which must be one at most.
     */
    val closures = AtomicInteger()

    /**
     * How many times the server closed the stream while sending a notice, which gRPC forbids.
     */
    val overlaps = AtomicInteger()

    /**
     * Whether the server is sending a notice now.
     */
    private val receiving = AtomicBoolean()

    /**
     * Called on the thread of the server each time it sends a notice, before the notice
     * is recorded.
     */
    @Volatile
    var beforeNotice: () -> Unit = {}

    @Volatile
    private var ready = ready

    @Volatile
    private var onCancel: Runnable? = null

    @Volatile
    private var onReady: Runnable? = null

    /**
     * The error the server closed the stream with, if any.
     */
    @Volatile
    var error: Throwable? = null
        private set

    override fun onNext(value: ShardedWorkAvailable) {
        receiving.set(true)
        try {
            check(!failing) { "The subscriber is gone." }
            beforeNotice()
            notices.add(Notice(value.shard, sentAt = System.nanoTime()))
        } finally {
            receiving.set(false)
        }
    }

    override fun onError(t: Throwable) {
        error = t
        close()
    }

    override fun onCompleted() = close()

    /**
     * Records that the stream is closed.
     */
    private fun close() {
        if (receiving.get()) {
            overlaps.incrementAndGet()
        }
        closures.incrementAndGet()
        closed.countDown()
    }

    override fun isCancelled(): Boolean = false

    override fun setOnCancelHandler(onCancelHandler: Runnable) {
        onCancel = onCancelHandler
    }

    override fun isReady(): Boolean = ready

    override fun setOnReadyHandler(onReadyHandler: Runnable) {
        onReady = onReadyHandler
    }

    override fun setCompression(compression: String) = Unit

    @Deprecated("Deprecated in gRPC")
    override fun disableAutoInboundFlowControl() = Unit

    override fun request(count: Int) = Unit

    override fun setMessageCompression(enable: Boolean) = Unit

    /**
     * Cancels the call, as a client that goes away does.
     */
    fun cancel() {
        onCancel?.run()
    }

    /**
     * Makes the stream ready for data, as a client that catches up does.
     */
    fun becomeReady() {
        ready = true
        onReady?.run()
    }

    /**
     * Returns the shard of the next notice, waiting for it.
     */
    fun next(): ShardIndex = nextNotice().shard

    /**
     * Returns the next notice, waiting for it.
     */
    fun nextNotice(): Notice =
        notices.poll(TIMEOUT.toMillis(), MILLISECONDS)
            ?: fail { "No notice arrived within $TIMEOUT." }

    /**
     * Checks that no notice arrives within the given period.
     */
    fun expectNone(period: Duration = QUIET_PERIOD) {
        notices.poll(period.toMillis(), MILLISECONDS).shouldBeNull()
    }

    /**
     * Waits until the server closes the stream.
     */
    fun awaitClosed() {
        if (!closed.await(TIMEOUT.toMillis(), MILLISECONDS)) {
            fail { "The stream was not closed within $TIMEOUT." }
        }
    }
}

/**
 * A notice that the server has sent.
 *
 * @property shard The shard of the notice.
 * @property sentAt When the server sent the notice, by [System.nanoTime]. Does not depend on
 *   when the test takes the notice.
 */
internal class Notice(val shard: ShardIndex, private val sentAt: Long) {

    /**
     * Returns the time that passed from sending the given notice to sending this one.
     */
    fun timeSince(earlier: Notice): Duration = Duration.ofNanos(sentAt - earlier.sentAt)
}

/**
 * How long a test waits for something that must happen.
 */
private val TIMEOUT: Duration = Duration.ofSeconds(10)

/**
 * How long a test waits to make sure that no notice arrives.
 */
private val QUIET_PERIOD: Duration = Duration.ofMillis(200)
