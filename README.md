# Workato Agent Extensions

Public Extension API for the Workato on-prem agent (OPA), the matching test
harness, and a set of reference sample extensions — all in one multi-module
Gradle workspace.

An **extension** is a customer-authored Spring `@RestController` that the
Workato on-prem agent exposes over the Workato tunnel, so a Workato recipe
can call code that runs inside the customer's firewall while still looking
like a normal Workato connector action from the recipe editor.

## Contents

- [Modules](#modules)
- [Architecture](#architecture) — module dependencies, deployment targets, runtime call chain
- [Quick start — write an extension](#quick-start--write-an-extension) — eight-step walkthrough from Gradle dependency
  to deployment
- [Building](#building)
    - [Dependency versions](#dependency-versions) — single-BOM policy, how to bump a library
    - [Versioning and publishing](#versioning-and-publishing) — `version.suffix` lever, SNAPSHOT vs release, CI publish
      job
- [Repository layout](#repository-layout)

## Modules

| Module                                                                        | Who uses it                                                       | What's in it                                                                                                                                                                                           |
|-------------------------------------------------------------------------------|-------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **[`workato-agent-extension-api/`](workato-agent-extension-api/README.md)**   | Customers writing an extension.                                   | The public API your `@RestController` compiles against (`AgentExtensionV1`, `AgentExtensionContextV1`, `AgentWebhookV1`). The agent provides the implementation at runtime.                            |
| **[`workato-agent-extension-test/`](workato-agent-extension-test/README.md)** | Customers testing an extension.                                   | Two complementary harnesses: `AgentExtensionHarness` (fast in-memory `MockMvc` runtime, no agent needed) and `DeployedAgentLauncher` (runs the real agent in-process against a deployed dist on disk). |
| **[`workato-agent-extension-demo/`](workato-agent-extension-demo/README.md)** | Anyone looking for a worked example — or evolving the API itself. | Four reference extensions (`security`, `ntlm`, `timer`, `config`) plus their Workato custom connectors (Ruby), JUnit tests, and VCR cassettes. Exercises every pattern the API and the harness expose. |

All three modules publish to GitHub Packages
(`https://maven.pkg.github.com/workato/opa-extensions`) with three
classifiers each: main jar, `-sources`, and `-javadoc`. The `-api` and
`-test` modules ship as regular libraries. The `-demo` module's main jar is
a shaded fat jar (drop into `lib_ext/`); its `-sources` classifier carries
Java code plus the Ruby custom connectors under a top-level `ruby/`
directory, so a customer can clone the reference material straight from
Maven coordinates.

Consuming the artifacts requires a GitHub personal access token with the
`read:packages` scope — GitHub Packages Maven requires authentication even
for public reads. Point Gradle/Maven at
`https://maven.pkg.github.com/workato/opa-extensions` with your GitHub
login and token as the repo credentials.

## Architecture

### Modules, dependencies, deployment

The three modules in this repo (green) sit between two external systems that
are **not** built here: OPA (the on-prem agent, shipped as a separate binary
customers install inside their firewall) and the Workato monolith (SaaS —
hosts recipes and runs Ruby custom connectors).

```mermaid
flowchart TB
    subgraph ws["opa-extensions workspace (this repo)"]
        direction LR
        api["<b>-api</b><br/>public contract:<br/>AgentExtensionV1, context, webhooks"]
        test["<b>-test</b><br/>MockMvc harness +<br/>DeployedAgentLauncher"]
        demo["<b>-demo</b><br/>reference extensions +<br/>Ruby custom connectors"]
    end

    agent["<b>OPA</b><br/>on-prem agent<br/>(separate binary, in customer's firewall)"]
    monolith["<b>Workato monolith</b><br/>SaaS: recipes + custom-connector runtime"]

    test -- "api project(':-api')" --> api
    demo -- "compileOnly project(':-api')" --> api
    demo -- "testImplementation project(':-test')" --> test

    agent -. "implements at runtime<br/>(ships -api JAR in dist)" .-> api
    test -. "emulates -api in-process<br/>(MockMvc)" .-> api

    demo == "Java fat jar<br/>→ agent's lib_ext/" ==> agent
    demo == "Ruby connector<br/>→ installed as custom connector" ==> monolith
    test == "starts in-process<br/>for DeployedAgentLauncher tests" ==> agent
    monolith <== "Workato tunnel" ==> agent

    classDef repo fill:#d4edda,stroke:#28a745,color:#000
    classDef external fill:#e2e3e5,stroke:#6c757d,color:#000
    class api,test,demo repo
    class agent,monolith external
```

Legend: solid arrows = Gradle compile-time dependencies; dotted = runtime
API implementation; thick = deployment / process-boundary interaction.

### Runtime call chain — recipe to extension

A Workato recipe step invokes a custom connector action; the connector
tunnels through OPA; OPA dispatches to the customer's `@RestController`;
the controller reads its own YAML config and the per-call connection values
via `AgentExtensionV1`.

```mermaid
flowchart LR
    recipe["<b>Workato recipe</b><br/>(monolith)"]
    conn["<b>Custom connector</b><br/>(Ruby, from -demo)<br/>defines connection schema +<br/>action input/output"]
    opa["<b>OPA router</b>"]
    ext["<b>@RestController extension</b><br/>(from -demo fat jar,<br/>loaded from lib_ext/)"]
    svc["<b>AgentExtensionV1</b><br/>(provided by agent, contract from -api):<br/>• extension YAML config<br/>• connection values (set in monolith UI)<br/>• webhook publisher"]

    recipe -->|"step: call connector action"| conn
    conn -->|"HTTPS over Workato tunnel"| opa
    opa -->|"routes by extension name"| ext
    ext <-->|"inject &amp; query"| svc

    classDef mono fill:#e7f3ff,stroke:#0366d6,color:#000
    classDef agentNode fill:#fff3cd,stroke:#f0ad4e,color:#000
    classDef extNode fill:#d4edda,stroke:#28a745,color:#000
    class recipe,conn mono
    class opa,svc agentNode
    class ext extNode
```

Key split of responsibilities between the two sides of the tunnel:

- **Connection schema** (field names, types, OAuth flow, secret fields) is
  declared in the Ruby connector — it is what the end user sees in the
  Workato connection-setup UI.
- **Connection values** (what the user typed in) live in the monolith but
  are forwarded on every call so the extension can read them through
  `AgentExtensionV1`.
- **Extension YAML config** is static per-deployment configuration living
  in the agent's `config.yml` under `extensions:` — also exposed through
  `AgentExtensionV1`.

## Quick start — write an extension

1. Take a dependency on `workato-agent-extension-api` (compile-only; the
   agent provides it at runtime) and on `workato-agent-extension-test`
   (test-only).
2. Write a Spring `@RestController`. Inject `AgentExtensionV1` to read the
   endpoint's YAML configuration and (optionally) send webhooks back to a
   Workato recipe. See [`workato-agent-extension-api/README.md`](workato-agent-extension-api/README.md)
   for the complete API reference and allowed-packages rules.
3. Write a JUnit test using `AgentExtensionHarness` — it wires your
   controller into a hermetic `MockMvc` context, no agent needed. See
   [`workato-agent-extension-test/README.md`](workato-agent-extension-test/README.md).
4. For live debugging against the real agent, add a
   `<Name>ExtensionDeployedTest` driven by `DeployedAgentLauncher`. The
   launcher starts the agent in-process, so IDE breakpoints fire inside
   both your controller and the agent itself (routing, mTLS, classloader
   isolation, gateway tunnel). Manual-only.
5. Write the Workato-facing side as a custom connector at
   `src/main/ruby/<name>/connector.rb` — recipes talk to the connector,
   the connector talks to your `@RestController` on the agent.
6. Spec the connector with the Workato SDK + RSpec + VCR under
   `src/test/ruby/<name>/`; cassettes live under
   `src/test/resources/tape_library/<name>/` and `record: :none` keeps
   tests off the network.
7. Hook the Ruby suite into Gradle via a one-line JUnit bridge — a
   `<Name>ConnectorRspecTest` whose `@Test` calls
   `ConnectorRspecRunner.runAndAssertPasses()`. `./gradlew :<module>:test`
   then runs the Ruby suite as part of the regular Java test report.
8. Package as a fat jar, drop it into `<agent>/lib_ext/`, add an entry under
   `extensions:` in the agent's `config.yml`.

Steps 3 – 7 are worked end-to-end — Java extension, `AgentExtensionHarness`,
Ruby connector, RSpec/VCR cassettes, `DeployedAgentLauncher`, full
Workato → OPA debugging chain — in
[`workato-agent-extension-demo/README.md`](workato-agent-extension-demo/README.md)
§ "Development workflow" and § "Ruby custom-connector tests".

Worked examples sit in
[`workato-agent-extension-demo/`](workato-agent-extension-demo/README.md),
each with its own README explaining which API features it demonstrates
and shipping both the Java extension and the matching Ruby connector +
RSpec suite.

## Building

```sh
./gradlew build          # Build + test every module (Java + Ruby)
./gradlew test           # Run every test suite
./gradlew :<module>:build # Build one module only
```

- **Java:** 21 target. Gradle wrapper is 9.9.1 (supports JDK 25+/26 as the
  launcher JVM).
- **Ruby:** 3.4+ (enforced by the Gemfile's `ruby '~> 3.4.0'` directive —
  no `.tool-versions` or `.ruby-version` file in the repo; use whichever
  Ruby manager you prefer or system Ruby). Only the demo module uses Ruby —
  the sibling connector tests run via `bundle exec rspec` through Gradle.

### Dependency versions

Every third-party version is pinned by a single BOM at
[`libs/workato-onprem-bom-0.1.0.xml`](libs/workato-onprem-bom-0.1.0.xml) and
consumed by every module as
`platform('com.workato.agent:workato-agent-bom:0.1.0')`. Module build files
declare `group:name` without versions. To bump a library, edit the BOM and
rebuild.

See [`CLAUDE.md`](CLAUDE.md) § Dependency version management for the
authoring workflow (GAV substitution, versionless-import stripping, Spring
7 floor), and each module's own `CLAUDE.md` for maintainer-facing
conventions.

### Versioning and publishing

The base version lives in [`gradle.properties`](gradle.properties)
(`version=0.1.0`); the `version.suffix` property flips the build between
release and SNAPSHOT:

| How you invoke Gradle                                   | Effective version                                                                                      | Where it lands                                               |
|---------------------------------------------------------|--------------------------------------------------------------------------------------------------------|--------------------------------------------------------------|
| `./gradlew publish` (no suffix flag)                    | auto-detect from git: `0.1.0-${branch}-SNAPSHOT`, or `0.1.0-SNAPSHOT` on master / main / detached HEAD | GitHub Packages (SNAPSHOT semantics from the version)        |
| `./gradlew publish -Pversion.suffix=SNAPSHOT`           | `0.1.0-SNAPSHOT`                                                                                       | GitHub Packages                                              |
| `./gradlew publish -Pversion.suffix=feature-x-SNAPSHOT` | `0.1.0-feature-x-SNAPSHOT`                                                                             | GitHub Packages                                              |
| `./gradlew publish -Pversion.suffix=`                   | `0.1.0` (explicit release)                                                                             | GitHub Packages                                              |
| `./gradlew publishToMavenLocal`                         | same resolution rules                                                                                  | `~/.m2/repository/com/workato/agent/`                        |
| `./gradlew publish githubRelease -Pversion.suffix=`     | `0.1.0` + GitHub Release `v0.1.0` with every module's `*.jar` attached                                 | GitHub Packages + github.com/workato/opa-extensions/releases |

Branch name on `release-0.1.0` → the auto-detected SNAPSHOT version becomes
`0.1.0-release-0.1.0-SNAPSHOT`, so a published `-SNAPSHOT` artifact always
identifies the branch it was built from.

Publishing runs in CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml))
as the `publish` job (`needs: build`, so a red test suite blocks every
upload). Every push triggers a SNAPSHOT publish; a manual *Actions → CI →
Run workflow* with `release: true` triggers a release publish plus a
GitHub Release. Credentials are the workflow's auto-provided `GITHUB_TOKEN`
(scoped via `permissions: packages: write`) plus `github.actor` — no
additional repo secrets are required. See [`CLAUDE.md`](CLAUDE.md)
§ Versioning and publishing for the full table and local-override
instructions.

## Repository layout

```
./
├── build.gradle                       # Shared config + maven repo pointing at build/bom-repo
├── settings.gradle                    # Module includes + BOM materialisation
├── CLAUDE.md                          # Workspace overview for Claude / maintainers
├── libs/
│   └── workato-onprem-bom-0.1.0.xml   # Single source of truth for dependency versions
├── build/bom-repo/                    # Generated (gitignored) Maven layout serving the BOM
├── gradle/wrapper/                    # Gradle 9.9.1
├── workato-agent-extension-api/       # Published to GitHub Packages (jar + sources + javadoc)
│   ├── README.md                      # ← customer-facing API guide
│   ├── CLAUDE.md                      # ← maintainer invariants
│   └── src/main/java/com/workato/agent/extension/api/
├── workato-agent-extension-test/      # Published to GitHub Packages (jar + sources + javadoc)
│   ├── README.md                      # ← customer-facing test-harness guide
│   ├── CLAUDE.md                      # ← maintainer invariants
│   └── src/main/java/com/workato/agent/extension/test/
└── workato-agent-extension-demo/      # Published to GitHub Packages (shaded fat jar + sources incl. Ruby + javadoc)
    ├── README.md                      # ← customer-facing six-step walkthrough
    ├── CLAUDE.md                      # ← demo-specific conventions (dep scoping, Ruby, DeployedTest)
    └── src/
        ├── main/java/com/workato/agent/extension/demo/{security,ntlm,timer,config}/
        ├── main/ruby/{security,ntlm,timer,config}/connector.rb
        ├── test/java/com/workato/agent/extension/demo/{security,ntlm,timer,config}/
        ├── test/resources/extensions/*.yml          # YAML fixtures for AgentExtensionHarness
        ├── test/resources/tape_library/*/           # VCR cassettes for Ruby RSpec
        └── test/ruby/                               # Shared Gemfile + per-connector specs
```
