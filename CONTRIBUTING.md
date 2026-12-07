# Contributing to Nucleus

## Branch

The base branch depends on the kind of change:

- **Bug fixes** (and docs, CI, refactors that change no behaviour) target `main`, the default
  branch. `main` carries the current release line (today 3.0) and ships as patch releases.
- **New features** (new API, new module, new option, new behaviour) target the next minor
  release branch, `nucleus-<major>.<minor+1>`: today **`nucleus-3.1`**. A feature pull request
  opened against `main` will be retargeted.

The rule moves with each release: once 3.1 ships, `nucleus-3.1` is merged into `main`, `main`
becomes the 3.1 line, and features go to `nucleus-3.2`, and so on. Maintainers merge `main` into
the feature branch regularly, so fixes reach it too; do not merge `main` into your own branch
unless asked.

## Before you start

- Search existing issues and pull requests to avoid duplicates.
- For a new feature, open a [discussion](https://github.com/NucleusFramework/Nucleus/discussions)
  first to agree on the scope, the API and the guidelines that apply. Feature pull requests
  without a prior discussion may be closed.

## Pull requests

- One change per pull request. Split unrelated changes.
- No unrelated reformatting, renames or dependency bumps.
- Describe how you tested, on which OS and desktop environment.
- Changes must work on macOS, Windows and Linux, and in both the JVM and GraalVM pipelines.
  Document any platform limitation in KDoc.
- Keep the description in sync with the code.

## Bug fixes

The pull request body must contain a minimal reproduction:

- the smallest self-contained code that triggers the bug, ideally a test, not your app;
- the setup it fails on (Nucleus version or commit, OS, desktop environment);
- what happens (exception and stack trace, or measured result) and what should happen.

Then explain the root cause and the fix, and give the result before and after. Say what you did
not test. Commit the reproduction as a regression test when the area allows it.

## AI tools

Using AI tools is fine and makes no difference to the review. But you take full responsibility
for what you submit: "Claude did this" or "the AI said that" is not an answer. You must understand
every line and be able to answer review questions yourself.

## Code

- Follow the existing style. Run `./gradlew reformatAll`.
- No reflection and no JNA in runtime modules (GraalVM native-image compatibility).
- Logging goes through `java.util.logging`.
- Public API needs KDoc. After an intentional API change, run `./gradlew apiDump` and commit the
  result.
- See [CLAUDE.md](CLAUDE.md) for architecture notes and the native module checklist.

## Build

Use JDK 17 or 21 to run Gradle.

```bash
./gradlew preMerge                                            # full verification, must pass
./gradlew publishDevToMavenLocal --no-configuration-cache     # try your change in an app (version "dev")
```

## Commits

Use [Conventional Commits](https://www.conventionalcommits.org/) with a scope, e.g.
`fix(tao): forward Linux IME preedit into Compose (#558)`.
