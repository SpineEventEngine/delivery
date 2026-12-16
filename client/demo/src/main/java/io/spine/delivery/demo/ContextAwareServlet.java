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
import io.spine.server.delivery.InboxMessage;
import io.spine.server.delivery.ShardIndex;
import io.spine.server.delivery.ShardObserver;
import io.spine.server.delivery.ShardedWorkRegistry;
import io.spine.server.delivery.UniformAcrossAllShards;
import io.spine.server.storage.StorageFactory;
import io.spine.server.storage.memory.InMemoryStorageFactory;
import io.spine.server.tenant.TenantAwareRunner;
import io.spine.server.transport.memory.InMemoryTransportFactory;

import javax.servlet.http.HttpServlet;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import static com.google.common.base.Preconditions.checkNotNull;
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
    private static final ExecutorService observerExecutor = Executors.newFixedThreadPool(50);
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
        server = startServer(newEnvironment(deliveryBuilder, storageFactory));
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
     * Configures the {@link ServerEnvironment} of the application.
     */
    private static ServerEnvironment newEnvironment(DeliveryBuilder deliveryBuilder,
                                                    StorageFactory storageFactory) {
        logger.atDebug()
              .log(() -> "Configuring `ServerEnvironment`.");
        var delivery = deliveryBuilder
                .setStrategy(UniformAcrossAllShards.forNumber(NUMBER_OF_SHARDS))
                .setCatchUpStorage(storageFactory.createCatchUpStorage(false))
                .build();
        delivery.subscribe(new AsyncLocalObserver(delivery, observerExecutor));
        return ServerEnvironment.newBuilder()
                .under(Production.class, env -> {
                    env.use(delivery);
                    env.use(InMemoryTransportFactory.newInstance());
                    env.use(storageFactory);
                })
                .build();
    }

    /**
     * An asynchronous shard observer that delivers the observed messages
     * on the {@linkplain #observerExecutor dedicated executor}.
     */
    private static final class AsyncLocalObserver implements ShardObserver {

        private final Delivery delivery;
        private final ExecutorService executor;

        private AsyncLocalObserver(Delivery delivery, ExecutorService executor) {
            this.delivery = checkNotNull(delivery);
            this.executor = checkNotNull(executor);
        }

        @SuppressWarnings("FutureReturnValueIgnored")
        @Override
        public void onMessage(InboxMessage update) {
            var index = update.shardIndex();
            executor.submit(() -> runDelivery(update, index));
        }

        @SuppressWarnings("HandleMethodResult")
        private void runDelivery(InboxMessage message, ShardIndex index) {
            var tenant = message.tenant();
            TenantAwareRunner.with(tenant)
                             .run(() -> delivery.deliverMessagesFrom(index));
        }
    }
}
