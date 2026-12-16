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

package io.spine.delivery

import com.google.protobuf.Message
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.spine.type.isInternal
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Tests that the states of the Delivery entities stay inside the Bounded Context that
 * serves them.
 *
 * An entity state is open to client applications and to other Bounded Contexts,
 * unless its type is marked with the `(internal_type)` option.
 */
@DisplayName("Entity states of Delivery should")
internal class EntityStatesSpec {

    @ParameterizedTest
    @MethodSource("entityStates")
    fun `be internal`(state: Class<out Message>) {
        withClue(state.simpleName) {
            state.isInternal() shouldBe true
        }
    }

    private companion object {

        @JvmStatic
        @Suppress("unused") // Called by JUnit.
        fun entityStates(): List<Class<out Message>> = listOf(
            CurrentShardState::class.java,
            InboxMessageHolder::class.java,
            InboxModifier::class.java,
            SessionsCleaner::class.java,
            ShardSessionRegistry::class.java
        )
    }
}
