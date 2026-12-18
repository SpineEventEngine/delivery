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

import com.google.protobuf.Empty
import com.google.protobuf.util.Durations
import io.grpc.stub.ClientCallStreamObserver
import io.grpc.stub.ClientResponseObserver
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.spine.delivery.ShardObservingServiceGrpc
import io.spine.delivery.ShardedWorkAvailable
import io.spine.delivery.command.WriteMessage
import io.spine.delivery.command.pickUpShard
import io.spine.delivery.command.releaseShard
import io.spine.delivery.server.WithApp
import io.spine.delivery.server.given.NoticeObserver
import io.spine.delivery.storage.given.message
import io.spine.delivery.storage.given.session
import io.spine.delivery.storage.given.shard
import io.spine.delivery.storage.memory.InMemoryInboxStore
import io.spine.delivery.storage.memory.InMemoryShardSessionStore
import io.spine.server.delivery.ShardIndex
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("`ShardObservingService` should")
internal class ShardObservingServiceSpec : WithApp() {

    private val shard = shard(1)
    private val worker = session(shard).worker
    private val node = Node()

    @AfterEach
    fun disconnect() = node.disconnect()

    private fun connect() =
        ShardObservingServiceGrpc.newStub(serverChannel())
            .observeAll(Empty.getDefaultInstance(), node)

    private fun writeMessage() {
        val command = WriteMessage.newBuilder()
            .setMessage(message(shard))
            .buildPartial()
        syncInboxService().writeOne(command)
    }

    @Test
    fun `stream the shards to a node from connection to release`() {
        writeMessage()
        connect()
        node.next() shouldBe shard

        syncShardService().pickShard(
            pickUpShard {
                shard = this@ShardObservingServiceSpec.shard
                worker = this@ShardObservingServiceSpec.worker
            }
        )
        writeMessage()
        node.poll(Duration.ofMillis(200)).shouldBeNull()

        syncShardService().releaseSession(
            releaseShard {
                shard = this@ShardObservingServiceSpec.shard
                worker = this@ShardObservingServiceSpec.worker
            }
        )
        node.next() shouldBe shard
    }

    @Test
    fun `not hold the server that shuts down`() {
        writeMessage()
        connect()
        node.next()
        val start = System.nanoTime()

        app().shutdown()

        node.completed.get(1, SECONDS)
        // The server would wait for an open stream for five seconds.
        Duration.ofNanos(System.nanoTime() - start).toMillis() shouldBeLessThan 3_000
    }

    @Test
    fun `repeat the notice with the given interval`() {
        val interval = Duration.ofMillis(300)
        val inbox = InMemoryInboxStore()
        inbox.write(listOf(message(shard)))
        val service = ShardObservingService(
            inbox = inbox,
            sessions = InMemoryShardSessionStore(),
            processingTimeout = Durations.ZERO,
            reminderInterval = interval
        )
        service.use {
            val observer = NoticeObserver()
            it.observeAll(Empty.getDefaultInstance(), observer)

            val notices = List(3) { observer.nextNotice() }

            notices.forEach { notice -> notice.shard shouldBe shard }
            notices.zipWithNext { earlier, later ->
                val gap = later.timeSince(earlier)
                gap shouldBeGreaterThanOrEqualTo interval
                gap shouldBeLessThan interval.multipliedBy(2)
            }
        }
    }

    /**
     * The client side of the stream.
     */
    private class Node : ClientResponseObserver<Empty, ShardedWorkAvailable> {

        private val shards = LinkedBlockingQueue<ShardIndex>()

        private var call: ClientCallStreamObserver<Empty>? = null

        /**
         * Completes when the stream ends.
         */
        val completed = CompletableFuture<Unit>()

        override fun beforeStart(requestStream: ClientCallStreamObserver<Empty>) {
            call = requestStream
        }

        override fun onNext(value: ShardedWorkAvailable) {
            shards.add(value.shard)
        }

        override fun onError(t: Throwable) {
            completed.completeExceptionally(t)
        }

        override fun onCompleted() {
            completed.complete(Unit)
        }

        fun poll(time: Duration): ShardIndex? = shards.poll(time.toMillis(), MILLISECONDS)

        fun next(): ShardIndex = checkNotNull(poll(Duration.ofSeconds(10))) { "No notice." }

        fun disconnect() {
            call?.cancel("The test is over.", null)
        }
    }
}
