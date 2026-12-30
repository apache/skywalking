---
name: release
description: Release Apache SkyWalking OAP - write the changelog from the merged pull requests, run the release script, vote, publish, announce and clean up. Use when preparing or driving a release, or when asked to write the changelog.
argument-hint: "[changelog|script|vote|publish]"
---

# Release Apache SkyWalking

[`docs/en/guides/How-to-release.md`](../../../docs/en/guides/How-to-release.md) is the process, with every command and
mail text. Read it first and follow it. This skill adds the order, who does what, and what to check at each step.

**A release is public and signed by a person.** Ask the release manager before each step marked "manager", and never
push a tag, commit to SVN, send a mail, merge or publish on your own. The release script does several of these in one
run, so the manager starts it.

| Step | Who | Done when |
|---|---|---|
| 1. Changelog | agent writes, a committer reviews | its PR is merged to `master` |
| 2. Release script | manager | the tag, the SVN staging folder and the next-version PR exist |
| 3. Vote | manager sends, PMC members vote | at least 3 binding +1, more +1 than -1, after 72 hours |
| 4. Name | agent proposes, manager picks | one to three key features, in plain words |
| 5. Publish | manager | the files are on `downloads.apache.org` |
| 6. Website, GitHub release, announcement | agent drafts, manager publishes | each link opens |
| 7. Docker images | the `publish-docker` workflow | the tags are on Docker Hub |
| 8. Clean up | manager | old releases are archived, the quick start uses the new versions |

## 1. Changelog

Pull requests don't edit `docs/en/changes/changes.md`. You write it here, following
[Write the changelog](../../../docs/en/guides/How-to-release.md#write-the-changelog):

1. List the merged pull requests that need an entry with the guide's `git log` command, in a full clone, and note the
   commit of `master` that the list ends with. It leaves out those that changed `changes.md` themselves, so no pull request
   is listed twice. Check the ones that only reworded an entry, as the guide says: they may still need their own.
   Work on a branch from the noted commit. An entry that is there already can cover a listed pull request. Change it only
   when a later pull request made it wrong, and say so in your report.
2. Compare the merged pull requests, and the issues they close, with the milestone. Report the differences and let the
   manager fix the milestone.
3. Read the title, the description and the diff of every listed pull request. Don't write an entry from the
   title alone. When the description and the diff disagree, the diff is right: say so in your report.
4. Group the entries as the sections `Project`, `OAP Server`, `UI` and `Documentation` do, one line of prose per bullet.
   State what a user notices and since which version, with the exact names of settings, metrics and APIs.
5. Look for breaking changes yourself, also where the description says "None": removed or renamed settings, metrics,
   APIs and rule keys, changed defaults, dropped versions, and storage schema changes. Mark each one
   `**Breaking Change**` and end it with the upgrade step.
6. Open the changelog pull request with the `gh-pull-request` skill once the manager agrees. Its description names the
   commit of step 1, and lists every pull request without an entry, with the reason, so that the reviewer can check that
   none was forgotten.

A pull request description must therefore state the user-visible effect, any breaking change and the upgrade step. When one
doesn't, take it from the diff, and mark the entry for the reviewer.

## 2. Release script

Before the manager starts `tools/releasing/release.sh`, check:

- `git log --oneline <commit>..origin/master` shows only the changelog, where `<commit>` is the one that the description
  of the changelog pull request names. The script releases the latest `master`, and asks once more with the commit it cloned.
- The last nightly CI run of `master` passed, or each failure is explained.
- The GPG key has an `@apache.org` address and is in the `KEYS` file, and Docker is running.

Afterwards, check the vote mail that the script prints: the version, both checksums, the submodule commits and the tag.
The next-version pull request it opens moves `changes.md` to `changes-x.y.z.md`. Merge it only once the vote passed.

## 3. Vote

Go through the [Vote Check](../../../docs/en/guides/How-to-release.md#vote-check) list on the staged files, not on a local
build, and report each point with its result. A failed point is for the manager to decide.

## 4. to 8. Name, publish, announce, clean up

Follow the guide's sections in their order:
[name](../../../docs/en/guides/How-to-release.md#name-the-release),
[publish](../../../docs/en/guides/How-to-release.md#publish-the-release),
[GitHub release](../../../docs/en/guides/How-to-release.md#publish-the-github-release),
[Docker images](../../../docs/en/guides/How-to-release.md#publish-the-docker-images),
[old releases](../../../docs/en/guides/How-to-release.md#clean-up-the-old-releases) and
[quick start versions](../../../docs/en/guides/How-to-release.md#update-the-quick-start-versions).

- The GitHub release body is the version's changelog. Check that no bullet's prose is wrapped over several lines.
- Draft the website pull request and the ANNOUNCE mail from the changelog, breaking changes first.
- Announce only after the download links open.
