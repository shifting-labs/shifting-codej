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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.github.shiftinglabs.codej.McpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** MCP servers for tests: a shell script over standard streams and a JDK HTTP server. Neither needs a network beyond loopback. */
final class FakeMcpServers
{
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SCRIPT = """
            #!/bin/sh
            echo $$ > "$PID_FILE"
            sleep 600 >/dev/null 2>&1 &
            echo $! > "$CHILD_FILE"
            echo "starting up, not JSON"
            while IFS= read -r line; do
              id=$(printf '%s\\n' "$line" | sed -n 's/^{"jsonrpc":"2.0","id":\\([0-9]*\\),.*/\\1/p')
              case "$line" in
                *'"method":"initialize"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"fake","version":"1"}}}\\n' "$id" ;;
                *'"method":"tools/list"'*'"cursor":"page2"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"Fail-Now","inputSchema":{"type":"object"}}]}}\\n' "$id" ;;
                *'"method":"tools/list"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"greet","description":"Greets someone","inputSchema":{"$schema":"http://json-schema.org/draft-07/schema#","type":"object","properties":{"who":{"type":"string","minLength":1}},"required":["who"]}},{"name":"hang","description":"Never answers","inputSchema":{"type":"object"}}],"nextCursor":"page2"}}\\n' "$id" ;;
                *'"method":"tools/call"'*'"name":"greet"'*)
                  printf '{"jsonrpc":"2.0","method":"notifications/message","params":{"level":"info","data":"working"}}\\n'
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"Hello from %s"},{"type":"image","data":"AA==","mimeType":"image/png"}]}}\\n' "$id" "$FAKE_GREETING" ;;
                *'"method":"tools/call"'*'"name":"hang"'*)
                  : > "$PID_FILE.hang" ;;
                *'"method":"tools/call"'*)
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"It broke"}],"isError":true}}\\n' "$id" ;;
              esac
            done
            """;

    private FakeMcpServers() {}

    /**
     * A local server named {@code fake} with tools {@code greet}, {@code hang} and {@code Fail-Now}. It writes its and its child's PIDs into
     * {@code directory}, and {@code mcp.pid.hang} there when a call to {@code hang} arrives, which it never answers.
     */
    static McpServer.Local stdio(Path directory)
            throws IOException
    {
        Path script = directory.resolve("fake-mcp.sh");
        Files.writeString(script, SCRIPT);
        return new McpServer.Local("fake", "/bin/sh", List.of(script.toString()), Map.of("PID_FILE", directory.resolve("mcp.pid").toString(),
                "CHILD_FILE", directory.resolve("mcp-child.pid").toString(), "FAKE_GREETING", "the fake server"));
    }

    static Optional<Long> pid(Path directory, String file)
            throws IOException
    {
        Path path = directory.resolve(file);
        return Files.exists(path) ? Optional.of(Long.parseLong(Files.readString(path).trim())) : Optional.empty();
    }

    static void await(Path file)
            throws InterruptedException
    {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!Files.exists(file) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
    }

    static boolean stops(long pid)
            throws InterruptedException
    {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(50);
        }
        return true;
    }

    /**
     * An HTTP server at {@code /mcp}: {@code json} answers with JSON bodies, {@code sse} answers requests with an event stream that
     * carries a notification first, and {@code 401} refuses everything. Each request's headers are added to {@code seen}.
     */
    static HttpServer http(String mode, List<Headers> seen)
            throws IOException
    {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                seen.add(exchange.getRequestHeaders());
                JsonNode message = JSON.readTree(exchange.getRequestBody());
                if (mode.equals("401")) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                if (!message.has("id")) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                long id = message.path("id").asLong();
                String result = switch (message.path("method").asText()) {
                    case "initialize" -> "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"web\",\"version\":\"1\"}}";
                    case "tools/list" -> "{\"tools\":[{\"name\":\"search\",\"description\":\"Searches\",\"inputSchema\":{\"type\":\"object\"}}]}";
                    default -> "{\"content\":[{\"type\":\"text\",\"text\":\"Found " + message.path("params").path("arguments").path("q").asText() + "\"}]}";
                };
                String response = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}";
                exchange.getResponseHeaders().add("Mcp-Session-Id", "session-1");
                if (mode.equals("sse")) {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    response = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n"
                            + "data: " + response + "\n\n";
                }
                else {
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                }
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            }
        });
        server.start();
        return server;
    }

    static URI url(HttpServer server) { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"); }
}
