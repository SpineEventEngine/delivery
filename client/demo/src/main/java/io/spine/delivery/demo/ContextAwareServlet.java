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

package io.spine.delivery.demo;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.spine.base.Identifier;
import io.spine.client.Client;
import io.spine.delivery.DeliveryBootstrapper;
import io.spine.delivery.client.DeliveryClient;
import io.spine.logging.Logger;
import io.spine.logging.LoggingFactory;
import io.spine.logging.WithLogging;
import io.spine.server.Application;
import io.spine.server.NodeId;
import io.spine.server.Server;
import io.spine.server.ServerEnvironment;
import io.spine.server.delivery.Delivery;
import io.spine.server.delivery.DeliveryBuilder;
import io.spine.server.delivery.ShardedWorkRegistry;
import io.spine.server.delivery.UniformAcrossAllShards;
import io.spine.server.storage.StorageFactory;
import io.spine.server.storage.memory.InMemoryStorageFactory;
import io.spine.server.transport.memory.InMemoryTransportFactory;

import javax.servlet.http.HttpServlet;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static io.spine.util.Exceptions.newIllegalStateException;

/**
 * An abstract base servlet for the demo Application.
 *
 * <p>Starts and configures the {@link GreeterContext demo} server and exposes a {@link Client} to
 * the server to inheritors.
 */
@SuppressWarnings("serial")
abstract class ContextAwareServlet extends HttpServlet implements WithLogging {

    private static final Logger logger = LoggingFactory.forEnclosingClass();

    /** The number of shards used for the signal delivery. **/
    private static final int NUMBER_OF_SHARDS = 50;

    @SuppressWarnings("unused")
    private static final String GCE_SERVER = "delivery-server.c.spine-dev.internal";

    private static final ExecutorService limitedCachingExecutor = Executors.newFixedThreadPool(250);
    private static final ExecutorService deliveryExecutor = Executors.newFixedThreadPool(50);
    private static final ManagedChannel channel;

    /**
     * The identifier of the server node on which this application runs.
     */
    protected static final NodeId nodeId = NodeId.newBuilder()
            .setValue(Identifier.newUuid())
            .build();

    protected static final Supplier<DeliveryClient> client;
    protected static final String SERVER_NAME = "DemoServer";
    protected static final Server server;
    protected static final Client spineClient;
    protected static final ShardedWorkRegistry workRegistry;

    static {
        channel = deliveryServerChannel();
        var storageFactory = InMemoryStorageFactory.newInstance();
        var deliveryBuilder = newDeliveryBuilder();
        workRegistry = deliveryBuilder.getWorkRegistry();
        var delivery = deliveryBuilder
                .setStrategy(UniformAcrossAllShards.forNumber(NUMBER_OF_SHARDS))
                .setStorageFactory(storageFactory)
                .build();
        server = startServer(newEnvironment(delivery, storageFactory));
        deliverAvailableShards(delivery);
        spineClient = inProcessClient();
        client = ContextAwareServlet::remoteDelivery;
    }

    private static DeliveryClient remoteDelivery() {
        return DeliveryClient.create(channel);
    }

    /**
     * Connects directly to a GCE instance.
     *
     * <p>For load-testing purposes only.
     */
    private static ManagedChannel deliveryServerChannel() {
        var server = "dns:///" + GCE_SERVER + ":8484";
        // Or use this one for local runs.
//        String server = "127.0.0.1:8484";
        return ManagedChannelBuilder
                .forTarget(server)
                .executor(limitedCachingExecutor)
                .usePlaintext()     // There is no SSL set up on GCE.
                // Detects a lost connection while no shard becomes available.
                .keepAliveTime(5, TimeUnit.MINUTES)
                .build();
    }

    private static Client inProcessClient() {
        var channel = InProcessChannelBuilder
                .forName(SERVER_NAME)
                .executor(limitedCachingExecutor)
                .build();
        return Client
                .usingChannel(channel)
                .build();
    }

    /**
     * Configures and starts the {@link GreeterContext demo} server.
     */
    private static Server startServer(ServerEnvironment environment) {
        var application = Application.newBuilder()
                .setServerEnvironment(environment)
                .add(GreeterContext.builder())
                .build();
        var server = Server.inProcess(SERVER_NAME)
                           .setApplication(application)
                           .build();
        try {
            server.start();
        } catch (IOException e) {
            throw newIllegalStateException(e, "Unable to start Demo in-process server.");
        }
        return server;
    }

    /**
     * Creates a builder of the {@link Delivery} backed by the Delivery Server.
     */
    private static DeliveryBuilder newDeliveryBuilder() {
        return DeliveryBootstrapper.newInstance()
                                   .withChannel(() -> channel)
                                   .init(nodeId);
    }

    /**
     * Delivers the messages of every shard that nobody has picked up, whichever node wrote
     * them, for as long as the application runs.
     *
     * <p>Must be called after the application server is started: the messages that already wait
     * are delivered at once, and the application server must know the entities that receive them.
     */
    private static void deliverAvailableShards(Delivery delivery) {
        remoteDelivery().observeAvailableShards(
                shard -> deliveryExecutor.execute(() -> delivery.deliverMessagesFrom(shard)));
    }

    /**
     * Configures the {@link ServerEnvironment} of the application.
     */
    private static ServerEnvironment newEnvironment(Delivery delivery,
                                                    StorageFactory storageFactory) {
        logger.atDebug()
              .log(() -> "Configuring `ServerEnvironment`.");
        return ServerEnvironment.newBuilder()
                .under(Production.class, env -> {
                    env.use(delivery);
                    env.use(InMemoryTransportFactory.newInstance());
                    env.use(storageFactory);
                })
                .build();
    }
}
