client
------

This module holds the Delivery Server client implementation coupled with the plain gRPC
[server](../../server) implementation.

# Delivering the available shards

`DeliveryClient` tells an application node which shards have messages that nobody delivers:

```java
client.observeAvailableShards(
        shard -> executor.execute(() -> delivery.deliverMessagesFrom(shard)));
```

The node learns about the messages written by any node, including those that were written before it
started, or left by a node that stopped. The server repeats its notice while nobody picks up
the shard. If the connection is lost, the client connects again.

- Start observing after the bounded contexts of the application are registered, because the first
  shards arrive at once.
- Run the deliveries on an executor. The listener receives the shards one by one, so it must
  not block.
- If the application creates its own `ManagedChannel`, set `keepAliveTime` of the channel to
  five minutes. Otherwise, the node may not notice that the connection is lost, because
  the stream is silent while there is no work.
- If deliveries may fail for long, slow down the next attempts in the listener or in
  a `DeliveryMonitor`. A shard whose delivery failed becomes available as soon as it is released.

The observation lasts until it is closed, or until its client is closed. It requires a Delivery
Server of version `0.26.0` or newer. See the [server documentation][available-shards] for when
the notices are sent.

[available-shards]: ../../server/README.md#notices-of-available-shards
