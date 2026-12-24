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

import io.spine.dependency.local.CoreJvm
import io.spine.dependency.storage.Redisson
import io.spine.dependency.test.Kotest
import io.spine.dependency.test.Testcontainers

plugins {
    module
}

dependencies {
    api(CoreJvm.server)
    implementation(project(":storage:base"))
    implementation(Redisson.lib)
    testImplementation(Kotest.assertions)
    testImplementation(Testcontainers.lib)
    testImplementation(project(path = ":storage:base", configuration = "testArtifacts"))
}

// The Testcontainers-based suites here (`RedisInboxStoreSpec`, `RedisShardSessionStoreSpec`,
// `RedisMultiNodeSpec`) start a `redis:6-alpine` container. Docker is enforced by the
// `checkDockerAvailable` gate the `module` plugin adds, because `DockerGates.kt` lists this
// module in `dockerDependentModules`.
