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
import com.google.common.collect.ImmutableSet;
import com.google.protobuf.Duration;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.Timestamps;
import io.spine.delivery.rejection.ShardAlreadyPickedUp;
import io.spine.delivery.storage.CasOutcome;
import io.spine.delivery.storage.ShardSessionStore;
import io.spine.delivery.storage.Stored;
import io.spine.logging.WithLogging;
import io.spine.server.delivery.ShardIndex;
import io.spine.server.delivery.ShardSessionRecord;
import io.spine.server.delivery.WorkerId;
import kotlin.uuid.Uuid;
import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.protobuf.util.Durations.checkNotNegative;
import static com.google.protobuf.util.Durations.compare;
import static com.google.protobuf.util.Timestamps.between;
import static io.spine.base.Time.currentTime;
import static io.spine.delivery.storage.Shards.tag;
import static java.lang.String.format;
import static java.lang.System.lineSeparator;

/**
 * The registry of the shard indexes along with the worker identifiers,
 * which process the messages corresponding to each index.
 *
 * <p>The session records are kept in a {@link ShardSessionStore}, which several Delivery
 * servers may share. Every read-then-write of a record is a compare-and-set against
 * the record that was read, so each change is atomic across all those servers.
 */
public final class DeliveryShardRegistry implements WithLogging {

    /**
     * How many times an operation tries to change a record before it gives up.
     *
     * <p>An attempt fails when another call changed the record after it was read, or when
     * the write itself failed. After a conflict, a pick usually finds the shard taken by another
     * worker and stops without writing, so a call needs more than a couple of attempts only when
     * something is wrong, such as a store whose writes keep failing. Sixteen attempts are
     * a generous bound, which keeps such a call from trying forever. The number is a choice,
     * not a measurement.
     */
    @VisibleForTesting
    static final int MAX_ATTEMPTS = 16;

    /**
     * The store of the session records.
     */
    private final ShardSessionStore store;

    /**
     * How long a worker may hold a shard before its session is stale, or zero if a session
     * never becomes stale.
     */
    private final Duration processingTimeout;

    /**
     * Creates a new {@code DeliveryShardRegistry} backed by the given store.
     *
     * <p>The given {@code processingTimeout} is used to determine whether a session is stale.
     * Stale sessions are released automatically. Pass {@link Durations#ZERO Durations.ZERO}
     * to disable the stale-check. In this case all picked up sessions will always be considered
     * active until explicitly released by a worker.
     */
    public DeliveryShardRegistry(ShardSessionStore store, Duration processingTimeout) {
        super();
        this.store = checkNotNull(store);
        this.processingTimeout = checkNotNegative(processingTimeout);
    }

    /**
     * Picks up the shard at a given index to process.
     *
     * <p>This action is exclusive across all the servers that share the store, with
     * the exception below: a single shard may be served by a single worker at a given moment
     * of time.
     *
     * <p>The exclusivity is per worker, and clients choose the worker IDs. An ID must stay
     * the same across a restart for the worker to recover its shards. Each unit of work that may
     * run concurrently needs its own ID, because pick-ups under one ID never exclude each other.
     *
     * <p>In case of a successful operation, an instance of {@link DeliveryShardSession}
     * is returned. There are three options when it is successful:
     *
     * <ol>
     *     <li>There is no worker associated with the requested shard.
     *     <li>The requested shard is already held by the given worker. The worker gets the shard
     *     again, and its session is renewed. A worker asks for a shard it holds when it loses
     *     track of its session, for example, when the reply to its pick-up is lost, when its
     *     release fails, or when it restarts after a failure.
     *     <li>The requested shard is already held by another worker, but its processing time
     *     reached {@link #processingTimeout}. Such a session is considered stale
     *     and released automatically.
     * </ol>
     *
     * <p>In case the shard at a given index is already picked up by another worker and
     * has not reached {@linkplain #processingTimeout processing timeout},
     * a {@link ShardAlreadyPickedUp} is thrown.
     *
     * <p>The exclusivity has one exception: a store shared by servers that a network split
     * divides may let each part of them pick the same shard.
     *
     * @param index
     *         the index of the shard to pick up for processing
     * @param worker
     *         the identifier of the worker for which to pick the shard
     * @return the session of shard processing
     * @throws ShardAlreadyPickedUp
     *         if another worker holds the shard, and its session is not stale
     */
    public DeliveryShardSession pickUp(ShardIndex index, WorkerId worker)
            throws ShardAlreadyPickedUp {
        var picked = ShardSessionRecord.newBuilder()
                .setIndex(index)
                .setWorker(worker)
                .setWhenLastPicked(currentTime())
                .build();
        var writeId = Uuid.Companion.random();
        var holder = update(index, writeId, store.read(index),
                            current -> decidePick(current, picked, writeId));
        if (holder != null) {
            throw ShardAlreadyPickedUp.newBuilder()
                    .setShard(index)
                    .setWorker(holder.getWorker())
                    .setWhenPicked(holder.getWhenLastPicked())
                    .build();
        }
        return new DeliveryShardSession(picked, this);
    }

    /**
     * Releases the shard under the given index, if the given worker holds it.
     *
     * <p>Clears the worker of the shard's record only if the given worker holds the shard,
     * and leaves the session of another worker intact. So a worker whose session became stale
     * cannot release the shard that another worker picked after that, even by a late or
     * a repeated request.
     *
     * <p>The release ends only the session it found when it first read the record. If the given
     * worker picked the shard again after that, its newer session is left intact. So a release
     * that stalls after it read the record cannot end the session that its worker started
     * meanwhile. A release that reads the record only after the worker picked the shard again
     * finds the newer session, and ends it.
     *
     * @param index
     *         the index of the shard to release
     * @param worker
     *         the worker that releases the shard
     * @return the {@linkplain ReleaseOutcome outcome} of the release
     */
    public ReleaseOutcome releaseShard(ShardIndex index, WorkerId worker) {
        checkNotNull(index);
        checkNotNull(worker);
        var writeId = Uuid.Companion.random();
        var found = store.read(index);
        var foundWriteId = found != null ? found.getWriteId() : null;
        return update(index, writeId, found,
                      current -> decideRelease(current, worker, writeId, foundWriteId));
    }

    /**
     * Clears up the recorded {@code WorkerId}s from the session records if there was no activity
     * for longer than the passed {@code inactivityPeriod}.
     *
     * <p>It may be handy if an instance of the application hangs or gets killed, so that it
     * is not able to complete the session in a conventional way.
     *
     * @return the released records as they were before the release, each reported by
     *         the only call whose write released it
     */
    public ImmutableSet<ShardSessionRecord> releaseInactiveSessions(Duration inactivityPeriod) {
        checkNotNull(inactivityPeriod);
        var now = currentTime();
        var result = ImmutableSet.<ShardSessionRecord>builder();
        for (var stored : store.readAll()) {
            var index = stored.getRecord()
                              .getIndex();
            var released = update(index, Uuid.Companion.random(), stored,
                                  current -> decideExpiry(current, inactivityPeriod, now));
            if (released != null) {
                result.add(released);
            }
        }
        return result.build();
    }

    /**
     * Tells how soon a worker that does not hold the shard can pick it up.
     *
     * <p>The answer follows the same rules as {@link #pickUp(ShardIndex, WorkerId) pickUp()}:
     *
     * <ul>
     *     <li>If no worker holds the shard, or its session is stale, the shard is free now, and
     *     the time is zero.
     *     <li>If the session can become stale, the time is what remains until then.
     *     <li>If sessions never become stale, the shard is not free until its worker releases
     *     it, so there is no time to return.
     * </ul>
     *
     * <p>The shard may become free earlier, if its worker releases it, or later, if the worker
     * renews its session.
     *
     * @param session
     *         the session record of the shard, or {@code null} if there is none
     * @param now
     *         the current time
     * @return the time after which the shard is free, or an empty {@code Optional} if only
     *         a release can free it
     */
    public Optional<Duration> timeUntilFree(@Nullable ShardSessionRecord session, Timestamp now) {
        checkNotNull(now);
        if (session == null || !hasWorker(session) || isStale(session, now)) {
            return Optional.of(Durations.ZERO);
        }
        if (!sessionsExpire()) {
            return Optional.empty();
        }
        var elapsed = between(session.getWhenLastPicked(), now);
        var remaining = Durations.subtract(processingTimeout, elapsed);
        // A session becomes stale strictly after the timeout.
        return Optional.of(Durations.add(remaining, Durations.fromNanos(1)));
    }

    /**
     * Repeats the decision on the current record of the shard and its write, until
     * the decision needs no write, or the write is applied.
     *
     * <p>After a conflict, decides again on the record that the store reports as current.
     * After a failed write, which may or may not have been applied, reads the record again
     * and decides again on it. A failure of that read fails the call.
     *
     * <p>Only the decision that is carried out runs its follow-up: the one that needs no
     * write, or the one whose write the store confirms.
     *
     * @param <T>
     *         the type of the result, which may be a nullable type
     * @param index
     *         the shard of the record
     * @param writeId
     *         the ID with which every attempt writes, which no other call uses
     * @param initial
     *         the record to decide on first
     * @param decide
     *         decides what to do with the current record of the shard
     * @return the result of the last decision
     * @throws IllegalStateException
     *         if the record keeps changing for {@link #MAX_ATTEMPTS} attempts
     */
    private <T extends @Nullable Object> T update(ShardIndex index,
                                                  Uuid writeId,
                                                  @Nullable Stored initial,
                                                  Function<@Nullable Stored, Decision<T>> decide) {
        var current = initial;
        for (var attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            var decision = decide.apply(current);
            var replacement = decision.replacement();
            if (replacement == null) {
                decision.followUp().run();
                return decision.result();
            }
            CasOutcome outcome;
            try {
                outcome = store.compareAndSet(index, current, replacement, writeId);
            } catch (RuntimeException e) {
                logger().atWarning().withCause(e).log(() -> format(
                        "Writing the session of the shard `%s` failed. Reading it again.",
                        tag(index)));
                current = store.read(index);
                continue;
            }
            if (outcome instanceof CasOutcome.Conflict conflict) {
                current = conflict.getCurrent();
                continue;
            }
            decision.followUp().run();
            return decision.result();
        }
        var message = format("The session of the shard `%s` kept changing for %d attempts.",
                             tag(index), MAX_ATTEMPTS);
        logger().atError()
                .log(() -> message);
        throw new IllegalStateException(message);
    }

    /**
     * Decides what a pick of a shard does with the current record of the shard.
     *
     * <p>Every attempt of the pick writes with the same write ID, which no other call uses.
     * So a record with this ID is the pick's own write, applied by an attempt whose outcome
     * was not known, and the pick succeeds without a write.
     *
     * <p>Otherwise, the pick writes its record if there is no record, if no worker holds
     * the shard, if the picking worker holds it, or if the session of another worker that holds
     * it is stale at the time of the pick. When the picking worker holds the shard, the write
     * renews its session. If the session of another worker is not stale, the pick finishes
     * without a write, with the record of the session.
     *
     * <p>When the picking worker holds the shard, the pick always writes, so the renewed session
     * gets a new write ID. A release in progress then tells it from the session it found.
     *
     * <p>The pick takes its time when it starts. If the stored session was picked at that time
     * or later, for example, by another attempt of the same pick on another server, or by
     * a server whose clock is ahead, the renewal keeps the stored time. So a renewal never
     * moves the session back in time, which would make it stale too early.
     *
     * <p>A renewed session is logged at most once, after the store confirms the write. If a
     * failed write proves to have been applied, the renewal is not logged. A stale session is
     * logged each time the pick decides to take it over.
     *
     * @param current
     *         the current record of the shard, or {@code null} if there is none
     * @param picked
     *         the record that the pick writes
     * @param writeId
     *         the ID with which every attempt of the pick writes
     * @return the decision whose result is the record of the session of the worker that
     *         holds the shard, or {@code null} if the pick took the shard
     */
    private Decision<@Nullable ShardSessionRecord> decidePick(@Nullable Stored current,
                                                              ShardSessionRecord picked,
                                                              Uuid writeId) {
        if (current == null) {
            return Decision.write(picked, null);
        }
        if (current.getWriteId()
                   .equals(writeId)) {
            return Decision.done(null);
        }
        var record = current.getRecord();
        if (!hasWorker(record)) {
            return Decision.write(picked, null);
        }
        if (record.getWorker()
                  .equals(picked.getWorker())) {
            var asRecentAsThisPick = Timestamps.compare(record.getWhenLastPicked(),
                                                        picked.getWhenLastPicked()) >= 0;
            var renewal = asRecentAsThisPick
                          ? picked.toBuilder()
                                  .setWhenLastPicked(record.getWhenLastPicked())
                                  .build()
                          : picked;
            return Decision.write(renewal, null, () -> logRenewed(record));
        }
        var whenPicked = picked.getWhenLastPicked();
        if (hasWorker(record)) {
            if (!isStale(record, whenPicked)) {
                return Decision.done(record);
            }
            logStale(record, whenPicked);
        }
        return Decision.write(picked, null);
    }

    /**
     * Decides what a release of a shard by the given worker does with the current record
     * of the shard.
     *
     * <p>Every attempt of the release writes with the same write ID, which no other call
     * uses. So a record with this ID is the release's own write, applied by an attempt whose
     * outcome was not known, and the result is {@link ReleaseOutcome#RELEASED} without
     * a write.
     *
     * <p>Otherwise, the release clears the worker of the record if the given worker holds
     * the shard in the session that the release found, which results in
     * {@link ReleaseOutcome#RELEASED}. The release finishes without a write in the other cases:
     *
     * <ul>
     *     <li>If no worker holds the shard, the result is {@link ReleaseOutcome#NOT_PICKED_UP}.
     *     <li>If another worker holds it, the result is
     *     {@link ReleaseOutcome#HELD_BY_ANOTHER_WORKER}.
     *     <li>If the given worker holds it, but the record is not the one that the release
     *     found, the worker picked the shard again in the meantime. The result is
     *     {@link ReleaseOutcome#RENEWED}, so the newer session stays intact.
     * </ul>
     *
     * @param current
     *         the current record of the shard, or {@code null} if there is none
     * @param worker
     *         the worker that releases the shard
     * @param writeId
     *         the ID with which every attempt of the release writes
     * @param foundWriteId
     *         the write ID of the record that the release found when it first read the record,
     *         or {@code null} if there was no record
     * @return the decision whose result is the outcome of the release
     */
    private static Decision<ReleaseOutcome> decideRelease(@Nullable Stored current,
                                                          WorkerId worker,
                                                          Uuid writeId,
                                                          @Nullable Uuid foundWriteId) {
        if (current == null) {
            return Decision.done(ReleaseOutcome.NOT_PICKED_UP);
        }
        if (current.getWriteId()
                   .equals(writeId)) {
            return Decision.done(ReleaseOutcome.RELEASED);
        }
        var record = current.getRecord();
        if (!hasWorker(record)) {
            return Decision.done(ReleaseOutcome.NOT_PICKED_UP);
        }
        if (!record.getWorker()
                   .equals(worker)) {
            return Decision.done(ReleaseOutcome.HELD_BY_ANOTHER_WORKER);
        }
        if (!current.getWriteId()
                    .equals(foundWriteId)) {
            return Decision.done(ReleaseOutcome.RENEWED);
        }
        return Decision.write(cleared(current), ReleaseOutcome.RELEASED);
    }

    /**
     * Decides what a release of inactive sessions does with the current record of a shard.
     *
     * <p>The release clears the worker of the record if the session has a worker, and has
     * lasted at least the given period. Otherwise, the release finishes without a write.
     *
     * @param current
     *         the current record of the shard, or {@code null} if there is none
     * @param inactivityPeriod
     *         the shortest duration of an inactive session
     * @param now
     *         the time of the release
     * @return the decision whose result is the released record as it was before
     *         the release, or {@code null} if there is no released record to report
     */
    private static Decision<@Nullable ShardSessionRecord> decideExpiry(@Nullable Stored current,
                                                                       Duration inactivityPeriod,
                                                                       Timestamp now) {
        if (current == null || !isInactive(current.getRecord(), inactivityPeriod, now)) {
            return Decision.done(null);
        }
        return Decision.write(cleared(current), current.getRecord());
    }

    /**
     * Returns the stored record without its worker.
     */
    private static ShardSessionRecord cleared(Stored stored) {
        return stored.getRecord()
                     .toBuilder()
                     .clearWorker()
                     .build();
    }

    /**
     * Logs that the worker that holds the shard of the session picked it up again.
     */
    private void logRenewed(ShardSessionRecord session) {
        logger().atDebug()
                .log(() -> format(
                        "Shard %d was picked up again by the worker that holds it." +
                                " The session is renewed.",
                        session.getIndex()
                               .getIndex()));
    }

    /**
     * Logs that the stale session is released, with how long it lasted.
     */
    private void logStale(ShardSessionRecord session, Timestamp now) {
        var processingTime = between(session.getWhenLastPicked(), now);
        var logMessage = String.join(
                lineSeparator(),
                format("Shard %d reached the processing timeout and was released automatically.",
                       session.getIndex()
                              .getIndex()),
                format("Processing time: %d seconds.", processingTime.getSeconds()),
                format("Configured threshold: %d seconds.", processingTimeout.getSeconds()));
        logger().atWarning()
                .log(() -> logMessage);
    }

    /**
     * Tells whether strictly more than the processing timeout has passed since the session
     * started, and the timeout is set.
     */
    private boolean isStale(ShardSessionRecord session, Timestamp now) {
        if (!sessionsExpire()) {
            return false;
        }
        var elapsed = between(session.getWhenLastPicked(), now);
        return compare(elapsed, processingTimeout) > 0;
    }

    /**
     * Tells whether a session becomes stale with time.
     */
    private boolean sessionsExpire() {
        return processingTimeout.getSeconds() != 0;
    }

    /**
     * Tells whether the session has a worker, and has lasted at least the given period.
     */
    private static boolean isInactive(ShardSessionRecord session,
                                      Duration inactivityPeriod,
                                      Timestamp now) {
        if (!session.hasWorker()) {
            return false;
        }
        var elapsed = between(session.getWhenLastPicked(), now);
        return compare(elapsed, inactivityPeriod) >= 0;
    }

    /**
     * Tells whether a worker holds the shard of the record.
     */
    private static boolean hasWorker(ShardSessionRecord record) {
        return !WorkerId.getDefaultInstance()
                        .equals(record.getWorker());
    }
}
