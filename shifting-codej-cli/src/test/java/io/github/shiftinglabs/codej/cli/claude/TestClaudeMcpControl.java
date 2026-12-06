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

        try (McpSignIn signIn = control.signIn(DOCS)) {
            assertThat(signIn.url()).isEqualTo(URI.create("https://mcp.example.com/authorize?state=1"));
            claude.signedIn.set(true);
            assertThat(signIn.result().toCompletableFuture().get(10, TimeUnit.SECONDS))
                    .isEqualTo(new McpServerStatus("docs", McpServerStatus.State.CONNECTED, Optional.empty(), ImmutableList.of("search", "fetch")));
        }
        assertThat(control.status(ImmutableList.of(DOCS)).getFirst().state()).isEqualTo(McpServerStatus.State.CONNECTED);

        control.signOut(DOCS);
        assertThat(claude.signedIn.get()).isFalse();
        assertThat(claude.requests).contains("mcp_authenticate:docs", "mcp_clear_auth:docs");
        assertThatThrownBy(() -> control.signIn(CATALOG)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aCancelledSignInFailsAndStopsTheSession()
    {
        FakeClaude claude = new FakeClaude();
        ClaudeMcpControl control = new ClaudeMcpControl(claude, "/fake/claude", ImmutableMap.of(), JSON);

        McpSignIn signIn = control.signIn(DOCS);
        signIn.cancel();

        assertThat(signIn.result().toCompletableFuture()).failsWithin(10, TimeUnit.SECONDS).withThrowableThat().havingCause().isInstanceOf(AgentUnavailableException.class);
        assertThat(claude.closed).isNotEmpty().allMatch(AtomicBoolean::get);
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
        private final AtomicBoolean signedIn = new AtomicBoolean();

        @Override
        public PreparedProcess prepare(ProcessSpec spec)
        {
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
                    return new Process(output);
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
            private final AtomicBoolean stopped = new AtomicBoolean();
            private final CompletableFuture<ProcessExit> exit = new CompletableFuture<>();

            private Process(ProcessOutputSink output)
            {
                this.output = output;
                closed.add(stopped);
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
            }
        }
    }
}
