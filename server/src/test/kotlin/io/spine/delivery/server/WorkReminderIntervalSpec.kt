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

package io.spine.delivery.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Duration
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("The interval of the work reminders should")
internal class WorkReminderIntervalSpec {

    @Test
    fun `be 10 seconds when the variable is not set`() {
        DeliveryServerApp.workReminderInterval(null) shouldBe Duration.ofSeconds(10)
        DeliveryServerApp.workReminderInterval("") shouldBe Duration.ofSeconds(10)
    }

    @Test
    fun `be the given number of seconds`() {
        DeliveryServerApp.workReminderInterval("3") shouldBe Duration.ofSeconds(3)
    }

    @Test
    fun `reject a value that is not a positive whole number, naming the variable`() {
        for (value in listOf("0", "-1", "10s", "2.5", "99999999999")) {
            val error = shouldThrow<IllegalArgumentException> {
                DeliveryServerApp.workReminderInterval(value)
            }
            error.message shouldContain DeliveryServerApp.WORK_REMINDER_VARIABLE
        }
    }
}
