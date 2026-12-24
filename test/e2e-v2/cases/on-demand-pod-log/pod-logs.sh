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

# Reads the logs of the Pod demo-shop through OAP and prints a summary in JSON.
#
#   pod-logs.sh containers                       the GraphQL query listContainers
#   pod-logs.sh graphql <container> [condition]  the GraphQL query ondemandPodLogs
#   pod-logs.sh stream <container> [condition]   the streaming query, until it ends. FOLLOW=true follows the log
#   pod-logs.sh follow-running <container>       follows the log for a few seconds and leaves before the stream ends
#
# [condition] is a JSON object with more fields of the condition. HTTP is a curl option that chooses the HTTP version.

set -e -o pipefail
export PATH=/tmp/skywalking-infra-e2e/bin:$PATH

api=$1
container=$2
more=$3
[ -n "$more" ] || more='{}'

oap="http://${service_skywalking_oap_host}:${service_skywalking_oap_12800}"
# The base64 of the service name, 1 for a real service, and the base64 of the instance name. Both names are demo-shop.
instance="ZGVtby1zaG9w.1_ZGVtby1zaG9w"

post() {
  local path=$1 body=$2
  shift 2
  curl -sS "${HTTP:---http1.1}" "$@" -X POST -H 'Content-Type: application/json' -d "$body" "$oap$path"
}

graphql() {
  post /graphql "$(jq -nc --arg query "$1" --argjson condition "$2" '{query: $query, variables: {condition: $condition}}')"
}

condition() {
  jq -nc --arg instance "$instance" --arg container "$container" --argjson more "$more" \
    --arg start "$(date -u -d '-30 minutes' '+%Y-%m-%d %H%M')" --arg end "$(date -u '+%Y-%m-%d %H%M')" \
    '{serviceInstanceId: $instance, container: $container, duration: {start: $start, end: $end, step: "MINUTE"}} + $more'
}

stream_request() {
  jq -nc --argjson condition "$(condition)" --argjson follow "$1" '{condition: $condition, follow: $follow}'
}

case $api in
containers)
  graphql 'query ($condition: OndemandContainergQueryCondition) {
             listContainers(condition: $condition) { errorReason containers } }' \
    "{\"serviceInstanceId\":\"$instance\"}" | jq '.data.listContainers'
  ;;
graphql)
  graphql 'query ($condition: OndemandLogQueryCondition) {
             ondemandPodLogs(condition: $condition) { errorReason logs { timestamp contentType content } } }' \
    "$(condition)" | jq '.data.ondemandPodLogs'
  ;;
stream)
  # A refusal is one JSON object without a header.
  post /query/stream/pod-logs "$(stream_request "${FOLLOW:-false}")" -N | jq -s '
    if .[0].header then {
      source: .[0].header.source,
      logs: [.[].log | select(. != null) | {timestamp, contentType, content}],
      end: .[-1]
    } else .[0] end'
  ;;
follow-running)
  since=$(date +%s)
  # curl exits with 28 when the time is over. The stream has not ended then, so what it printed was sent line by line.
  { post /query/stream/pod-logs "$(stream_request true)" -N --max-time 6 || [ $? -eq 28 ]; } |
    jq -s --argjson since "$since" '
      [.[].log | select(. != null)] as $logs
      | [$logs[].content | capture("^\\[ticker\\] tick (?<n>[0-9]+)$").n | tonumber] as $ticks
      | {
          source: .[0].header.source,
          newLines: ([$logs[] | select(.timestamp >= $since * 1000)] | length >= 3),
          noneMissing: ($ticks == [range($ticks[0]; $ticks[0] + ($ticks | length))]),
          ended: any(.[]; has("trailer") or has("error"))
        }'
  ;;
*)
  echo "unknown command: $api" >&2
  exit 1
  ;;
esac
