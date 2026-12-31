# Contributing to kt-mcpx

Thanks for helping. kt-mcpx has a narrow scope: it serves MCP 2026-07-28 to a Kotlin SDK `Server`
that already exists, and it's meant to be deleted once the SDK serves both eras itself. Changes that
fit that scope are welcome. Anything else belongs in the
[Kotlin SDK](https://github.com/modelcontextprotocol/kotlin-sdk).

For anything bigger than a small fix, open an issue first, so we can agree on the approach before you
spend time on it. Security problems go through [`SECURITY.md`](SECURITY.md), never a public issue.

## Building

You need a JDK 17 or newer to run Gradle. The build compiles with JDK 25, which Gradle downloads when
it isn't installed.

```shell
./gradlew build              # compile, test, check the public API
./gradlew :kt-mcpx-core:test --tests "*InputRequiredTest*"
./gradlew publishToMavenLocal
```

Every module emits JVM 17 bytecode with Kotlin language/API 2.2, treats warnings as errors, and uses
explicit API mode. Consumers need Kotlin 2.3 or newer, because kt-mcpx brings kotlin-stdlib
2.4: bumping `kotlin` in the version catalog, or an SDK that brings a newer stdlib, can raise that floor.

## Conformance

CI runs the official MCP conformance suite against `fixture-server`, which serves both eras on one
endpoint. To run it locally, start the fixture server:

```shell
./gradlew :fixture-server:installDist
fixture-server/build/install/fixture-server/bin/fixture-server   # port 3000
```

Then, in a second shell, run the suite (Node.js needed):

```shell
npm ci --prefix .github/conformance --ignore-scripts
.github/conformance/node_modules/.bin/conformance server --url http://127.0.0.1:3000/mcp \
  --requirements 2026-07-28 --expected-failures .github/conformance/baseline-2026-07-28.yml
```

Run the same command for `2025-11-25`. Each baseline lists the scenarios that are expected to fail,
with a reason for each. A listed scenario that starts passing fails the run, so remove its entry in the
change that makes it pass.

## Rules a change must follow

- **Public API.** The `api/` dumps of each published module pin its public API, and `build` fails when
  they differ. After an intended change, run `./gradlew updateKotlinAbi` and commit the dumps. A patch
  release may add API, but never removes or changes it.
- **Dependencies.** No runtime dependency beyond what the Kotlin SDK and Ktor already bring.
- **SDK version.** Each kt-mcpx minor version targets exactly one SDK minor version. An SDK minor bump
  is a release decision, not a dependency update.
- **Adopters.** Tool, resource and prompt code keeps using SDK registration APIs and never needs a
  kt-mcpx type.
- **Changelog.** If adopters will notice the change, add an entry under `## [Unreleased]` in
  `CHANGELOG.md`.

## Commits and pull requests

- Write a short, imperative subject without a prefix ("Bound stdio lines", not "feat: bound stdio
  lines"), and explain the reason in the body when it isn't obvious.
- Sign your commits (GPG, SSH or S/MIME, see
  [GitHub's guide](https://docs.github.com/en/authentication/managing-commit-signature-verification/signing-commits)):
  `main` accepts only verified commits, so a pull request with an unsigned one can't be merged.
- Keep a commit to one change. To save CI runs, put small related changes, such as dependency updates,
  in one pull request with a commit for each; a bigger change gets its own pull request.
- CI must pass: a build on Linux and Windows, both conformance revisions, and workflow linting.
- Every action in a workflow is pinned to a full commit SHA, with its version in a comment.

## License

kt-mcpx is licensed under the [Apache License 2.0](LICENSE). As section 5 of that license says, a
contribution you submit is licensed under the same terms, with no additional agreement or sign-off.

Everyone taking part follows the [Code of Conduct](CODE_OF_CONDUCT.md).
