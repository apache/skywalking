---
name: review-pr
description: Review an Apache SkyWalking pull request - the tradeoffs the project has accepted, what a change has to prove, the GraalVM distro impact, which tests to run locally, and how a maintainer merges on a local run when GitHub Actions is blocked. Use when reviewing a pull request, deciding whether it can be merged, or replacing a blocked CI run.
argument-hint: "<PR number>"
---

# Review a pull request

For reviewers and maintainers. The first four sections apply to every review. [Fix small things yourself](#fix-small-things-yourself)
and [Merge on a local run](#merge-on-a-local-run) are for maintainers only.

An agent that uses this skill reports to the person it works for. It posts a comment, approves, sets a status, merges or
cancels only when that person said so for this pull request.

## 1. Before you read the code

```bash
N=<number>
gh pr view $N --json title,body,mergeable,reviewDecision,headRefOid,files
git fetch origin master pull/$N/head:pr-$N
tools/ci/pr-gap.sh origin/master pr-$N      # how far it is behind, and which of its files changed on master too
```

- **A conflict** has to be solved by the author first. Don't spend CI time on it.
- **Far behind, or files that changed on both sides:** read both changes. A clean text merge doesn't prove that they work
  together. Run the tests of the shared area on the merge of both.
- **The description** states the user-visible effect, breaking changes and the upgrade step. Check each against the diff.
  The changelog is written from them at release time, so a pull request doesn't edit `changes.md`.
- **Tests:** a regression test has to fail without the change. Check that CI really runs it.

## 2. Tradeoffs the project has accepted

These are decisions, not defects. Don't ask a contributor to change them, and decline a pull request that only does so.

| Tradeoff | What we accept for it | Still a bug |
|---|---|---|
| **OAP nodes aren't kept in sync.** They agree after the next timer or cache expiry: cluster list, network aliases and profiling tasks 10 s, runtime rules 30 s, dynamic configuration and continuous profiling policies 60 s. | Nodes answer differently for that time. No locks, broadcasts or invalidation across nodes to shorten it. | Nothing ever corrects the difference. A new call between nodes on the receive path. |
| **Metrics persistence trusts the memory of its node,** because one entity goes to one node. | Some points of a minute can be lost when a read or write fails or the cluster changes. No extra buffer, copy or read in every flush to cover that. | Wrong values without a failure or a cluster change. |
| **Records are written once:** traces, logs, profiling data and tasks. | They are lost when the write fails. No retry, and no copy in memory. | They are lost although the write succeeded. |
| **A streaming query needs a storage that streams.** | Other storages answer 501, and the client uses the existing query API. OAP doesn't imitate a stream by paging. | A 501 that comes after the storage was queried. |
| **The Zipkin support stays as it is.** OTLP is recommended for new scenarios. | No change for data that no real tracer sends. | A serious bug with data of a real tracer that follows Zipkin's instrumentation rules. |
| **OAP runs in English,** set in the first statement of `OAPServerBootstrap.start()`. | No `Locale.ROOT` or `Locale.ENGLISH` in single calls. | That statement isn't the first one any more. |
| **Keeping secrets out of the logs is best effort.** | No proof that no leak is left. | A change that logs a password, a token or a URL that carries one, also through `toString()` or an exception. |
| **Benchmarks are started by hand.** | No benchmark in the unit tests or in CI. | A benchmark whose class name matches the patterns of Surefire or Failsafe. |
| **The GraalVM distro follows this repo.** | A change that the distro can't take yet is merged. | The description doesn't state the impact. |
| **Cases that don't happen in practice** aren't handled. | A reviewer names the agent, the setting or the request that leads to the case, or drops the finding. | |

Where they come from: [node sync](https://github.com/apache/skywalking/pull/14503),
[metrics persistence](https://github.com/apache/skywalking/pull/14519#issuecomment-8178208567),
[streaming](https://github.com/apache/skywalking/issues/14396),
[Zipkin](https://github.com/apache/skywalking/pull/14479#issuecomment-8143817838),
[locale](https://github.com/apache/skywalking/pull/14384),
[secrets](https://github.com/apache/skywalking/pull/14462#issuecomment-8117270572),
[benchmarks](https://github.com/apache/skywalking/pull/14463).

## 3. What a change has to prove

| The change touches | Ask for |
|---|---|
| A hot path or a shared library | A benchmark before and after with the same data, threads and warm-up: throughput, tail latency, allocation, I/O. Also what it costs when nothing fails. |
| A lock | The failure that needs it, its scope, and a concurrent test. |
| Threads, executors, queues, callbacks | What happens when it is full, cancelled or shut down. No blocking work on an event loop. For a bounded queue, that work taken in a batch still counts until it is done. |
| A protocol, an API, a setting or stored data | Every breaking change by name with its upgrade step, old and new nodes in one cluster, and each supported storage with existing data. |
| A setting | It takes effect: a test with the default and one with another value. Name, default and docs agree. |
| OAL, MAL, LAL or TAL rules | Exact expected values, with units, several cores or instances, and missing values. |
| Service names, groups, or names resolved from addresses | The same name in storage, span listeners, records and queries, for native and Zipkin traces. Equal short names in two namespaces, and a node that knows only one of them. |
| Failure handling | A test that makes one part fail, and shows that the rest goes on. |
| Collected content or credentials | Off by default where it is sensitive, and bounded. |
| A dependency or a copied file | Its source, a fixed version, its license and the notices. |

**When the code and the docs differ,** find out which it is: a **regression** breaks what the docs say, an **expansion** adds to
it and may cost performance, and a **docs chore** changes no behavior. The first two are for a maintainer to decide.

**A comment on the pull request** gives a real case: the input, what happens now, and what should happen. Confirm it in the
code first. Show the effect of a setting, a query or an API as a diff of the result.

### GraalVM distro impact

Use the [`graalvm-distro-impact` skill](../graalvm-distro-impact/SKILL.md), section "When reviewing a change", on the diff of
this pull request alone. Then compare the result with the item in the description: exactly one box is checked, and an impact
names the class, engine, setting or file. A wrong or missing item is a finding. The impact itself never blocks the merge.

## 4. What to run locally

CI runs everything. Run a part yourself when the pull request is far behind, when it changes what
[section 3](#3-what-a-change-has-to-prove) lists, or when a job failed and its log doesn't show why.

| Changed | Run |
|---|---|
| Any Java code | `compile`, `license` and `test` skills: checkstyle, headers, and the unit tests of the module and of those that use it |
| `server-core`, `server-library`, a DSL compiler | All unit and integration tests, and one E2E case for each kind of data that passes the change. For cluster code also `cluster/*` |
| A storage plugin | Its integration tests, with the slow ones for Elasticsearch, and the E2E cases of all kinds of data on that storage |
| A receiver, fetcher or analyzer, or its rules | The E2E case of that feature, on BanyanDB and one other storage if it has both |
| A query plugin | The E2E cases that query through it, such as `promql`, `logql`, `traceql`. For GraphQL, one case for each kind of data |
| `application.yml` | `storage/mysql`, which compares the whole config dump, and `storage/banyandb` for the settings of BanyanDB |
| Istio, Cilium, Rover | The kind cases of that feature, with the versions that the workflow lists |

### Which E2E cases you may skip

**Skip a case only when the change can't affect it.** A case is a pipeline: the data it sends, the receiver, the analysis, the storage,
and the queries that it checks. Follow the callers of the changed code to see which pipelines it is in.

- **In no part of the pipeline of a case:** skip the case.
- **In a few pipelines,** such as one receiver or one rule file: run all these cases.
- **In nearly every pipeline,** such as the internals of GraphQL, `server-core` or the DSL compilers: you don't need every case, because
  most of them send the same kinds of data through the same code. Run one case for each kind of data that passes the changed code:

  | Data | Case, all on BanyanDB |
  |---|---|
  | Traces, services, instances, endpoints, topology, OAL metrics | `storage/banyandb` |
  | Meters (MAL), and metric expressions (MQE) | `meter`, `mqe` |
  | Logs | `log/banyandb` |
  | OTLP traces, top N records (TAL) | `otlp-traces/native/banyandb` |
  | Zipkin traces | `zipkin/banyandb` |
  | Browser metrics and error logs | `browser` |
  | Events, alarms | `event/banyandb`, `alarm/banyandb` |
  | AI agent conversations | `ai-agent/banyandb` |
  | Profiling | `profiling/trace/banyandb`, `profiling/async-profiler/banyandb`, `profiling/pprof/banyandb`, and `profiling/ebpf/oncpu/banyandb` (kind) |
  | UI templates | `ui-management/banyandb` |

- **When the storage, the Java version, the cluster, or the version of Istio or Kubernetes matters to the change,** run the cases for each
  of them that it touches, too. A changed query of a DAO needs the storage of that DAO.
- **When you can't tell** whether a case is affected, run it.

No E2E case checks the service hierarchy or the GraphQL health query. When the change is in their code, query them by hand.

The [`run-e2e` skill](../run-e2e/SKILL.md) says how to run a case on Linux and macOS. The names of all jobs, with their
environment, are in `.github/workflows/skywalking.yaml`.

## Fix small things yourself

For maintainers. When the review leaves only small things, don't send the pull request back, and don't wait for another CI round.
Push the fix to its branch, merge, and cancel the CI run that the push started.

**It is small** when the push changes only:

- docs, such as a wrong word, a broken link or an outdated page, and a conflict in `changes.md`
- comments and Javadoc
- a nit that can't change what the program does, such as an empty line or the order of imports

**It is not small,** and needs its tests first, when it changes:

- a statement, a name, a log message, a default, a dependency, a workflow or a test
- a rule file (OAL, MAL, LAL, TAL, hierarchy), also only a comment in it: tests and generated class names contain its line numbers
- a doc that a unit test reads: `oal.md`, `mal.md`, `lal.md`, `tal.md` and `service-hierarchy-configuration.md` in
  `docs/en/concepts-and-designs/`. Run the test that names the page first: `git grep -l '<page>' -- '*Test.java'`

**The commit before the push must have passed CI.** Your fix adds nothing to test, but it doesn't replace a run that never passed.

```bash
PASSED=<head commit before your push, with a green Required>
# commit the fix on pr-$N, then check it before anything leaves your machine:
SHA=$(git rev-parse pr-$N)
changed_lines() { git diff "origin/master...$1" | grep '^[-+]'; }
diff <(changed_lines $PASSED) <(changed_lines $SHA)         # only what the first list allows
./mvnw -B -q checkstyle:check && license-eye header check   # when a source file changed; also compile its module

git push https://github.com/<author>/skywalking.git pr-$N:<branch of the pull request>
gh pr review $N --approve                          # the push has dismissed the approval
gh api repos/apache/skywalking/statuses/$SHA -f state=success -f context=Required \
  -f description="Docs and comments only since ${PASSED:0:10}, which passed" -f target_url=<link of the run that passed>
gh pr merge $N --squash --match-head-commit "$SHA" --subject "<title> (#$N)" --body-file message.txt
for run in $(gh run list --commit "$SHA" --json databaseId,status --jq '.[] | select(.status != "completed") | .databaseId'); do
  gh run cancel $run                               # only after the merge
done
```

- **Say on the pull request** in one sentence what you pushed, so that the author sees it.
- **Write the squash message yourself,** see [step 6](#steps) of a merge on a local run.
- **To solve a conflict in a doc or in `changes.md`,** you merge all of `master` into the branch. Check the gap to the commit of `master`
  that the passed run tested first, as in [step 2](#steps) of a merge on a local run. When other files changed on both sides too, it isn't
  small any more. For `changes.md`, take the version of `master`, and move the text of the entry to the release note in the description.
- **The author has to allow edits by maintainers.** Otherwise, merge the pull request as it is and fix the doc in one of your own.
- **In your own pull request** you can't approve again. Ask the reviewer to look at the last commit.

## Merge on a local run

GitHub Actions must not hold up a merge when its queue doesn't move or its runners fail. A maintainer can then run the
checks on their own machine, publish the result, and merge.

### When it is allowed

All of these hold:

1. **CI is blocked, not red.** Jobs wait for hours, or they fail for a reason outside the change, such as a registry that
   can't be reached. A test that fails on GitHub and passes locally is no reason to override: find out why first.
   You also needn't wait when everything else passed, and only E2E cases are left that the change can't affect.
2. The pull request is approved, has no conflict, and has its milestone.
3. **You read the whole diff.** The run executes the code of the pull request on your machine, with your access.
4. The result is for **the exact head commit**, merged into a named commit of `master`. After a new commit it is void.
5. Every check that the change needs passed for that head commit, on GitHub or locally. Always needed are license headers, code
   style, the dist tar, and the unit and integration tests on Linux.
6. Every E2E case that the change can affect passed, or another case that sends the same kind of data through the changed code, see
   [Which E2E cases you may skip](#which-e2e-cases-you-may-skip). The report lists the skipped cases in groups, each with the reason why the
   change isn't in their pipeline. The nightly run covers them later.

### Steps

1. **Prepare the commit.** Use a separate worktree, so that your own changes don't get into the result.

   ```bash
   SHA=$(gh pr view $N --json headRefOid --jq .headRefOid)
   git fetch origin master "$SHA"
   BASE=$(git rev-parse origin/master)
   git worktree add --detach ../local-run-$N "$BASE" && cd ../local-run-$N
   git merge --no-ff --no-edit "$SHA" && git submodule update --init --recursive
   ```

2. **Take what GitHub has already done.** The summary of the `changes` job names the commit of `master` that the run was tested with.

   ```bash
   gh run list --commit "$SHA" --workflow CI --json databaseId,status
   gh run view <run id> --json jobs --jq '.jobs[] | [.name, .status, .conclusion] | @tsv' | sort
   tools/ci/pr-gap.sh origin/master "$SHA" <tested base of the run>
   ```

   - **A passed job counts** when it ran for the same `$SHA`, and nothing that landed on `master` since its tested base touches the files or
     the area of the pull request. The rest is your list.
   - **When the `Required` job has already ended as failed or cancelled,** a status can't replace it. Re-run the failed jobs on GitHub before
     you spend hours on a local run: `gh run rerun <run id> --failed`.

3. **Run the list,** with the commands and the environment of the workflow file. Build the dist tar and the images from this
   worktree first, so that no E2E case tests an older image. Keep what [Data to keep](#data-to-keep) names.
4. **Check the gap once more,** for `$BASE` and for the tested base of each run that you took jobs from. When `master` moved and changed
   the same files or the same area, start again from step 1.

   ```bash
   git fetch origin master && tools/ci/pr-gap.sh origin/master "$SHA" "$BASE"
   ```

5. **Publish the report** as a comment from your own account, see [What to post](#what-to-post).
6. **Set the status and merge,** while the run on GitHub is still waiting or running. The branch protection asks for a green
   `Required`, and the job of that name only starts when all others have ended.

   ```bash
   gh api repos/apache/skywalking/statuses/$SHA -f state=success -f context=Required \
     -f description='Passed in a local run, see the comment' -f target_url=<link of the comment>
   gh pr merge $N --squash --match-head-commit "$SHA" --subject "<title> (#$N)" --body-file message.txt
   ```

   Write `message.txt` yourself, from the final diff: what was wrong or missing, what the change does, and what a user must know.
   The default message is built from all commits of the branch. The message credits people only, with a `Co-authored-by` line for each
   other person who wrote a part of it, and no AI tool.

7. **Then cancel the run on GitHub,** never before the merge. The jobs of a cancelled run count as failed, so its `Required` job
   fails, and GitHub wants both the job and the status to be green.

   ```bash
   for run in $(gh run list --commit "$SHA" --json databaseId,status --jq '.[] | select(.status != "completed") | .databaseId'); do
     gh run cancel $run
   done
   ```

   A run with many waiting jobs can stay in the queue after that, and hold up the others. When it hasn't ended after a minute:
   `gh api -X POST repos/apache/skywalking/actions/runs/<run id>/force-cancel`.

If GitHub refuses the merge, stop. Re-run the failed jobs there. Never change the branch protection for a single merge.

### What to post

One comment, before the merge. Post results, not logs.

```markdown
### Local run instead of GitHub Actions

<What is stuck on GitHub Actions and since when, or which cases are left and why the change can't affect them. The link of the run.>

- Head commit: <full SHA>
- Merged into: <full SHA of master, and the tested base of the run on GitHub if it is another one>
- Read before the run: the whole diff

| Check | Where | Result | Attempts | Minutes |
|---|---|---|---|---|
| Unit test, JDK 11 | local | passed | 1 | 14 |
| Integration test, JDK 17 | GitHub, <link of the job> | passed | 1 | 21 |
| Storage BanyanDB | local | passed | 2, first failed: image pull timed out | 9 |

**Not run**
- Unit test on macOS and Windows: no such machine here
- E2E of the agents, Kafka, Istio and the third-party monitoring: only the GraphQL trace query changed. `storage/banyandb` and
  `profiling/trace/banyandb` send traces through it, and both passed.
- <checks>: <reason>

**Environment**
- OS: Ubuntu 24.04, kernel 6.8, x86_64
- Machine: 16 CPUs, 64 GB memory
- JDK: Temurin 11.0.25 and 17.0.13
- Docker 29.1, Compose 5.0, kind 0.30, Kubernetes 1.34
- e2e <commit>, swctl <commit>
```

**Environment:** only what can change a result, as above. For macOS add the chip, and the CPUs and memory that Docker gets.

**Never post** an IP address, a host or user name, a home directory, an email address, a token, the name of a cloud project,
region or instance, an internal registry or mirror, or a raw log. This has to print nothing before you post:

```bash
grep -nE '([0-9]{1,3}\.){3}[0-9]{1,3}|/(home|Users|root)/|[[:alnum:]._%+-]+@[[:alnum:]-]+\.|gh[pousr]_|github_pat_' report.md
grep -niF -e "$(hostname)" -e "$(hostname -s)" -e "$(whoami)" report.md
```

### Reruns

- Read the log before you run anything again. Rerun only when it shows a cause outside the change: a download, a registry, a full
  disk, or too little CPU because other work ran beside it.
- At most two reruns of a check. If it still fails, it is a failure, and the pull request isn't merged.
- Every attempt goes into the report, also the failed ones, with the cause in a few words.
- Don't change the code, the test, a timeout or the environment between attempts. If you have to, all attempts before it are void.
- A fix is a new commit. It needs a new run of every check that covers the changed code, and a new report.

### Data to keep

Keep it on your machine until the next nightly run of `master` has passed. It is what you look at when someone asks.

| Data | Where it comes from |
|---|---|
| Check, command, environment variables of the matrix entry, start in UTC, minutes, exit code, attempt | Write a line for each attempt when it ends, not from memory afterwards |
| Unit and integration tests | `**/target/surefire-reports`, `**/target/failsafe-reports` |
| E2E | The log folder of `e2e run -l <folder>`. When the case keeps its containers after a failure, also `docker ps -a` and `docker logs` of each |
| What was tested | `git rev-parse HEAD HEAD^1 HEAD^2`, `git submodule status`, `docker images --digests` |

Read a log excerpt line by line before you post it. OAP logs contain addresses and host names.

### After the merge

- Look at the next nightly run of `master`. It starts at 18:17 UTC and covers what you didn't run.
- When a check fails there that you listed as "Not run", say so on the pull request, and fix or revert it the same day.
- Remove the worktree and the containers that you started, and nothing else.
