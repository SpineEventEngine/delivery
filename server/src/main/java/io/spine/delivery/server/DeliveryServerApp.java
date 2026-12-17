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

package io.spine.delivery.server;

import com.google.common.annotations.VisibleForTesting;
import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.spine.delivery.server.grpc.AdminService;
import io.spine.delivery.server.grpc.HealthService;
import io.spine.delivery.server.grpc.InboxService;
import io.spine.delivery.server.grpc.ShardObservingService;
import io.spine.delivery.server.grpc.ShardService;
import io.spine.logging.WithLogging;
import org.checkerframework.checker.nullness.qual.MonotonicNonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.protobuf.util.Durations.checkPositive;
import static java.lang.String.format;
import static java.util.concurrent.Executors.newFixedThreadPool;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * The Delivery server: exposes {@link InboxService}, {@link ShardService},
 * {@link ShardObservingService}, {@link AdminService}, and {@link HealthService} via gRPC.
 *
 * <p>The services keep their data in the stores that the environment variables choose:
 * in memory by default, in Redis if {@code USE_REDIS} and {@code REDIS_HOST} are set,
 * or in a Hazelcast cluster if {@code USE_HAZELCAST} is set.
 */
public final class DeliveryServerApp implements WithLogging {

    /**
     * The port of the gRPC server when {@code PORT} is not set.
     */
    private static final int DEFAULT_PORT = 8484;

    /**
     * The number of bytes in a mebibyte.
     */
    private static final int BYTES_IN_MB = 1_048_576;

    /**
     * How long {@link #awaitPort()} waits for the gRPC server to start.
     */
    private static final int STARTUP_TIMEOUT_SECONDS = 10;

    /**
     * How long {@link #shutdown()} waits for the gRPC server to terminate gracefully
     * before forcing the termination.
     */
    private static final int SHUTDOWN_TIMEOUT_SECONDS = 5;

    /**
     * The largest inbound message when {@code MAX_INBOUND_MESSAGE_SIZE} is not set, 4 MiB.
     */
    private static final int DEFAULT_MESSAGE_SIZE = 4 * BYTES_IN_MB;

    /**
     * A default value for {@link #SHARD_PROCESSING_TIMEOUT} constant.
     *
     * <p>Specifying of {@linkplain Durations#ZERO zero duration} means that no restrictions
     * are imposed on shard processing time. Long-running sessions will NOT be considered stale.
     * They continue to be held until released by a worker itself.
     */
    private static final Duration NO_SHARD_PROCESSING_TIMEOUT = Durations.ZERO;

    /**
     * The environment variable that sets the {@linkplain #SHARD_UPDATES_INTERVAL interval of
     * the shard updates}, in milliseconds.
     */
    @VisibleForTesting
    static final String SHARD_UPDATES_INTERVAL_VARIABLE = "SHARD_UPDATES_INTERVAL_MILLIS";

    /**
     * The interval of the shard updates when {@value #SHARD_UPDATES_INTERVAL_VARIABLE}
     * is not set.
     */
    @VisibleForTesting
    static final java.time.Duration DEFAULT_SHARD_UPDATES_INTERVAL =
            java.time.Duration.ofMillis(25);

    /**
     * The environment variable that sets the {@linkplain #WORK_REMINDER_INTERVAL interval of
     * the reminders} of the available shards, in seconds.
     */
    @VisibleForTesting
    static final String WORK_REMINDER_VARIABLE = "WORK_REMINDER_SECONDS";

    /**
     * The interval of the reminders when {@value #WORK_REMINDER_VARIABLE} is not set.
     */
    @VisibleForTesting
    static final java.time.Duration DEFAULT_WORK_REMINDER_INTERVAL =
            java.time.Duration.ofSeconds(10);

    /**
     * The loopback address that tests bind the gRPC server to and their clients connect to.
     */
    @VisibleForTesting
    public static final String HOST = "127.0.0.1";

    /**
     * A port to use for a gRPC server.
     */
    @VisibleForTesting
    public static final int PORT = port();

    /**
     * A max size of the inbound payload that can be received through the gRPC channel.
     */
    private static final int MESSAGE_SIZE = messageSize();

    /**
     * Maximum span of time, during which the session can be held
     * by a {@linkplain io.spine.server.delivery.WorkerId worker}.
     *
     * <p>Sometimes a worker fails to release a session. Such can happen due to
     * networking troubles, internal/application errors or an instance shutdown.
     *
     * <p>If a shard session is not released by the worker explicitly within
     * the specified timeout, it will be released automatically by the Delivery server.
     *
     * <p>By default, the stale-check is {@linkplain #NO_SHARD_PROCESSING_TIMEOUT turned off}.
     */
    private static final Duration SHARD_PROCESSING_TIMEOUT = shardProcessingTimeout();

    /**
     * The shortest time between two updates of one shard that the {@link AdminService} sends
     * to a subscriber of the shard updates.
     *
     * <p>Zero turns the throttling of the updates off.
     */
    @SuppressWarnings("CallToSystemGetenv")
    private static final java.time.Duration SHARD_UPDATES_INTERVAL =
            shardUpdatesInterval(System.getenv(SHARD_UPDATES_INTERVAL_VARIABLE));

    /**
     * The time after which the {@link ShardObservingService} repeats the notice of a shard
     * that has messages to deliver, and that nobody picks up.
     */
    @SuppressWarnings("CallToSystemGetenv")
    private static final java.time.Duration WORK_REMINDER_INTERVAL =
            workReminderInterval(System.getenv(WORK_REMINDER_VARIABLE));

    /**
     * The threads on which the gRPC server handles the calls.
     */
    private static final ExecutorService executor = newFixedThreadPool(20);

    /**
     * The gRPC server, once created.
     */
    private @MonotonicNonNull Server server;

    /**
     * The service that reports whether the other services are serving, once created.
     */
    private @MonotonicNonNull HealthService healthService;

    /**
     * The service that streams the available shards to the application nodes, once created.
     */
    private @MonotonicNonNull ShardObservingService observingService;

    /**
     * The address at which the gRPC server is exposed.
     *
     * <p>Port zero asks the operating system to assign a free port when the server starts.
     * The assigned port is then available via {@link #awaitPort()}.
     */
    private final InetSocketAddress address;

    /**
     * Completes with the port the gRPC server listens on once it has started, or
     * completes exceptionally if the application fails to start.
     */
    private final CompletableFuture<Integer> boundPort = new CompletableFuture<>();

    /**
     * Creates a new instance of the application exposed on all interfaces
     * at the {@linkplain #PORT default port}.
     */
    public DeliveryServerApp() {
        this(new InetSocketAddress(PORT));
    }

    /**
     * Creates a new instance of the application exposed at the given {@code address}.
     *
     * <p>Intended for tests, which bind an ephemeral port so that concurrently running
     * servers — such as the {@code server} module's app during a parallel build — do not
     * clash on a shared fixed port.
     *
     * <p>Tests bind the {@linkplain #HOST loopback address} that their clients connect to,
     * rather than all interfaces. On macOS, an app that listens on all interfaces can share
     * its port with a server of another process that listens on {@value #HOST}, and that
     * server then receives the connections to that address. If such an app binds port zero,
     * the operating system may even assign it a port that the other server already holds.
     */
    @VisibleForTesting
    DeliveryServerApp(InetSocketAddress address) {
        this.address = address;
    }

    /**
     * Creates and starts a gRPC server and serves the {@code Delivery} bounded context.
     */
    public static void main(String[] args) {
        var app = new DeliveryServerApp();
        Runtime.getRuntime()
               .addShutdownHook(new Thread(app::shutdown));
        app.initAndStart();
    }

    @VisibleForTesting
    void initAndStart() {
        try {
            runServer();
        } catch (IOException | InterruptedException e) {
            boundPort.completeExceptionally(e);
            logger().atError().withCause(e)
                    .log(() -> "Error running the gRPC server.");
        }
    }

    /**
     * Creates the stores, starts the gRPC server, and blocks until the server terminates.
     *
     * <p>Completes {@link #boundPort} with the port the started server listens on. Failures
     * are left to {@link #initAndStart()}, which records them in the same future, so that
     * a caller waiting for the port learns the cause instead of waiting for the timeout.
     *
     * <p>When the server terminates, this method stops sending the shard updates and
     * the notices of the available shards, and then closes the stores.
     */
    private void runServer() throws IOException, InterruptedException {
        try (var stores = stores();
             var adminService = new AdminService(stores.inbox(), stores.sessions(),
                                                 SHARD_UPDATES_INTERVAL);
             var observing = new ShardObservingService(stores.inbox(), stores.sessions(),
                                                       SHARD_PROCESSING_TIMEOUT,
                                                       WORK_REMINDER_INTERVAL)) {
            observingService = observing;
            serve(stores, adminService);
        }
    }

    /**
     * Creates the services on top of the given stores, starts the gRPC server, and blocks
     * until the server terminates.
     */
    private void serve(Stores stores, AdminService adminService)
            throws IOException, InterruptedException {
        var inboxService = new InboxService(stores.inbox());
        var shardService = new ShardService(stores.sessions(), SHARD_PROCESSING_TIMEOUT);
        healthService = new HealthService()
                .register(inboxService)
                .register(shardService)
                .register(adminService)
                .register(observingService);
        this.server = NettyServerBuilder
                .forAddress(address)
                .executor(executor)
                .addService(inboxService)
                .addService(shardService)
                .addService(adminService)
                .addService(observingService)
                .addService(healthService)
                .maxInboundMessageSize(MESSAGE_SIZE)
                .build();
        logger().atInfo()
                .log(() -> "Starting gRPC server...");
        logger().atInfo()
                .log(() -> format("Configured inbound message size: `%d` bytes.", MESSAGE_SIZE));
        var runtime = Runtime.getRuntime();
        logger().atInfo()
                .log(() -> format("Available memory %dMb.", runtime.maxMemory() / BYTES_IN_MB));
        logger().atInfo()
                .log(() -> format("Configured shard processing timeout: `%d` seconds.",
                    SHARD_PROCESSING_TIMEOUT.getSeconds()));
        logger().atInfo()
                .log(() -> format("Configured shard updates interval: `%d` ms.",
                                  SHARD_UPDATES_INTERVAL.toMillis()));
        logger().atInfo()
                .log(() -> format("Configured work reminder interval: `%d` seconds.",
                                  WORK_REMINDER_INTERVAL.toSeconds()));
        server.start();
        var assignedPort = server.getPort();
        boundPort.complete(assignedPort);
        logger().atInfo().log(() -> format(
                "gRPC server started at host '%s' and port '%d'.",
                address.getHostString(), assignedPort));
        server.awaitTermination();
    }

    /**
     * Waits for the gRPC server to start, and returns the port it listens on.
     *
     * <p>Tests construct the app with port zero and read the port back here, instead of
     * picking a free port in advance: the operating system assigns the port while binding
     * it, so no other process can take it in between.
     *
     * @throws IllegalStateException
     *         if the application fails to start, with the original failure as the cause, or
     *         if it does not start within {@link #STARTUP_TIMEOUT_SECONDS} seconds
     * @throws InterruptedException
     *         if the current thread is interrupted while waiting
     */
    @VisibleForTesting
    int awaitPort() throws InterruptedException {
        return awaitPort(STARTUP_TIMEOUT_SECONDS, SECONDS);
    }

    /**
     * Same as {@link #awaitPort()}, but waiting for the given time.
     *
     * <p>Allows a test to exercise the timeout without waiting for
     * {@link #STARTUP_TIMEOUT_SECONDS} seconds.
     */
    @VisibleForTesting
    @SuppressWarnings("ThrowInsideCatchBlockWhichIgnoresCaughtException" /*
        We get the original exception as the cause, so it is not ignored.
    */)
    int awaitPort(long timeout, TimeUnit unit) throws InterruptedException {
        try {
            return boundPort.get(timeout, unit);
        } catch (ExecutionException e) {
            throw new IllegalStateException("The gRPC server failed to start.", e.getCause());
        } catch (TimeoutException e) {
            throw new IllegalStateException(
                    format("The gRPC server has not started within %d %s.",
                           timeout, unit.name().toLowerCase(Locale.ROOT)), e);
        }
    }

    /**
     * Shuts down the application and awaits the termination of the gRPC server.
     *
     * <p>Awaiting matters both in production — the method runs as a JVM shutdown hook,
     * so returning early would let the JVM die while connections are still served — and
     * in tests, where a server still releasing its resources after this method returns
     * may race the connections of the next started test.
     *
     * <p>If the server does not terminate within {@link #SHUTDOWN_TIMEOUT_SECONDS},
     * or the current thread is interrupted, the termination is forced.
     */
    @VisibleForTesting
    public void shutdown() {
        if (healthService != null) {
            healthService.markNonHealthy();
        }
        if (server != null) {
            server.shutdown();
            // The server accepts no new calls now, and waits for the open ones. The streams of
            // the available shards stay open until someone closes them.
            observingService.close();
            awaitTermination();
        }
    }

    /**
     * Waits until the {@link #server} terminates, forcing the termination on timeout
     * or interruption.
     */
    private void awaitTermination() {
        try {
            var terminated = server.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, SECONDS);
            if (!terminated) {
                // A forceful shutdown is asynchronous too, so it is awaited as well.
                // Otherwise this method could return while `runServer()` is still
                // blocked and its storage factory still open.
                server.shutdownNow();
                server.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, SECONDS);
            }
        } catch (InterruptedException e) {
            server.shutdownNow();
            Thread.currentThread()
                  .interrupt();
        }
    }

    /**
     * Returns the configured health check service.
     */
    @VisibleForTesting
    public HealthService healthService() {
        return healthService;
    }

    /**
     * Returns the port from {@code PORT}, or {@link #DEFAULT_PORT} if it is not set.
     */
    private static int port() {
        @SuppressWarnings("CallToSystemGetenv")
        var port = System.getenv("PORT");
        if (isNullOrEmpty(port)) {
            return DEFAULT_PORT;
        }
        return Integer.parseInt(port);
    }

    /**
     * Returns the largest inbound message size from {@code MAX_INBOUND_MESSAGE_SIZE}, or
     * {@link #DEFAULT_MESSAGE_SIZE} if it is not set.
     */
    private static int messageSize() {
        @SuppressWarnings("CallToSystemGetenv")
        var size = System.getenv("MAX_INBOUND_MESSAGE_SIZE");
        if (isNullOrEmpty(size)) {
            return DEFAULT_MESSAGE_SIZE;
        }
        return Integer.parseInt(size);
    }

    /**
     * Returns the shard processing timeout from {@code SHARD_PROCESSING_TIMEOUT}, in seconds,
     * or {@link #NO_SHARD_PROCESSING_TIMEOUT} if it is not set.
     */
    private static Duration shardProcessingTimeout() {
        @SuppressWarnings("CallToSystemGetenv")
        var envVariable = System.getenv("SHARD_PROCESSING_TIMEOUT");
        if (isNullOrEmpty(envVariable)) {
            return NO_SHARD_PROCESSING_TIMEOUT;
        }
        var timeout = Integer.parseInt(envVariable);
        var duration = Durations.fromSeconds(timeout);
        return checkPositive(duration);
    }

    /**
     * Parses the value of {@value #SHARD_UPDATES_INTERVAL_VARIABLE}.
     *
     * @param value
     *         the value of the variable, or {@code null} if it is not set
     * @return the interval, or the {@linkplain #DEFAULT_SHARD_UPDATES_INTERVAL default one}
     *         if the value is {@code null} or empty
     * @throws IllegalArgumentException
     *         if the value is not a non-negative whole number of milliseconds
     */
    @VisibleForTesting
    static java.time.Duration shardUpdatesInterval(@Nullable String value) {
        if (isNullOrEmpty(value)) {
            return DEFAULT_SHARD_UPDATES_INTERVAL;
        }
        long millis;
        try {
            millis = Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(invalidInterval(value), e);
        }
        checkArgument(millis >= 0, invalidInterval(value));
        return java.time.Duration.ofMillis(millis);
    }

    /**
     * Returns the message that rejects the given value of
     * {@value #SHARD_UPDATES_INTERVAL_VARIABLE}.
     */
    private static String invalidInterval(String value) {
        return format("`%s` must be a non-negative whole number of milliseconds, but was `%s`.",
                      SHARD_UPDATES_INTERVAL_VARIABLE, value);
    }

    /**
     * Parses the value of {@value #WORK_REMINDER_VARIABLE}.
     *
     * @param value
     *         the value of the variable, or {@code null} if it is not set
     * @return the interval, or the {@linkplain #DEFAULT_WORK_REMINDER_INTERVAL default one}
     *         if the value is {@code null} or empty
     * @throws IllegalArgumentException
     *         if the value is not a positive whole number of seconds that fits into {@code int}
     */
    @VisibleForTesting
    static java.time.Duration workReminderInterval(@Nullable String value) {
        if (isNullOrEmpty(value)) {
            return DEFAULT_WORK_REMINDER_INTERVAL;
        }
        int seconds;
        try {
            seconds = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(invalidReminder(value), e);
        }
        checkArgument(seconds > 0, invalidReminder(value));
        return java.time.Duration.ofSeconds(seconds);
    }

    /**
     * Returns the message that rejects the given value of {@value #WORK_REMINDER_VARIABLE}.
     */
    private static String invalidReminder(String value) {
        return format("`%s` must be a positive whole number of seconds, but was `%s`.",
                      WORK_REMINDER_VARIABLE, value);
    }

    /**
     * Creates the stores that the environment variables choose.
     */
    private Stores stores() {
        if (useRedis()) {
            logger().atConfig().log(() -> "Using Redis storage.");
            return Stores.redis();
        }
        if (useHazelcast()) {
            logger().atConfig().log(() -> "Using Hazelcast storage.");
            return Stores.hazelcast();
        }
        logger().atConfig().log(() -> "Using in-memory storage.");
        return Stores.inMemory();
    }

    /**
     * Tells whether both {@code USE_REDIS} and {@code REDIS_HOST} are set, whatever their values.
     */
    private static boolean useRedis() {
        var envs = System.getenv();
        return envs.containsKey("USE_REDIS") && envs.containsKey("REDIS_HOST");
    }

    /**
     * Tells whether {@code USE_HAZELCAST} is set, whatever its value.
     */
    @SuppressWarnings("DuplicateStringLiteralInspection")
    private static boolean useHazelcast() {
        var envs = System.getenv();
        return envs.containsKey("USE_HAZELCAST");
    }
}
