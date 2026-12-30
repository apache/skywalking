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

# Shows how far a pull request is behind its base branch, and which of its files changed there too.
#
# Usage: pr-gap.sh <base branch> <pull request head> [<tested base>]
#
# <tested base> is the commit of the base branch that a CI run merged the pull request into. What landed after it
# isn't covered by that run, and running it again doesn't help: a re-run tests the same merge, and so does a run that
# waited for approval. So check again right before merging, with the <tested base> that the summary of the run names:
#   git fetch origin master pull/<number>/head:pr-<number>
#   tools/ci/pr-gap.sh origin/master pr-<number> <tested base>
#
# On GitHub Actions the report goes to the job summary, and its first line to an annotation.

set -euo pipefail

if [[ $# -lt 2 || $# -gt 3 ]]; then
    echo "Usage: $0 <base branch> <pull request head> [<tested base>]" >&2
    exit 2
fi

base=$(git rev-parse --verify "$1^{commit}")
head=$(git rev-parse --verify "$2^{commit}")
if [[ $(git rev-parse --is-shallow-repository) == true ]]; then
    echo "This is a shallow clone, which can give a wrong common commit. Run git fetch --unshallow first." >&2
    exit 1
fi
if ! fork_point=$(git merge-base "${base}" "${head}"); then
    echo "No common commit of $1 and $2." >&2
    exit 1
fi

changed_files() {
    git -c core.quotePath=false diff --name-only --no-renames "$1" "$2" | LC_ALL=C sort
}

# The files of the pull request that also changed on the base branch since the given commit.
shared_files() {
    local base_files
    base_files=$(changed_files "$1" "${base}")
    LC_ALL=C comm -12 <(echo "${pr_files}") <(echo "${base_files}") | sed '/^$/d'
}

count_lines() {
    sed '/^$/d' <<< "$1" | wc -l | tr -d ' '
}

pr_files=$(changed_files "${fork_point}" "${head}")
behind=$(git rev-list --count "${fork_point}..${base}")
days=$(( ($(date +%s) - $(git show -s --format=%ct "${fork_point}")) / 86400 ))
shared=$(shared_files "${fork_point}")
shared_count=$(count_lines "${shared}")

level=notice
[[ ${shared_count} -eq 0 ]] || level=warning
headline="Commits behind the base branch: ${behind}. Age of the last common commit in days: ${days}."
headline+=" Changed files that changed there too: ${shared_count} of $(count_lines "${pr_files}")."

report="${headline}"
if [[ ${shared_count} -gt 0 ]]; then
    report+=$'\n\nChanged on both sides:\n\n'"$(sed 's/^/    /' <<< "${shared}")"
fi

if [[ $# -eq 3 ]]; then
    tested=$(git rev-parse --verify "$3^{commit}")
    untested=$(git rev-list --count "${tested}..${base}")
    report+=$'\n\n'"Tested base: ${tested}. Commits that landed after it, which the run doesn't test: ${untested}."
    if [[ ${untested} -gt 0 ]]; then
        level=warning
        headline+=" Commits after the tested base: ${untested}."
        report+=$'\n\n'"$(git log --format='    %h %s' "${tested}..${base}")"
        untested_shared=$(shared_files "${tested}")
        if [[ -n ${untested_shared} ]]; then
            report+=$'\n\nThey change these files of the pull request:\n\n'"$(sed 's/^/    /' <<< "${untested_shared}")"
        fi
    fi
fi

if [[ -n ${GITHUB_STEP_SUMMARY:-} ]]; then
    printf '### Gap to the base branch\n\n%s\n' "${report}" >> "${GITHUB_STEP_SUMMARY}"
    [[ ${behind} -eq 0 ]] || echo "::${level} title=Behind the base branch::${headline}"
else
    echo "${report}"
fi
