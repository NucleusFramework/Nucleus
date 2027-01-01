# macOS launch agents (`launchAgents { agent(…) }`)

`macOS { launchAgents { agent("label") { … } } }` embeds one plist per agent in
`Contents/Library/LaunchAgents/<label>.plist`; the app registers it at run time with
`AppServiceManager.register(AppService.Agent("label"))` (`service-management-macos`, `SMAppService`).

## Where the plists are written

The plists are signed content: written after `codesign`, they break the seal. Both pipelines share
`LaunchAgentPlistGenerator`:

| Pipeline | Written by | Default program |
|---|---|---|
| JVM | `AbstractJPackageTask`, before it signs the bundle | `Contents/MacOS/<packageName>` |
| GraalVM | `generateGraalvmLaunchAgents`, a dependency of `codesignGraalvmBundle` | `Contents/MacOS/<imageName>` |
| GraalVM sandboxed | nothing: `createSandboxedGraalvmNativeDistributable` copies the regular bundle, plists included, then signs it | same executable name |

The GraalVM pipeline used to ignore the block without a word: it does not go through jpackage, so
anything `AbstractJPackageTask` adds to a bundle has to be added there separately. The default program
follows `graalvm { imageName }`, which can differ from `packageName`; an explicit `bundleProgram(…)` is
written as is in both pipelines.

## Replacing the app can kill its agent (ad hoc signatures)

Measured on macOS 27.2.1 with a dummy app **signed ad hoc**; a Developer ID signature has **not** been
tested. On registration, macOS bound the agent to the cdhash of its program (a lightweight code
requirement, LWCR). Once the app was replaced by another build:

- the agent was killed at every launch: `OS_REASON_CODESIGNING`, "Launch Constraint Violation";
- `register()` alone did not repair it;
- `unregister()` followed by `register()` repaired it only sometimes, so it is not a fix;
- an agent whose `BundleProgram` was a `#!/bin/sh` script in `Contents/Resources` that `exec`s the
  binary got no LWCR, and survived three replacements without registering again.

An ad hoc signature has no identity but its cdhash, which every build changes. A Developer ID one names a
team, so it may well behave differently: test an update of the signed app before relying on either
answer. The plugin does not generate such a script.
