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
import com.google.protobuf.Empty
import io.grpc.stub.StreamObserver
import io.spine.delivery.ShardObservingServiceGrpc
import io.spine.delivery.ShardedWorkAvailable
import io.spine.delivery.admin.StreamObservers.toServerCall
import io.spine.delivery.storage.InboxStore
import io.spine.delivery.storage.ShardSessionStore
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tells the application nodes which shards have work that nobody has picked up.
 *
 * Closing the service completes the open streams, so that they do not hold the server
 * that shuts down.
 *
 * @param inbox The store of the messages.
 * @param sessions The store of the shard sessions.
 * @param processingTimeout How long a worker may hold a shard before another one may pick
 *   it up. Zero means that there is no limit.
 * @param reminderInterval The time after which the notice of a shard that nobody picks up
 *   is repeated. Must be positive.
 */
public class ShardObservingService(
    inbox: InboxStore,
    sessions: ShardSessionStore,
    processingTimeout: ProtoDuration,
    reminderInterval: Duration
) : ShardObservingServiceGrpc.ShardObservingServiceImplBase(),
    NamedHealthAwareService,
    AutoCloseable {

    /**
     * Whether the service reports itself as serving.
     */
    private val healthy = AtomicBoolean(true)

    /**
     * Sends the notices to the nodes.
     */
    private val sender = AvailableShardSender(
        inbox = inbox,
        sessions = sessions,
        processingTimeout = processingTimeout,
        reminderInterval = reminderInterval
    )

    override fun observeAll(request: Empty, observer: StreamObserver<ShardedWorkAvailable>) {
        sender.subscribe(toServerCall(observer))
    }

    /**
     * Stops sending the notices, and completes the open streams.
     *
     * Closing the service again does nothing.
     */
    override fun close() {
        sender.close()
    }

    override fun healthy(): Boolean = healthy.get()

    override fun healthy(value: Boolean) {
        healthy.set(value)
    }

    override fun name(): String = ShardObservingServiceGrpc.SERVICE_NAME
}
