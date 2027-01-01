# Dependencies and lanes

You add one dependency, then pick a lane: a builder that returns an `Agent`. Every lane gives you
the same `Session`, `Turn`, `AgentEvent` and `TurnResult` types, so code written for one lane runs
on another. What differs is what you install, how you sign in, and, for `ClaudeApi` only, one more
dependency.

## Add the dependency

Maven:

```xml
<dependency>
    <groupId>io.github.shifting-labs</groupId>
    <artifactId>shifting-codej</artifactId>
    <version>${shifting-codej.version}</version>
</dependency>
```

Gradle:

```kotlin
implementation("io.github.shifting-labs:shifting-codej:$shiftingCodejVersion")
```

What comes with it:

| Library | How | Notes |
| --- | --- | --- |
| Jackson `jackson-databind`, `jackson-datatype-jdk8` 2.19 | Ordinary dependency; your build adds it | If you pin Jackson, for example through Spring Boot, keep it at 2.19 or newer. |
| Guava | Inside the jar, renamed | Never meets your own Guava. [It is being removed.](design/remove-guava.md) |
| Anthropic Java SDK | Optional; not added | Only `ClaudeApi` needs it. Add it yourself, as shown under [Direct Claude API](#direct-claude-api). |

You also need Java 25, macOS 14 or newer on Apple silicon or Linux on arm64 or x86_64, and the JVM flag
`--enable-native-access=ALL-UNNAMED`. Without it the JDK warns: the library starts each CLI in its
own process session so it can stop the CLI's whole process tree.

Releases up to and including 0.169.0-5 carry Jackson and the Anthropic SDK renamed inside the jar;
they need no other dependency.

## Pick a lane

| Lane | Builder | What runs | Install | Sign-in | Extra dependency |
| --- | --- | --- | --- | --- | --- |
| Codex | `Codex.builder()` | Codex App Server | Nothing: the library downloads Codex | ChatGPT login, once per home folder | None |
| Codex with an OpenAI key | `Codex.builder().apiKey()` | Codex App Server | Nothing | `OPENAI_API_KEY`, or `apiKey(supplier)` | None |
| Codex through a gateway | `Codex.builder().gateway(url, token)` | Codex App Server | Nothing | The gateway's token | None |
| DeepSeek through Codex | `Codex.builder().deepSeek()` | Codex App Server | Nothing | `DEEPSEEK_API_KEY`, or `deepSeek(supplier)` | None |
| Claude Code | `Claude.builder()` | `claude` CLI | Claude Code 2.1.200 or newer as `claude` | Claude login, once per config folder; or `gateway(url, token)` | None |
| Antigravity | `Antigravity.builder()` | `agy` over ACP | Antigravity CLI 1.5.10 or newer as `agy` | Google sign-in, or `apiKey()` with `GEMINI_API_KEY` | None |
| Direct Claude API | `ClaudeApi.builder()` | HTTP; no CLI | Nothing | `ANTHROPIC_API_KEY`, or `apiKey(supplier)` | `com.anthropic:anthropic-java-core` |
| Direct DeepSeek API | `DeepSeekApi.builder()` | HTTP; no CLI | Nothing | `DEEPSEEK_API_KEY`, or `apiKey(supplier)` | None |

Each Codex lane takes only one of `account`, `gateway`, `deepSeek` and `apiKey`; `build()` refuses
more. Each agent keeps its login and settings in its own folder under the state folder, never in
`~/.codex` or `~/.claude`, so your own CLI settings never reach a session.

## Check an agent before its first session

`build()` starts no process and sends no request. `status()` says whether the lane is ready and,
when a login is missing, the command that signs in to the agent's own folder:

```java
try (Agent agent = Codex.builder().build()) {
    AgentStatus status = agent.status();
    if (!status.ready()) {
        System.err.println(status.detail());
        status.signInCommand().ifPresent(command -> System.err.println("Sign in with: " + command));
    }
}
```

`status()` never throws for a missing or signed-out CLI. It reports `CLI_MISSING`,
`UNSUPPORTED_VERSION`, `SIGN_IN_REQUIRED`, `TEMPORARILY_UNAVAILABLE` or `UNAVAILABLE`.

## CLI lanes: Codex, Claude Code and Antigravity

The CLI runs the agent loop; the library starts and stops it, and owns every process it starts.
A new session can only read (`Access.READ_ONLY`). Turn on writes with `Access.WORKSPACE_WRITE`.

```java
try (Agent codex = Codex.builder().build();
        Session session = codex.startSession(SessionOptions.in(checkout).build())) {
    if (session.run(Input.text("Summarize this repository in three lines")) instanceof TurnResult.Completed done) {
        System.out.println(done.finalText());
    }
}
```

The other CLI lanes differ only in the builder:

```java
Agent openAi = Codex.builder().apiKey().build();
Agent gateway = Codex.builder().gateway(URI.create("https://llm.example.com/v1"), vault::gatewayToken).build();
Agent deepSeekOnCodex = Codex.builder().deepSeek().build();
Agent claude = Claude.builder().build();
Agent google = Antigravity.builder().apiKey().build();
```

- **Codex.** The first `build()` downloads Codex, about 150 MB, from OpenAI's npm package and checks
  it against hashes in the jar. `Codex.VERSION` names the release; the library's version starts with
  it. To run your own Codex, pass `executable(path)`. Behind a company npm mirror, see the README.
- **Claude Code.** Install it yourself. Pass `executable(path)` when `claude` is not on the `PATH`.
- **Antigravity.** Install it yourself. Omit `apiKey()` to use Google sign-in. Antigravity has no
  native web search.

## API lanes: Claude API and DeepSeek API

These lanes send HTTP requests directly and start no CLI. The library's own engine runs the agent
loop, saves the conversation in the profile folder and runs your tools. Both require a model id.

A session must use `Access.TOOLS_ONLY`: the agent answers and calls the `Tool`s you register. For
file reads, edits and contained commands, add `codingTools(CodingTools.defaults())` to the builder,
then `READ_ONLY` or `WORKSPACE_WRITE` work too; commands need macOS. Without coding tools, a
`READ_ONLY` session, network access, web search or extra writable folders fail with "Requested API
engine access or constraints are unsupported; coding tools require explicit configuration".

### Direct Claude API

Add Anthropic's Java SDK at the version the library names. It brings Kotlin and a few other
libraries onto your classpath.

```xml
<dependency>
    <groupId>com.anthropic</groupId>
    <artifactId>anthropic-java-core</artifactId>
    <version>3.8.0</version>
</dependency>
```

```java
try (Agent agent = ClaudeApi.builder().model(modelId).apiKey().stateDirectory(stateDir).build();
        Session session = agent.startSession(SessionOptions.in(workDir).access(Access.TOOLS_ONLY).build())) {
    TurnResult result = session.run(Input.text("Hello"));
}
```

Without the SDK, `build()` throws `IllegalStateException` naming the dependency and version to add.
No other lane loads it.

### Direct DeepSeek API

```java
try (Agent agent = DeepSeekApi.builder().model(modelId).apiKey().stateDirectory(stateDir).build();
        Session session = agent.startSession(SessionOptions.in(workDir).access(Access.TOOLS_ONLY).build())) {
    TurnResult result = session.run(Input.text("Hello"));
}
```

This is separate from DeepSeek through Codex: a saved conversation from one cannot resume in the other.

## Everything else is the same on every lane

The README covers the shared session API: [watching a turn](../README.md#watch-a-turn-as-it-runs),
[approvals](../README.md#let-it-write-with-approvals), [your own tools](../README.md#give-it-your-own-tools),
[questions](../README.md#let-it-ask-questions), [steering, stopping and resuming](../README.md#steer-stop-and-resume),
and [accounts and gateways](../README.md#accounts-gateways-and-claude).

## Versions in each release

Each release adds a row.

| shifting-codej | Codex | Jackson | Anthropic SDK |
| --- | --- | --- | --- |
| 0.180.0-1 | 0.180.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.179.0-6 | 0.179.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.179.0-5 | 0.179.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.179.0-4 | 0.179.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.179.0-3 | 0.179.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.179.0-2 | 0.179.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.179.0-1 | 0.179.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-11 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-10 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-9 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-8 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-7 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-6 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-5 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-4 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-3 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-2 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.174.0-1 | 0.174.0 | 2.19.4, ordinary dependency | 3.8.0, optional |
| 0.169.0-1 to 0.169.0-5 | 0.169.0 | Inside the jar | Inside the jar |

## When something is missing

| You see | Cause | Fix |
| --- | --- | --- |
| `NoClassDefFoundError: com/fasterxml/jackson/...` | The jar runs without its dependencies, for example `java -cp shifting-codej.jar` | Run through Maven or Gradle, or add the Jackson jars to the classpath |
| `NoSuchMethodError` inside Jackson | Your build pins a Jackson older than 2.19 | Raise the pin to 2.19 or newer |
| `IllegalStateException: ClaudeApi needs Anthropic's Java SDK ...` | `ClaudeApi` without the optional SDK | Add the dependency the message names |
| `status()` reports `CLI_MISSING` | `claude` or `agy` is not installed or not on the `PATH` | Install it, or pass `executable(path)` |
| `status()` reports `SIGN_IN_REQUIRED` | The agent's own folder has no login | Run the command from `status().signInCommand()` |
| "Requested API engine access or constraints are unsupported" | An API lane session asks for file access or sandbox options without coding tools | Use `Access.TOOLS_ONLY`, or add `codingTools(...)` to the builder |
