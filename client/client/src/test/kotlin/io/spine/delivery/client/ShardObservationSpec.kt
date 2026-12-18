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

package io.spine.delivery.client

import com.google.protobuf.Empty
import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.HandlerRegistry
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.MethodDescriptor
import io.grpc.Server
import io.grpc.ServerMethodDefinition
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.StreamObserver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.spine.delivery.ShardObservingServiceGrpc
import io.spine.delivery.ShardedWorkAvailable
import io.spine.delivery.shardedWorkAvailable
import io.spine.server.delivery.DeliveryStrategy.newIndex
import io.spine.server.delivery.ShardIndex
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("`DeliveryClient` should observe the available shards")
internal class ShardObservationSpec {

    private val service = ObservingService()
    private lateinit var server: Server
    private lateinit var client: DeliveryClient

    private val first = newIndex(1, 10)
    private val second = newIndex(2, 10)

    /**
     * The shards passed to the listener.
     */
    private val passed = LinkedBlockingQueue<ShardIndex>()

    @BeforeEach
    fun start() {
        server = serve(port = 0)
        client = DeliveryClient.create(LOCALHOST, server.port)
    }

    @AfterEach
    fun stop() {
        client.close()
        server.stop()
    }

    private fun serve(port: Int): Server =
        serverAt(port)
            .addService(service)
            .build()
            .start()

    private fun Server.stop() {
        shutdownNow()
        awaitTermination(10, SECONDS) shouldBe true
    }

    private fun observe(): ShardObservation =
        client.observeAvailableShards { passed.add(it) }

    private fun nextPassed(): ShardIndex =
        checkNotNull(passed.poll(10, SECONDS)) { "No shard was passed to the listener." }

    @Test
    fun `passing them to the listener`() {
        observe()
        val stream = service.nextStream()

        stream.send(first)
        stream.send(second)

        nextPassed() shouldBe first
        nextPassed() shouldBe second
    }

    @Test
    fun `connecting again after the server completes the stream`() {
        observe()
        service.nextStream().onCompleted()

        service.nextStream().send(first)

        nextPassed() shouldBe first
    }

    @Test
    fun `connecting again after the stream fails`() {
        observe()
        repeat(3) {
            service.nextStream().onError(Status.INTERNAL.asRuntimeException())
        }

        service.nextStream().send(first)

        nextPassed() shouldBe first
    }

    @Test
    fun `connecting again after the server restarts`() {
        observe()
        service.nextStream()
        val port = server.port
        server.stop()
        Thread.sleep(1_000) // Several attempts to connect fail in the meantime.

        server = serve(port)
        service.nextStream().send(first)

        nextPassed() shouldBe first
    }

    @Test
    fun `connecting again after the channel refuses several calls`() {
        val channel = BasicChannel(channelToServer())
        try {
            DeliveryClient.create(channel).observeAvailableShards { passed.add(it) }
            val stream = service.nextStream()
            channel.refusals.set(2)
            stream.onCompleted()

            service.nextStream().send(first)

            nextPassed() shouldBe first
            channel.calls.get() shouldBe 4
            service.expectNoStream()
        } finally {
            channel.shutdownNow()
        }
    }

    @Test
    fun `going on when the listener fails`() {
        client.observeAvailableShards {
            passed.add(it)
            error("The listener failed, as the test requires.")
        }
        val stream = service.nextStream()

        stream.send(first)
        stream.send(second)

        nextPassed() shouldBe first
        nextPassed() shouldBe second
    }

    @Test
    fun `until the observation is closed`() {
        val observation = observe()
        val stream = service.nextStream()

        observation.close()
        observation.close()

        stream.awaitCancelled()
        service.expectNoStream()
    }

    @Test
    fun `until the observation is closed while waiting to connect again`() {
        val observation = observe()
        // The delays before these streams add up to 700 ms, and the next one is 800 ms.
        repeat(4) { service.nextStream().onCompleted() }

        observation.close()

        service.expectNoStream(millis = 1_200)
    }

    @Test
    fun `until the client is closed`() {
        val channel = channelToServer()
        try {
            val sharing = DeliveryClient.create(channel)
            sharing.observeAvailableShards { passed.add(it) }
            val stream = service.nextStream()

            sharing.close()

            stream.awaitCancelled()
            service.expectNoStream()
            shouldThrow<IllegalStateException> { sharing.observeAvailableShards { } }
        } finally {
            channel.shutdownNow()
        }
    }

    @Test
    fun `until its channel is shut down, letting the channel terminate`() {
        val channel = BasicChannel(channelToServer())
        DeliveryClient.create(channel).observeAvailableShards { passed.add(it) }
        val stream = service.nextStream()

        channel.shutdown()

        channel.awaitTermination(10, SECONDS) shouldBe true
        stream.awaitCancelled()
    }

    @Test
    fun `until its channel is shut down at once`() {
        val channel = channelToServer()
        val closed = CountDownLatch(1)
        ReconnectingObservation(
            channel = channel,
            onAvailable = { passed.add(it) },
            onClosed = { closed.countDown() }
        ).open()
        service.nextStream()

        channel.shutdownNow()

        closed.await(10, SECONDS) shouldBe true
    }

    @Test
    fun `until its channel is shut down, even if the common pool is busy`() {
        val channel = BasicChannel(channelToServer())
        DeliveryClient.create(channel).observeAvailableShards { passed.add(it) }
        val stream = service.nextStream()
        val busy = CommonPoolLoad.start()
        try {
            channel.shutdown()

            channel.awaitTermination(3, SECONDS) shouldBe true
            stream.awaitCancelled()
        } finally {
            busy.stop()
        }
    }

    @Test
    fun `making no calls after its channel is shut down`() {
        val channel = BasicChannel(channelToServer())
        val scheduler = ManualRetries()
        val closed = CountDownLatch(1)
        try {
            ReconnectingObservation(
                channel = channel,
                onAvailable = { passed.add(it) },
                onClosed = { closed.countDown() },
                scheduler = scheduler
            ).open()
            service.nextStream().onCompleted()
            val retry = scheduler.nextRetry()

            channel.shutdown()
            retry.run()

            channel.calls.get() shouldBe 1
            closed.count shouldBe 0
        } finally {
            scheduler.shutdownNow()
            channel.shutdownNow()
        }
    }

    @Test
    fun `closing the observation if the channel refuses the first call`() {
        val channel = BasicChannel(channelToServer())
        channel.refusals.set(1)
        val closed = CountDownLatch(1)
        val observation = ReconnectingObservation(
            channel = channel,
            onAvailable = { passed.add(it) },
            onClosed = { closed.countDown() }
        )
        try {
            shouldThrow<IllegalStateException> { observation.open() }

            closed.count shouldBe 0
        } finally {
            channel.shutdownNow()
        }
    }

    @Test
    fun `not asking again a server that does not provide them`() {
        val port = server.port
        server.stop()
        val unknownCalls = UnknownCalls()
        server = serverAt(port)
            .fallbackHandlerRegistry(unknownCalls)
            .build()
            .start()

        observe()
        Thread.sleep(1_000)

        unknownCalls.count.get() shouldBe 1
    }

    private fun channelToServer(): ManagedChannel =
        ManagedChannelBuilder.forAddress(LOCALHOST, server.port)
            .usePlaintext()
            .build()
}

/**
 * The loopback address that the servers bind and the clients connect to.
 *
 * On macOS, a server listening on all interfaces can share its port with a server of another
 * process that listens on the loopback address, and that server then gets the connections.
 */
private const val LOCALHOST = "127.0.0.1"

/**
 * Returns the builder of a server at the given port of the [LOCALHOST].
 */
private fun serverAt(port: Int): NettyServerBuilder =
    NettyServerBuilder.forAddress(InetSocketAddress(LOCALHOST, port))

/**
 * The service that lets a test control the streams opened by the client.
 */
private class ObservingService : ShardObservingServiceGrpc.ShardObservingServiceImplBase() {

    private val streams = LinkedBlockingQueue<Stream>()

    override fun observeAll(request: Empty, observer: StreamObserver<ShardedWorkAvailable>) {
        streams.add(Stream(observer as ServerCallStreamObserver<ShardedWorkAvailable>))
    }

    /**
     * Returns the next stream that the client opens, waiting for it.
     */
    fun nextStream(): Stream =
        checkNotNull(streams.poll(10, SECONDS)) { "The client opened no stream." }

    /**
     * Checks that the client opens no stream within the given time.
     */
    fun expectNoStream(millis: Long = 500) {
        streams.poll(millis, MILLISECONDS).shouldBeNull()
    }
}

/**
 * The server side of one stream.
 */
private class Stream(
    private val observer: ServerCallStreamObserver<ShardedWorkAvailable>
) : StreamObserver<ShardedWorkAvailable> by observer {

    private val cancelled = CountDownLatch(1)

    init {
        observer.setOnCancelHandler { cancelled.countDown() }
    }

    fun send(shard: ShardIndex) {
        observer.onNext(shardedWorkAvailable { this.shard = shard })
    }

    fun awaitCancelled() {
        cancelled.await(10, SECONDS) shouldBe true
    }
}

/**
 * A channel that supports only the operations that every channel must support.
 *
 * In particular, it does not tell the state of its connection.
 */
private class BasicChannel(private val delegate: ManagedChannel) : ManagedChannel() {

    /**
     * How many calls were requested, including the refused ones.
     */
    val calls = AtomicInteger()

    /**
     * How many of the next calls the channel refuses by throwing an exception.
     */
    val refusals = AtomicInteger()

    override fun <Q : Any, R : Any> newCall(
        method: MethodDescriptor<Q, R>,
        options: CallOptions
    ): ClientCall<Q, R> {
        calls.incrementAndGet()
        check(refusals.getAndUpdate { maxOf(it - 1, 0) } == 0) {
            "The channel refuses the call, as the test requires."
        }
        return delegate.newCall(method, options)
    }

    override fun authority(): String = delegate.authority()

    override fun shutdown(): ManagedChannel = apply { delegate.shutdown() }

    override fun shutdownNow(): ManagedChannel = apply { delegate.shutdownNow() }

    override fun isShutdown(): Boolean = delegate.isShutdown

    override fun isTerminated(): Boolean = delegate.isTerminated

    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean =
        delegate.awaitTermination(timeout, unit)
}

/**
 * A scheduler that runs the attempts to open the stream again only when the test asks,
 * and the checks of the channel as usual.
 */
private class ManualRetries : ScheduledThreadPoolExecutor(1) {

    private val retries = LinkedBlockingQueue<Runnable>()

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
        retries.add(command)
        return super.schedule({ }, 0, NANOSECONDS)
    }

    /**
     * Returns the next attempt to open the stream, waiting for the client to schedule it.
     */
    fun nextRetry(): Runnable =
        checkNotNull(retries.poll(10, SECONDS)) { "The client scheduled no retry." }
}

/**
 * Tasks that occupy every thread of the common pool, as a busy application could.
 */
private class CommonPoolLoad private constructor() {

    private val stopped = AtomicBoolean()

    /**
     * Stops the tasks.
     */
    fun stop() = stopped.set(true)

    companion object {

        /**
         * Starts the tasks, and waits until each of them runs.
         */
        fun start(): CommonPoolLoad {
            val load = CommonPoolLoad()
            val threads = ForkJoinPool.getCommonPoolParallelism()
            val running = CountDownLatch(threads)
            repeat(threads) {
                ForkJoinPool.commonPool().execute {
                    running.countDown()
                    while (!load.stopped.get()) {
                        Thread.sleep(10)
                    }
                }
            }
            running.await(10, SECONDS) shouldBe true
            return load
        }
    }
}

/**
 * Counts the calls of the methods that the server does not have.
 */
private class UnknownCalls : HandlerRegistry() {

    val count = AtomicInteger()

    override fun lookupMethod(
        methodName: String,
        authority: String?
    ): ServerMethodDefinition<*, *>? {
        count.incrementAndGet()
        return null
    }
}
