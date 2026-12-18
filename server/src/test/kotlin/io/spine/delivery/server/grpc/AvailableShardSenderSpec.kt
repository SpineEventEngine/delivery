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

import com.google.protobuf.util.Durations
import com.google.protobuf.util.Timestamps
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.spine.base.Time.currentTime
import io.spine.delivery.server.DeliveryShardRegistry
import io.spine.delivery.server.given.NoticeObserver
import io.spine.delivery.server.given.ObservedInboxStore
import io.spine.delivery.storage.given.message
import io.spine.delivery.storage.given.session
import io.spine.delivery.storage.given.shard
import io.spine.delivery.storage.given.withStatus
import io.spine.delivery.storage.memory.InMemoryInboxStore
import io.spine.delivery.storage.memory.InMemoryShardSessionStore
import io.spine.server.delivery.InboxMessage
import io.spine.server.delivery.InboxMessageStatus.DELIVERED
import io.spine.server.delivery.ShardIndex
import io.spine.server.delivery.WorkerId
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.uuid.Uuid
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * An interval of the reminders that no test lives long enough to see.
 */
private val NO_REMINDERS: Duration = Duration.ofHours(1)

@DisplayName("`AvailableShardSender` should")
internal class AvailableShardSenderSpec {

    private val inbox = ObservedInboxStore(InMemoryInboxStore())
    private val sessions = InMemoryShardSessionStore()
    private val registry = DeliveryShardRegistry(sessions, Durations.ZERO)

    /**
     * The senders created by a test, closed after it.
     */
    private val senders = ArrayList<AvailableShardSender>()

    private val first = shard(1)
    private val second = shard(2)
    private val third = shard(3)

    private val east: WorkerId = session(first, "east").worker
    private val west: WorkerId = session(first, "west").worker

    @AfterEach
    fun closeSenders() {
        senders.forEach { it.close() }
    }

    /**
     * Creates a sender that sends a notice for each change at once, unless told otherwise.
     */
    private fun sender(
        timeoutSeconds: Long = 0,
        reminders: Duration = NO_REMINDERS,
        throttling: Duration = Duration.ZERO
    ): AvailableShardSender =
        AvailableShardSender(
            inbox, sessions, Durations.fromSeconds(timeoutSeconds), reminders, throttling
        ).also { senders.add(it) }

    private fun AvailableShardSender.subscribed(
        observer: NoticeObserver = NoticeObserver()
    ): NoticeObserver {
        subscribe(observer)
        return observer
    }

    /**
     * Subscribes, and waits until the shards available at that time are read.
     *
     * The notice of the [sentinel] shard shows that they are. The sender must have no other
     * subscribers: with them, the write of the sentinel may result in one more notice.
     */
    private fun AvailableShardSender.following(sentinel: ShardIndex = third): NoticeObserver {
        val message = write(sentinel)
        val observer = subscribed()
        observer.next() shouldBe sentinel
        inbox.delete(listOf(message.id))
        return observer
    }

    private fun write(shard: ShardIndex): InboxMessage =
        message(shard).also { inbox.write(listOf(it)) }

    @Nested
    @DisplayName("notify a new subscriber")
    inner class NewSubscriber {

        @Test
        fun `of every available shard`() {
            write(first)
            write(second)

            val observer = sender().subscribed()

            listOf(observer.next(), observer.next())
                .shouldContainExactlyInAnyOrder(first, second)
            observer.expectNone()
        }

        @Test
        fun `of nothing when there is no work`() {
            inbox.write(listOf(message(first, status = DELIVERED)))

            val observer = sender().subscribed()

            observer.expectNone()
            observer.error.shouldBeNull()
        }

        @Test
        fun `leaving out the shards that a worker holds`() {
            write(first)
            write(second)
            registry.pickUp(first, east)

            val observer = sender().subscribed()

            observer.next() shouldBe second
            observer.expectNone()
        }

        @Test
        fun `leaving out a shard whose index is not set`() {
            write(ShardIndex.getDefaultInstance())
            write(first)

            val observer = sender().subscribed()

            observer.next() shouldBe first
            observer.expectNone()
        }

        @Test
        fun `without notifying the others again`() {
            write(first)
            val sender = sender()
            val earlier = sender.subscribed()
            earlier.next() shouldBe first

            sender.subscribed().next() shouldBe first

            earlier.expectNone()
        }

        @Test
        fun `once the stores can be read`() {
            write(first)
            inbox.failingAllReads.set(2)

            sender().subscribed().next() shouldBe first
        }
    }

    @Nested
    @DisplayName("when a shard changes, notify")
    inner class Change {

        @Test
        fun `every subscriber of a message written to a free shard`() {
            write(second)
            val sender = sender()
            val one = sender.subscribed()
            val another = sender.subscribed()
            // After these notices, both have received the shards available at the start.
            one.next() shouldBe second
            another.next() shouldBe second

            write(first)

            one.next() shouldBe first
            another.next() shouldBe first
        }

        @Test
        fun `nobody of a message written to a held shard`() {
            registry.pickUp(first, east)
            val observer = sender().following()

            write(first)

            observer.expectNone()
        }

        @Test
        fun `of a message left in the shard when the worker releases it`() {
            write(first)
            registry.pickUp(first, east)
            val observer = sender().following()

            registry.releaseShard(first, east)

            observer.next() shouldBe first
        }

        @Test
        fun `of a message left in the shard when its expired session is released`() {
            write(first)
            registry.pickUp(first, east)
            val observer = sender().following()

            registry.releaseInactiveSessions(Durations.ZERO)

            observer.next() shouldBe first
        }

        @Test
        fun `nobody when the worker releases a shard without work`() {
            val message = write(first)
            registry.pickUp(first, east)
            val observer = sender().following()

            inbox.write(listOf(message.withStatus(DELIVERED)))
            registry.releaseShard(first, east)

            observer.expectNone()
        }

        @Test
        fun `once of the changes made within the throttling interval`() {
            val observer = sender(throttling = Duration.ofMillis(500)).following()

            write(first)
            observer.next() shouldBe first // The first change is sent at once.
            repeat(19) { write(first) }

            observer.next() shouldBe first // The others are sent together.
            observer.expectNone(Duration.ofMillis(700))
        }

        @Test
        fun `with the throttling interval between the notices even if a read is slow`() {
            val interval = Duration.ofMillis(500)
            val observer = sender(throttling = interval).following()
            observer.expectNone()
            inbox.beforeShardRead = {
                inbox.beforeShardRead = {}
                write(first) // The shard changes again during the read.
                Thread.sleep(interval.toMillis() * 3 / 2)
            }

            write(first)
            val one = observer.nextNotice()
            val another = observer.nextNotice()

            one.shard shouldBe first
            another.shard shouldBe first
            another.timeSince(one) shouldBeGreaterThanOrEqualTo interval
            observer.expectNone(interval.multipliedBy(2))
        }

        @Test
        fun `once the stores can be read`() {
            val observer = sender().following()
            observer.expectNone()
            inbox.failingShardReads.set(2)

            write(first)

            observer.next() shouldBe first
        }

        @Test
        fun `reading again only after a delay from a failure that took long`() {
            // The first retry waits for the throttling interval, which is longer than
            // the shortest delay.
            val retryDelay = Duration.ofMillis(200)
            val observer = sender(throttling = retryDelay).following()
            observer.expectNone()
            val failing = CountDownLatch(1)
            val failedAt = AtomicLong()
            val nextReadAt = LinkedBlockingQueue<Long>()
            inbox.beforeShardRead = {
                if (failing.count > 0) {
                    failing.countDown()
                    Thread.sleep(retryDelay.toMillis() + 100)
                    failedAt.set(System.nanoTime())
                } else {
                    nextReadAt.add(System.nanoTime())
                }
            }
            inbox.failingShardReads.set(1)
            write(first)
            failing.await(10, SECONDS) shouldBe true

            write(second) // Its read waits for the failing one to end.

            setOf(observer.next(), observer.next()) shouldBe setOf(first, second)
            val nextRead = nextReadAt.poll(10, SECONDS).shouldNotBeNull()
            Duration.ofNanos(nextRead - failedAt.get()) shouldBeGreaterThanOrEqualTo retryDelay
        }

        @Test
        fun `of the changes that the store could have missed`() {
            val observer = sender().following()
            inbox.muted = true
            write(first)
            observer.expectNone()

            inbox.reportMissedChanges()

            observer.next() shouldBe first
        }
    }

    @Nested
    @DisplayName("repeat the notice")
    inner class Reminder {

        private val interval = Duration.ofMillis(600)

        @Test
        fun `while nobody picks up the shard`() {
            write(first)
            val observer = sender(reminders = interval).subscribed()

            val notices = List(3) { observer.nextNotice() }

            notices.forEach { it.shard shouldBe first }
            notices.zipWithNext { earlier, later ->
                later.timeSince(earlier) shouldBeGreaterThanOrEqualTo interval
            }
        }

        @Test
        fun `at the same time even if the shard changes`() {
            write(first)
            val observer = sender(reminders = interval).subscribed()
            val initial = observer.nextNotice()
            initial.shard shouldBe first
            Thread.sleep(interval.toMillis() / 2)

            write(first)
            observer.next() shouldBe first // For the change.
            val reminder = observer.nextNotice()

            reminder.shard shouldBe first
            reminder.timeSince(initial) shouldBeLessThan interval.multipliedBy(3).dividedBy(2)
        }

        @Test
        fun `until a worker picks up the shard`() {
            write(first)
            val observer = sender(reminders = interval).subscribed()
            observer.next() shouldBe first

            registry.pickUp(first, east)

            observer.expectNone(interval.multipliedBy(2))
        }

        @Test
        fun `until the last message to deliver is removed`() {
            val message = write(first)
            val observer = sender(reminders = interval).subscribed()
            observer.next() shouldBe first

            inbox.delete(listOf(message.id))

            observer.expectNone(interval.multipliedBy(2))
        }

        @Test
        fun `only while there are subscribers`() {
            write(first)
            val observer = sender(reminders = interval).subscribed()
            observer.next() shouldBe first

            observer.cancel()
            val reads = inbox.shardReads.get()
            Thread.sleep(interval.toMillis() * 2)

            inbox.shardReads.get() shouldBe reads
        }
    }

    @Nested
    @DisplayName("when sessions expire, notify")
    inner class Expiry {

        private val timeout = 2L
        private val expiring = DeliveryShardRegistry(sessions, Durations.fromSeconds(timeout))

        /**
         * Picks up the shard as if it happened the given time ago.
         */
        private fun pickedUp(shard: ShardIndex, millisAgo: Long) {
            val record = session(shard).toBuilder()
                .setWhenLastPicked(
                    Timestamps.subtract(currentTime(), Durations.fromMillis(millisAgo))
                )
                .build()
            sessions.compareAndSet(shard, sessions.read(shard), record, Uuid.random())
        }

        @Test
        fun `a new subscriber of a shard with an expired session`() {
            write(first)
            pickedUp(first, millisAgo = 5_000)

            sender(timeoutSeconds = timeout).subscribed().next() shouldBe first
        }

        @Test
        fun `at the moment when the session of a shard with work expires`() {
            write(first)
            pickedUp(first, millisAgo = 1_000)
            val observer = sender(timeoutSeconds = timeout).subscribed()
            observer.expectNone()

            observer.next() shouldBe first

            expiring.pickUp(first, west).shouldNotBeNull()
        }

        @Test
        fun `at that moment even if the shard has just been read`() {
            val throttling = Duration.ofSeconds(5)
            pickedUp(first, millisAgo = 1_000)
            val observer = sender(timeoutSeconds = timeout, throttling = throttling).subscribed()
            observer.expectNone()

            write(first) // The read of this change starts the throttling interval.
            val start = System.nanoTime()
            observer.next() shouldBe first

            Duration.ofNanos(System.nanoTime() - start) shouldBeLessThan Duration.ofSeconds(3)
        }

        @Test
        fun `nobody while the worker renews its session`() {
            write(first)
            pickedUp(first, millisAgo = 1_000)
            val observer = sender(timeoutSeconds = timeout).subscribed()
            observer.expectNone()

            pickedUp(first, millisAgo = 0)

            observer.expectNone(Duration.ofMillis(1_500))
        }

        @Test
        fun `every subscriber even if a new one connects at that moment`() {
            write(first)
            pickedUp(first, millisAgo = 1_000)
            val sender = sender(timeoutSeconds = timeout)
            val observer = sender.subscribed()
            observer.expectNone()
            // The session expires while the shards are read for the new subscriber.
            inbox.beforeAllRead = { Thread.sleep(1_500) }

            val another = sender.subscribed()

            another.next() shouldBe first
            observer.next() shouldBe first
        }
    }

    @Nested
    @DisplayName("handle a subscriber")
    inner class Subscribers {

        @Test
        fun `that is slow, keeping one notice per shard`() {
            val sender = sender()
            val fast = sender.following()
            val slow = sender.subscribed(NoticeObserver(ready = false))
            repeat(3) {
                write(first)
                fast.next() shouldBe first
            }
            write(second)
            fast.next() shouldBe second
            slow.expectNone()

            slow.becomeReady()

            slow.next() shouldBe first
            slow.next() shouldBe second
            slow.expectNone()
        }

        @Test
        fun `that is slow, dropping the notices of the shards no longer available`() {
            write(first)
            write(second)
            val slow = sender().subscribed(NoticeObserver(ready = false))
            slow.expectNone()

            registry.pickUp(first, east)
            slow.expectNone()
            slow.becomeReady()

            slow.next() shouldBe second
            slow.expectNone()
        }

        @Test
        fun `that is slow, with the throttling interval after a notice that waited`() {
            val interval = Duration.ofMillis(600)
            write(first)
            val slow = sender(throttling = interval)
                .subscribed(NoticeObserver(ready = false))
            write(second)
            slow.expectNone()
            write(second) // Waits for the interval that started with the previous write.
            slow.becomeReady()
            val delayed = listOf(slow.nextNotice(), slow.nextNotice())
            delayed.map { it.shard }.shouldContainExactlyInAnyOrder(first, second)

            val next = slow.nextNotice()

            next.shard shouldBe second
            next.timeSince(delayed.first { it.shard == second })
                .shouldBeGreaterThanOrEqualTo(interval)
            slow.expectNone()
        }

        @Test
        fun `that fails, closing its stream and serving the others`() {
            val sender = sender()
            val healthy = sender.following()
            val failing = sender.subscribed(NoticeObserver(failing = true))

            write(first)

            healthy.next() shouldBe first
            failing.awaitClosed()
            failing.error.shouldNotBeNull()
            write(second)
            healthy.next() shouldBe second
            failing.closures.get() shouldBe 1
        }

        @Test
        fun `that cancels its call, sending it nothing more`() {
            val sender = sender()
            val observer = sender.following()

            observer.cancel()
            write(first)

            observer.expectNone()
        }

        @Test
        fun `by completing its stream once when closed`() {
            val sender = sender()
            val observer = sender.following()

            sender.close()
            sender.close()

            observer.awaitClosed()
            observer.error.shouldBeNull()
            observer.closures.get() shouldBe 1
        }

        @Test
        fun `by completing its stream after the notice being sent, if the thread does not stop`() {
            val sender = sender()
            val observer = sender.following()
            observer.expectNone()
            val sending = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            observer.beforeNotice = {
                sending.countDown()
                proceed.awaitIgnoringInterrupts()
            }
            write(first)
            sending.await(10, SECONDS) shouldBe true

            // An interrupted thread does not wait for the sending thread to stop.
            val closing = thread {
                Thread.currentThread().interrupt()
                sender.close()
            }
            closing.join(500)
            proceed.countDown()

            closing.join(10_000)
            observer.awaitClosed()
            observer.overlaps.get() shouldBe 0
            observer.closures.get() shouldBe 1
        }

        @Test
        fun `by rejecting it after being closed`() {
            val sender = sender()
            sender.close()

            val observer = sender.subscribed()

            observer.awaitClosed()
            observer.error.shouldBeInstanceOf<StatusRuntimeException>()
                .status.code shouldBe Status.Code.UNAVAILABLE
        }
    }

    @Test
    fun `read nothing without subscribers`() {
        sender()

        write(first)
        registry.pickUp(first, east)
        Thread.sleep(100)

        inbox.shardReads.get() shouldBe 0
        inbox.allReads.get() shouldBe 0
    }

    @Test
    fun `stop reading the failing stores once the last subscriber leaves`() {
        val observer = sender().following()
        observer.expectNone()
        val shardReadsBefore = inbox.shardReads.get()
        val allReadsBefore = inbox.allReads.get()
        inbox.failingShardReads.set(Int.MAX_VALUE)
        inbox.failingAllReads.set(Int.MAX_VALUE)
        write(first)
        inbox.reportMissedChanges()
        // Each read fails, and is repeated at least once.
        inbox.shardReads.awaitAtLeast(shardReadsBefore + 2)
        inbox.allReads.awaitAtLeast(allReadsBefore + 2)

        observer.cancel()
        Thread.sleep(100) // Lets a read that is already in progress end.
        val shardReads = inbox.shardReads.get()
        val allReads = inbox.allReads.get()
        Thread.sleep(2_500) // Longer than two of the longest delays between the retries.

        inbox.shardReads.get() shouldBe shardReads
        inbox.allReads.get() shouldBe allReads
    }

    private fun AtomicInteger.awaitAtLeast(count: Int) {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (get() < count && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        get() shouldBeGreaterThanOrEqual count
    }

    /**
     * Waits until the latch opens, ignoring the interrupts, as a stream that does not support
     * them would.
     */
    private fun CountDownLatch.awaitIgnoringInterrupts() {
        var interrupted = false
        while (count > 0) {
            try {
                await()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
    }

    @Test
    fun `reject an interval of the reminders that is not positive`() {
        shouldThrow<IllegalArgumentException> { sender(reminders = Duration.ZERO) }
    }
}
