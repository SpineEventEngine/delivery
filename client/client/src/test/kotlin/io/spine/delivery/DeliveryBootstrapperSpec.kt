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

package io.spine.delivery

import com.google.protobuf.Duration
import com.google.protobuf.Message
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.spine.base.Identifier.newUuid
import io.spine.base.Time.currentTime
import io.spine.server.ContextSpec
import io.spine.server.NodeId
import io.spine.server.delivery.CatchUp
import io.spine.server.delivery.DeliveryStrategy.newIndex
import io.spine.server.delivery.PickUpOutcome
import io.spine.server.delivery.PickUpOutcomeMixin
import io.spine.server.delivery.ShardIndex
import io.spine.server.delivery.ShardSessionRecord
import io.spine.server.delivery.ShardedWorkRegistry
import io.spine.server.delivery.WorkerId
import io.spine.server.nodeId
import io.spine.server.storage.RecordSpec
import io.spine.server.storage.RecordStorage
import io.spine.server.storage.StorageFactory
import io.spine.server.storage.StorageGroup
import io.spine.server.storage.memory.InMemoryStorageFactory
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Tests what [DeliveryBootstrapper] passes to the `Delivery` it configures.
 *
 * Supplements [DeliveryBootstrapperTest].
 */
@DisplayName("`DeliveryBootstrapper` should")
internal class DeliveryBootstrapperSpec {

    private val node = nodeId { value = newUuid() }

    private val bootstrapper = DeliveryBootstrapper.newInstance()
        .withChannel(::NoOpChannel)

    @Test
    fun `run the delivery on the given node`() {
        val registry = BusyRegistry()
        val delivery = bootstrapper.init(node, null)
            .setWorkRegistry(registry)
            .build()

        delivery.deliverMessagesFrom(newIndex(0, 1))

        registry.askedBy shouldContainExactly listOf(node)
    }

    @Test
    fun `store the catch-ups with the given storage factory`() {
        val factory = RecordingStorageFactory()

        bootstrapper.init(node, factory).build()

        factory.storedTypes.shouldNotBeEmpty()
        factory.storedTypes.toSet() shouldContainExactly setOf(CatchUp::class.java)
    }
}

/**
 * A registry in which another worker always holds the requested shard.
 */
private class BusyRegistry : ShardedWorkRegistry {

    /**
     * The nodes that asked for a shard, in the order of their requests.
     */
    val askedBy = mutableListOf<NodeId>()

    private val holder = WorkerId.newBuilder()
        .setNodeId(nodeId { value = newUuid() })
        .setValue("another-worker")
        .build()

    override fun pickUp(index: ShardIndex, node: NodeId): PickUpOutcome {
        askedBy.add(node)
        return PickUpOutcomeMixin.alreadyPicked(holder, currentTime())
    }

    override fun release(session: ShardSessionRecord) = Unit

    override fun releaseExpiredSessions(inactivityPeriod: Duration): Iterable<ShardIndex> =
        emptyList()
}

/**
 * An in-memory storage factory that records the types it is asked to store.
 */
private class RecordingStorageFactory : StorageFactory {

    private val delegate = InMemoryStorageFactory.newInstance()

    /**
     * The types of the objects, such as entity states, for which the storages were created.
     */
    val storedTypes = mutableListOf<Class<out Message>>()

    override fun <I : Any, R : Message> createRecordStorage(
        context: ContextSpec,
        recordSpec: RecordSpec<I, R>,
        group: StorageGroup?
    ): RecordStorage<I, R> {
        storedTypes.add(recordSpec.sourceType())
        return delegate.createRecordStorage(context, recordSpec, group)
    }

    override fun isOpen(): Boolean = delegate.isOpen

    override fun close() = delegate.close()
}
