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

package io.spine.delivery.demo

import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.kotest.matchers.shouldBe
import io.spine.base.Identifier.newUuid
import io.spine.client.Client
import io.spine.delivery.DeliveryBootstrapper
import io.spine.delivery.client.DeliveryClient
import io.spine.delivery.demo.command.SayHello
import io.spine.delivery.demo.event.SaidHello
import io.spine.delivery.given.DeliveryImage
import io.spine.delivery.given.RequiresDeliveryImage
import io.spine.environment.Tests
import io.spine.server.Application
import io.spine.server.Server
import io.spine.server.ServerEnvironment
import io.spine.server.delivery.Delivery
import io.spine.server.delivery.DeliveryStrategy.newIndex
import io.spine.server.delivery.UniformAcrossAllShards
import io.spine.server.nodeId
import io.spine.server.storage.memory.InMemoryStorageFactory
import io.spine.server.transport.memory.InMemoryTransportFactory
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer

/**
 * Runs the nodes of the demo application against the Delivery server in a Docker container.
 */
@Tag("integration")
@RequiresDeliveryImage
@DisplayName("A node of the demo application should")
internal class DemoNodeSpec {

    private val deliveryServer = GenericContainer(DeliveryImage.dockerImageName())
        .withExposedPorts(8484)
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun connect() {
        deliveryServer.start()
        channel = ManagedChannelBuilder
            .forAddress(deliveryServer.host, deliveryServer.firstMappedPort)
            .usePlaintext()
            .build()
    }

    @AfterEach
    fun disconnect() {
        channel.shutdownNow()
        deliveryServer.stop()
    }

    @Test
    fun `deliver the messages left by a node that stopped`() {
        // This node writes the message, and stops before delivering it.
        Node(channel).use { stopped ->
            stopped.sayHelloTo("Alice")
            workIsWaiting() shouldBe true
        }

        Node(channel).use { node ->
            node.deliverAvailableShards()

            node.nextGreeted() shouldBe "Alice"
            awaitNoWork()
        }
    }

    /**
     * Tells whether the Delivery server holds a message to deliver.
     */
    private fun workIsWaiting(): Boolean =
        DeliveryClient.create(channel).use {
            it.newestMessageToDeliver(SHARD).isPresent
        }

    /**
     * Waits for the delivery to save its results, after which no message is to be delivered.
     */
    private fun awaitNoWork() {
        val deadline = System.nanoTime() + SECONDS.toNanos(10)
        while (workIsWaiting() && System.nanoTime() < deadline) {
            MILLISECONDS.sleep(50)
        }
        workIsWaiting() shouldBe false
    }
}

/**
 * The only shard of the demo application under test.
 */
private val SHARD = newIndex(0, 1)

/**
 * A node of the demo application.
 *
 * @param channel The channel to the Delivery server.
 */
private class Node(private val channel: ManagedChannel) : AutoCloseable {

    private val name = newUuid()
    private val storage = InMemoryStorageFactory.newInstance()
    private val delivery: Delivery = DeliveryBootstrapper.newInstance()
        .withChannel { channel }
        .init(nodeId { value = name })
        .setStrategy(UniformAcrossAllShards.singleShard())
        .setStorageFactory(storage)
        .build()
    private val deliveryClient = DeliveryClient.create(channel)
    private val server: Server = Server.inProcess(name)
        .setApplication(
            Application.newBuilder()
                .setServerEnvironment(environment())
                .add(GreeterContext.builder())
                .build()
        )
        .build()
    private val client: Client
    private val greeted = LinkedBlockingQueue<String>()

    init {
        server.start()
        client = Client.inProcess(name).build()
        client.asGuest()
            .subscribeToEvent(SaidHello::class.java)
            .observe { greeted.add(it.name) }
            .post()
    }

    private fun environment(): ServerEnvironment =
        ServerEnvironment.newBuilder()
            .under(Tests::class.java) {
                it.use(delivery)
                it.use(storage)
                it.use(InMemoryTransportFactory.newInstance())
            }
            .build()

    fun sayHelloTo(person: String) {
        client.asGuest()
            .command(SayHello.newBuilder().setName(person).build())
            .postAndForget()
    }

    /**
     * Starts the deliveries as the demo application does.
     */
    fun deliverAvailableShards() {
        deliveryClient.observeAvailableShards { shard ->
            Thread { delivery.deliverMessagesFrom(shard) }.start()
        }
    }

    /**
     * Returns the name of the next person greeted on this node.
     */
    fun nextGreeted(): String =
        checkNotNull(greeted.poll(20, SECONDS)) { "Nobody was greeted." }

    override fun close() {
        deliveryClient.close()
        client.close()
        server.shutdownAndWait()
    }
}
