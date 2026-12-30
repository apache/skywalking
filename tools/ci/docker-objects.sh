#!/usr/bin/env bash

#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#


# Lists the containers, networks, volumes, images, builders and kind clusters of this Docker, one in each line, with
# the ID where there is one. It changes nothing.
#
# Usage: docker-objects.sh [<earlier list>]
#
# Before a local run, write the list to a file. After it, give that file to the script, and it lists only what is new:
#   tools/ci/docker-objects.sh > docker-before.txt
#   tools/ci/docker-objects.sh docker-before.txt
#
# It fails when a part of the list can't be read, because a missing part looks like nothing was left behind. The last line
# says that the list is complete, so that one that was cut off, such as on a full disk, isn't taken for a whole one.

set -euo pipefail

if [[ $# -gt 1 ]]; then
    echo "Usage: $0 [<earlier list>]" >&2
    exit 2
fi
complete="end of the list"
if [[ $# -eq 1 && $(tail -n 1 "$1") != "${complete}" ]]; then
    echo "$1 is no complete list of an earlier run of this script." >&2
    exit 1
fi

containers=$(docker ps -a --no-trunc --format 'container {{.Names}} {{.ID}}')
networks=$(docker network ls --no-trunc --format 'network {{.Name}} {{.ID}}')
volumes=$(docker volume ls --format 'volume {{.Name}}')
# Without --all, Docker 29 leaves out the images that have lost their tag to a newer build.
images=$(docker images --all --no-trunc --format 'image {{.Repository}}:{{.Tag}} {{.ID}}')
builders=$(docker buildx ls)
builders=$(awk 'NR > 1 && /^[^ ]/ { sub(/\*$/, "", $1); print "builder", $1 }' <<< "${builders}")
# From the containers, because the e2e tool creates clusters without the kind command.
clusters=$(docker ps -a --filter label=io.x-k8s.kind.cluster \
    --format 'kind-cluster {{.Label "io.x-k8s.kind.cluster"}}' | LC_ALL=C sort -u)

list=$(printf '%s\n' "${clusters}" "${builders}" "${containers}" "${networks}" "${volumes}" "${images}" | sed '/^$/d')
if [[ $# -eq 0 ]]; then
    printf '%s\n' "${list}" "${complete}"
    exit
fi
# A build that takes over a tag leaves the image that had it as <none>. That image was there before.
awk 'NR == FNR { earlier[$0]; if ($1 == "image") id[$3]; next }
     !($0 in earlier) && !($1 == "image" && $2 ~ /<none>$/ && $3 in id)' "$1" - <<< "${list}"
