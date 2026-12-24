#!/usr/bin/env bash

# Copyright 2026 CodeMatters, Lda.
#
# Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
# except in compliance with the License. You may obtain a copy of the License at
#
# https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software distributed under
# the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
# either express or implied. See the License for the specific language governing permissions
# and limitations under the License.

##########################################################################################
# Starts Redis docker container with a default Redis 6379 port exposed to the localhost. #
##########################################################################################

CONTAINER_NAME="${CONTAINER_NAME:-delivery-server-redis}"
REDIS_IMAGE="${REDIS_IMAGE:-redis:6-alpine}"

echo "Starting Redis docker image '${REDIS_IMAGE}' in a '${CONTAINER_NAME}' docker container."
docker run --rm --name "${CONTAINER_NAME}" -p 6379:6379 -d "${REDIS_IMAGE}"
