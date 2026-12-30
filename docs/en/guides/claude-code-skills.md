# AI Agent Skills for SkyWalking Development

This project provides a set of skills for AI coding agents that automate common development workflows.

They are defined in the `.claude/skills/` directory. [Claude Code](https://docs.anthropic.com/en/docs/claude-code) runs them as slash
commands. `.agents/skills` links to the same directory, so that other agents, such as Codex and Antigravity, find them too. How a
skill is started there depends on the agent. An agent without skill support can read the `SKILL.md` as plain instructions.

## Available Skills

| Skill | Command | Description |
|-------|---------|-------------|
| Compile | `/compile [all\|backend\|javadoc\|checkstyle\|module-name]` | Build the OAP server, run javadoc checks, or verify checkstyle |
| Test | `/test [unit\|integration\|slow\|module-name]` | Run unit tests, integration tests, or slow integration tests matching CI |
| License | `/license [check\|fix\|deps]` | Check and fix Apache 2.0 license headers and dependency licenses |
| Pull Request | `/gh-pull-request` | Commit, push, and create a PR with pre-flight checks (compile, checkstyle, license headers) |
| E2E Debug | `/ci-e2e-debug <RUN_ID or URL>` | Download and inspect CI e2e test logs from GitHub Actions artifacts |
| Generate Classes | `/generate-classes <mal\|oal\|lal\|hierarchy\|all>` | Generate bytecode classes from DSL scripts for inspection |
| Run E2E | `/run-e2e [test-case-path]` | Run SkyWalking e2e tests locally, on Linux or macOS |
| Package | `/package` | Rebuild the distribution and the OAP Docker image after source changes |
| Review | `/review-pr <PR number>` | Review a pull request, and merge on a local run when CI is blocked |
| Release | `/release [changelog\|test\|script\|vote\|publish]` | Write the changelog and drive a release |
| New Monitoring Feature | `/new-monitoring-feature` | Add a new monitoring target or layer |
| TAL | `/tal` | Write, compile and verify Trace Analysis Language rules |
| GraalVM Distro Impact | `/graalvm-distro-impact` | Evaluate what a change means for the GraalVM native image distro |

## Typical Workflow

1. Make your code changes.
2. Run `/compile` to verify the build passes.
3. Run `/test` to run relevant tests.
4. Run `/license check` to verify license headers.
5. Run `/gh-pull-request` to commit, push, and open a PR.

If a CI e2e test fails after pushing, use `/ci-e2e-debug <RUN_ID>` to download and inspect the logs.
