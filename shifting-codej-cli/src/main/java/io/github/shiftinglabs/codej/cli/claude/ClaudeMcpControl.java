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
import io.github.shiftinglabs.codej.cli.driver.PolledMcpSignIn;
import io.github.shiftinglabs.codej.cli.mcp.ClaudeMcpEntries;
import io.github.shiftinglabs.codej.cli.process.ManagedProcess;
import io.github.shiftinglabs.codej.cli.process.ProcessOwner;
import io.github.shiftinglabs.codej.cli.process.ProcessSpec;
import io.github.shiftinglabs.codej.cli.process.ProcessStream;
import io.github.shiftinglabs.codej.cli.process.ProcessSupervisor;
import io.github.shiftinglabs.codej.cli.process.ProviderCli;
import io.github.shiftinglabs.codej.cli.process.Utf8LineBuffer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.util.Objects.requireNonNull;

/**
 * Checks, signs in to and signs out of MCP servers through Claude's own control channel, in a session that never sends a prompt. The
 * session holds the servers in the same strict configuration a task's session does, so Claude keys their sign-ins identically; a
 * sign-in is kept in the profile's credentials, not in its server list, and {@code claude mcp login} would need a terminal.
 */
final class ClaudeMcpControl
{
    private static final Duration REPLY_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration SIGN_IN_TIMEOUT = Duration.ofMinutes(10);
    // The token exchange, then Claude's own reconnect, which gives up after its 30-second connect timeout.
    private static final Duration SIGN_IN_SETTLE = CONNECT_TIMEOUT.multipliedBy(2);
    private static final Duration POLL = Duration.ofMillis(500);
    // Longer than the three seconds a stopped Claude gets before it is killed.
    private static final Duration EXIT_WAIT = Duration.ofSeconds(5);
    private static final int MAX_LINE_BYTES = 4 * 1024 * 1024;

    private final ProcessSupervisor supervisor;
    private final String executable;
    private final Map<String, String> environment;
    private final ObjectMapper mapper;
    private final Duration signInSettle;

    ClaudeMcpControl(ProcessSupervisor supervisor, String executable, Map<String, String> environment, ObjectMapper mapper)
    {
        this(supervisor, executable, environment, mapper, SIGN_IN_SETTLE);
    }

    ClaudeMcpControl(ProcessSupervisor supervisor, String executable, Map<String, String> environment, ObjectMapper mapper, Duration signInSettle)
    {
        this.supervisor = requireNonNull(supervisor, "supervisor is null");
        this.executable = requireNonNull(executable, "executable is null");
        this.environment = ImmutableMap.copyOf(environment);
        this.mapper = requireNonNull(mapper, "mapper is null");
        this.signInSettle = requireNonNull(signInSettle, "signInSettle is null");
    }

    List<McpServerStatus> status(List<McpServer> servers)
    {
        if (servers.isEmpty()) {
            return ImmutableList.of();
        }
        try (ControlSession session = new ControlSession(servers, CONNECT_TIMEOUT.plus(REPLY_TIMEOUT), false)) {
            return session.settledStatus(servers, Instant.now().plus(CONNECT_TIMEOUT));
        }
    }

    /** With {@code debugLog}, the sign-in ends as soon as Claude's debug log shows it failed; without it, only at the timeout. */
    McpSignIn signIn(McpServer server, boolean debugLog)
    {
        checkArgument(server instanceof McpServer.Remote, "A local command has no browser sign-in: %s", server.name());
        McpServer.Remote remote = (McpServer.Remote) server;
        remote.clientSecret().ifPresent(secret -> saveClientSecret(remote, secret));
        ControlSession session = new ControlSession(ImmutableList.of(server), SIGN_IN_TIMEOUT.plus(REPLY_TIMEOUT), debugLog);
        try {
            JsonNode started = session.request(ImmutableMap.of("subtype", "mcp_authenticate", "serverName", server.name()));
            String url = started.path("authUrl").asText("");
            if (url.isBlank()) {
                // Claude answers without a page when the server needs no sign-in, or already has one.
                session.close();
                throw new AgentUnavailableException("Claude has no browser sign-in to offer for " + server.name());
            }
            AtomicReference<Instant> settled = new AtomicReference<>(Instant.MAX);
            return new PolledMcpSignIn(URI.create(url), server.name(), () -> signInStatus(session, server, settled), SIGN_IN_TIMEOUT, session::close);
        }
        catch (RuntimeException failure) {
            session.close();
            throw failure;
        }
    }

    /**
     * Claude shows the browser a success page as soon as the code arrives, and tells how the sign-in then ended only in its debug log:
     * a token exchange the server refused as a line with the reason, and a server that turns the new token down not at all, so that
     * sign-in fails once Claude had time to connect after the browser returned.
     */
    private McpServerStatus signInStatus(ControlSession session, McpServer server, AtomicReference<Instant> settled)
    {
        McpServerStatus status = session.status(ImmutableList.of(server)).getFirst();
        if (status.state() == McpServerStatus.State.CONNECTED) {
            return status;
        }
        List<String> log = session.debugLog();
        Optional<String> refused = after(log, "MCP OAuth failed for " + server.name() + ": ");
        if (refused.isPresent()) {
            throw new AgentUnavailableException("Claude could not sign in to " + server.name() + ": " + refused.orElseThrow());
        }
        if (after(log, "MCP server \"" + server.name() + "\": Completing auth flow").isPresent()) {
            settled.compareAndSet(Instant.MAX, Instant.now().plus(signInSettle));
        }
        if (Instant.now().isAfter(settled.get())) {
            throw new AgentUnavailableException("Claude finished the browser sign-in, but " + server.name() + " still asks for a sign-in");
        }
        return status;
    }

    private static Optional<String> after(List<String> lines, String marker)
    {
        return lines.stream().filter(line -> line.contains(marker)).findFirst().map(line -> line.substring(line.indexOf(marker) + marker.length()).strip());
    }

    void signOut(McpServer server)
    {
        try (ControlSession session = new ControlSession(ImmutableList.of(server), REPLY_TIMEOUT.multipliedBy(2), false)) {
            session.request(ImmutableMap.of("subtype", "mcp_clear_auth", "serverName", server.name()));
        }
        if (server instanceof McpServer.Remote remote && remote.clientSecret().isPresent()) {
            // Also drops the secret; Claude exits with an error when it has no such server, which leaves the same state.
            claude(ImmutableMap.of(), "mcp", "remove", "--scope", "user", server.name());
        }
    }

    /**
     * Claude reads a client secret only from the profile's credentials, keyed by the server's name and entry, and only {@code mcp add}
     * puts one there. The user-scope entry it also saves is never read: sessions take a strict server list.
     */
    private void saveClientSecret(McpServer.Remote server, String secret)
    {
        // add-json keys the secret by the name and URL alone, so it would never match an entry with headers, whose values would reach the command line.
        if (!server.headers().isEmpty()) {
            throw new AgentUnavailableException("Claude cannot sign in with a client secret to " + server.name() + ", which also sends headers");
        }
        String entry;
        try {
            entry = mapper.writeValueAsString(ClaudeMcpEntries.entry(server));
        }
        catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        // Claude refuses a name it already has; removing it also drops the earlier secret and sign-in, which this sign-in replaces.
        claude(ImmutableMap.of(), "mcp", "remove", "--scope", "user", server.name());
        ProviderCli.Result added = claude(ImmutableMap.of("MCP_CLIENT_SECRET", secret), "mcp", "add-json", "--scope", "user", "--client-secret", server.name(), entry);
        // Claude still exits 0 when it saved the server but not the secret.
        if (added.exitCode() != 0 || added.stderr().contains("couldn't be saved")) {
            throw new AgentUnavailableException("Claude could not keep the client secret for " + server.name() + ": " + added.combinedOutput());
        }
    }

    private ProviderCli.Result claude(Map<String, String> variables, String... arguments)
    {
        ProcessSpec spec = new ProcessSpec(new ProcessOwner(ProcessOwner.Kind.CLI_PROBE, "claude-mcp"), ImmutableList.<String>builder().add(executable).add(arguments).build(),
                Path.of(System.getProperty("user.dir")).toAbsolutePath(), ImmutableMap.<String, String>builder().putAll(environment).putAll(variables).buildKeepingLast(),
                OptionalInt.of(64 * 1024), 64 * 1024, REPLY_TIMEOUT, Duration.ofSeconds(3));
        try {
            return ProviderCli.run(supervisor, spec, "Claude CLI");
        }
        catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new AgentUnavailableException("Interrupted while Claude kept the client secret");
        }
    }

    /** One {@code claude -p} process speaking stream-json, with the servers in a configuration file only its owner can read. */
    private final class ControlSession
            implements AutoCloseable
    {
        private final Path directory;
        private final Optional<Path> debugLog;
        private final ManagedProcess process;
        private final Map<String, CompletableFuture<JsonNode>> replies = new ConcurrentHashMap<>();
        private final AtomicLong ids = new AtomicLong();
        private final Utf8LineBuffer lines = new Utf8LineBuffer(MAX_LINE_BYTES, false, this::receive);
        private volatile boolean closed;

        private ControlSession(List<McpServer> servers, Duration maximumRuntime, boolean writesDebugLog)
        {
            try {
                directory = Files.createTempDirectory("codej-claude-mcp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                Path config = directory.resolve("mcp.json");
                Map<String, Object> entries = servers.stream().collect(ImmutableMap.toImmutableMap(McpServer::name, ClaudeMcpEntries::entry));
                Files.writeString(config, mapper.writeValueAsString(ImmutableMap.of("mcpServers", entries)), StandardCharsets.UTF_8);
                Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"));
                // The log stays in this private folder and goes with it; Claude redacts codes and tokens in it.
                debugLog = writesDebugLog ? Optional.of(directory.resolve("claude-debug.log")) : Optional.empty();
                ImmutableList.Builder<String> argv = ImmutableList.<String>builder().add(executable, "-p", "--input-format", "stream-json", "--output-format", "stream-json",
                        "--verbose", "--strict-mcp-config", "--setting-sources=", "--no-session-persistence", "--mcp-config", config.toString());
                debugLog.ifPresent(path -> argv.add("--debug-file", path.toString()));
                ProcessSpec spec = new ProcessSpec(new ProcessOwner(ProcessOwner.Kind.CLI_PROBE, "claude-mcp"), argv.build(), directory, environment,
                        OptionalInt.empty(), 64 * 1024, maximumRuntime, Duration.ofSeconds(3));
                process = supervisor.prepare(spec).start(this::output);
            }
            catch (IOException failure) {
                throw new UncheckedIOException("Could not prepare Claude's MCP check", failure);
            }
            process.exit().whenComplete((_, _) -> replies.values().forEach(reply ->
                    reply.completeExceptionally(new AgentUnavailableException("Claude stopped before answering"))));
            try {
                request(ImmutableMap.of("subtype", "initialize"));
            }
            catch (RuntimeException failure) {
                close();
                throw failure;
            }
        }

        /** Claude reports a server pending while it connects; reads again until every server settled or the deadline passed. */
        private List<McpServerStatus> settledStatus(List<McpServer> servers, Instant deadline)
        {
            while (true) {
                JsonNode reported = request(ImmutableMap.of("subtype", "mcp_status")).path("mcpServers");
                boolean pending = false;
                for (JsonNode server : reported) {
                    pending |= server.path("status").asText().equals("pending");
                }
                if (!pending || Instant.now().isAfter(deadline)) {
                    return map(servers, reported);
                }
                sleep();
            }
        }

        private List<McpServerStatus> status(List<McpServer> servers)
        {
            return map(servers, request(ImmutableMap.of("subtype", "mcp_status")).path("mcpServers"));
        }

        // ponytail: reads the whole log at each poll; a sign-in's session lives at most ten minutes and logs little while it waits.
        private List<String> debugLog()
        {
            if (debugLog.isEmpty() || !Files.exists(debugLog.orElseThrow())) {
                return ImmutableList.of();
            }
            try {
                return new String(Files.readAllBytes(debugLog.orElseThrow()), StandardCharsets.UTF_8).lines().collect(toImmutableList());
            }
            catch (IOException _) {
                // Read again at the next poll; the sign-in still ends at its timeout.
                return ImmutableList.of();
            }
        }

        private JsonNode request(Map<String, Object> request)
        {
            String id = "codej-" + ids.incrementAndGet();
            CompletableFuture<JsonNode> reply = new CompletableFuture<>();
            replies.put(id, reply);
            try {
                byte[] line = (mapper.writeValueAsString(ImmutableMap.of("type", "control_request", "request_id", id, "request", request)) + "\n")
                        .getBytes(StandardCharsets.UTF_8);
                process.write(ByteBuffer.wrap(line)).toCompletableFuture().get(REPLY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                return reply.get(REPLY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            }
            catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                throw new AgentUnavailableException("Interrupted while Claude answered");
            }
            catch (ExecutionException failure) {
                throw failure.getCause() instanceof RuntimeException runtime ? runtime : new AgentUnavailableException("Claude could not answer", failure.getCause());
            }
            catch (TimeoutException | IOException _) {
                throw new AgentUnavailableException("Claude did not answer in time");
            }
            finally {
                replies.remove(id);
            }
        }

        private void output(ProcessStream stream, ByteBuffer bytes)
        {
            if (stream == ProcessStream.STDOUT) {
                lines.accept(bytes);
            }
        }

        private void receive(String line)
        {
            JsonNode message;
            try {
                message = mapper.readTree(line);
            }
            catch (IOException _) {
                return;
            }
            if (message == null || !message.path("type").asText().equals("control_response")) {
                return;
            }
            JsonNode response = message.path("response");
            CompletableFuture<JsonNode> reply = replies.get(response.path("request_id").asText());
            if (reply == null) {
                return;
            }
            if (response.path("subtype").asText().equals("success")) {
                reply.complete(response.path("response"));
            }
            else {
                reply.completeExceptionally(new AgentUnavailableException("Claude refused: " + response.path("error").asText("no reason given")));
            }
        }

        private void sleep()
        {
            try {
                Thread.sleep(POLL);
            }
            catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                throw new AgentUnavailableException("Interrupted while Claude connected");
            }
        }

        @Override
        public synchronized void close()
        {
            if (closed) {
                return;
            }
            closed = true;
            try {
                process.closeInput();
                process.close();
                if (debugLog.isPresent()) {
                    // Claude writes its last debug lines while it exits; deleting the folder before then lets it make the folder again.
                    process.exit().toCompletableFuture().get(EXIT_WAIT.toMillis(), TimeUnit.MILLISECONDS);
                }
            }
            catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            catch (ExecutionException | TimeoutException _) {
                // Delete what is there; a line Claude writes later may leave the folder behind.
            }
            finally {
                try (var files = Files.walk(directory)) {
                    files.sorted((left, right) -> right.compareTo(left)).forEach(path -> path.toFile().delete());
                }
                catch (IOException _) {
                    // The folder is private to this user; a leftover holds no more than the server list itself.
                }
            }
        }
    }

    private static List<McpServerStatus> map(List<McpServer> servers, JsonNode reported)
    {
        return servers.stream().map(server -> {
            Optional<JsonNode> match = ImmutableList.copyOf(reported).stream().filter(candidate -> candidate.path("name").asText().equals(server.name())).findFirst();
            if (match.isEmpty()) {
                return new McpServerStatus(server.name(), McpServerStatus.State.FAILED, Optional.of("Claude did not load the server"), ImmutableList.of());
            }
            JsonNode found = match.orElseThrow();
            Optional<String> error = Optional.of(found.path("error").asText("")).filter(text -> !text.isBlank());
            List<String> tools = ImmutableList.copyOf(found.path("tools")).stream().map(tool -> tool.path("name").asText()).filter(name -> !name.isBlank())
                    .collect(toImmutableList());
            return switch (found.path("status").asText()) {
                case "connected" -> new McpServerStatus(server.name(), McpServerStatus.State.CONNECTED, Optional.empty(), tools);
                case "needs-auth" -> new McpServerStatus(server.name(), McpServerStatus.State.SIGN_IN_NEEDED, error, ImmutableList.of());
                case "pending" -> new McpServerStatus(server.name(), McpServerStatus.State.FAILED, Optional.of("Still connecting"), ImmutableList.of());
                default -> new McpServerStatus(server.name(), McpServerStatus.State.FAILED, error.or(() -> Optional.of(found.path("status").asText("failed"))), ImmutableList.of());
            };
        }).collect(toImmutableList());
    }
}
