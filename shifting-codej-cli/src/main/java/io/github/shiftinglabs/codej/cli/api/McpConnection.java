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
package io.github.shiftinglabs.codej.cli.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.io.ByteStreams;
import io.github.shiftinglabs.codej.McpServer;
import io.github.shiftinglabs.codej.cli.driver.AgentUnavailableException;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The API engine's MCP client for one server: newline-delimited JSON-RPC over a local command's standard streams, or Streamable
 * HTTP. It lists the server's tools when it opens and then calls them; it offers the server no client capabilities.
 */
final class McpConnection
        implements AutoCloseable
{
    static final Duration OPEN_TIMEOUT = Duration.ofSeconds(30);
    static final Duration CALL_TIMEOUT = Duration.ofMinutes(10);
    private static final int MAXIMUM_MESSAGE_BYTES = 8 << 20;
    private static final int MAXIMUM_TOOL_PAGES = 100;
    static final ObjectMapper JSON = new ObjectMapper();

    record McpTool(String name, String description, String inputSchema) {}

    /** A failure that names its server; {@code signIn} when the server wants a sign-in the API engine cannot make. */
    static final class Failure
            extends AgentUnavailableException
    {
        final boolean signIn;

        Failure(String message, boolean signIn)
        {
            super(message);
            this.signIn = signIn;
        }
    }

    private interface Transport
            extends AutoCloseable
    {
        /** Sends one message and returns the response to it, or {@code null} for a notification. */
        JsonNode exchange(ObjectNode message)
                throws Exception;

        @Override
        void close();
    }

    private final String server;
    private final Transport transport;
    private final AtomicLong ids = new AtomicLong();
    private List<McpTool> tools = List.of();

    private McpConnection(McpServer server, Path directory)
    {
        this.server = server.name();
        transport = switch (server) {
            case McpServer.Local local -> new Stdio(local, directory);
            case McpServer.Remote remote -> new Http(remote);
        };
    }

    /** Connects, initializes and lists the server's tools; a local command starts in {@code directory}. */
    static McpConnection open(McpServer server, Path directory)
    {
        McpConnection connection = new McpConnection(server, directory);
        try {
            connection.handshake();
            return connection;
        }
        catch (InterruptedException failure) {
            connection.close();
            Thread.currentThread().interrupt();
            throw connection.failure("was interrupted while connecting");
        }
        catch (RuntimeException failure) {
            connection.close();
            throw failure;
        }
    }

    List<McpTool> tools() { return tools; }

    private void handshake()
            throws InterruptedException
    {
        ObjectNode initialize = JSON.createObjectNode().put("protocolVersion", "2025-06-18");
        initialize.putObject("capabilities");
        initialize.putObject("clientInfo").put("name", "codej").put("version", "1");
        JsonNode initialized = request("initialize", initialize, OPEN_TIMEOUT);
        if (transport instanceof Http http) {
            http.protocol = Optional.of(initialized.path("protocolVersion").asText("2025-06-18"));
        }
        exchange(message(Optional.empty(), "notifications/initialized", JSON.createObjectNode()), OPEN_TIMEOUT);
        List<McpTool> listed = new ArrayList<>();
        Optional<String> cursor = Optional.empty();
        for (int page = 0; page == 0 || cursor.isPresent(); page++) {
            if (page == MAXIMUM_TOOL_PAGES) {
                throw failure("listed more than " + MAXIMUM_TOOL_PAGES + " pages of tools");
            }
            ObjectNode params = JSON.createObjectNode();
            cursor.ifPresent(value -> params.put("cursor", value));
            JsonNode result = request("tools/list", params, OPEN_TIMEOUT);
            for (JsonNode tool : result.path("tools")) {
                String name = tool.path("name").asText("");
                if (name.isBlank()) {
                    throw failure("listed a tool without a name");
                }
                String description = tool.path("description").asText("");
                JsonNode schema = tool.path("inputSchema");
                listed.add(new McpTool(name, description.isBlank() ? "Tool " + name + " of MCP server " + server : description,
                        schema.isObject() ? schema.toString() : "{\"type\":\"object\"}"));
            }
            cursor = Optional.of(result.path("nextCursor")).filter(JsonNode::isTextual).map(JsonNode::textValue);
        }
        tools = List.copyOf(listed);
    }

    /** Calls a tool; the server's {@code isError} makes an error result. Text content is joined, other content is named only. */
    ToolRegistration.Result call(String tool, String arguments, Duration timeout)
            throws InterruptedException
    {
        ObjectNode params = JSON.createObjectNode().put("name", tool);
        try {
            params.set("arguments", JSON.readTree(arguments));
        }
        catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Tool arguments are not JSON");
        }
        JsonNode result = request("tools/call", params, timeout);
        List<String> parts = new ArrayList<>();
        for (JsonNode content : result.path("content")) {
            String type = content.path("type").asText("unknown");
            parts.add(type.equals("text") ? content.path("text").asText("") : "[" + type + " omitted]");
        }
        return new ToolRegistration.Result(String.join("\n", parts), result.path("isError").asBoolean(false));
    }

    private JsonNode request(String method, ObjectNode params, Duration timeout)
            throws InterruptedException
    {
        JsonNode response = exchange(message(Optional.of(ids.incrementAndGet()), method, params), timeout);
        if (response.has("error")) {
            throw failure("answered " + method + " with an error: " + response.path("error").path("message").asText("no message"));
        }
        if (!response.path("result").isObject()) {
            throw failure("answered " + method + " without a result");
        }
        return response.path("result");
    }

    /** Runs one exchange on its own thread, so a timeout or the caller's interrupt also interrupts its blocking I/O. */
    private JsonNode exchange(ObjectNode message, Duration timeout)
            throws InterruptedException
    {
        FutureTask<JsonNode> exchange = new FutureTask<>(() -> transport.exchange(message));
        Thread.ofVirtual().name("codej-mcp-" + server).start(exchange);
        try {
            return exchange.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }
        catch (TimeoutException failure) {
            throw failure("did not answer " + message.path("method").asText() + " within " + timeout.toSeconds() + " s");
        }
        catch (ExecutionException failure) {
            if (failure.getCause() instanceof Failure known) {
                throw known;
            }
            Throwable cause = failure.getCause();
            throw failure("could not be reached: " + Optional.ofNullable(cause.getMessage()).orElse(cause.getClass().getSimpleName()));
        }
        finally {
            exchange.cancel(true);
        }
    }

    private static ObjectNode message(Optional<Long> id, String method, ObjectNode params)
    {
        ObjectNode message = JSON.createObjectNode().put("jsonrpc", "2.0");
        id.ifPresent(value -> message.put("id", value));
        message.put("method", method).set("params", params);
        return message;
    }

    private Failure failure(String problem) { return new Failure("MCP server " + server + " " + problem, false); }

    @Override
    public void close() { transport.close(); }

    private final class Stdio
            implements Transport
    {
        private final Process process;
        private final OutputStream input;
        private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        private volatile String ended;

        Stdio(McpServer.Local local, Path directory)
        {
            List<String> command = new ArrayList<>();
            command.add(local.command());
            command.addAll(local.arguments());
            ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().putAll(local.environment());
            try {
                process = builder.start();
            }
            catch (IOException failure) {
                throw failure("could not start: " + failure.getMessage());
            }
            input = process.getOutputStream();
            Thread.ofVirtual().name("codej-mcp-" + server).start(this::read);
        }

        private void read()
        {
            String reason = "exited";
            try (InputStream output = new BufferedInputStream(process.getInputStream())) {
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                int next;
                while ((next = output.read()) != -1) {
                    if (next != '\n') {
                        if (line.size() == MAXIMUM_MESSAGE_BYTES) {
                            reason = "sent a message over " + (MAXIMUM_MESSAGE_BYTES >> 20) + " MiB";
                            break;
                        }
                        line.write(next);
                        continue;
                    }
                    received(line.toString(StandardCharsets.UTF_8));
                    line.reset();
                }
            }
            catch (IOException failure) {
                reason = "closed its output";
            }
            ended = reason;
            Failure failure = failure(reason);
            pending.values().forEach(answer -> answer.completeExceptionally(failure));
        }

        private void received(String line)
        {
            JsonNode message;
            try {
                message = JSON.readTree(line);
            }
            catch (JsonProcessingException failure) {
                // Servers may log to standard output; only JSON-RPC messages count.
                return;
            }
            if (message == null || !message.isObject() || !message.has("id")) {
                return;
            }
            if (!message.has("method")) {
                Optional.ofNullable(pending.get(message.path("id").asLong())).ifPresent(answer -> answer.complete(message));
                return;
            }
            ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0").set("id", message.get("id"));
            if (message.path("method").asText().equals("ping")) {
                reply.putObject("result");
            }
            else {
                reply.putObject("error").put("code", -32601).put("message", "Method not found");
            }
            try {
                write(reply);
            }
            catch (IOException ignored) {
                // The reader notices a server that stopped reading.
            }
        }

        @Override
        public JsonNode exchange(ObjectNode message)
                throws Exception
        {
            if (!message.has("id")) {
                write(message);
                return null;
            }
            long id = message.path("id").asLong();
            CompletableFuture<JsonNode> answer = new CompletableFuture<>();
            pending.put(id, answer);
            try {
                if (ended != null) {
                    throw failure(ended);
                }
                write(message);
                return answer.get();
            }
            catch (ExecutionException failure) {
                throw (Failure) failure.getCause();
            }
            finally {
                pending.remove(id);
            }
        }

        private void write(ObjectNode message)
                throws IOException
        {
            byte[] line = (JSON.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (input) {
                input.write(line);
                input.flush();
            }
        }

        @Override
        public void close()
        {
            List<ProcessHandle> tree = process.descendants().toList();
            try {
                input.close();
            }
            catch (IOException ignored) {
                // The process is stopped below either way.
            }
            process.destroy();
            tree.forEach(ProcessHandle::destroy);
            try {
                process.waitFor(1, TimeUnit.SECONDS);
            }
            catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
            process.destroyForcibly();
            tree.forEach(ProcessHandle::destroyForcibly);
        }
    }

    private final class Http
            implements Transport
    {
        private final McpServer.Remote remote;
        private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(OPEN_TIMEOUT).build();
        private volatile Optional<String> session = Optional.empty();
        private volatile Optional<String> protocol = Optional.empty();

        Http(McpServer.Remote remote) { this.remote = remote; }

        @Override
        public JsonNode exchange(ObjectNode message)
                throws Exception
        {
            HttpRequest.Builder request = HttpRequest.newBuilder(remote.url())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(message)));
            remote.headers().forEach(request::header);
            session.ifPresent(value -> request.header("Mcp-Session-Id", value));
            protocol.ifPresent(value -> request.header("MCP-Protocol-Version", value));
            HttpResponse<InputStream> response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() == 401) {
                    throw new Failure("MCP server " + server + " needs a sign-in, which the API engine cannot do; give it a token in a header", true);
                }
                if (response.statusCode() / 100 != 2) {
                    throw failure("answered HTTP " + response.statusCode());
                }
                response.headers().firstValue("Mcp-Session-Id").ifPresent(value -> session = Optional.of(value));
                if (!message.has("id")) {
                    return null;
                }
                if (response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                    return event(body, message.path("id").asLong());
                }
                byte[] json = body.readNBytes(MAXIMUM_MESSAGE_BYTES + 1);
                if (json.length > MAXIMUM_MESSAGE_BYTES) {
                    throw failure("sent a message over " + (MAXIMUM_MESSAGE_BYTES >> 20) + " MiB");
                }
                return JSON.readTree(json);
            }
        }

        /** Reads server-sent events until the response with this ID; other messages in the stream are not for this client. */
        private JsonNode event(InputStream body, long id)
                throws IOException
        {
            // ponytail: a server request inside the stream goes unanswered; answer it when a server needs client capabilities
            BufferedReader events = new BufferedReader(new InputStreamReader(ByteStreams.limit(body, MAXIMUM_MESSAGE_BYTES), StandardCharsets.UTF_8));
            StringBuilder data = new StringBuilder();
            for (String line = events.readLine(); line != null; line = events.readLine()) {
                if (line.startsWith("data:")) {
                    data.append(data.isEmpty() ? "" : "\n").append(line.substring(line.startsWith("data: ") ? 6 : 5));
                    continue;
                }
                if (line.isEmpty() && !data.isEmpty()) {
                    JsonNode message = JSON.readTree(data.toString());
                    data.setLength(0);
                    if (message.isObject() && !message.has("method") && message.path("id").asLong() == id) {
                        return message;
                    }
                }
            }
            throw failure("ended its event stream without an answer");
        }

        @Override
        public void close() { client.shutdownNow(); }
    }
}
