# Observe shard availability through the Delivery Server's gRPC

## Context

An application node learns about work only from its own writes: `Delivery` calls its local
`ShardObserver`s after it stores a message. So pending messages wait for the next write if the node
that wrote them goes down, if the worker holding the shard crashes, or if the messages were stored
before any node started.

SpineTS solved this in [spine-ts#28](https://github.com/SpineEventEngine/spine-ts/pull/28) with
`ShardObservingService.ObserveAll`: the server streams the index of every free shard that has
messages to deliver. This change brings the same RPC to the JVM server, and an observing method
to the JVM client.

**Decided:** the client observes and reconnects. The application runs the deliveries.

## The contract

Add `ShardObservingService` and `ShardedWorkAvailable` to
`grpc-api/src/main/proto/spine/delivery/message_delivery.proto`, with the same names, field numbers,
and documented behavior as in SpineTS, so that clients of either platform work with either server.
Nothing existing changes, so Spine 1.x clients are not affected.

A shard is **available** if it has a `TO_DELIVER` message and a new worker could pick it up now.
The server sends a notice:

| When | Notice |
|---|---|
| A node connects | every available shard; no acknowledgment, silence if there are none |
| A shard changes (write, removal, pick-up, release) and is available | sent to all the observers, at most one per shard per 25 ms |
| A shard stays available | repeated every 10 s; further writes do not postpone it |
| A session exceeds `SHARD_PROCESSING_TIMEOUT` | sent at that moment |
| A store reports missed changes | every available shard |

The session timeout row goes beyond the SpineTS text. `pickUp()` already gives a stale shard to
another worker, but today nobody is told, so the work of a crashed node would stay unnoticed.

A notice reserves nothing. Two nodes may race, and `PickShard` decides.

## Server

1. **Stores** (`storage/base`, `redis`, `hazelcast`). `InboxStore` gets two queries which do not read
   the messages: `shardsToDeliver()`, and `shardsToDeliver(shards)` for a batch.
   - In memory: a property of `ShardInbox`, next to `newestToDeliver()`.
   - Redis: `ZCARD` of `pendingKey` in one batch, following `countAll()`.
   - Hazelcast: a new reading processor with the next free `ClassId`, following `CountMessages`.
2. **Shared change feed.** `ShardUpdateSender.kt` already has what is needed: store subscriptions,
   per-shard throttling on one thread, retries with backoff, and recovery from missed changes.
   Extract that into an internal `ShardChangeFeed`, used by both senders. The behavior of the admin
   updates does not change, and `ShardUpdateSenderSpec` must pass unmodified.
3. **`AvailableShardSender`** (Kotlin, `server/grpc`). Checks the changed shards in one batch, sends
   the notices, and remembers when to check each shard again: at the next reminder, or when its
   session becomes stale.
   - A slow observer gets no growing queue: while its stream is not ready, its shards wait in a set,
     and are checked again before they are sent.
   - Without observers, it reads nothing and schedules nothing.
4. **Staleness rule.** `DeliveryShardRegistry` exposes the check that `decidePick` uses, so "available"
   and "can be picked up" cannot diverge.
5. **`ShardObservingService`**, registered in `DeliveryServerApp` and `HealthService`. The reminder
   interval comes from the optional `WORK_REMINDER_SECONDS` (default 10, positive whole number),
   the same name as in SpineTS.
6. **Shutdown.** The server completes the open streams when it shuts down. Otherwise every connected
   node would make the shutdown wait for its 5-second timeout.

With Redis or Hazelcast, each server tells its own observers about the changes made through any server.

## Client

`DeliveryClient` gets one method:

```java
ShardObservation observeAvailableShards(Consumer<ShardIndex> onAvailable)
```

- `ShardObservation` is `AutoCloseable`; closing it, or the client, ends the observation.
- The stream is reopened after any disconnect, waiting from 100 ms up to 30 s between attempts.
  Each connection starts with a fresh scan, so missed notices need no replay.
- If the server does not have the RPC (`UNIMPLEMENTED`), the observation stops and logs an error.
- The listener is called for one shard at a time and must not block. Its exceptions are logged.
- A channel created by the client gets a keep-alive, as a silent stream cannot otherwise tell
  an idle server from a dead connection. The docs tell the owners of their own channels to do the same.

An application connects the two in one statement:

```java
client.observeAvailableShards(
        shard -> executor.execute(() -> delivery.deliverMessagesFrom(shard)));
```

The demo (`ContextAwareServlet`) switches from its `AsyncLocalObserver` to this.

## A consequence to know about

If a delivery run fails before it saves its results, the messages stay `TO_DELIVER`. The release
makes the shard available, so the server announces it at once, and a node runs it again. Today such
a shard waits for the next write. A message that always fails this way is therefore retried
continuously. The contract requires this and SpineTS does the same, as the server cannot tell
a failed run from a late message. Applications can slow down the retries in their listener or
`DeliveryMonitor`, as the documentation of the server and the client tells.

## Tests

- **Stores:** new cases in `InboxStoreContract`, which all three stores run.
- **`AvailableShardSenderSpec`:** each row of the table above; a picked shard is silent; removing
  the last message stops the reminders; a delivered message that is still stored is not work; a late
  message is announced after a release; a slow, failing, or cancelled observer; a failing store.
- **Server over gRPC:** connect, notice, pick up, release; the reminder setting; a prompt shutdown
  with an open stream.
- **Client:** reconnecting, `UNIMPLEMENTED`, closing, a throwing listener.
- **`client/integration-test`:** an observer of one server hears of a write made through another;
  a second node delivers the messages that a stopped node left behind.

## Verification

- `./gradlew clean build dokkaGenerate`, with Docker running, so that the Redis, Hazelcast, and
  multi-server suites run against the image built from this tree.
- Run the demo against a local server: post greetings, then stop a node while messages are pending,
  and check that another node delivers them.
- Review the diff with the `kotlin-engineer`, `spine-code-review`, and `review-docs` reviewers.

## Out of scope

Starting deliveries automatically from `DeliveryBootstrapper`, a limit of concurrent deliveries,
and changes in `core-jvm`.
