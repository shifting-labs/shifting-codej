/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.shiftinglabs.codej.cli.claude;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.github.shiftinglabs.codej.McpServer;
import io.github.shiftinglabs.codej.McpServerStatus;
import io.github.shiftinglabs.codej.McpSignIn;
import io.github.shiftinglabs.codej.cli.driver.AgentUnavailableException;
import io.github.shiftinglabs.codej.cli.process.ManagedProcess;
import io.github.shiftinglabs.codej.cli.process.OwnedProcessRecovery;
import io.github.shiftinglabs.codej.cli.process.PreparedProcess;
import io.github.shiftinglabs.codej.cli.process.ProcessExit;
import io.github.shiftinglabs.codej.cli.process.ProcessIdentity;
import io.github.shiftinglabs.codej.cli.process.ProcessOutputSink;
import io.github.shiftinglabs.codej.cli.process.ProcessSpec;
import io.github.shiftinglabs.codej.cli.process.ProcessStream;
import io.github.shiftinglabs.codej.cli.process.ProcessSupervisor;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestClaudeMcpControl
{
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final McpServer DOCS = new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"));
    private static final McpServer CATALOG = new McpServer.Local("catalog", "/usr/local/bin/catalog", ImmutableList.of("--stdio"), ImmutableMap.of("TOKEN", "secret"));

    @Test
    void checksSignsInAndSignsOutThroughClaudesControlChannel()
            throws Exception
    {
        FakeClaude claude = new FakeClaude();
        ClaudeMcpControl control = new ClaudeMcpControl(claude, "/fake/claude", ImmutableMap.of("CLAUDE_CONFIG_DIR", "/profiles/work"), JSON);

        assertThat(control.status(ImmutableList.of(DOCS, CATALOG))).containsExactly(
                new McpServerStatus("docs", McpServerStatus.State.SIGN_IN_NEEDED, Optional.empty(), ImmutableList.of()),
                new McpServerStatus("catalog", McpServerStatus.State.FAILED, Optional.of("spawn ENOENT"), ImmutableList.of()));
        // The check runs no prompt, keeps no conversation, and holds the servers as a task's session does.
        ProcessSpec checked = claude.specs.getFirst();
        assertThat(checked.argv()).contains("-p", "--strict-mcp-config", "--setting-sources=", "--no-session-persistence");
        assertThat(checked.environment()).containsEntry("CLAUDE_CONFIG_DIR", "/profiles/work");
        assertThat(JSON.readTree(claude.configs.getFirst()).path("mcpServers")).isEqualTo(JSON.readTree("""
                {"docs":{"type":"http","url":"https://mcp.example.com/mcp"},
                "catalog":{"type":"stdio","command":"/usr/local/bin/catalog","args":["--stdio"],"env":{"TOKEN":"secret"}}}"""));
        assertThat(claude.configFiles.getFirst()).doesNotExist();

        try (McpSignIn signIn = control.signIn(DOCS, true)) {
            assertThat(claude.specs.getFirst().argv()).doesNotContain("--debug-file");
            assertThat(claude.specs.getLast().argv()).contains("--debug-file");
            assertThat(signIn.url()).isEqualTo(URI.create("https://mcp.example.com/authorize?state=1"));
            claude.signedIn.set(true);
            assertThat(signIn.result().toCompletableFuture().get(10, TimeUnit.SECONDS))
                    .isEqualTo(new McpServerStatus("docs", McpServerStatus.State.CONNECTED, Optional.empty(), ImmutableList.of("search", "fetch")));
        }
        assertThat(control.status(ImmutableList.of(DOCS)).getFirst().state()).isEqualTo(McpServerStatus.State.CONNECTED);

        control.signOut(DOCS);
        assertThat(claude.signedIn.get()).isFalse();
        assertThat(claude.requests).contains("mcp_authenticate:docs", "mcp_clear_auth:docs");
        assertThatThrownBy(() -> control.signIn(CATALOG, true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aClientSecretGoesToTheProfileThroughClaudesOwnCommandBeforeTheSignIn()
            throws Exception
    {
        FakeClaude claude = new FakeClaude();
        ClaudeMcpControl control = new ClaudeMcpControl(claude, "/fake/claude", ImmutableMap.of("CLAUDE_CONFIG_DIR", "/profiles/work"), JSON);
        McpServer confidential = new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"), ImmutableMap.of(), Optional.of("client"),
                Optional.of("client-secret-value"), Optional.of(8099), ImmutableList.of());

        control.signIn(confidential, true).close();

        List<ProcessSpec> commands = claude.commands();
        assertThat(commands).extracting(ProcessSpec::argv).containsExactly(
                ImmutableList.of("/fake/claude", "mcp", "remove", "--scope", "user", "docs"),
                ImmutableList.of("/fake/claude", "mcp", "add-json", "--scope", "user", "--client-secret", "docs",
                        "{\"type\":\"http\",\"url\":\"https://mcp.example.com/mcp\",\"oauth\":{\"clientId\":\"client\",\"callbackPort\":8099}}"));
        // The secret travels in the command's environment, never its arguments, into the profile the sign-in then uses.
        assertThat(commands.getLast().environment()).containsEntry("MCP_CLIENT_SECRET", "client-secret-value").containsEntry("CLAUDE_CONFIG_DIR", "/profiles/work");
        assertThat(commands.getFirst().environment()).doesNotContainKey("MCP_CLIENT_SECRET");
        assertThat(claude.requests).contains("mcp_authenticate:docs");

        control.signOut(confidential);
        assertThat(claude.commands().getLast().argv()).containsExactly("/fake/claude", "mcp", "remove", "--scope", "user", "docs");
        control.signOut(DOCS);
        assertThat(claude.commands()).hasSize(3);
    }

    @Test
    void aClientSecretClaudeCouldNotKeepStopsTheSignIn()
    {
        FakeClaude claude = new FakeClaude();
        claude.addOutput = "Server added, but the client secret couldn't be saved (keychain locked).";
        ClaudeMcpControl control = new ClaudeMcpControl(claude, "/fake/claude", ImmutableMap.of(), JSON);

        assertThatThrownBy(() -> control.signIn(new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"), ImmutableMap.of(), Optional.of("client"),
                Optional.of("secret"), Optional.empty(), ImmutableList.of()), true))
                .isInstanceOf(AgentUnavailableException.class).hasMessageContaining("keychain locked");
        assertThatThrownBy(() -> control.signIn(new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"), ImmutableMap.of("X-Api-Key", "key"),
                Optional.of("client"), Optional.of("secret"), Optional.empty(), ImmutableList.of()), true))
                .isInstanceOf(AgentUnavailableException.class).hasMessageContaining("headers");
        assertThat(claude.requests).doesNotContain("mcp_authenticate:docs");
    }

    @Test
    void aCancelledSignInFailsAndStopsTheSession()
    {
        FakeClaude claude = new FakeClaude();
        ClaudeMcpControl control = new ClaudeMcpControl(claude, "/fake/claude", ImmutableMap.of(), JSON);

        McpSignIn signIn = control.signIn(DOCS, true);
        signIn.cancel();

        assertThat(signIn.result().toCompletableFuture()).failsWithin(10, TimeUnit.SECONDS).withThrowableThat().havingCause().isInstanceOf(AgentUnavailableException.class);
        assertThat(claude.closed).isNotEmpty().allMatch(AtomicBoolean::get);
    }

    @Test
    void aTokenExchangeTheServerRefusedEndsTheSignInWithClaudesReason()
            throws IOException, InterruptedException
    {
        FakeClaude claude = new FakeClaude();
        ClaudeMcpControl control = new ClaudeMcpControl(claude, "/fake/claude", ImmutableMap.of(), JSON);

        McpSignIn signIn = control.signIn(DOCS, true);
        Path folder = claude.debugLogPath().getParent();
        // Claude's browser page already said the sign-in succeeded; only its debug log tells that the exchange failed.
        claude.debugLog("2026-12-14T13:52:13.766Z [ERROR] MCP OAuth failed for docs: client authentication failed");

        assertThat(signIn.result().toCompletableFuture()).failsWithin(10, TimeUnit.SECONDS).withThrowableThat().havingCause()
                .isInstanceOf(AgentUnavailableException.class).withMessage("Claude could not sign in to docs: client authentication failed");
        // The sign-in stops Claude and removes the folder on its own thread; a line Claude writes as it exits must not bring it back.
        for (Instant deadline = Instant.now().plusSeconds(10); Files.exists(folder) && Instant.now().isBefore(deadline); ) {
            Thread.sleep(10);
        }
        assertThat(CompletableFuture.allOf(claude.exits.toArray(CompletableFuture[]::new))).succeedsWithin(10, TimeUnit.SECONDS);
        assertThat(folder).doesNotExist();
        assertThat(claude.closed).isNotEmpty().allMatch(AtomicBoolean::get);
    }

    @Test
    void aServerThatStillAsksForASignInAfterTheBrowserReturnedEndsTheSignIn()
            throws IOException
    {
        FakeClaude claude = new FakeClaude();
        ClaudeMcpControl control = new ClaudeMcpControl(claude, "/fake/claude", ImmutableMap.of(), JSON, Duration.ZERO);

        McpSignIn signIn = control.signIn(DOCS, true);
        claude.debugLog("2026-12-14T13:52:13.734Z [DEBUG] MCP server \"docs\": Completing auth flow with authorization code");

        assertThat(signIn.result().toCompletableFuture()).failsWithin(10, TimeUnit.SECONDS).withThrowableThat().havingCause()
                .isInstanceOf(AgentUnavailableException.class).withMessage("Claude finished the browser sign-in, but docs still asks for a sign-in");
    }

    /** Answers Claude's control requests the way Claude 2.1.336 does, sharing one profile across its processes. */
    private static final class FakeClaude
            implements ProcessSupervisor
    {
        private final List<ProcessSpec> specs = new CopyOnWriteArrayList<>();
        private final List<String> configs = new CopyOnWriteArrayList<>();
        private final List<Path> configFiles = new CopyOnWriteArrayList<>();
        private final List<String> requests = new CopyOnWriteArrayList<>();
        private final List<AtomicBoolean> closed = new CopyOnWriteArrayList<>();
        private final List<CompletableFuture<ProcessExit>> exits = new CopyOnWriteArrayList<>();
        private final AtomicBoolean signedIn = new AtomicBoolean();
        private final List<ProcessSpec> commands = new CopyOnWriteArrayList<>();
        /** What {@code claude mcp add-json} writes to stderr; it exits 0 either way. */
        private volatile String addOutput = "";

        /** The short {@code claude mcp} commands run so far. */
        private List<ProcessSpec> commands()
        {
            return ImmutableList.copyOf(commands);
        }

        /** Writes what Claude would to the debug log the last session was told to keep. */
        private void debugLog(String line)
                throws IOException
        {
            Files.writeString(debugLogPath(), line + "\n", StandardCharsets.UTF_8);
        }

        private Path debugLogPath()
        {
            return debugLogOf(specs.getLast()).orElseThrow();
        }

        private static Optional<Path> debugLogOf(ProcessSpec spec)
        {
            int flag = spec.argv().indexOf("--debug-file");
            return flag < 0 ? Optional.empty() : Optional.of(Path.of(spec.argv().get(flag + 1)));
        }

        @Override
        public PreparedProcess prepare(ProcessSpec spec)
        {
            if (!spec.argv().contains("--mcp-config")) {
                commands.add(spec);
                // Like Claude, remove fails when the profile has no such server.
                boolean add = spec.argv().contains("add-json");
                return new PreparedProcess()
                {
                    @Override
                    public String launchId()
                    {
                        return "command";
                    }

                    @Override
                    public ManagedProcess start(ProcessOutputSink output)
                    {
                        Process process = new Process(output, Optional.empty());
                        String error = add ? addOutput : "No MCP server found with name: docs";
                        output.onOutput(ProcessStream.STDERR, ByteBuffer.wrap(error.getBytes(StandardCharsets.UTF_8)).asReadOnlyBuffer());
                        process.exit.complete(new ProcessExit(add ? 0 : 1, ProcessExit.Reason.EXITED, ProcessExit.TreeTermination.VERIFIED_STOPPED, Duration.ZERO, false, false));
                        return process;
                    }
                };
            }
            specs.add(spec);
            Path config = Path.of(spec.argv().get(spec.argv().indexOf("--mcp-config") + 1));
            try {
                configs.add(Files.readString(config));
            }
            catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            configFiles.add(config);
            return new PreparedProcess()
            {
                @Override
                public String launchId()
                {
                    return "launch";
                }

                @Override
                public ManagedProcess start(ProcessOutputSink output)
                {
                    return new Process(output, debugLogOf(spec));
                }
            };
        }

        @Override
        public List<OwnedProcessRecovery> recoverOwnedProcesses()
        {
            return ImmutableList.of();
        }

        @Override
        public OwnedProcessRecovery recoverOwnedProcess(String launchId)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean launchedHere(String launchId)
        {
            return false;
        }

        @Override
        public void acknowledge(String launchId) {}

        private final class Process
                implements ManagedProcess
        {
            private final ProcessOutputSink output;
            private final Optional<Path> debugLog;
            private final AtomicBoolean stopped = new AtomicBoolean();
            private final CompletableFuture<ProcessExit> exit = new CompletableFuture<>();

            private Process(ProcessOutputSink output, Optional<Path> debugLog)
            {
                this.output = output;
                this.debugLog = debugLog;
                closed.add(stopped);
                exits.add(exit);
            }

            @Override
            public CompletionStage<Void> write(ByteBuffer bytes)
            {
                try {
                    JsonNode message = JSON.readTree(StandardCharsets.UTF_8.decode(bytes).toString());
                    JsonNode request = message.path("request");
                    String subtype = request.path("subtype").asText();
                    String server = request.path("serverName").asText();
                    requests.add(server.isEmpty() ? subtype : subtype + ":" + server);
                    Object response = switch (subtype) {
                        case "mcp_status" -> ImmutableMap.of("mcpServers", ImmutableList.of(
                                signedIn.get()
                                        ? ImmutableMap.of("name", "docs", "status", "connected", "tools", ImmutableList.of(ImmutableMap.of("name", "search"), ImmutableMap.of("name", "fetch")))
                                        : ImmutableMap.of("name", "docs", "status", "needs-auth"),
                                ImmutableMap.of("name", "catalog", "status", "failed", "error", "spawn ENOENT")));
                        case "mcp_authenticate" -> ImmutableMap.of("authUrl", "https://mcp.example.com/authorize?state=1", "callbackExpected", true);
                        case "mcp_clear_auth" -> {
                            signedIn.set(false);
                            yield ImmutableMap.of();
                        }
                        default -> ImmutableMap.of();
                    };
                    byte[] reply = (JSON.writeValueAsString(ImmutableMap.of("type", "control_response", "response",
                            ImmutableMap.of("subtype", "success", "request_id", message.path("request_id").asText(), "response", response))) + "\n").getBytes(StandardCharsets.UTF_8);
                    output.onOutput(ProcessStream.STDOUT, ByteBuffer.wrap(reply).asReadOnlyBuffer());
                    return CompletableFuture.completedFuture(null);
                }
                catch (IOException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            }

            @Override
            public String launchId()
            {
                return "launch";
            }

            @Override
            public long pid()
            {
                return 1;
            }

            @Override
            public Optional<List<ProcessIdentity>> observedDescendants()
            {
                return Optional.empty();
            }

            @Override
            public void closeInput() {}

            @Override
            public CompletionStage<ProcessExit> exit()
            {
                return exit;
            }

            @Override
            public void cancel()
            {
                close();
            }

            @Override
            public CompletionStage<ProcessExit.TreeTermination> stopAndVerify()
            {
                close();
                return CompletableFuture.completedFuture(ProcessExit.TreeTermination.VERIFIED_STOPPED);
            }

            @Override
            public CompletionStage<ProcessExit.TreeTermination> stopAfterWorkFinished()
            {
                return stopAndVerify();
            }

            @Override
            public void close()
            {
                stopped.set(true);
                // Like Claude, writes its last debug lines while it exits, making the folder again when it is gone.
                CompletableFuture.runAsync(() -> {
                    debugLog.ifPresent(path -> {
                        try {
                            Thread.sleep(50);
                            Files.createDirectories(path.getParent());
                            Files.writeString(path, "exiting\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        }
                        catch (IOException | InterruptedException failure) {
                            throw new IllegalStateException(failure);
                        }
                    });
                    exit.complete(new ProcessExit(0, ProcessExit.Reason.EXITED, ProcessExit.TreeTermination.VERIFIED_STOPPED, Duration.ZERO, false, false));
                });
            }
        }
    }
}
