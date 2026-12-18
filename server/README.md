Delivery Server
---------------

This module holds the server component of Delivery Server that is written as a plain gRPC
application.

The server is a runnable application that exposes gRPC APIs for working with the delivery.

# Exposed ports

By default, the server is running a gRPC server that is available at port `8484`.

The port may be additionally configured by setting the `PORT` environment variable.

# Storage mode

The server supports 3 storage modes: in-memory, Redis-based, and Hazelcast-based.

In every mode, the messages are stored per shard: each operation on messages costs in proportion to
the shard it touches, or to the single message it names, and never to the whole inbox. Picking up
a shard is exclusive across all the servers that share the storage, with one exception: while
a network split divides a Hazelcast cluster, each part may pick up the same shard, as described
below.

The exclusivity is per worker. The worker that holds a shard may pick it up again, which renews
its session. This lets a worker recover when it loses track of its session: for example, when
the reply to its pick-up is lost, when its release fails, or when it restarts after a failure.
Any other worker is rejected while the session is not stale.

Clients choose the worker IDs. An ID must stay the same across a restart for the worker to
recover its shards. Each unit of work that may run concurrently needs its own ID, because
pick-ups under one ID never exclude each other.

Two rules narrow the window in which a late request can affect the newer requests of the same
worker. First, a release ends only the session it found: if the worker picks the shard up again
while its release is in progress, the newer session stays intact. Second, a pick-up or release
call that is cancelled before the server starts serving it is not served. A call is cancelled,
for example, when its deadline passes or its connection is reset.

The in-memory storage provides the best-possible performance and is used by default.

The Redis storage adds an ability to store the server info in a separate more durable storage. In
order to use Redis storage one must set the `USE_REDIS` environment variable to any value (we check
only the presence of the variable and ignore its value) and also configure the `REDIS_HOST`
environment variable. The latter allows configuring the host where the Redis server should be
accessible by the application. It is also possible to configure the `REDIS_PORT`
environment variable that denotes the port on which Redis is accessible. The port defaults to
`6379`. If the `USE_REDIS` variable is set, but the `REDIS_HOST` is not configured, the server will
stay in in-memory mode. All the servers connected to the same Redis database serve the same
content. Redis 6 or newer is required.

The Hazelcast-based storage adds an ability to start several Delivery Server instances in a
cluster, so that no single server is a point of failure: changes made on one Delivery Server
instance are available for all other instances in the cluster. In order to use Hazelcast storage
one must set the `USE_HAZELCAST` environment variable to any value (we check only the presence of
the variable and ignore its value).

Each shard is kept by one member of the cluster, which applies every operation on the shard
atomically. Another member keeps a backup copy of the shard, which is updated before an operation
completes. When a member leaves, the others keep serving all the data. A completed operation is lost
only after two failures in a row: its backup copy is not updated within Hazelcast's backup timeout
(5 seconds by default), and then the member that holds the shard fails before the backup copy is
updated. When a network split divides the members, each part of the cluster may pick up the same
shard, and when the parts join again, Hazelcast keeps one part's version of each shard.

# Cluster discovery

Delivery servers running in Hazelcast mode find each other by IP multicast under the cluster
name `delivery`. This is configured by the `hazelcast.yaml` resource shipped with the server, and
it works wherever the network carries multicast: a LAN, a Docker or Compose network, or virtual
machines on one private network. Managed serverless platforms such as Cloud Run do not carry
multicast between instances, so instances there stay standalone.

Deployments sharing a network, for example staging and production, should use distinct cluster
names by setting the `HZ_CLUSTERNAME` environment variable.

Hazelcast's cloud auto-detection is switched off on purpose. When it is on, a member running on
an Azure, GCP, AWS, or Kubernetes host selects that platform's discovery, which needs credentials
the server does not have, and starts standalone instead of falling back to multicast.
GitHub-hosted CI runners are Azure virtual machines, which is where this first showed up.

## Cloud discovery

Where multicast is unavailable, the members can discover each other through the cloud provider's
API instead. Implementing this requires:

1. Multicast disabled and exactly one provider join enabled, since Hazelcast refuses to start
   with two discovery mechanisms enabled: `HZ_NETWORK_JOIN_MULTICAST_ENABLED=false` together
   with one of `HZ_NETWORK_JOIN_AZURE_ENABLED=true`, `HZ_NETWORK_JOIN_GCP_ENABLED=true`,
   `HZ_NETWORK_JOIN_AWS_ENABLED=true`, or `HZ_NETWORK_JOIN_KUBERNETES_ENABLED=true`.
2. An identity for the instances that may list the other instances: a managed identity on
   Azure, a service account on GCP, an instance or task role on AWS, or a service account with
   RBAC access to endpoints and pods on Kubernetes.
3. Network rules that allow TCP traffic on port `5701` between the instances.
4. Provider-specific settings, such as a resource group, zones, labels, or a headless service
   name on Kubernetes. The `HZ_*` variables suit single-value switches like the ones above.
   For anything richer, such as a member list or provider-specific keys, use a complete
   Hazelcast configuration file and point the server at it with
   `JAVA_TOOL_OPTIONS=-Dhazelcast.config=/path/to/hazelcast.yaml`. The Jib-built image has a
   fixed entry point, so `JAVA_TOOL_OPTIONS` is the way to pass JVM options to it.

The provider-specific keys are described in the [Hazelcast discovery documentation][hz-discovery].

# Inbound message size

By default, the maximum message size allowed to be received by the server is `4 MiB`.

This can be configured by setting a custom value (in bytes) to the `MAX_INBOUND_MESSAGE_SIZE`
environment variable. Allowed values are in bounds from `1` to `Integer.MAX_VALUE` inclusive.

# Stale shards auto release

`DeliveryShardRegistry` accepts `processingTimeout` upon which the registry can decide if a session
is stale. The check is performed when a session is asked for picking up. If a gap between the
session's last pick-up time and `now()` is strictly more than `processingTimeout`, the session is
considered stale and can be picked up again. The fact of a session "auto-release" is logged to
`WARNING` level.

The processing timeout is read from the `SHARD_PROCESSING_TIMEOUT` env variable. The number of
seconds is expected there. By default, it is 0, which means that the stale-check is not performed at
all.

# Notices of available shards

`ShardObservingService` tells the application nodes which shards have work that nobody has picked
up. A node calls `ObserveAll` and keeps the stream open. Each notice carries the index of one
available shard.

A shard is available if it holds a message in the `TO_DELIVER` status, and a worker that does not
hold the shard could pick it up now. So a shard is not available while a worker holds it, unless its
session is stale as described above.

The server sends a notice:

 * to a node that connects, for every shard available at that time;
 * to all the nodes, when a shard changes and is available after that. A change is a write or
   a removal of messages, a pick-up, or a release. A node receives the notices of one shard at
   least 25 milliseconds apart, so the changes made in the meantime result in one notice. This
   interval cannot be changed;
 * to all the nodes, again and again while the shard stays available. The interval is read from
   the `WORK_REMINDER_SECONDS` env variable, as a whole number of seconds. By default, it is `10`.
   A value that is not a positive whole number stops the server at startup;
 * to all the nodes, when the session of a shard with work becomes stale. This way other nodes take
   over the work of a node that crashed. It requires `SHARD_PROCESSING_TIMEOUT` to be set;
 * to all the nodes, for every available shard, when the storage reports that changes may have been
   missed, for example after a Redis connection is established again.

All the nodes receive the same notices, and a notice reserves nothing. The first node to pick up
the shard delivers its messages, and the others are rejected. With Redis or Hazelcast, a node learns
about the changes made through any server that shares the storage.

If a delivery fails before it saves its results, its messages stay `TO_DELIVER`. Releasing the shard
makes it available, so the nodes are notified at once, and one of them repeats the delivery.
A failure that does not pass is therefore repeated without a pause, unless the application
slows down its deliveries.

When the server shuts down, it completes the streams, and the nodes connect again.

# Shard updates for the admin UI

The Admin Service streams an update of a shard after the shard is picked up or released, and after
its messages change. Each update carries the full current state of its shard: the status, the time
of the last pick-up, and the number of messages, including `0`. Right after the acknowledgement of a
subscription, the subscriber receives the current state of every shard that has a session record or
holds messages. A shard whose index is not set, which only a defective client can write, is never
sent, because an update must carry the index of its shard. `GetShardInfo` leaves such a shard out
for the same reason. When the storage reports that changes may have been missed, for example after a
Redis connection is established again, the state of every such shard is sent again, together with
every shard that a subscriber last saw with messages or picked up.

The updates are throttled per shard: at most one update of a shard is sent per interval, and the
changes made during the interval are sent as one update with the final state. The interval is read
from the `SHARD_UPDATES_INTERVAL_MILLIS` env variable, as a whole number of milliseconds. By
default, it is `25` milliseconds. The value `0` turns the throttling off. A value that is not a
non-negative whole number stops the server at startup.

[hz-discovery]: https://docs.hazelcast.com/hazelcast/latest/clusters/discovery-mechanisms
