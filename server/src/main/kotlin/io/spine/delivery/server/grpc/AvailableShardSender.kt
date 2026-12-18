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

import com.google.protobuf.Duration as ProtoDuration
import com.google.protobuf.util.Durations
import io.grpc.Status
import io.grpc.stub.ServerCallStreamObserver
import io.spine.base.Time.currentTime
import io.spine.delivery.ShardedWorkAvailable
import io.spine.delivery.server.DeliveryShardRegistry
import io.spine.delivery.shardedWorkAvailable
import io.spine.delivery.storage.InboxStore
import io.spine.delivery.storage.ShardSessionStore
import io.spine.delivery.storage.tag
import io.spine.logging.WithLogging
import io.spine.server.delivery.ShardIndex
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import kotlin.jvm.optionals.getOrNull

/**
 * Tells its subscribers which shards have work that nobody has picked up.
 *
 * A subscriber is the response stream of a gRPC call, passed to [subscribe]. It receives
 * notices, each of which carries the index of one available shard.
 *
 * A shard is available if it holds a message in the `TO_DELIVER` status, and a worker that
 * does not hold the shard could pick it up now. This is so if no worker holds the shard,
 * or if its session has exceeded the processing timeout.
 *
 * A notice reserves nothing: by the time a subscriber asks for the shard, the shard may be
 * taken by another worker, or have no more messages to deliver.
 *
 * ## When the notices are sent
 *
 *  - A new subscriber receives a notice for each shard available at that time.
 *  - When a shard changes, and is available after that, every subscriber receives a notice.
 *    A change is a write or a removal of messages, a pick-up, or a release. The changes made
 *    within a short interval result in one notice.
 *  - While a shard stays available, the notice is repeated with the interval of the reminders.
 *    A notice sent for a change in the meantime does not postpone the next reminder.
 *  - When the session of a shard exceeds the processing timeout, and the shard has messages
 *    to deliver, every subscriber receives a notice. Such a session makes no change that
 *    the stores could report.
 *
 * A [ShardChangeFeed] reports the changes, whichever Delivery server sharing the stores made
 * them, and recovers those that a store could have missed.
 *
 * ## Slow subscribers
 *
 * While the stream of a subscriber is not ready for more data, the shards to notify about are
 * kept in a set, so however slow the subscriber is, each shard waits only once. A shard that
 * is no longer available leaves the set. The throttling interval starts when a notice is sent
 * to the subscriber, so a notice that had to wait does not bring the next one closer.
 *
 * A shard whose index is not set, which only a defective client can write, is never sent,
 * because a notice must carry the index of its shard.
 *
 * While there are no subscribers, the sender ignores all changes, and sets no timers.
 *
 * @param inbox The store of the inbox messages.
 * @param sessions The store of the shard session records.
 * @param processingTimeout How long a worker may hold a shard before another one may pick
 *   it up. Zero means that there is no limit.
 * @param reminderInterval The time after which a notice is repeated.
 * @param throttlingInterval The shortest time between two notices of one shard to
 *   one subscriber.
 */
internal class AvailableShardSender(
    private val inbox: InboxStore,
    private val sessions: ShardSessionStore,
    processingTimeout: ProtoDuration,
    reminderInterval: Duration,
    throttlingInterval: Duration = THROTTLING_INTERVAL
) : AutoCloseable, WithLogging {

    /**
     * Tells when a shard can be picked up.
     */
    private val registry = DeliveryShardRegistry(sessions, processingTimeout)

    /**
     * The time after which a notice is repeated, in nanoseconds.
     */
    private val reminderNanos = reminderInterval.toNanos()

    /**
     * The shortest time between two notices of one shard to one subscriber, in nanoseconds.
     */
    private val throttlingNanos = throttlingInterval.toNanos()

    init {
        require(reminderNanos > 0) {
            "The interval of the reminders must be positive, but was `$reminderInterval`."
        }
    }

    /**
     * The subscribers whose streams are open.
     *
     * Whoever removes a subscriber from the set closes its stream, so it is closed once.
     */
    private val subscribers: MutableSet<Subscriber> = ConcurrentHashMap.newKeySet()

    /**
     * The scheduled checks of the shards that may need a notice without being changed.
     *
     * Accessed on the feed thread only.
     */
    private val rechecks = HashMap<ShardIndex, Recheck>()

    /**
     * Whether the sender is closed, after which it accepts no subscribers.
     */
    @Volatile
    private var closed = false

    /**
     * Follows the changes of the shards, and runs all the reading and sending on its thread.
     *
     * Declared after all the other properties, as the feed may ask about the subscribers at once.
     */
    private val feed = ShardChangeFeed(
        threadName = THREAD_NAME,
        inbox = inbox,
        sessions = sessions,
        interval = throttlingInterval,
        reader = Reader()
    )

    /**
     * Adds a subscriber, and arranges for sending it the notices for the shards that are
     * available now.
     *
     * The subscriber is added before the shards are read, so a shard that becomes available
     * in between is not missed. The subscriber may receive two notices for it.
     *
     * The subscriber is removed when its call is cancelled. If the sender is closed, the call
     * ends with the `UNAVAILABLE` status.
     *
     * Must be called while the gRPC method that opened the stream is being served.
     *
     * @param observer The response stream of the subscription call.
     */
    fun subscribe(observer: ServerCallStreamObserver<ShardedWorkAvailable>) {
        val subscriber = Subscriber(observer)
        observer.setOnCancelHandler { remove(subscriber) }
        observer.setOnReadyHandler { feed.schedule { subscriber.sendWaiting() } }
        subscribers.add(subscriber)
        if (closed) {
            if (remove(subscriber)) {
                observer.onError(
                    Status.UNAVAILABLE
                        .withDescription("The server is shutting down.")
                        .asRuntimeException()
                )
            }
            return
        }
        feed.read("the available shards for a new subscriber") {
            val present = subscriber in subscribers
            if (present) {
                notifyOfAvailable(inbox.shardsToDeliver(), listOf(subscriber))
            }
            present
        }
    }

    /**
     * Stops following the changes, and completes the streams of the subscribers.
     *
     * Closing the sender again does nothing.
     */
    override fun close() {
        closed = true
        try {
            feed.close()
        } finally {
            subscribers.forEach {
                if (remove(it)) {
                    it.complete()
                }
            }
        }
    }

    /**
     * Removes the subscriber. Once there are no subscribers left, cancels the scheduled checks.
     *
     * @return `true` if this call removed the subscriber.
     */
    private fun remove(subscriber: Subscriber): Boolean {
        val removed = subscribers.remove(subscriber)
        if (removed && subscribers.isEmpty()) {
            feed.schedule {
                // Another subscriber may have come in the meantime.
                if (subscribers.isEmpty()) {
                    rechecks.values.forEach { it.cancel() }
                    rechecks.clear()
                }
            }
        }
        return removed
    }

    /**
     * Finds out which of the shards are available, notifies the given subscribers of them,
     * and schedules the next checks.
     *
     * If the session of a shard has expired since the last check, notifies all the subscribers
     * of the shard, because the check scheduled for that moment does not run after this one.
     *
     * Each subscriber is sent its notices once all the shards are checked, so a subscriber
     * that is not ready for them costs no more than the others. The reminders are scheduled
     * after the notices are sent, so a reminder never comes earlier than its interval.
     *
     * @param pending The shards that have messages to deliver.
     * @param receivers The subscribers to notify.
     */
    private fun notifyOfAvailable(
        pending: Set<ShardIndex>,
        receivers: Collection<Subscriber>
    ) {
        val records = sessions.read(pending)
        val now = currentTime()
        val readAt = System.nanoTime()
        val available = ArrayList<ShardIndex>()
        val notified = HashSet<Subscriber>()
        for (shard in pending) {
            if (shard == UNSET_INDEX) {
                continue
            }
            val wait = registry.timeUntilFree(records[shard]?.record, now).getOrNull()
            if (wait == Durations.ZERO) {
                val justExpired = rechecks[shard]?.isReminder == false
                val shardReceivers = if (justExpired) subscribers.toList() else receivers
                shardReceivers.forEach { it.offer(shard) }
                notified.addAll(shardReceivers)
                available.add(shard)
            } else {
                withdraw(shard)
                if (wait != null) {
                    val expiresAt = readAt + Durations.toNanos(wait)
                    scheduleRecheck(shard, expiresAt, isReminder = false)
                }
            }
        }
        notified.forEach { it.sendWaiting() }
        available.forEach(::scheduleReminder)
    }

    /**
     * Cancels the next check of a shard that is not available, and the notices of it that
     * are not sent yet.
     */
    private fun withdraw(shard: ShardIndex) {
        rechecks.remove(shard)?.cancel()
        subscribers.forEach { it.withdraw(shard) }
    }

    /**
     * Schedules a reminder of the available shard, unless one is already scheduled.
     */
    private fun scheduleReminder(shard: ShardIndex) {
        if (rechecks[shard]?.isReminder != true) {
            scheduleRecheck(shard, System.nanoTime() + reminderNanos, isReminder = true)
        }
    }

    /**
     * Schedules a check of the shard at the given time, instead of the one scheduled before.
     *
     * The shard is read together with the changed ones, and read again if the read fails.
     * The read does not wait for the throttling interval, so a change made just before
     * a session expires does not delay the notice. [Subscriber] still throttles the notices.
     *
     * @param shard The shard to check.
     * @param atNanos When to check the shard, by [System.nanoTime]. The time is fixed
     *   beforehand, so the work done before the check is scheduled does not delay it.
     * @param isReminder Whether the check repeats the notice of an available shard.
     */
    private fun scheduleRecheck(shard: ShardIndex, atNanos: Long, isReminder: Boolean) {
        rechecks.remove(shard)?.cancel()
        val delayNanos = maxOf(atNanos - System.nanoTime(), 0L)
        val task = feed.schedule(delayNanos) {
            rechecks.remove(shard)
            feed.readNow(shard)
        }
        rechecks[shard] = Recheck(isReminder, task)
    }

    /**
     * Reads the changed shards while there are subscribers, and notifies them of those that
     * are available.
     */
    private inner class Reader : ShardChangeReader {

        override val interested: Boolean
            get() = subscribers.isNotEmpty()

        override fun readChanged(shards: List<ShardIndex>) {
            val pending = inbox.shardsToDeliver(shards)
            notifyOfAvailable(pending, subscribers)
            shards.filterNot { it in pending }
                .forEach(::withdraw)
        }

        /**
         * Returns the shards that have messages to deliver, and those that had them when they
         * were last read.
         */
        override fun readKnownShards(): Collection<ShardIndex> =
            inbox.shardsToDeliver() + rechecks.keys
    }

    /**
     * A subscriber to the notices.
     *
     * Accessed on the feed thread only, except for [complete]. The calls of the stream are
     * synchronized on the subscriber, because gRPC requires that they never overlap.
     *
     * @property observer The response stream of the subscription call.
     */
    private inner class Subscriber(
        private val observer: ServerCallStreamObserver<ShardedWorkAvailable>
    ) {

        /**
         * The shards to notify about once the stream is ready for more data, and
         * the throttling interval of the shard has passed.
         */
        private val waiting = LinkedHashSet<ShardIndex>()

        /**
         * When the last notice of each shard was sent, by [System.nanoTime].
         */
        private val sentAt = HashMap<ShardIndex, Long>()

        /**
         * Whether the stream is completed, or sending to it has failed, after which nothing
         * is sent to it.
         *
         * Written while synchronized on the subscriber.
         */
        @Volatile
        private var ended = false

        /**
         * Adds the shard to those to notify the subscriber about.
         *
         * The notice is sent by the next [sendWaiting], as soon as the stream and
         * the throttling allow.
         */
        fun offer(shard: ShardIndex) {
            waiting.add(shard)
        }

        /**
         * Cancels the notice of the shard, if it is not sent yet.
         */
        fun withdraw(shard: ShardIndex) {
            waiting.remove(shard)
        }

        /**
         * Sends the waiting notices while the stream is ready.
         *
         * When the stream becomes ready again, gRPC calls the handler set by [subscribe],
         * which sends the rest. The notices that are too early are sent when the first of
         * their throttling intervals ends, or later.
         */
        fun sendWaiting() {
            var nextDelay: Long? = null
            val shards = waiting.iterator()
            while (shards.hasNext()) {
                if (ended || !observer.isReady) {
                    return
                }
                val shard = shards.next()
                val delay = throttlingDelay(shard)
                if (delay > 0) {
                    nextDelay = minOf(delay, nextDelay ?: delay)
                } else {
                    shards.remove()
                    send(shard)
                }
            }
            nextDelay?.let { feed.schedule(it, ::sendWaiting) }
        }

        /**
         * Returns the time in nanoseconds until the next notice of the shard may be sent.
         *
         * The time is not positive if the notice may be sent now.
         */
        private fun throttlingDelay(shard: ShardIndex): Long {
            val last = sentAt[shard] ?: return 0
            return last + throttlingNanos - System.nanoTime()
        }

        /**
         * Sends the notice, unless the stream has ended. A subscriber that fails to receive
         * the notice is removed, and its call is closed.
         */
        @Synchronized
        private fun send(shard: ShardIndex) {
            if (ended) {
                return
            }
            try {
                observer.onNext(noticeOf(shard))
                sentAt[shard] = System.nanoTime()
            } catch (e: RuntimeException) {
                ended = true
                logger.atWarning().withCause(e).log {
                    "Sending the notice of the shard `${shard.tag()}` failed." +
                            " The subscriber is removed."
                }
                if (remove(this)) {
                    closeCall { observer.onError(e) }
                }
            }
        }

        /**
         * Completes the stream, unless it has ended.
         *
         * Waits for the notice that is being sent, if any. The feed thread may still send
         * one if it did not stop in time.
         */
        @Synchronized
        fun complete() {
            if (!ended) {
                ended = true
                closeCall { observer.onCompleted() }
            }
        }

        /**
         * Runs the action that closes the call, unless the call is already closed.
         */
        private fun closeCall(action: () -> Unit) {
            try {
                action()
            } catch (_: RuntimeException) {
                // The call is already closed.
            }
        }
    }
}

/**
 * A scheduled check of a shard.
 *
 * @property isReminder Whether the check repeats the notice of an available shard, rather
 *   than waits for the session of the shard to exceed the processing timeout.
 * @property task The scheduled task, or `null` if the sender was closed in the meantime.
 */
private class Recheck(val isReminder: Boolean, private val task: Future<*>?) {

    /**
     * Cancels the check.
     */
    fun cancel() {
        task?.cancel(false)
    }
}

/**
 * The name of the thread on which the shards are checked and the notices are sent.
 */
private const val THREAD_NAME = "delivery-available-shards"

/**
 * The shortest time between two notices about the changes of one shard.
 *
 * Long enough for a burst of writes to a free shard to result in a few notices only, and
 * short enough not to delay the delivery noticeably.
 */
private val THROTTLING_INTERVAL: Duration = Duration.ofMillis(25)

/**
 * The index of a shard that is not set, which only a defective client can write.
 */
private val UNSET_INDEX: ShardIndex = ShardIndex.getDefaultInstance()

/**
 * Returns the notice that the shard is available.
 */
private fun noticeOf(index: ShardIndex): ShardedWorkAvailable =
    shardedWorkAvailable { shard = index }
