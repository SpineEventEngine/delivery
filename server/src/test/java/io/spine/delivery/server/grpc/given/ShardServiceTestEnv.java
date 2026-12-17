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

package io.spine.delivery.server.grpc.given;

import com.google.protobuf.Duration;
import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.spine.base.Identifier;
import io.spine.delivery.command.PickUpShard;
import io.spine.delivery.command.ReleaseExpiredSessions;
import io.spine.delivery.command.ReleaseShard;
import io.spine.delivery.event.ExpiredSession;
import io.spine.delivery.event.ExpiredSessionsReleased;
import io.spine.delivery.event.ShardPickedUp;
import io.spine.delivery.ShardServiceGrpc;
import io.spine.delivery.server.grpc.ShardService;
import io.spine.delivery.storage.memory.InMemoryShardSessionStore;
import io.spine.server.NodeId;
import io.spine.server.delivery.DeliveryStrategy;
import io.spine.server.delivery.ShardIndex;
import io.spine.server.delivery.WorkerId;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;

import static io.spine.base.Identifier.newUuid;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Test environment for
 * {@link io.spine.delivery.server.grpc.ShardServiceTest ShardServiceTest} and
 * {@code ShardServiceSpec}.
 */
public final class ShardServiceTestEnv implements Closeable {

    private static final NodeId node = NodeId.newBuilder()
            .setValue(Identifier.newUuid())
            .build();
    private static final ShardIndex shard = DeliveryStrategy.newIndex(0, 1);
    private static final WorkerId worker = newWorker();

    private final Collection<Server> runningServers = new ArrayList<>();

    /**
     * Returns a blocking {@link ShardService} with the given {@code processingTimeout} specified.
     *
     * <p>This method differs from {@code WithApp.syncShardService()} in that it assembles
     * its own instance of {@link ShardService}, which can be customized with the passed timeout.
     */
    public ShardServiceGrpc.ShardServiceBlockingStub syncShardService(Duration processingTimeout) {
        var shardService = new ShardService(new InMemoryShardSessionStore(), processingTimeout);
        var channel = startServerWith(shardService);
        var service = ShardServiceGrpc.newBlockingStub(channel);
        return service;
    }

    private ManagedChannel startServerWith(BindableService service) {
        var serverName = InProcessServerBuilder.generateName();
        var server = InProcessServerBuilder.forName(serverName)
                                           .directExecutor()
                                           .addService(service)
                                           .build();
        try {
            server.start();
            runningServers.add(server);
        } catch (IOException cause) {
            fail("Failed to start a test server with `ShardService`.", cause);
        }
        var channel = InProcessChannelBuilder.forName(serverName)
                                             .directExecutor()
                                             .build();
        return channel;
    }

    /**
     * Creates a new request to {@linkplain PickUpShard pick up a shard}.
     */
    public static PickUpShard pickUpShard() {
        return PickUpShard.newBuilder()
                .setShard(shard)
                .setWorker(worker)
                .build();
    }

    /**
     * Creates a new request to {@linkplain ReleaseShard release a shard} that was picked up
     * by the given {@link PickUpShard pick up} request.
     */
    public static ReleaseShard release(PickUpShard request) {
        return ReleaseShard.newBuilder()
                .setShard(request.getShard())
                .setWorker(request.getWorker())
                .build();
    }

    /**
     * Returns a copy of the given request to pick up a shard, as if another worker sent it.
     *
     * <p>Each call uses a new worker.
     */
    public static PickUpShard byAnotherWorker(PickUpShard request) {
        return request.toBuilder()
                .setWorker(newWorker())
                .build();
    }

    /**
     * Returns a copy of the given request to release a shard, as if another worker sent it.
     *
     * <p>Each call uses a new worker.
     */
    public static ReleaseShard byAnotherWorker(ReleaseShard request) {
        return request.toBuilder()
                .setWorker(newWorker())
                .build();
    }

    /**
     * Creates the ID of a new worker of this node.
     */
    private static WorkerId newWorker() {
        return WorkerId.newBuilder()
                .setNodeId(node)
                .setValue(newUuid())
                .build();
    }

    /**
     * Creates a new request to {@linkplain ReleaseExpiredSessions release expired sessions}
     * with the given {@code inactivityPeriod}.
     */
    public static ReleaseExpiredSessions releaseExpiredSessions(Duration inactivityPeriod) {
        return ReleaseExpiredSessions.newBuilder()
                .setInactivityPeriod(inactivityPeriod)
                .build();
    }

    /**
     * Creates a new {@link ShardPickedUp} response, which could potentially be returned
     * as a result of the given {@code request}.
     */
    public static ShardPickedUp asPickedUp(PickUpShard request) {
        return ShardPickedUp.newBuilder()
                .setShard(request.getShard())
                .setWorker(request.getWorker())
                .buildPartial();
    }

    /**
     * Creates a new {@link ExpiredSessionsReleased} response, which could potentially be returned
     * as a result of releasing the given {@code pickedUp} shard.
     */
    public static ExpiredSessionsReleased asReleased(ShardPickedUp pickedUp) {
        var expiredSession = ExpiredSession.newBuilder()
                .setShard(pickedUp.getShard())
                .setWorker(pickedUp.getWorker())
                .buildPartial();
        return ExpiredSessionsReleased.newBuilder()
                .addShard(expiredSession)
                .buildPartial();
    }

    @Override
    public void close() {
        runningServers.forEach(Server::shutdownNow);
    }
}
