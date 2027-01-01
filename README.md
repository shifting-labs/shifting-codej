# shifting-codej

Run [Codex](https://github.com/openai/codex), [Claude Code](https://github.com/anthropics/claude-code)
and [Antigravity CLI](https://antigravity.google/docs/cli/acp/)
from Java through one small API: sessions, turns, live events, approvals, questions, and tools of
your own. Direct Anthropic and DeepSeek API sessions use the same API through `ClaudeApi` and `DeepSeekApi`.

OpenAI ships Codex SDKs for Python and TypeScript; this is one for Java, and it drives Claude Code
the same way. CLI agents run on your machine, and the library owns every process they start.
`ClaudeApi` uses the Anthropic Java SDK, which you add yourself; `DeepSeekApi` uses Chat Completions over JDK HTTP.
Both use the shared API engine and keep conversation replay locally.

> Draft. Not released yet.

## Requirements

- Java 25 or newer, the current LTS release.
- macOS 14 or newer on Apple silicon, or Linux on arm64 or x86_64. Intel Macs are planned.
- On Linux: bubblewrap at `/usr/bin/bwrap` for Claude's status checks and sandbox (Claude's sandbox
  also needs `socat`), and `jq` at `/usr/bin/jq` for review sessions. In a container, run an init
  process (`docker run --init`) so the processes the SDK stops are reaped. Antigravity runs only on macOS.
- Codex: nothing to install. The first time you build a Codex agent, the SDK downloads Codex
  0.180.0, the release it's tested against, from OpenAI's npm package: about 150 MB, exactly as
  OpenAI built and signed it. To run your own Codex instead, pass `Codex.builder().executable(path)`.
- Internet access the first time, unless you pass `executable(path)`.
- Claude Code 2.1.200 or newer, installed as `claude`.
- For Google, install Antigravity CLI 1.5.10 or newer as `agy`, or pass its path to `Antigravity.builder().executable(path)`.
- Run with `--enable-native-access=ALL-UNNAMED`, or the JDK warns: the SDK starts each CLI in its own
  process session through the JDK's foreign-function API, so it can stop the CLI's whole process tree.

## Install

```xml
<dependency>
    <groupId>io.github.shifting-labs</groupId>
    <artifactId>shifting-codej</artifactId>
    <version>0.180.0-1</version>
</dependency>
```

- Maven also brings Jackson 2.19 (`jackson-databind` and `jackson-datatype-jdk8`); if your build pins
  Jackson, keep it at 2.19 or newer. Guava is renamed inside the jar, so it never meets yours.
- `ClaudeApi` needs Anthropic's Java SDK, an optional dependency you add yourself: see
  [Direct Claude API](#direct-claude-api). Nothing else loads it.
- [Dependencies and lanes](docs/lanes.md) lists what each lane needs installed, how it signs in,
  and which Codex, Jackson and Anthropic SDK versions each release uses.
- The SDK's version starts with the Codex release it runs: `0.180.0-1` runs Codex 0.180.0, and
  `0.180.0-2` contains Codej fixes on the same Codex. `Codex.VERSION` names it.
- The first `Codex.builder().build()` downloads Codex into `~/Library/Caches/shifting-codej/codex/`
  and checks it against hashes recorded in the SDK; anything else is refused. Later builds reuse that
  copy without a network request. Versions no build has used for 30 days are deleted.
- When the download fails, `build()` still returns an agent; `status()` says why and suggests
  `executable(path)`.

### Behind a company npm mirror

If your network allows only an internal npm mirror, point the SDK at it with an environment variable
or a Java system property; the property wins if both are set:

```bash
export CODEJ_CODEX_REGISTRY=https://artifactory.example.com/artifactory/api/npm/npm-remote/
java -Dcodej.codex.registry=https://artifactory.example.com/artifactory/api/npm/npm-remote/ -jar my-app.jar
```

The SDK then downloads `<mirror>/@openai/codex/-/codex-0.180.0-darwin-arm64.tgz` from the mirror only,
with the same checks; on Linux, `codex-0.180.0-linux-arm64.tgz` or `codex-0.180.0-linux-x64.tgz`. To see whether your mirror has it:

```bash
curl -I https://artifactory.example.com/artifactory/api/npm/npm-remote/@openai/codex/-/codex-0.180.0-darwin-arm64.tgz
```

A mirror that needs a login isn't supported; install Codex with your own tools and pass
`executable(path)`.

## Quick start

```java
public static void main(String[] args)
        throws InterruptedException
{
    try (Agent codex = Codex.builder().build();
            Session session = codex.startSession(SessionOptions.in(Path.of(".")).build())) {
        TurnResult result = session.run(Input.text("Summarize this repository in three lines"));
        if (result instanceof TurnResult.Completed done) {
            System.out.println(done.finalText());
        }
    }
}
```

A new session can only read, and every request beyond that is denied. Turn on what you need.

## Five types

| Type | What it is |
| --- | --- |
| `Agent` | One provider account. CLI builders include `Codex.builder()`, `Claude.builder()`, and `Antigravity.builder()`. |
| `Session` | One conversation in one working directory. |
| `Turn` | One message you sent, and the agent's work on it. |
| `AgentEvent` | What the agent does during a turn, as it happens. |
| `TurnResult` | How the turn ended: `Completed`, `Failed` or `Interrupted`. |

Everything else configures these: `SessionOptions`, `TurnOptions`, `Input`, `Tool`,
`ApprovalHandler` and `QuestionHandler`.

## Check the agent first

```java
AgentStatus status = codex.status();
if (!status.ready()) {
    System.err.println(status.detail());
    status.signInCommand().ifPresent(command -> System.err.println("Sign in with: " + command));
    return;
}
for (Model model : codex.models()) {
    System.out.println(model.id() + (model.isDefault() ? " (default)" : ""));
}
for (Limits.Window window : codex.limits().windows()) {
    System.out.println(window.label() + ": " + window.usedPercent() + "% used");
}
```

- `status()` never throws for a missing or signed-out CLI. It says what is wrong: `CLI_MISSING`,
  `UNSUPPORTED_VERSION`, `SIGN_IN_REQUIRED`, `TEMPORARILY_UNAVAILABLE` (try again later) or
  `UNAVAILABLE`.
- `limits()` reads the account's usage limits without spending a request.
- The first session checks the CLI too, so you can skip `status()` and catch `AgentException`.

## Watch a turn as it runs

```java
Turn turn = session.start(Input.text("Run the tests and fix what fails"), event -> {
    switch (event) {
        case AgentEvent.MessageDelta delta -> System.out.print(delta.delta());
        case AgentEvent.Command command when command.activity() == AgentEvent.Activity.STARTED -> System.out.println("$ " + command.command());
        case AgentEvent.FileChange change -> System.out.println("edited " + change.path());
        default -> {}
    }
});

switch (turn.await()) {
    case TurnResult.Completed done -> System.out.println("Done, " + done.usage().outputTokens() + " tokens written");
    case TurnResult.Failed failed -> System.err.println("Failed: " + failed.message());
    case TurnResult.Interrupted _ -> System.err.println("Stopped");
}
```

- A turn's events arrive in order, one at a time, on the agent's callback executor: a new virtual
  thread per callback by default, never the thread that reads the CLI. A slow listener cannot stall
  the agent.
- `result()` completes after the listener has returned for the turn's last event.
- Keep the `default` case. Providers keep adding kinds of work, so new event types can arrive in a
  minor release. `TurnResult` and `Approval` change only in a major release, so their `switch` can
  list every case.

## Let it write, with approvals

```java
Set<String> safe = Set.of("mvn -q test", "mvn -q verify");

ApprovalHandler approvals = approval -> switch (approval) {
    case Approval.Command command when safe.contains(command.command()) -> completedStage(Decision.ALLOW_ONCE);
    case Approval.FileChange _ -> completedStage(Decision.ALLOW_ONCE);
    default -> askOnSlack(approval);   // completes when a person decides
};

Session session = codex.startSession(SessionOptions.in(checkout)
        .access(Access.WORKSPACE_WRITE)
        .approvals(approvals)
        .approvalTimeout(Duration.ofMinutes(10))
        .build());
```

`Access` is `TOOLS_ONLY`, `READ_ONLY` or `WORKSPACE_WRITE`, and the provider's sandbox enforces it.
Anything beyond it goes to your handler, which may answer at once or later. A decision that does
not arrive in time, a failed stage, a thrown exception, or a decision outside `approval.choices()`
all count as `DENY`. `Decision.deny(reason)` tells the agent why. `ALLOW_FOR_SESSION` also allows
matching later requests, when the provider offers it. A command's request says whether it would run
inside the sandbox, and the hosts it would reach when the provider names them.

## Widen the sandbox

```java
Session session = codex.startSession(SessionOptions.in(checkout)
        .access(Access.WORKSPACE_WRITE)
        .allowNetwork()                                  // builds may download dependencies
        .writableRoot(Path.of(System.getProperty("user.home"), ".m2", "repository"))
        .denyCommand("git push")                         // refused without asking you
        .readOnlySubagents()
        .build());
```

Each setting is off until you turn it on:

| Setting | What it allows or refuses |
| --- | --- |
| `allowNetwork()` | Commands may use the network. |
| `allowWebSearch()` | The agent may search and fetch the web with its own tools. |
| `allowCommits()` | Commands may commit, also in a linked Git worktree. |
| `writableRoot(path)` | One more folder the agent may write. |
| `denyCommand(prefix)` | Commands that start with it are refused. |
| `denyRead(path)` | The agent may not read it. Claude only. |
| `noSubagents()`, `readOnlySubagents()` | No helpers, or helpers that only read. |
| `approveEveryCommand()`, `approveEveryEdit()` | Every command, or every edit, goes to your handler first. |
| `fixedSandbox()` | Nothing during the session can widen the sandbox. |

## Give it your own tools

```java
record IssueKey(String key) {}

Tool readIssue = Tool.of("read_issue", "Reads one issue by its key, such as ENG-1", IssueKey.class,
        args -> tracker.text(args.key()));

Session session = codex.startSession(SessionOptions.in(checkout)
        .tool(readIssue)
        .instructions("Read the issue before you change any code.")
        .build());
```

The record's components become the tool's JSON schema, and each call binds into a new record. A
handler may block. An exception it throws reaches the agent as a failed call, and the turn goes on.
Only the root agent can call a tool unless you pass `readIssue.forSubagents()`. For arguments a
record cannot describe, use `Tool.withSchema(name, description, jsonSchema, handler)`.

The model reaches your tools through an MCP server named `codej`: Claude sees `mcp__codej__read_issue`,
and both providers get a `codej_call_tool` catalog. To use your application's name instead:

```java
Agent codex = Codex.builder().toolServerName("tracker").build();
```

## Connect MCP servers

```java
Session session = claude.startSession(SessionOptions.in(checkout)
        .mcpServer(new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp")))
        .mcpServer(new McpServer.Local("catalog", "/usr/local/bin/catalog-mcp", List.of("--stdio"),
                Map.of("CATALOG_TOKEN", catalogToken)))
        .approvals(approvals)
        .build());
```

The agent connects to these servers with its own MCP client, beside the `codej` server that carries
your tools. A server that needs a browser sign-in is signed in by the agent, and the sign-in stays in
the agent's profile for its later sessions:

```java
McpServer docs = new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"));
if (claude.mcpStatus(List.of(docs)).getFirst().state() == McpServerStatus.State.SIGN_IN_NEEDED) {
    try (McpSignIn signIn = claude.mcpSignIn(docs)) {
        browser.open(signIn.url());   // the agent listens for the browser's return
        McpServerStatus connected = signIn.result().toCompletableFuture().join();
        System.out.println(connected.tools());
    }
}
claude.mcpSignOut(docs);
```

`mcpStatus` connects the way a session would, without a model request, and lists each server's tools.
Claude CLI and Codex do all three; Antigravity reports `UNKNOWN` and cannot sign in; the direct API
engine checks servers but cannot sign in. Each Codex home keeps its sign-ins in its own file, apart
from every other Codex on the machine.

A client registered with a secret takes it as `clientSecret`, beside its `clientId`. Claude CLI
signs in with it: before the sign-in, `claude mcp add-json` keeps it in the profile's credentials,
reading it from its environment, and lists the server in the profile's user settings, which sessions
do not read. That server can send no headers. Codex reads a client secret only from its
configuration, which would put it on a command line, so it refuses that sign-in.

Calls to a server's tools are approved like the agent's other actions: Claude's permission mode and
Codex's automatic reviewer decide them, and a call they pass on reaches your `ApprovalHandler` as an
`Approval.ToolUse` such as `mcp__docs__search`. A Codex session that approves every command passes
on every call. Header values and variables never reach a command line: Claude reads them from a file
only you can read, and Codex from its own environment, which model commands do not inherit.
Antigravity gets the servers in its session setup. It has no sign-in command, so give it servers
that need no browser sign-in.

To keep some of a server's tools from Claude CLI, deny them on the server. Claude refuses every call
to them, whatever its permission mode would allow. Take the names from `mcpStatus`: a name the server
does not list denies nothing. Codex, Antigravity and the direct API engine cannot deny a server's
tools, so they refuse such a session.

```java
McpServer chat = new McpServer.Remote("chat", URI.create("https://mcp.example.com/mcp"))
        .withDeniedTools(List.of("send_message", "schedule_message"));
```

Codex signed in with ChatGPT also reaches the apps that account has connected, such as Slack. A
session turns them on only by naming them: `appTools` names one app's tools, every other app stays
off, and the named tools run without asking your `ApprovalHandler`. Give the app's ID and its tools'
names as Codex lists them. Claude CLI, Antigravity, the direct API engines and Codex on any other
sign-in refuse such a session.

```java
Session session = codex.startSession(SessionOptions.in(workDir)
        .access(Access.TOOLS_ONLY)
        .appTools(slackAppId, List.of("slack.slack_read_channel", "slack.slack_search_users"))
        .build());
```

`ClaudeApi` and `DeepSeekApi` connect with their own small MCP client when the session opens, and
close the connections when it closes: local commands, and remote servers that need no sign-in or
take a token in a header.

```java
Session session = api.startSession(SessionOptions.in(workDir)
        .access(Access.TOOLS_ONLY)
        .mcpServer(new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"),
                Map.of("Authorization", "Bearer " + docsToken), Optional.empty(), Optional.empty()))
        .approvals(approvals)
        .build());
```

The model sees each tool as `<server>__<tool>`, such as `docs__search`. A name with other characters
is lowercased, gets `_` for each of them, and ends in a short hash. A call reaches your
`ApprovalHandler` as an `Approval.ToolUse`, like a call to your own tools. Text results reach the
model; images and other content are only named. The engine cannot sign in through a browser: it
refuses a server with a `clientId` or `callbackPort`, a server that answers 401 stops the session
from starting, and `mcpStatus` reports both as `SIGN_IN_NEEDED`.

## Let it ask questions

```java
Session session = codex.startSession(SessionOptions.in(checkout)
        .questions(ui::ask)   // completes when the user answers
        .build());
```

Without a question handler, the agent is told it cannot ask, and decides for itself.

## A text-only helper

```java
Path empty = Files.createTempDirectory("naming");
try (Session session = codex.startSession(SessionOptions.in(empty).access(Access.TOOLS_ONLY).build())) {
    return session.run(Input.text("Name this task in at most five words: " + request));
}
```

`TOOLS_ONLY` removes the shell, file and web tools; with no tools of your own, the agent can only
answer.

## Per-turn settings

```java
TurnOptions quick = TurnOptions.defaults()
        .withModel("gpt-6-astra")
        .withEffort("low")
        .withTimeLimit(Duration.ofMinutes(10));
session.start(Input.text("List the modules this change touches"), quick, _ -> {});
```

- `withServiceTier(tier)` picks one of the model's `serviceTiers()`.
- A turn past its time limit ends as `Failed` with `TIME_LIMIT`.
- A turn the provider never received ends as `Failed` with `NOT_SENT`. One it may or may not have
  received ends with `DELIVERY_UNCERTAIN`, so look before you send it again.

## Steer, stop and resume

```java
Turn turn = session.start(Input.text("Upgrade the build to Java 25"), _ -> {});
if (codex.status().capabilities().steering()) {
    turn.steer(Input.text("Leave the Gradle wrapper alone"));
}
stop.onClick(turn::interrupt);

String saved = session.ref().orElseThrow().asString();   // keep it anywhere; empty until the provider saved it
session.close();

Session resumed = codex.resumeSession(SessionRef.parse(saved), SessionOptions.in(checkout).build());
```

- `interrupt()` stops the provider's work, then `result()` holds `Interrupted`.
- `steer` throws `DeliveryUncertainException` when the provider may or may not have the input.
- Between turns a session may keep its process for the next one; `keepsProcess()` says so.
- `close()` returns only once the session's process has exited, and the conversation stays
  resumable.

## Chain turns without blocking

```java
session.start(Input.text("Write release notes for the last ten commits"), _ -> {})
        .result()
        .thenApply(result -> result instanceof TurnResult.Completed done ? done.finalText() : "No notes: " + result)
        .thenAccept(chat::post);
```

`result()` never completes exceptionally, so a chain needs no error handling: a failed turn is a
`TurnResult.Failed`. The stage is read-only, so no caller can complete it. If you use Guava, wrap it
in a `ListenableFuture`:

```java
static <T> ListenableFuture<T> listenable(CompletionStage<T> stage)
{
    SettableFuture<T> future = SettableFuture.create();
    stage.whenComplete((value, failure) -> {
        if (failure == null) {
            future.set(value);
        }
        else {
            future.setException(failure);
        }
    });
    return future;
}
```

## Antigravity CLI

`Antigravity` uses the installed CLI's Agent Client Protocol (ACP). The CLI runs the agent loop
and saves conversation history in its private profile. Java callers use the same `Agent`, `Session`, and `Turn` types
as the other connectors.

```java
try (Agent google = Antigravity.builder().apiKey().build();
        Session session = google.startSession(SessionOptions.in(checkout).build())) {
    TurnResult result = session.run(Input.text("Read " + checkout.resolve("pom.xml").toAbsolutePath() + " and summarize the build requirements."));
}
```

`apiKey()` reads `GEMINI_API_KEY` and passes it to the CLI. To use a secret store, pass a supplier
such as `apiKey(vault::geminiKey)`.
For Google sign-in, omit `apiKey(...)` and run the command from `google.status().signInCommand()`
when prompted. Each authentication mode has its own directory under the agent's private profile.
`status()` checks the executable, model catalog, and SDK-managed read-only agent.
Google validates the API key on inference.

On macOS, read-only and workspace-write sessions can inspect checkout files, call registered
host tools, and use managed instructions and question handlers. `denyRead(path)` applies to both
modes and to workspace commands. `Access.TOOLS_ONLY` exposes only the registered host tools.
With an empty tool list, the session is text-only.

`Access.WORKSPACE_WRITE` adds checkout edits and the `codej_run_command` tool. Pass the executable
and its arguments separately. Commands run from the checkout and can write there, in private
scratch space, and in any directory granted by `writableRoot(path)`. To use an external build
cache, grant its directory and configure the build to use it. `allowNetwork()` enables network
access for commands. `denyCommand(prefix)` rejects matching commands before approval.
Use `approveEveryCommand()` or `approveEveryEdit()` with `approvals(handler)` to review each
action. Approved actions still run in the sandbox.

`allowCommits()` requires a linked worktree on a named local branch. It grants direct
`git add` and `git commit` access to that worktree's metadata, shared objects, and its branch
ref and reflog. These two commands run offline, with other worktree metadata and remote refs
protected from writes.

A saved conversation resumes with the same profile, checkout, access, and question setting.
The private profile must be outside the checkout. Antigravity sessions do not support native web search.

## Direct Claude API

Add Anthropic's Java SDK at the version this release is tested with; `build()` names it if it is missing.
It brings Kotlin and a few other libraries onto your classpath.

```xml
<dependency>
    <groupId>com.anthropic</groupId>
    <artifactId>anthropic-java-core</artifactId>
    <version>3.8.0</version>
</dependency>
```

```java
try (Agent agent = ClaudeApi.builder()
        .model(modelId) // An explicit model identifier available to your Anthropic account.
        .apiKey() // Reads ANTHROPIC_API_KEY for each HTTP operation.
        .stateDirectory(stateDir)
        .build();
     Session session = agent.startSession(SessionOptions.in(workDir)
             .access(Access.TOOLS_ONLY)
             .build())) {
    TurnResult result = session.run(Input.text("Hello"));
    SessionRef saved = session.ref().orElseThrow();
    // Keep saved.asString() and the profile folder to resume through agent.resumeSession(...).
}
```

This lane needs an API key and network access; it starts no Claude Code process. The shared API
engine owns sessions, checkpoints, approvals and the host-tool loop. Add tools with the existing
`SessionOptions.tool(...)` and approval handler. Tools are trusted Java callbacks and run on the
agent's callback executor. Choose `TOOLS_ONLY` for this mode; text-only sessions are `TOOLS_ONLY`
sessions without tools. The existing read-only default requires opting into built-in coding tools.

Both direct API builders accept `.codingTools(CodingTools.defaults())`, enabling bounded file
reads/listing, literal search, single-file patches and contained commands through the same engine.
Use `READ_ONLY` or `WORKSPACE_WRITE` access and an approval handler. Commands currently require
macOS, cannot fork or use the network, and have read-only workspace access; edits use the patch
tool. Host callbacks retain their trusted authority. See the [coding-tool contracts and limits](docs/design/coding-tools.md).

`status()` and `models()` use metadata endpoints without inference. Quota is unavailable.
The initial adapter supports text, image attachments and client tool calls; effort, service tiers,
provider-hosted tools and context compaction are not advertised. Inference is never automatically
retried. Unknown delivery requires reconciliation instead of replaying possibly accepted work.
Replay may include signed private reasoning and is stored with private permissions; it is not
sent to event listeners. Separate profile folders isolate accounts; rotating the key keeps identity.

The [design and checkbox plan](docs/design/direct-api-connectors.md) explains the SPI boundaries.
The [fake HTTP facade tests](shifting-codej/src/test/java/io/github/shiftinglabs/codej/TestClaudeApi.java)
show durable resume and host tools using only the existing public session API.

## Direct DeepSeek API

```java
try (Agent agent = DeepSeekApi.builder()
        .model(modelId)
        .apiKey() // Reads DEEPSEEK_API_KEY for each HTTP operation.
        .stateDirectory(stateDir)
        .build();
     Session session = agent.startSession(SessionOptions.in(workDir)
             .access(Access.TOOLS_ONLY)
             .build())) {
    TurnResult result = session.run(Input.text("Hello"));
}
```

This uses the same session store, tool loop, approvals, cancellation and limits as `ClaudeApi`.
It sends Chat Completions requests directly to DeepSeek and starts no Codex process. The existing
`Codex.builder().deepSeek(...)` lane continues to use Codex App Server.

The initial direct adapter supports text and host-provided tools. Set `SessionOptions.effort(...)`
to `none`, `low`, `high` or `max` when supported by the chosen model. The adapter retains private
`reasoning_content` across tool workflows and later turns, and emits only visible answer text.
Images, hosted tools and balance reporting are not exposed by this first binding. Metadata checks
use `/models`; inference has no automatic retry. The same `TOOLS_ONLY` host-tool mode and
opt-in built-in coding tools described above apply. A saved direct DeepSeek reference requires its own profile
and cannot resume a Codex or Claude conversation.

## Accounts, gateways and Claude

```java
Agent work = Codex.builder().home(workHome).account("me@example.com").keepSessionsFor(Duration.ofDays(30)).build();
Agent proxy = Codex.builder().gateway(URI.create("https://llm.example.com/v1"), vault::gatewayToken).build();
Agent deepSeek = Codex.builder().deepSeek().build();
Agent openAi = Codex.builder().apiKey().build();
Agent claude = Claude.builder()
        .runOutsideSandbox("mvn", "./mvnw")
        .allowUnixSocket(Path.of("/var/run/docker.sock"))
        .autoModeRules("Never push to a protected branch")
        .build();
```

- Every session API works the same on each agent.
- Each agent keeps its login in its own folder, never `~/.codex` or `~/.claude`, so your own CLI
  settings never reach a session.
- For a custom gateway, pass its URL and a token supplier to `gateway(url, token)`. The CLI
  receives the token in its process environment.
- `deepSeek()` runs DeepSeek models through Codex using `DEEPSEEK_API_KEY`. Pass
  `deepSeek(vault::deepSeekKey)` to supply the key yourself.
- `apiKey()` signs Codex in using `OPENAI_API_KEY`. Pass `apiKey(vault::openAiKey)` to supply
  the key yourself. Each Codex process signs in with it right after it starts and keeps it only
  in memory, so Codex's environment, its home and the
  commands the agent runs never see it.
- Codex and Claude Code keep every conversation's transcript forever. `keepSessionsFor(age)` has the agent delete
  the ones unused for longer, while it runs; a deleted conversation can't be resumed. To delete one at once, with its
  subagents', close its session and call `deleteSession(ref)`. Antigravity and the direct APIs can't delete one.
- On Claude, `runOutsideSandbox` and `allowUnixSocket` apply only to sessions that may use the
  network. `autoModeRules` turns on Claude's own reviewer, which checks the agent's actions before
  they run; `reviewSandboxedCommands()` has it check sandboxed commands too.

## After a crash

```java
Agent codex = Codex.builder().stateDirectory(state).build();   // stops what an earlier run left
for (Path directory : codex.unconfirmedDirectories()) {
    System.err.println("A process may still be writing in " + directory);
}
```

Each agent keeps its working files and the records of the processes it starts in a state folder.
Building the first agent on that folder stops whatever an earlier run of your program left there.
`unconfirmedDirectories()` names the working directories where a process could not be shown stopped,
so keep other work out of them. Each call checks again.

## What the SDK promises

- **No nulls.** An absent value is an `Optional`.
- **Immutable values.** Every record, and every collection it holds, is fixed once built.
- **Your code runs on your executor**, set with `callbackExecutor(...)`, never on the SDK's I/O
  threads.
- **A turn's future never fails.** `AgentException` is thrown only when work cannot start at all.
- **Safe defaults.** Read-only access, every approval denied, and a five-minute timeout on requests.
- **Processes are owned.** `close()` waits for the CLI processes it started to exit, and a new run
  stops what a crashed one left.
- **One tested Codex.** Each SDK release pins the Codex release it was tested with, and runs only
  the files whose checksums it records.

## License

Apache License 2.0.
