---
name: open-pr
description: Open a pull request on NucleusFramework/Nucleus — run the linters first, then branch, commit, push and create the PR from the repo's template. Use when the user asks to "open a PR", "fais la PR", "pr", "push and open a pull request", or similar on this project.
---

# Open a PR — Nucleus

## Procedure

1. **Run the linters first. Never push or open a PR before they pass.** Run them on every
   touched module (`:<module>:` prefix), with the exit code checked rather than piped away:
   ```bash
   JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew \
     :<module>:ktlintCheck :<module>:detekt :<module>:apiCheck --console=plain > /tmp/lint.log 2>&1
   echo "EXIT=$?"
   ```
   - Plugin changes: `cd plugin-build && ./gradlew :plugin:ktlintCheck :plugin:detekt`.
   - ktlint failure: run `./gradlew reformatAll` (Kotlin only), check the diff touches only your
     lines, re-run the check.
   - detekt failure: fix the code or write the KDoc. Never regenerate a `detekt-baseline.xml` to
     hide a new finding.
   - apiCheck failure: an intentional API change needs `./gradlew apiDump` with the dump committed;
     an accidental one gets fixed.
   - A KMP module runs detekt per source set (`detekt*MainSourceSet`); `check` lists them.
2. **Run the tests** of the touched modules (`:<module>:test`, or the class you changed). For a
   native change, rebuild the library first (`:<module>:buildNative<Os>`).
3. **Branch** from the base (CONTRIBUTING.md): `main` for a fix (`fix/<issue>-<slug>`), the next
   minor branch, today `nucleus-3.1`, for a feature (`feat/<issue>-<slug>`). Stage only the files of
   this change, never unrelated edits already in the tree (e.g. a local `gradle.properties`).
4. **Commit** in Conventional Commits with a scope and the issue number:
   `fix(tray): … (#989)`. No `Co-Authored-By` or AI attribution.
5. **Push** with `git push -u origin <branch>`.
6. **Create the PR** against that base, **`main`** for a fix or **`nucleus-3.1`** for a feature,
   with `gh pr create --base <base> --body-file <file>`, filling
   `.github/PULL_REQUEST_TEMPLATE`:
   - bug fix: minimal reproduction (ideally the regression test), setup (commit, OS, DE), result
     before and after, root cause and fix;
   - Testing: the exact commands run, including the linters, and what was **not** tested
     (other OSes, live desktop, full `preMerge`). Tick only the boxes that are true.
7. **Report** the PR URL, the lint and test results, and anything left untested.

## Hard rules

- Linters green before step 3. If they cannot run, say so; do not open the PR silently.
- One change per PR; no unrelated reformatting.
- Never force-push to `main`.
