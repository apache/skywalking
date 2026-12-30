Apache SkyWalking release guide
--------------------
If you're a committer, you can learn how to release SkyWalking in The Apache Way and start the voting process by reading this document.


## Prerequisites
Add your GPG public key into the [SkyWalking GPG KEYS](https://dist.apache.org/repos/dist/release/skywalking/KEYS) file.
- If you are a PMC member, use your Apache ID and password to log in this svn, and update the file. **Don't override the existing file.**
- If you are a committer, please ask a PMC member to help you. 

## Write the changelog
Pull requests don't edit `docs/en/changes/changes.md`. It is written once per release, from the merged pull requests,
and must be merged to `master` before the release script runs: the script releases the latest `master` and only changes the version, and
the source package and the vote email both carry the file.

1. List the merged pull requests, in the order they were merged, and note the commit of `master` that the list ends with. Use a
   full clone, a shallow one gives a shorter list.
   ```shell
   export LAST_TAG=va.b.c RELEASE_VERSION=x.y.z
   git fetch origin master --tags
   git rev-parse origin/master
   git log --reverse --format='%h %s' $LAST_TAG..origin/master
   ```
2. Compare all merged pull requests with the milestone, and set the milestone where it is missing. The first command
   lists the numbers merged since the last release, the second the numbers in the milestone. The third one lists commits
   without a number in the subject: find their pull request with `gh api repos/apache/skywalking/commits/<sha>/pulls`.
   ```shell
   git log --format=%s $LAST_TAG..origin/master | grep -oE '#[0-9]+\)$' | tr -d '#)' | sort
   gh pr list -R apache/skywalking --state merged --search "milestone:$RELEASE_VERSION" --limit 1000 --json number --jq '.[].number' | sort
   git log --format='%h %s' $LAST_TAG..origin/master | grep -vE '#[0-9]+\)$'
   ```
   The issues that the pull requests close need the milestone as well, see `Closes #<number>` in the descriptions.
3. For each listed pull request, read the title, the description and the diff. The commit log alone is not enough: a subject
   doesn't name the effect, a breaking change or the upgrade step. The description does. Check it against the diff, which is
   what ships.
   ```shell
   gh pr view <number> -R apache/skywalking --json title,body
   git show <commit>
   ```
   The older pull requests of 11.2.0 have no release note in the description. They wrote an entry into `changes.md`
   instead, which was removed later and is part of their diff. Use it in the same way. A later pull request can have made it
   wrong.
4. Create a branch from the commit of step 1. In `changes.md`, keep the title and the link at the end, and replace the text between
   them with these sections. Leave out a section without entries.
   - `#### Project`: build, CI, tests, dependencies and the release itself.
   - `#### OAP Server`: everything that changes how the server behaves.
   - `#### UI`: what users see in the web UI, such as the dashboards and menus of a new layer.
   - `#### Documentation`: changes of the docs alone.

   Write one bullet per user-visible change, in the order the pull requests were merged, with its **prose on one line** and
   sub-bullets for its parts. Pull requests that build one feature share a bullet. A fix of something that was never released
   needs none. Describe what ships now: when a later pull request changed a feature or an upgrade step again, only the last state
   counts.
   How to write one is in [How to write an entry](#how-to-write-an-entry).
5. Start the bullet of a breaking change with `**Breaking Change** — `, and end it with the upgrade step.
6. Open a pull request with the changelog. Its description names the commit of `master` from step 1, and lists the pull
   requests that got no entry, each with the reason.
   A committer reviews every entry against its pull request, also when an AI agent wrote them.
7. Right before you run the release script, check that nothing but the changelog landed since that commit, and add what is
   missing in the same way. Start from the commit of step 1, not from the changelog's own commit: that one already
   contains everything merged while its pull request was open.
   ```shell
   git fetch origin master
   git log --oneline <commit of step 1>..origin/master
   ```

### How to write an entry
The reader runs SkyWalking and decides whether to upgrade. They don't know the code.

- **Start with what changes for them:** `Fix ...` names what went wrong and when, `Add ...` or `Support ...` what they can do now, and
  `Remove ...` what is gone.
- **One to three sentences.** How the code worked, the names of classes and threads, and how it was tested belong in the pull request.
- **Exact names in backticks:** the setting with its environment variable and default, the metric, the API, the rule file. Someone
  will search for them.
- **Say who is affected** when it isn't everyone: the storage, the receiver, the version it broke in, the size of the cluster.
- **A changed stored value or default is a breaking change,** also when the new one is right: dashboards and alarms depend on it.
- **For dependencies,** the old and the new version: `kafka-clients` `3.9.2` → `4.2.2`. Put several small ones into one bullet.

| | Entry |
|---|---|
| Too much | Fix OAP running out of memory when receiving Envoy metrics from a large mesh. Converting a metric name went through a cache capped at 1,000 names, the cache kept missing, and every miss took a lock shared by all streams; the blocked streams piled up gRPC threads until ... |
| Too little | Fix Envoy metrics memory issue. |
| Right | Fix OAP running out of memory when it receives Envoy metrics from a large mesh, with many more than 1,000 different metric names. |
| Breaking change | **Breaking Change** — TAL rules of OpenTelemetry traces write their records with `source {}`. The `outputType` key and the `sink {}` block are removed. Upgrade: in a custom rule file written for 11.1.0, move the record to a `source {}`, otherwise the file fails to load. |

## Test before the release
Run these on the commit that becomes the release, and keep a list of what ran, on which commit, with the result. A failed test, or one
that wasn't run, goes into the vote mail with its reason.

**1. Everything that CI has.** The nightly run of `master` starts at 18:17 UTC and runs all unit and integration tests, also on macOS and
Windows, and all E2E cases with every Java, Istio and Kubernetes version. Find the run of your commit:

```shell
gh run list -R apache/skywalking --workflow CI --event schedule --branch master --json databaseId,headSha,conclusion,createdAt
```

- Only the changelog may have landed after the commit it tested.
- It has to be green. Read the log of each failed job, and run only the failed jobs again, at most twice:
  `gh run rerun <run id> --failed`. A job that still fails is a bug to fix before the release.

**2. What CI doesn't test.** Run it by hand, with the binary package and an image built from it:

| Test | How | Passed when |
|---|---|---|
| Upgrade with data, for BanyanDB, Elasticsearch, MySQL and PostgreSQL | Run the last release (`apache/skywalking-oap-server:<last version>`) with an agent for some minutes, stop it, and start the new one on the same storage. CI does this for Elasticsearch alone, and only for the check before the installation | OAP starts without an error in the log, the old traces and metrics are still there, and new ones are added |
| Every breaking change | Follow its upgrade step in the changelog word by word, on a setup of the last release | The step is complete, and what happens without it is what the entry says |
| Rolling upgrade | A cluster of two nodes on the last release. Replace one, wait some minutes, then the other | The errors between the nodes end once both are new, and the metrics have no gap besides the restarts |
| Start scripts | Unpack the package and run `bin/startup.sh`, and `bin\startup.bat` on Windows, with the default settings and a running BanyanDB | OAP answers on port 12800, and the log has no error |
| Released agents | The latest released Java agent, and one more language. CI uses fixed commits instead of releases | Services, topology and traces show up |
| Released UI | The latest [Horizon UI](https://github.com/apache/skywalking-horizon-ui) release against the new OAP | The pages of a service, the topology, traces, logs and alarms open without an error |
| Performance, when the release changes a hot path, a storage or a rule engine | The same load on the last release and on the new one, on the same machine | CPU, memory and storage traffic are not clearly higher, or the changelog says why |

**3. The staged files,** after the release script ran: the [Vote Check](#vote-check).

**4. The published images,** after the release: pull each tag for `linux/amd64` and `linux/arm64`, and start it once.

## Run the release script

The release script [`tools/releasing/release.sh`](https://github.com/apache/skywalking/blob/master/tools/releasing/release.sh) automates the following steps:

1. Verify GPG signer (`@apache.org` email required) and test GPG signing upfront
2. Check required tools (`gpg`, `svn`, `shasum`, `git`, `yq`, `gh`, `docker`), and that the Docker daemon is running
3. Detect current version from `pom.xml`
4. Calculate release version (strip `-SNAPSHOT`) and next version (bump minor)
5. Clone the repository, show the commit that becomes the release and ask whether the [changelog](#write-the-changelog)
   covers everything up to it. Then build source and binary tarballs, GPG sign, SHA512 checksum. The source tarball is packed with
   GNU tar in a Linux container, not with the host's `tar`, so a release made on macOS carries no macOS metadata
   (extended-attribute headers or AppleDouble `._*` entries). Both tarballs are then unpacked with GNU tar in the same
   image, and the release stops before signing if tar prints any warning or finds a `._*` entry.
6. Upload artifacts to SVN staging (`https://dist.apache.org/repos/dist/dev/skywalking/{version}`)
7. Generate the vote email (with sha512 checksums, submodule commit IDs, and release tag link filled in)
8. Prepare next version PR (bump version, rotate changelog, update `menu.yml`, push branch)

```bash
cd tools/releasing
bash release.sh
```

The script is interactive — it confirms the GPG signer and version numbers before proceeding.
The GPG signing is verified before the build starts, so passphrase or agent issues are caught early.
If the Maven build fails, the last 30 lines of the build log are printed for diagnosis.

After the script completes, copy the generated vote email and send it to `dev@skywalking.apache.org`.

## Call a vote in dev
The release script generates the vote email automatically. Send it to `dev@skywalking.apache.org`.

## Vote Check
All PMC members and committers should check these before casting +1 votes.

1. Features test. [Test before the release](#test-before-the-release) lists what the release manager ran. Test what you use yourself.
1. Source code and distribution package (`apache-skywalking-x.y.z-src.tar.gz`, `apache-skywalking-bin-x.y.z.tar.gz`, `apache-skywalking-bin-x.y.z.zip`)
are found in `https://dist.apache.org/repos/dist/dev/skywalking/x.y.z` with `.asc` and `.sha512`.
1. `LICENSE` and `NOTICE` are in the source code and distribution package.
1. Check `shasum -c apache-skywalking-apm-x.y.z-src.tgz.sha512`.
1. Check `gpg --verify apache-skywalking-apm-x.y.z-src.tgz.asc apache-skywalking-apm-x.y.z-src.tgz`
1. Build a distribution package from the source code package (`apache-skywalking-x.y.z-src.tar.gz`) by following this [doc](How-to-build.md#building-from-apache-source-code-release).
1. Check the Apache License Header. Run `docker run --rm -v $(pwd):/github/workspace apache/skywalking-eyes header check`. (No binaries in source codes)

The voting process is as follows:
1. All PMC member votes are +1 binding, and all other votes are +1 but non-binding.
1. If you obtain at least 3 (+1 binding) votes with more +1 than -1 votes within 72 hours, the release will be approved.


## Name the release
Each release has a name: a few plain words that state its key features, not a codename. Pick one to three
features, the ones the release's blog post or the top of its changelog leads with, and join them with commas
and "and":

- `10.3.0 - New Trace Model in BanyanDB`
- `11.0.0 - Horizon Ready, Runtime Rule Hot-Update and Live DSL Debugger`

Keep it short; a long list of features reads as a changelog, not a name. The [GitHub release](#publish-the-github-release)
is titled `x.y.z - <release name>`, and the name alone heads the release event on the website and is the first
highlight of the ANNOUNCE email.

## Publish the release
1. Move source codes tar and distribution packages to `https://dist.apache.org/repos/dist/release/skywalking/`.
```
> export SVN_EDITOR=vim
> svn mv https://dist.apache.org/repos/dist/dev/skywalking/x.y.z https://dist.apache.org/repos/dist/release/skywalking
....
enter your apache password
....

```
2. Public download source and distribution tar/zip with asc and sha512 are located in `http://www.apache.org/dyn/closer.cgi/skywalking/x.y.z/xxx`.
The Apache mirror path is the only release information that we publish.
3. Once `https://downloads.apache.org/skywalking/x.y.z/` lists the files, open a [website](https://github.com/apache/skywalking-website) PR that adds the release to `data/projects.yml` as latest, moves the previous release's links to the archive, and adds a release event headed with the [release name](#name-the-release), as the website's `CLAUDE.md` describes.
4. Send ANNOUNCE email to `dev@skywalking.apache.org`, `announce@apache.org`. The sender should use the Apache email account.
```
Mail title: [ANNOUNCE] Apache SkyWalking x.y.z released

Mail content:
Hi all,

Apache SkyWalking Team is glad to announce the first release of Apache SkyWalking x.y.z.

SkyWalking: APM (application performance monitor) tool for distributed systems,
especially designed for microservices, cloud native and container-based architectures.

This release contains a number of new features, bug fixes and improvements compared to
version a.b.c(last release). The notable changes since x.y.z include:

(Highlight key changes)
1. ...
2. ...
3. ...

Please refer to the change log for the complete list of changes:
https://skywalking.apache.org/docs/main/vx.y.z/en/changes/changes/

Apache SkyWalking website:
http://skywalking.apache.org/

Downloads:
https://skywalking.apache.org/downloads/#SkyWalkingAPM

Twitter:
https://twitter.com/ASFSkyWalking

SkyWalking Resources:
- GitHub: https://github.com/apache/skywalking
- Issue: https://github.com/apache/skywalking/issues
- Mailing list: dev@skywalkiing.apache.org


- Apache SkyWalking Team
```

## Publish the GitHub release

Create a GitHub release for the signed tag, titled with the [release name](#name-the-release), so the
changelog is discoverable at `https://github.com/apache/skywalking/releases/tag/vx.y.z`:

```shell
gh release create vx.y.z --title "x.y.z - <release name>" --notes-file release-notes.md --verify-tag
```

After the `#### Download` and `#### Notice` sections of the previous release, add a `#### <release name>` section with screenshots of its features.

Use the version's section of `docs/en/changes/changes.md` as the release body, with **one formatting
step that matters**: GitHub renders release notes (like issues / PRs / comments) as GitHub-Flavored
Markdown, where a **single newline that continues a bullet's prose becomes a `<br>` line break** —
unlike the documentation website, which reflows soft-wrapped lines into a paragraph. So a bullet whose
prose is hard-wrapped across several source lines renders with jagged mid-sentence breaks. This is real,
not theoretical: on `v10.4.0` the wrapped `DrainBalancer` entry renders as
`… drain rebalancing (DrainBalancer).<br>Designed to replace DataCarrier …`.

Before pasting, **collapse each bullet's prose onto a single line** (join its wrapped continuation
lines). Nested sub-bullets (`  - …`) are **fine** — they are real list items and render as a clean nested
list (this is how `v10.4.0` structures its multi-part entries); only *prose* continuation lines turn into
`<br>`. [Writing the changelog](#write-the-changelog) with one line of prose per bullet avoids this step entirely.

## Publish the Docker images

We have a [GitHub workflow](../../../.github/workflows/publish-docker.yaml) to automatically publish the Docker images to
Docker Hub once the GitHub release is published as a release (not a `pre-release`), all you need to do is to watch that workflow and see
whether it succeeds, if it fails, you can use the following steps to publish the Docker images in your local machine.

```shell
export SW_VERSION=x.y.z
git clone --depth 1 --branch v$SW_VERSION https://github.com/apache/skywalking.git
cd skywalking

svn co https://dist.apache.org/repos/dist/release/skywalking/$SW_VERSION release # (1)

export CONTEXT=release
export HUB=apache
export OAP_NAME=skywalking-oap-server
export TAG=$SW_VERSION
export DIST=<the binary package name inside (1), e.g. apache-skywalking-apm-8.8.0.tar.gz>
make docker.push
```

> Note: this repository no longer builds the UI Docker image. The official
> web UI ships from [`apache/skywalking-horizon-ui`](https://github.com/apache/skywalking-horizon-ui),
> which has its own release cadence and publishes images independently:
> released images to Docker Hub `apache/skywalking-ui`, per-commit development
> images to `ghcr.io/apache/skywalking-horizon-ui`. The OAP release described
> above is independent of any Horizon UI release — they advance on
> separate schedules and are matched at deploy time, not at release time.

## Clean up the old releases
Once the latest release has been published, you should clean up the old releases from the mirror system.
1. Update the download links (source, dist, asc, and sha512) on the website to the archive repo (https://archive.apache.org/dist/skywalking).
2. Remove previous releases from https://dist.apache.org/repos/dist/release/skywalking/.

## Update the Quick Start Versions

We hosted the [SkyWalking Quick Start script](../setup/backend/backend-docker.md#start-the-storage-oap-and-horizon-ui-with-docker-compose),
which is a shell script that helps users to download and start SkyWalking quickly.
The versions of OAP, Horizon UI and BanyanDB are hard-coded in the script, so you need to update the versions in the script.

Update the versions for [shell script](https://github.com/apache/skywalking-website/blob/master/content/quickstart-docker.sh) and [powershell script](https://github.com/apache/skywalking-website/blob/master/content/quickstart-docker.ps1).
