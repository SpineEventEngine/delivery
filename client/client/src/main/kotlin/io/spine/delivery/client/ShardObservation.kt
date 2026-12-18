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

/**
 * An observation of the shards that have messages to deliver, and that nobody has picked up.
 *
 * Lasts until it is closed. See [DeliveryClient.observeAvailableShards] for the details.
 */
public interface ShardObservation : AutoCloseable {

    /**
     * Ends the observation.
     *
     * No shard is passed to the listener after that, except for one that may be being passed
     * at the moment of this call. Closing the observation again does nothing.
     */
    override fun close()
}
