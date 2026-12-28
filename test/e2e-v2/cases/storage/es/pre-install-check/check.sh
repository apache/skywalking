#!/usr/bin/env bash
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# check.sh <case> [Elasticsearch URL]: checks what the OAPs of docker-compose.yml logged about the installed tables, and
# prints `passed`, or what is wrong.

set -uo pipefail

CHECK='Elasticsearch pre-install check'
SHARDING=${LOGIC_SHARDING:-false}

fail() {
  echo "failed: $*"
  exit 0
}

container() {
  docker ps -aq --filter "label=com.docker.compose.service=$1" | head -1
}

check_log() {
  docker logs "$(container "$1")" 2>&1 | grep "$CHECK"
}

finished() {
  [ "$(docker inspect -f '{{.State.Status}} {{.State.ExitCode}}' "$(container "$1")")" = "exited 0" ] \
    || fail "$1 has not finished"
}

# The tables a clean install plans, as it logged them, one per line.
planned() {
  check_log oap-clean | sed -n 's/.*clean install, none of the [0-9]* planned tables exists: \[\(.*\)\].*/\1/p' \
    | tr -d ' ' | tr ',' '\n' | sort -u
}

# The tables of the namespace `sw`, as Elasticsearch has them. `sw_upgrade_` is the other namespace.
installed() {
  curl -sf "$ES_URL/sw_*/_alias" | yq e -P 'keys | .[]' - | grep -v '^sw_upgrade_' | sed -E 's/^sw_//; s/-[0-9]{8}$//' | sort -u
}

ES_URL=${2:-}

case $1 in
  clean)
    finished oap-clean
    [ "$(check_log oap-clean | wc -l)" -eq 1 ] || fail "$(check_log oap-clean)"
    check_log oap-clean | grep -q 'namespace \[sw\]: clean install' || fail "$(check_log oap-clean)"
    ;;
  restart)
    finished oap-restart
    [ "$(check_log oap-restart | wc -l)" -eq 1 ] || fail "$(check_log oap-restart)"
    check_log oap-restart | grep -q 'namespace \[sw\]: existing environment' || fail "$(check_log oap-restart)"
    check_log oap-restart | grep -q 'Not installed yet: \[.*\]' || fail "$(check_log oap-restart)"
    not_installed=$(check_log oap-restart | sed -n 's/.*Not installed yet: \[\(.*\)\].*/\1/p' | tr -d ' ' | tr ',' '\n' | sort -u)
    [ -n "$(installed)" ] || fail "no installed table"
    missing=$(comm -23 <(planned) <(installed))
    [ "$not_installed" = "$missing" ] || fail "reported as not installed: $not_installed, but missing: $missing"
    # Every other table is installed, but for the functions that no OAL or MAL rule uses.
    if [ "$SHARDING" = true ]; then
      not_installed=$(echo "$not_installed" | grep -vE '^(metrics|meter)-')
    fi
    [ -z "$not_installed" ] || fail "not installed: $not_installed"
    ;;
  no-init)
    [ "$(docker inspect -f '{{.State.Health.Status}}' "$(container oap-no-init)")" = healthy ] \
      || fail "oap-no-init is not ready"
    [ -z "$(check_log oap-no-init)" ] || fail "$(check_log oap-no-init)"
    ;;
  upgrade)
    finished oap-upgrade
    check_log oap-upgrade | grep -q 'namespace \[sw_upgrade\]: existing environment' || fail "$(check_log oap-upgrade)"
    ! check_log oap-upgrade | grep -q 'is not compatible' || fail "$(check_log oap-upgrade)"
    ;;
  tables)
    finished oap-clean
    [ -n "$(planned)" ] || fail "no planned table"
    # Every table of the namespace was planned, so none is missing in the check.
    [ -n "$(installed)" ] || fail "no installed table"
    unplanned=$(comm -13 <(planned) <(installed))
    [ -z "$unplanned" ] || fail "installed but not planned: $unplanned"
    ;;
esac
echo passed
