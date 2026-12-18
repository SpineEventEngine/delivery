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

package io.spine.delivery.server

import com.google.protobuf.Timestamp
import com.google.protobuf.util.Durations
import com.google.protobuf.util.Timestamps
import io.kotest.assertions.throwables.shouldNotThrow
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.spine.base.Time
import io.spine.delivery.rejection.ShardAlreadyPickedUp
import io.spine.delivery.server.ReleaseOutcome.HELD_BY_ANOTHER_WORKER
import io.spine.delivery.server.ReleaseOutcome.NOT_PICKED_UP
import io.spine.delivery.server.ReleaseOutcome.RELEASED
import io.spine.delivery.server.ReleaseOutcome.RENEWED
import io.spine.delivery.server.given.FlakyShardSessionStore
import io.spine.delivery.server.given.RacingShardSessionStore
import io.spine.delivery.storage.ShardSessionStore
import io.spine.delivery.storage.Stored
import io.spine.delivery.storage.given.shard
import io.spine.delivery.storage.memory.InMemoryShardSessionStore
import io.spine.server.NodeId
import io.spine.server.delivery.ShardIndex
import io.spine.server.delivery.WorkerId
import io.spine.testing.time.FrozenMadHatterParty
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("`DeliveryShardRegistry` should")
internal class DeliveryShardRegistrySpec {

    /**
     * The store of the registry, into whose writes the tests inject failures.
     */
    private val store = FlakyShardSessionStore(InMemoryShardSessionStore())

    /**
     * The registry under test, whose sessions never become stale.
     */
    private val registry = DeliveryShardRegistry(store, Durations.ZERO)
    private val first = shard(1)

    @AfterEach
    fun resetTime() {
        Time.resetProvider()
    }

    @Test
    fun `pick a shard whose write was applied before its reply was lost`() {
        store.lostReplies = 1

        registry.pickUp(first, worker("w"))

        store.read(first).shouldNotBeNull().record.worker shouldBe worker("w")
    }

    @Test
    fun `pick a shard when an earlier attempt of the same call lands late`() {
        registry.pickUp(first, worker("w"))
        registry.releaseShard(first, worker("w"))
        store.lateWrites = 1

        registry.pickUp(first, worker("w"))

        store.read(first).shouldNotBeNull().record.worker shouldBe worker("w")
    }

    @Test
    fun `let the worker that holds a shard pick it again`() {
        val start = freezeAt(Time.currentTime())
        registry.pickUp(first, worker("w"))
        val held = store.read(first).shouldNotBeNull()
        val later = freezeAt(Timestamps.add(start, Durations.fromSeconds(1)))

        registry.pickUp(first, worker("w"))

        val renewed = store.read(first).shouldNotBeNull()
        renewed.record.worker shouldBe worker("w")
        renewed.record.whenLastPicked shouldBe later
        renewed.writeId shouldNotBe held.writeId
    }

    @Test
    fun `let a retried pick of the worker that holds a shard succeed on another server`() {
        val shared = InMemoryShardSessionStore()
        val other = DeliveryShardRegistry(shared, Durations.ZERO)
        val racing = RacingShardSessionStore(shared, beforeFirstWrite = {
            other.pickUp(it, worker("w"))
        })
        val retrying = DeliveryShardRegistry(racing, Durations.ZERO)

        shouldNotThrow<ShardAlreadyPickedUp> { retrying.pickUp(first, worker("w")) }

        shared.read(first).shouldNotBeNull().record.worker shouldBe worker("w")
    }

    @Test
    fun `not move the session back in time when a pick of its worker loses a race`() {
        val start = freezeAt(Time.currentTime())
        val later = Timestamps.add(start, Durations.fromSeconds(1))
        val shared = InMemoryShardSessionStore()
        val other = DeliveryShardRegistry(shared, Durations.ZERO)
        val racing = RacingShardSessionStore(shared, beforeFirstWrite = {
            freezeAt(later)
            other.pickUp(it, worker("w"))
        })
        val stalled = DeliveryShardRegistry(racing, Durations.ZERO)

        stalled.pickUp(first, worker("w"))

        val record = shared.read(first).shouldNotBeNull().record
        record.worker shouldBe worker("w")
        record.whenLastPicked shouldBe later
    }

    @Test
    fun `not let another worker pick a shard that a worker holds`() {
        registry.pickUp(first, worker("a"))

        val rejection = shouldThrow<ShardAlreadyPickedUp> { registry.pickUp(first, worker("b")) }

        rejection.messageThrown().worker shouldBe worker("a")
        store.read(first).shouldNotBeNull().record.worker shouldBe worker("a")
    }

    @Test
    fun `release a shard that the worker holds`() {
        registry.pickUp(first, worker("w"))

        registry.releaseShard(first, worker("w")) shouldBe RELEASED

        store.read(first).shouldNotBeNull().record.hasWorker() shouldBe false
    }

    @Test
    fun `release a shard whose reply was lost`() {
        registry.pickUp(first, worker("w"))
        store.lostReplies = 1

        registry.releaseShard(first, worker("w")) shouldBe RELEASED

        store.read(first).shouldNotBeNull().record.hasWorker() shouldBe false
    }

    @Test
    fun `not release a shard that another worker holds`() {
        registry.pickUp(first, worker("a"))

        registry.releaseShard(first, worker("b")) shouldBe HELD_BY_ANOTHER_WORKER

        store.read(first).shouldNotBeNull().record.worker shouldBe worker("a")
    }

    @Test
    fun `not let a worker with a stale session release the shard that another worker picked`() {
        val timeout = Durations.fromSeconds(1)
        val expiring = DeliveryShardRegistry(store, timeout)
        val start = freezeAt(Time.currentTime())
        expiring.pickUp(first, worker("a"))
        freezeAt(Timestamps.add(start, Durations.add(timeout, timeout)))
        expiring.pickUp(first, worker("b"))

        expiring.releaseShard(first, worker("a")) shouldBe HELD_BY_ANOTHER_WORKER

        store.read(first).shouldNotBeNull().record.worker shouldBe worker("b")
        shouldThrow<ShardAlreadyPickedUp> { expiring.pickUp(first, worker("c")) }
    }

    @Test
    fun `not release a shard that another worker picks while the release is in progress`() {
        val shared = InMemoryShardSessionStore()
        val other = DeliveryShardRegistry(shared, Durations.ZERO)
        other.pickUp(first, worker("a"))
        val racing = RacingShardSessionStore(shared, beforeFirstWrite = {
            other.releaseShard(it, worker("a"))
            other.pickUp(it, worker("b"))
        })
        val releasing = DeliveryShardRegistry(racing, Durations.ZERO)

        releasing.releaseShard(first, worker("a")) shouldBe HELD_BY_ANOTHER_WORKER

        shared.read(first).shouldNotBeNull().record.worker shouldBe worker("b")
    }

    @Test
    fun `not end a session that the same worker renewed while the release is in progress`() {
        val shared = InMemoryShardSessionStore()
        val other = DeliveryShardRegistry(shared, Durations.ZERO)
        other.pickUp(first, worker("w"))
        lateinit var renewed: Stored
        val racing = RacingShardSessionStore(shared, beforeFirstWrite = {
            other.pickUp(it, worker("w"))
            renewed = shared.read(it).shouldNotBeNull()
        })
        val releasing = DeliveryShardRegistry(racing, Durations.ZERO)

        releasing.releaseShard(first, worker("w")) shouldBe RENEWED

        val current = shared.read(first).shouldNotBeNull()
        current.record.worker shouldBe worker("w")
        current.writeId shouldBe renewed.writeId
    }

    @Test
    fun `keep a session renewed at the same instant while its release is in progress`() {
        val now = freezeAt(Time.currentTime())
        val shared = InMemoryShardSessionStore()
        val other = DeliveryShardRegistry(shared, Durations.ZERO)
        other.pickUp(first, worker("w"))
        val found = shared.read(first).shouldNotBeNull()
        val racing = RacingShardSessionStore(shared, beforeFirstWrite = {
            other.pickUp(it, worker("w"))
        })
        val releasing = DeliveryShardRegistry(racing, Durations.ZERO)

        releasing.releaseShard(first, worker("w")) shouldBe RENEWED

        val current = shared.read(first).shouldNotBeNull()
        current.record.worker shouldBe worker("w")
        current.record.whenLastPicked shouldBe now
        current.writeId shouldNotBe found.writeId
    }

    @Test
    fun `not write when releasing a shard that no worker holds`() {
        val neverPicked = shard(2)
        registry.pickUp(first, worker("w"))
        registry.releaseShard(first, worker("w"))
        val writes = store.writes

        registry.releaseShard(first, worker("w")) shouldBe NOT_PICKED_UP
        registry.releaseShard(neverPicked, worker("w")) shouldBe NOT_PICKED_UP

        store.writes shouldBe writes
    }

    @Test
    fun `complete a session by releasing its shard`() {
        val session = registry.pickUp(first, worker("w"))

        session.complete()

        store.read(first).shouldNotBeNull().record.hasWorker() shouldBe false
    }

    @Test
    fun `not release the shard of another worker when completing a session`() {
        val session = registry.pickUp(first, worker("a"))
        registry.releaseShard(first, worker("a"))
        registry.pickUp(first, worker("b"))

        session.complete()

        store.read(first).shouldNotBeNull().record.worker shouldBe worker("b")
    }

    @Test
    fun `not report an inactive session released by a write whose reply was lost`() {
        registry.pickUp(first, worker("w"))
        store.lostReplies = 1

        val released = registry.releaseInactiveSessions(Durations.ZERO)

        released.shouldBeEmpty()
        store.read(first).shouldNotBeNull().record.hasWorker() shouldBe false
    }

    @Test
    fun `fail when the record keeps changing`() {
        store.alwaysConflicting = true

        shouldThrow<IllegalStateException> { registry.pickUp(first, worker("w")) }
        store.writes shouldBe DeliveryShardRegistry.MAX_ATTEMPTS
    }

    @Test
    fun `fail when the read after a failed write fails too`() {
        store.lostReplies = 1
        val failingAfterWrite = object : ShardSessionStore by store {
            private var reads = 0
            override fun read(shard: ShardIndex): Stored? =
                if (reads++ == 0) store.read(shard) else error("The read failed.")
        }
        val failing = DeliveryShardRegistry(failingAfterWrite, Durations.ZERO)

        shouldThrow<IllegalStateException> { failing.pickUp(first, worker("w")) }
    }

    @Test
    fun `let exactly one of concurrent picks win`() {
        val registry = DeliveryShardRegistry(InMemoryShardSessionStore(), Durations.ZERO)
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results = (1..threads).map { i ->
                pool.submit(Callable {
                    start.await()
                    try {
                        registry.pickUp(first, worker("w$i"))
                        true
                    } catch (_: ShardAlreadyPickedUp) {
                        false
                    }
                })
            }
            start.countDown()
            results.count { it.get(10, SECONDS) } shouldBe 1
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `report each released session to exactly one of concurrent calls`() {
        val store = InMemoryShardSessionStore()
        val registry = DeliveryShardRegistry(store, Durations.ZERO)
        val shards = (0 until 50).map { shard(it) }
        shards.forEach { registry.pickUp(it, worker("w${it.index}")) }
        val threads = 4
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results = (1..threads).map {
                pool.submit(Callable {
                    start.await()
                    registry.releaseInactiveSessions(Durations.ZERO)
                })
            }
            start.countDown()
            val released = results.flatMap { it.get(10, SECONDS) }
            released shouldHaveSize shards.size
            released.map { it.index }.toSet() shouldBe shards.toSet()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `tell that a shard without a worker is free now`() {
        val now = Time.currentTime()
        registry.pickUp(first, worker("w"))
        registry.releaseShard(first, worker("w"))
        val released = store.read(first).shouldNotBeNull().record

        registry.timeUntilFree(null, now).get() shouldBe Durations.ZERO
        registry.timeUntilFree(released, now).get() shouldBe Durations.ZERO
    }

    @Test
    fun `tell that only a release frees a shard when sessions do not expire`() {
        registry.pickUp(first, worker("w"))
        val held = store.read(first).shouldNotBeNull().record

        registry.timeUntilFree(held, Time.currentTime()).isPresent shouldBe false
    }

    @Test
    fun `tell the time after which another worker can pick up the shard`() {
        val expiring = DeliveryShardRegistry(store, Durations.fromSeconds(10))
        val start = freezeAt(Time.currentTime())
        expiring.pickUp(first, worker("w"))
        val held = store.read(first).shouldNotBeNull().record
        val later = Timestamps.add(start, Durations.fromSeconds(4))

        val wait = expiring.timeUntilFree(held, later).get()

        wait shouldBe Durations.add(Durations.fromSeconds(6), Durations.fromNanos(1))
        val freeAt = freezeAt(Timestamps.add(later, wait))
        expiring.timeUntilFree(held, freeAt).get() shouldBe Durations.ZERO
        expiring.pickUp(first, worker("another"))
        store.read(first).shouldNotBeNull().record.worker shouldBe worker("another")
    }

    /**
     * Freezes the current time at the given moment until the end of the test, and returns
     * the moment.
     */
    private fun freezeAt(moment: Timestamp): Timestamp {
        Time.setProvider(FrozenMadHatterParty(moment))
        return moment
    }

    /**
     * Creates the ID of a worker with the given name.
     */
    private fun worker(name: String): WorkerId =
        WorkerId.newBuilder()
            .setNodeId(NodeId.newBuilder().setValue("node"))
            .setValue(name)
            .build()
}
