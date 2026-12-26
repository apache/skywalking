#!/usr/bin/env bash

# ----------------------------------------------------------------------------
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.
# ----------------------------------------------------------------------------

# Runs a command that downloads something, up to 5 times. The command must be safe to repeat.
# Usage: bash retry.sh <command> [args...]

attempts=5

for attempt in $(seq 1 $attempts); do
  "$@" && exit 0
  status=$?
  if [ "$attempt" -lt "$attempts" ]; then
    echo "attempt $attempt of $attempts failed with exit code $status, retry in $((attempt * 5))s: $*" >&2
    sleep $((attempt * 5))
  fi
done

echo "failed after $attempts attempts: $*" >&2
exit $status
