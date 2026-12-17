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

import io.grpc.stub.ServerCallStreamObserver
import io.spine.delivery.admin.ShardInfoUpdates.currentState
import io.spine.delivery.admin.SubscriptionResponses.ack
import io.spine.delivery.admin.SubscriptionResponses.toResponse
import io.spine.delivery.admin.grpc.ShardInfoUpdate
import io.spine.delivery.admin.grpc.ShardStatus.PICKED
import io.spine.delivery.admin.grpc.SubscriptionResponse
import io.spine.delivery.storage.InboxStore
import io.spine.delivery.storage.ShardSessionStore
import io.spine.delivery.storage.tag
import io.spine.logging.WithLogging
import io.spine.server.delivery.ShardIndex
import io.spine.server.delivery.ShardSessionRecord
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * The name of the thread on which the updates are read and sent.
 */
private const val THREAD_NAME = "delivery-shard-updates"

/**
 * Tells its subscribers how the shards change.
 *
 * A subscriber is the response stream of a gRPC call, passed to [subscribe]. It receives
 * [ShardInfoUpdate]s, each of which carries the full current state of one shard: whether
 * a worker has picked the shard, when the shard was last picked, and how many messages
 * it holds.
 *
 * A [ShardChangeFeed] tells which shards changed, whichever Delivery server sharing the stores
 * made the change. The sender reads their states from the stores, and sends them. The code that
 * changes the stores never waits for the subscribers: all the reading and sending happens on
 * the thread of the feed.
 *
 * ## Throttling
 *
 * At most one update of a shard is sent per [interval], with the state as of that moment, so
 * all the changes made during an interval arrive as one update.
 *
 * A subscriber never receives the same state of a shard twice in a row.
 *
 * ## New subscribers
 *
 * A new subscriber first receives the acknowledgment of its subscription. Then it receives
 * the current state of every known shard, and only after that the updates of later changes.
 * A change made in between is recorded as any other, so it is not lost.
 *
 * The known shards are:
 *  - the shards that have a session record;
 *  - the shards that hold messages;
 *  - the shards that a subscriber last received with messages, as picked, or with the time
 *    of a pick. The data of such a shard may have vanished, which the subscribers must learn.
 *
 * ## Missed changes
 *
 * A store may report that it could have missed changes, for example after it connected to
 * its backend again. Every known shard is then treated as changed.
 *
 * A shard whose index is not set, which only a defective client can write, is never sent,
 * because an update must carry the index of its shard. The other shards are sent as usual.
 *
 * While there are no subscribers, the sender ignores all changes.
 *
 * @param inbox The store of the inbox messages.
 * @param sessions The store of the shard session records.
 * @param interval The shortest time between two updates of one shard. Zero turns
 *   the throttling off.
 */
internal class ShardUpdateSender(
    private val inbox: InboxStore,
    private val sessions: ShardSessionStore,
    interval: Duration
) : AutoCloseable, WithLogging {

    /**
     * The subscribers, from the moment their subscription is acknowledged until they cancel
     * it, or fail to receive an update.
     */
    private val subscribers: MutableSet<Subscriber> = ConcurrentHashMap.newKeySet()

    /**
     * Follows the changes of the shards, and runs all the reading and sending on its thread.
     *
     * As there is only one thread, a subscriber never receives two updates at the same
     * time, and the properties accessed on the feed thread only need no synchronization.
     *
     * Declared after the subscribers, as the feed may ask about them at once.
     */
    private val feed = ShardChangeFeed(
        threadName = THREAD_NAME,
        inbox = inbox,
        sessions = sessions,
        interval = interval,
        reader = Reader()
    )

    /**
     * Adds a subscriber.
     *
     * Sends the acknowledgment of the subscription on the calling thread. Then, on the feed
     * thread, sends the current state of every known shard, after which the subscriber
     * receives the updates of later changes.
     *
     * The subscriber is removed when its call is cancelled.
     *
     * @param observer The response stream of the subscription call.
     */
    fun subscribe(observer: ServerCallStreamObserver<SubscriptionResponse>) {
        val subscriber = Subscriber(observer)
        observer.setOnCancelHandler { subscribers.remove(subscriber) }
        subscribers.add(subscriber)
        try {
            observer.onNext(ack())
        } catch (e: RuntimeException) {
            subscribers.remove(subscriber)
            throw e
        }
        feed.read("the state of the shards for a new subscriber") {
            sendInitialStates(subscriber)
        }
    }

    /**
     * Stops following the changes, and forgets the subscribers.
     */
    override fun close() {
        try {
            feed.close()
        } finally {
            subscribers.clear()
        }
    }

    /**
     * Reads the states of the given shards, in one batch per store.
     */
    private fun readStates(shards: List<ShardIndex>): List<ShardInfoUpdate> {
        val counts = inbox.count(shards)
        val records = sessions.read(shards)
        return shards.mapNotNull { stateOf(it, records[it]?.record, counts[it] ?: 0) }
    }

    /**
     * Returns the update with the given state of the shard, or `null` if a defective
     * client made the state impossible to express, for example with a shard index that
     * is not set.
     *
     * Such a shard is left out of the updates, so that it does not stop the others.
     */
    private fun stateOf(
        shard: ShardIndex,
        record: ShardSessionRecord?,
        count: Int
    ): ShardInfoUpdate? =
        try {
            currentState(shard, record, count)
        } catch (e: IllegalArgumentException) {
            logger.atWarning().withCause(e).log {
                "The state of the shard `${shard.tag()}` cannot be sent to the subscribers."
            }
            null
        }

    /**
     * Sends the current state of every known shard to a new subscriber, after which
     * the subscriber receives the updates of later changes.
     *
     * Runs on the feed thread, so no update of a change reaches the subscriber before its
     * initial states.
     *
     * @return `false` if the subscriber is already gone, so nothing was read.
     */
    private fun sendInitialStates(subscriber: Subscriber): Boolean {
        if (subscriber !in subscribers) {
            return false
        }
        subscriber.receivesChanges = readKnownStates().all { subscriber.send(it) }
        return true
    }

    /**
     * Reads the current states of all the known shards.
     */
    private fun readKnownStates(): List<ShardInfoUpdate> {
        val records = sessions.readAll().associateBy({ it.record.index }, { it.record })
        val counts = inbox.counts()
        val known = LinkedHashSet<ShardIndex>(records.keys)
        known.addAll(counts.keys)
        subscribers.forEach { known.addAll(it.shardsWithData()) }
        return known.mapNotNull { stateOf(it, records[it], counts[it] ?: 0) }
    }

    /**
     * Reads the changed shards while there are subscribers, and sends their states.
     */
    private inner class Reader : ShardChangeReader {

        override val interested: Boolean
            get() = subscribers.isNotEmpty()

        /**
         * Sends the state of each shard to every subscriber that has received its initial
         * states.
         */
        override fun readChanged(shards: List<ShardIndex>): Boolean {
            for (update in readStates(shards)) {
                subscribers.forEach { if (it.receivesChanges) it.send(update) }
            }
            return true
        }

        override fun readKnownShards(): Collection<ShardIndex> =
            readKnownStates().map { it.index }
    }

    /**
     * A subscriber to the shard updates.
     *
     * Remembers the state of each shard that it last received, so that it never receives
     * the same state twice in a row.
     *
     * @property observer The response stream of the subscription call.
     */
    private inner class Subscriber(
        private val observer: ServerCallStreamObserver<SubscriptionResponse>
    ) {

        /**
         * Whether the subscriber has received its initial states, after which it receives
         * the updates of changes.
         *
         * Accessed on the feed thread only.
         */
        var receivesChanges = false

        /**
         * The state of each shard that the subscriber received last.
         *
         * Accessed on the feed thread only.
         */
        private val lastReceived = HashMap<ShardIndex, ShardInfoUpdate>()

        /**
         * Whether sending to the subscriber has failed, after which nothing is sent to it.
         *
         * Accessed on the feed thread only.
         */
        private var failed = false

        /**
         * Sends the update, unless it is the state that the subscriber received last.
         *
         * A subscriber that fails to receive it is removed, and its call is closed.
         *
         * @return `false` if sending to the subscriber has failed, now or before.
         */
        fun send(update: ShardInfoUpdate): Boolean {
            if (failed) {
                return false
            }
            val shard = update.index
            if (lastReceived[shard] == update) {
                return true
            }
            try {
                observer.onNext(toResponse(update))
                lastReceived[shard] = update
                return true
            } catch (e: RuntimeException) {
                failed = true
                logger.atWarning().withCause(e).log {
                    "Sending the update of the shard `${shard.tag()}` failed." +
                            " The subscriber is removed."
                }
                subscribers.remove(this)
                closeWithError(e)
                return false
            }
        }

        /**
         * Closes the subscription call with the given error, unless it is already closed.
         */
        private fun closeWithError(e: RuntimeException) {
            try {
                observer.onError(e)
            } catch (_: RuntimeException) {
                // The call is already closed.
            }
        }

        /**
         * Returns the shards that the subscriber last received with messages, as picked, or
         * with the time of a pick.
         *
         * A shard without messages and without a session record has none of these, so its
         * state differs from all of them.
         */
        fun shardsWithData(): List<ShardIndex> =
            lastReceived.values
                .filter(::hasData)
                .map { it.index }

        /**
         * Tells whether the state has messages, is picked, or has the time of a pick.
         */
        private fun hasData(state: ShardInfoUpdate): Boolean =
            state.newMessagesCount > 0 || state.newStatus == PICKED || state.hasWhenLastPicked()
    }
}
