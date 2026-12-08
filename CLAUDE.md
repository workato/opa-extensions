# CLAUDE.md — workspace root

Workspace-level invariants for Claude agents. Per-module invariants live in
each module's own `CLAUDE.md`; customer-facing walkthroughs live in each
module's `README.md`.

> **For the workspace tour — module map, build/test/publish commands,
> repository layout, baseline dependency versions, release cookbook — read
> [`README.md`](README.md).** This file keeps only the invariants and
> gotchas a maintainer needs when changing build scripts, the BOM, or
> publishing. If something looks under-explained here, the README expands
> on it.

## Modules

| Module                              | Per-module guidance                                                                                                                          |
|-------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|
| **`workato-agent-extension-api/`**  | [CLAUDE](workato-agent-extension-api/CLAUDE.md) + [README](workato-agent-extension-api/README.md) — public API extensions compile against    |
| **`workato-agent-extension-test/`** | [CLAUDE](workato-agent-extension-test/CLAUDE.md) + [README](workato-agent-extension-test/README.md) — mock harness + real-agent launcher     |
| **`workato-agent-extension-demo/`** | [CLAUDE](workato-agent-extension-demo/CLAUDE.md) + [README](workato-agent-extension-demo/README.md) — reference extensions + Ruby connectors |

All three publish to `https://maven.pkg.github.com/workato/opa-extensions`
as `com.workato.agent:*:<version>`.

Toolchain: Java 21 target, Gradle 9.9.1 (wrapper), Ruby 3.4+ (demo only,
enforced by its `Gemfile`). Full toolchain story in the README.

## Dependency versions — two BOMs, never inline

All third-party versions come from one of two curated BOM sources in `libs/`.
Module `build.gradle` files declare `group:name` without versions.

| BOM source file                          | Gradle coordinates                              | Covers                                                |
|------------------------------------------|-------------------------------------------------|-------------------------------------------------------|
| `libs/workato-onprem-bom-0.1.0.xml`      | `com.workato.agent:workato-agent-bom:0.1.0`     | All production and shared runtime dependencies        |
| `libs/workato-agent-test-bom-0.1.0.xml`  | `com.workato.agent:workato-agent-test-bom:0.1.0`| JUnit 5 (via `junit-bom:6.1.3`), AssertJ, spring-test |

Modules import the main BOM via `platform('com.workato.agent:workato-agent-bom:0.1.0')` on
all configurations. The test BOM is added on `testImplementation` (and `api` in
`extension-test`, which exports JUnit and spring-test to consumers).

**To bump a version:** edit the `<version>` in the relevant `.xml` and rebuild.
`settings.gradle` detects mtime change and regenerates the materialised POM.

### BOM materialisation — two load-bearing transformations

`settings.gradle` at init time materialises both BOM sources into
`build/bom-repo/` via a shared `materializeBom` closure. Both transformations
are mandatory — Gradle 9 silently rejects the POM otherwise (`FAILED` in
dependency reports, no parse error):

1. **GAV substitution.** The workato-onprem source .xml has empty `<groupId>`,
   `<artifactId>version-catalog</artifactId>`, `<version>unspecified</version>`
   (Gradle's defaults for an un-configured publication). Rewrite to
   `com.workato.agent:workato-agent-bom:0.1.0`. For the test BOM the coords are
   already correct; the substitution is a harmless no-op.
2. **Versionless-import stripping.** The workato-onprem source contains three
   `<dependency scope="import" type="pom">` entries without `<version>`
   (grpc-bom, protobuf-bom, guava-bom — their versions would be inherited
   from a parent POM, which this standalone BOM does not have). No module
   in this workspace uses grpc/protobuf/guava, so stripping them is harmless.
   The test BOM has no versionless entries; the stripping is a no-op for it.

### Exceptions to the BOM-only rule

None at present. All third-party versions are managed through the two BOMs.

### Spring 7 floor

Spring Framework ≥ 7.0.9 is required — first Spring with full Jackson 3
support. Downgrade breaks MockMvc-driven JSON tests with 415 Unsupported
Media Type. Other current pins live in the BOM `.xml` — read it directly
for the authoritative list.

## Published POMs must be self-contained — three measures

The `workato-agent-bom` is build-time-internal and is **NOT** published.
For Maven / Gradle consumers to resolve `com.workato.agent:*:<version>`
without the BOM, every `MavenPublication` in root `build.gradle` applies
all three:

1. **`versionMapping`** — bakes the runtime-resolved version onto every
   `<dependency>` in the generated POM.
2. **`pom.withXml`** — strips the `<dependencyManagement>` block that
   `platform(...)` would otherwise leave in the POM.
3. **Gradle Module Metadata (`*.module`) publication is disabled**
   (`tasks.withType(GenerateModuleMetadata).configureEach { enabled = false }`).
   Steps 1+2 only sanitise the POM; `.module` still carries the
   `api platform(...)` constraint, and Gradle-native consumers prefer
   `.module` over POM. Without this step a Gradle consumer still tries to
   resolve `workato-agent-bom` and fails with 404 from GitHub Packages.
   Trade-off: Gradle-native consumers lose variant-aware resolution —
   acceptable for plain Java libraries.

A PR that adds a new `MavenPublication` without inheriting all three is
broken for downstream consumption.

## Versioning — `version.suffix` lever

Base version is in `gradle.properties` (`version=0.1.0`). The
`version.suffix` property flips release ↔ SNAPSHOT:

| How supplied                          | Effective version          | Semantics           |
|---------------------------------------|----------------------------|---------------------|
| `-Pversion.suffix=SNAPSHOT`           | `0.1.0-SNAPSHOT`           | SNAPSHOT — mutable  |
| `-Pversion.suffix=feature-x-SNAPSHOT` | `0.1.0-feature-x-SNAPSHOT` | SNAPSHOT            |
| `-Pversion.suffix=` (explicit empty)  | `0.1.0`                    | release — immutable |
| **Not passed**                        | git auto-detect (below)    | depends on branch   |

**Local auto-detect** runs when the property is absent:

| git state                           | Resolved suffix               |
|-------------------------------------|-------------------------------|
| `master` / `main`                   | `SNAPSHOT`                    |
| any other branch                    | `<sanitized-branch>-SNAPSHOT` |
| detached HEAD, git failure, timeout | `SNAPSHOT` (**safe default**) |

Sanitisation replaces anything outside `[A-Za-z0-9._-]` with `-` and
collapses consecutive dashes. The sanitised branch is directly recoverable
from the published version string.

**CI always passes `-Pversion.suffix=…` explicitly** (computed in
`ci.yml` from `GITHUB_REF_NAME` + the `release` dispatch input), so
auto-detect only fires on developer laptops. Safe-default on failure is
`SNAPSHOT` — a glitchy local environment can never silently release
`0.1.0`.

**`githubRelease` refuses SNAPSHOT.** The task throws when `version` ends
in `-SNAPSHOT`. Per policy, SNAPSHOTs never create a GitHub Release — they
live only in GitHub Packages.

## Credentials

**CI (primary path).** `.github/workflows/ci.yml` `publish` job uses the
auto-provided workflow token:

| GitHub Actions value   | Injected as                      | Used for                           |
|------------------------|----------------------------------|------------------------------------|
| `github.actor`         | `ORG_GRADLE_PROJECT_githubActor` | GitHub Packages basic-auth user    |
| `secrets.GITHUB_TOKEN` | `ORG_GRADLE_PROJECT_githubToken` | basic-auth password + `gh` session |

Workflow declares `permissions: packages: write` (for the Packages upload)
and `contents: write` (for `gh release create`). No manual secret config
required.

**Local (ad-hoc).** `./gradlew publish` reads credentials via Gradle's
property lookup: `-PgithubActor=... -PgithubToken=...`, `~/.gradle/gradle.properties`,
or `ORG_GRADLE_PROJECT_*` env vars. Token needs `write:packages`. Missing
credentials only break `publish` — `publishToMavenLocal` and SNAPSHOT dev
loops work without them.

**Downstream consumers.** GitHub Packages Maven requires auth even for
public reads — consumers need a PAT with `read:packages`. Setup example
in [README](README.md) § Modules.
