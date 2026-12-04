# Published artifact compatibility

Requirements: Python 3, JDK 25 or newer (`java`, `javac`, `javap`; optionally set `JAVA_HOME`),
the cached published `io.github.shifting-labs:shifting-codej:0.164.0-1` jar, and a fresh candidate
built with the existing `publish` profile. No additional Python or Maven dependencies are added.

```sh
python3 scripts/check-compatibility.py \
  --candidate /absolute/path/to/shifting-codej-0.174.0-1-SNAPSHOT.jar \
  --output /tmp/codej-compat-final
```

Use `--baseline /absolute/path/to/published.jar` to override the default cached baseline.
The candidate runs with the jars listed in the `runtime-classpath.txt` the publish build writes next
to it (or `--dependencies <file>`): Jackson for every fixture, and Anthropic's optional SDK only
for fixtures that use `ClaudeApi`. `MissingAnthropicSdkConsumer` builds `ClaudeApi` without the SDK
and expects the error that names it.
The checker does not run Maven, download anything, or install artifacts. It writes evidence only
to `--output` and temporary fixture/state directories. Use an output directory outside the checkout.
Run it with the same JDK used to build the candidate.

The check inventories classes from the **baseline**, so new SPI types are additive. It compares:

- Public/protected JVM descriptors, constructors, generic signatures, inheritance, default methods
  and constant declarations/compile-time values for the public API (including both builders),
  the legacy `cli.driver` package, and `ToolServer` exposed by the builders.
- Record component names/order/types, enum values/order, sealed status and permitted subclass names,
  and public runtime constants.
- A relocated Guava sentinel class, no other bundled dependency, and absence of any class entries
  outside `io/github/shiftinglabs/codej/` (including multi-release entries), matching the CI packaging gate.
- Exact reviewed bytes at `io/github/shiftinglabs/codej/sdk/impl/codex-checksums.properties`, relative
  resource lookup from `CodexBinary`, archive/file checksum forms, and the existing release-version
  convention using the runtime `Codex.VERSION` field rather than its inlined value.
- A legacy driver/session/turn implementation and public builder calls compiled **once against
  the baseline only**, then executed with unchanged class bytes on the baseline and candidate in
  separate JVMs. Runtime classpaths contain only those fixture classes, one jar and, for the
  candidate, the Jackson jars its POM requires.
- Exact `provider:<numeric contract>:<native value>` text, including embedded colons and Unicode,
  and Bytequay-style numeric parsing. `TestSessionReferenceCompatibility` separately exercises
  the actual SDK encode/decode bridge, account lanes and malformed references.

The standalone smoke test constructs and closes both providers with explicit temporary state and
missing executables. It does not probe providers, run model turns, read credentials, download
Codex, touch a database, or prove all provider behavior. Signature/source compatibility alone
does not prove behavioral compatibility. The surface snapshot is intentionally strict: edits
within existing types (even compatible additions/reordering) need review; new types are allowed.
The explicit additive-member allowlist contains `Tool.withParameters`, `Codex.Builder.apiKey()`
and `deepSeek()`, `cli.driver.AgentTurnFailureKind.DELIVERY_UNCERTAIN`, and the stopped-subagent
constants released in 0.169.0-3: `AgentEvent.Activity.STOPPED`, and `ActivityState.STOPPED` and
`LifecyclePhase.AGENT_STOPPED` in `cli.driver.ProviderAgentEvent`. Their exact new
declarations/descriptors, runtime fields and places in `values()` are filtered before comparison;
all published members, and the order of every published constant, still compare exactly. The
constants are binary compatible, but an exhaustive `switch` over those enums needs a new case when
recompiled. Full candidate snapshots remain in `*-candidate-full.txt`. Controls prove that changed
or removed existing members, reordered constants and unreviewed additions still fail. The named
factory preserves source compatibility for existing `Tool.of(..., null, ...)` calls.

The Codex pin exception permits only `Codex.VERSION` and its exact checksum resource to change
to a reviewed pair in `CODEX_CHECKSUMS` in the checker. The version field keeps its declaration and descriptor;
only its reviewed value is normalized to the baseline for signature and runtime comparisons.
Every other constant still compares exactly. The checker records both resource hashes and the
candidate's actual Codex version, and preserves unnormalized candidate snapshots as evidence.
An unknown version, changed checksum bytes, moved resource or changed version-field declaration
fails the gate. Verify a new resource with `scripts/codex-checksums.mjs` before recording its hash.

When the candidate contains direct API facades, the checker also runs separate JDK-only HTTP
fixtures for `ClaudeApi` and `DeepSeekApi`. These verify each protocol's tool continuation and
private replay, credential rotation and restart/resume through the unchanged public API. They
exercise only loopback fake servers and use no live credentials or provider executables.

## Build isolation and final gate

When other workers own the checkout, package a temporary **copy** of the latest stable sources,
excluding `.git` and all `target` directories. Use a separate copied Maven cache (ordinary copies
or copy-on-write clones; never symlink/hardlink it to the default repository). For example, in
that temporary source copy, with an already populated isolated cache:

```sh
mvn -o -Dmaven.repo.local=/tmp/codej-compat/repository -Ppublish -DskipTests package
mvn -o -Dmaven.repo.local=/tmp/codej-compat/repository -pl shifting-codej -am \
  -Dtest=TestSessionReferenceCompatibility -Dsurefire.failIfNoSpecifiedTests=false test
```

Do not run those commands in the shared checkout, install a candidate into the default Maven
repository, change Bytequay's tracked dependency/version, or invoke `deploy` or the `release` profile.
For downstream Maven validation, use a temporary Bytequay copy and another isolated cache, stage
the candidate at the unchanged `0.164.0-1` coordinate there, and record the exact tested modules.
Bytequay's checksum reader uses the default home-relative cache path, so its execution also needs
an isolated home resolver or equivalent test setup; changing `maven.repo.local` alone is insufficient.

Record candidate/source hashes and the tested snapshot. Intermediate results must be rerun on the
coordinator's final integrated shaded jar, together with affected unmodified Bytequay tests.
`summary.json`, signature/shape snapshots, diffs and fixture outputs identify what actually passed.

## Focused downstream validation

Keep the consumer's dependency declaration and test sources unchanged. In its temporary source
copy, select only tests that cross the SDK boundary: session references/events, host-tool schemas,
lane factories, accounts, catalog/quota metadata and text helpers. Stage the self-contained
candidate jar alongside the existing published POM at the consumer's unchanged coordinate in an
isolated repository. Verify the staged jar hash and the Surefire reports' actual classpaths.

A large shared cache need not be copied. A temporary Maven settings file can name the isolated
local repository and mirror `*` to a `file:` URL for the existing cache. Maven then copies only
required artifacts into the isolated repository; the original cache remains read-only. Do not use
offline mode while populating through this file mirror. No external mirror is needed when all
selected dependencies are already cached.

Limit Maven to `-T1`, disable JUnit parallel execution and set one Surefire fork. Check effective
configuration: a consumer's literal `<forkCount>4</forkCount>` overrides a command-line property.
Change that literal only in the temporary copy and record the execution-only difference. Use
`JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=1 -Xmx512m -XX:+UseSerialGC'` and low process priority.
Prepare only required upstream modules with tests skipped, then verify the selected consumers.

For a Node packaging reader that resolves `os.homedir()`, an isolated process can override that
resolver and call `syncBuiltinESMExports()` before importing the unchanged reader. This lets it
read the staged candidate without changing the user's home or default Maven cache. Compare the
reader's supported-architecture inventory with the candidate's real checksum resource, including
empty inventories for unsupported architectures. Run local bundle fixture tests serially; do not
start a native build or download a provider executable for this check.

The [direct API connector plan](../../docs/design/direct-api-connectors.md#downstream-integration-validation)
records the completed scoped run, tested revisions, counts and candidate hash. Full application
and live-provider behavior remain outside these checks.

## Checker controls

```sh
python3 scripts/compatibility/test_checker.py
```

These standard-library tests cover descriptor mismatches, missing relocation sentinels, unrelocated
dependency entries, the exact reviewed additive members and enum order, and an added sealed subtype
that `javap -protected -s -constants` cannot see. They also verify that Codex pin normalization
accepts only an explicitly reviewed version and exact resource bytes, preserving all other
declarations, descriptors and runtime constants.
The sealed control uses the cached baseline and JDK, with all compilation in temporary directories.

Run the published jar as both baseline and candidate to test the checker/fixture independently of
the refactor. As a negative control, copy that jar to a temporary file without the checksum resource
and confirm the checker exits nonzero with `success: false`. Keep all controls outside the checkout.

On macOS, the candidate-only Claude API fixture also runs in `coding` mode. It reads a temporary
file through record-bound built-in tools, performs the contained command startup check, and
resumes the same conversation from the shaded artifact. Its classpath contains only the JDK and
candidate jar; no CLI download or live provider is used. Existing baseline-compiled consumer
checks continue unchanged.

`ToolSpiConsumer` is a candidate-only usage example of the new tool SPI. It implements parameter
binding without Class tokens, installs a configured provider, invokes a typed tool through a
wildcard registry entry, encodes the result, and verifies shutdown. Those direct tool examples
start no background work and depend only on the JDK and shaded candidate jar. It also uses
`RecordToolParameters`, the additive `Tool.withParameters` factory and `LegacyToolAdapter` to
run an existing facade tool through the SPI, with explicit host-invocation authority.

The same consumer now injects an alternate WorkspaceReader into the production ReadFileTool.
It binds the existing optional record parameters, supplies an explicit scoped read grant and
encodes the typed FileContent result. This checks the exported handler/resource boundary from
the shaded jar without filesystem access, provider execution or changes to the shared engine.

The provider-installation example also calls ApiEngineConfig.Builder.toolProvider and opens the
real shared engine with a fake ModelClient. It approves and executes the configured greeting tool,
checks its result returns to the model boundary, and closes the session/tool set. This example
uses one bounded engine worker and temporary checkpoint state, with no subprocess, network or
live model request. Configured providers remain separate from model/agent connectors.

That model client also consumes the additive `ModelRequest.history()` SPI: it verifies a complete
empty prefix on the first request, then validates ordered tool continuation against the settled
assistant exchange and its provider/model provenance. Native replay remains separate from this
provider-neutral prefix. This example runs from the shaded artifact with only the JDK on its classpath.

The configured engine example also installs a session-owned `PromptProvider`. The model client
checks that its instruction section reaches the prompt and its contextual section reaches user
input, while tool continuation remains a typed result batch. The example starts no extra executor.

The same engine example installs an `EngineExtensionProvider` implementing separate `ToolPolicy`
and `EngineObserver` ports. It checks prepared requirements, passes admission through the existing
approval path, receives typed metadata notifications, and verifies scope cleanup. No raw model
arguments, prompt text or result content is supplied to the observer.

That engine also borrows `ToolExecutionBudget.bounded(2)` and opts into `maximumParallelTools(2)`.
Its pure greeting handler declares `parallelSafe()`. A two-call batch exercises admission, ordered
typed results/history, observer delivery and lease release from the shaded jar, without another executor.

`ContextCompactionConsumer` is enabled when the candidate exposes `ContextCompactor`. With only the
JDK and shaded jar, it installs a borrowed policy through each public API facade, compacts native
replay twice, and resumes across agents with the policy later disabled. The policy still sees full
canonical history while outgoing requests contain the compacted active context. Loopback HTTP
counts prove that compaction adds no hidden inference calls; no live model or provider CLI is used.
Older candidates skip this additive fixture and keep the existing baseline consumer checks.

`ContextSummarizationConsumer` is enabled separately when `ContextSummarizationPolicy` is present.
It reuses that loopback fixture to opt both public facades into engine-owned LLM summaries. Five
conversation inferences plus two selected summary inferences are counted per provider, with repeated
compaction, full audit-prefix visibility and durable resume after disabling the policy. Summary
generation uses the existing model client; no live provider or separate summary backend is used.

`IncrementalSummaryConsumer` is guarded separately by `ModelCompactionMemory`. It configures both
public API builders with a 2,000-character input bound, summarizes a growing prefix in two chunks,
then restarts and reuses committed memory for the next new group. Request counts and outgoing bodies
check that earlier raw prefixes are not repeated. It uses only the JDK, shaded jar and loopback HTTP;
older candidates continue to skip this additive fixture.

`AuditRetentionConsumer` is guarded by the new `AuditRetentionPolicy`. It enables both public
facades to prune summary-covered history between bounded summary chunks, reopens their format-3
checkpoints, and continues with retention disabled. It verifies raw audit removal and retained
memory through the JDK and shaded jar only. Its synthetic Claude checkpoint is copied to the
report directory as `retained-checkpoint.json` for checking explicit rejection by older readers.

`ContextBudgetConsumer` is guarded by `ContextBudget`. It installs both public facades' sizing and
budget options, triggers compaction from measured pressure, verifies the provider output cap and
resumes the compacted replay. Four conversation requests plus one summary request per provider
confirm that sizing itself adds no inference. Its character counts deliberately simulate token
counts for the loopback fixture; they are not a production tokenizer or provider limit table.

The context-budget packaged consumer also enables `contextBudget(...)` without a custom sizer for
`claude-sonnet-4-5` and `deepseek-flash`. Strict admission must succeed locally and cap the outgoing
output reservation to the smaller of the built-in provider limit and the existing engine turn budget. Each fixture receives exactly one inference;
no token-count or metadata endpoint is needed. These are conservative local estimates, not tokenizer
accuracy tests or a live model-availability check.

`CommandToolsConsumer` compiles with only the JDK and candidate shaded artifact. It verifies the
legacy command executor's unsupported default, then registers `CommandToolProvider` through both
public API facades. A scripted Java backend exercises approval, shared-budget wiring, prepared
resource journaling, typed command/result codecs and stop-before-acknowledgement. No command tree
or external execution runtime is launched; real platform containment requires backend-specific tests.
