# Mark the entity states of Delivery with `(internal_type)`

Issue: https://github.com/SpineEventEngine/delivery/issues/88

## Goal

Move to the latest published `local/` dependencies, adapt to the API changes of Base and
CoreJvm, and keep the entity states of Delivery inside their Bounded Context.

## Dependencies

`./config/pull` brought most of the versions. These are newer than in `config`:

| Dependency | `config` | Here |
|---|---|---|
| Base | `2.0.0-SNAPSHOT.474` | `2.0.0-SNAPSHOT.477` |
| Compiler | `2.0.0-SNAPSHOT.102` | `2.0.0-SNAPSHOT.111` |
| CoreJvm | `2.0.0-SNAPSHOT.980` | `2.0.0-SNAPSHOT.1080` |
| CoreJvm Compiler | `2.0.0-SNAPSHOT.128` | `2.0.0-SNAPSHOT.131` |
| Validation | `2.0.0-SNAPSHOT.476` | `2.0.0-SNAPSHOT.480` |

## Adapting to Base and CoreJvm

- `(type_url_prefix)` is ignored since Base `.475`, so it is removed from the proto files.
- `TypeUrl` is deprecated; the tests use `TypeName`. `InboxId.type_url` is now `type_name`,
  with the same field number.
- `AbstractDeliveryBootstrapper.init()` takes a `NodeId`. It used to come from the global
  `ServerEnvironment`, which no longer exists.
- The catch-ups used to go to the storage factory of that environment too. Their storage belongs
  to the application, so the bootstrapper does not create it: the application calls
  `DeliveryBuilder.setStorageFactory()` or `setCatchUpStorage()`. Since CoreJvm `.1070`,
  `build()` throws an exception if it calls neither.
- `InboxMessage.context` is required, but Spine 1.x clients do not send it. The server never
  validates the messages it stores, and `InboxServiceSpec` now covers this.
- The demo builds a `ServerEnvironment` and an `Application` of its own.

## Entity states

All five states of `model` are `(internal_type)`: `CurrentShardState`, `InboxMessageHolder`,
`InboxModifier`, `SessionsCleaner`, and `ShardSessionRegistry`. The two projections were open
by default before CoreJvm `.870`. Only the Spine-based server and its client, both removed in
July 2026, read them. The current clients use the gRPC services instead.

The `Greeter` state of `client/demo` was hidden as an aggregate, so it is marked too.

## Status

Implemented. Delete this file when the branch merges to `master`.
