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
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.hash.Hashing;
import io.github.shiftinglabs.codej.McpServer;
import io.github.shiftinglabs.codej.cli.spi.tool.AgentTool;
import io.github.shiftinglabs.codej.cli.spi.tool.ToolCapability;
import io.github.shiftinglabs.codej.cli.spi.tool.ToolExecution;
import io.github.shiftinglabs.codej.cli.spi.tool.ToolExecutionContext;
import io.github.shiftinglabs.codej.cli.spi.tool.ToolFailure;
import io.github.shiftinglabs.codej.cli.spi.tool.ToolOutcome;
import io.github.shiftinglabs.codej.cli.spi.tool.ToolPreparationContext;
import io.github.shiftinglabs.codej.cli.spi.tool.ToolRequirements;
import io.github.shiftinglabs.codej.cli.spi.tool.ToolStopResult;
import io.github.shiftinglabs.codej.tool.ToolArguments;
import io.github.shiftinglabs.codej.tool.ToolDefinition;
import io.github.shiftinglabs.codej.tool.ToolDefinitions;
import io.github.shiftinglabs.codej.tool.ToolDescriptor;
import io.github.shiftinglabs.codej.tool.ToolOutput;
import io.github.shiftinglabs.codej.tool.ToolParameters;
import io.github.shiftinglabs.codej.tool.ToolSchema;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.regex.Pattern;

/**
 * The MCP servers one API session connected to, closed with it. Each server tool reaches the model as {@code <server>__<tool>};
 * a name outside the engine's tool-name rule is lowercased, its other characters become {@code _}, and it ends in {@code _} and
 * eight hex digits of the original name's SHA-256, cut to fit 64 characters.
 */
final class SessionMcpServers
{
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final ToolRequirements HOST = ToolRequirements.builder().require(ToolCapability.HOST_INVOKE).build();
    private final List<McpConnection> owned = new ArrayList<>();

    /** Connects to each server in turn and returns its tools; a connection is owned as soon as it opens. */
    List<ToolRegistration> open(List<McpServer> servers, Path directory, Set<String> taken, boolean approval)
    {
        Set<String> names = new HashSet<>(taken);
        List<ToolRegistration> result = new ArrayList<>();
        for (McpServer server : servers) {
            McpConnection connection = McpConnection.open(server, directory);
            owned.add(connection);
            for (McpConnection.McpTool tool : connection.tools()) {
                String name = toolName(server.name(), tool.name());
                if (!names.add(name)) {
                    throw new McpConnection.Failure("MCP server " + server.name() + " has a tool named " + name + ", like another tool of the session", false);
                }
                // Legacy registration keeps the server's own schema: the engine's schema check knows only a subset of JSON Schema.
                result.add(ToolRegistration.create(new McpTool(connection, name, tool), true, approval, Optional.empty(), ToolFailure::message));
            }
        }
        return result;
    }

    static String toolName(String server, String tool)
    {
        String wanted = server + "__" + tool;
        if (NAME.matcher(wanted).matches()) {
            return wanted;
        }
        String name = wanted.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        if (!Character.isLetter(name.charAt(0))) {
            name = "mcp_" + name;
        }
        return name.substring(0, Math.min(name.length(), 55)) + "_" + Hashing.sha256().hashString(wanted, StandardCharsets.UTF_8).toString().substring(0, 8);
    }

    void close()
    {
        while (!owned.isEmpty()) {
            owned.getLast().close();
            owned.removeLast();
        }
    }

    private record McpTool(McpConnection connection, String name, McpConnection.McpTool tool)
            implements AgentTool<String, String>
    {
        @Override
        public ToolDefinition<String, String> definition()
        {
            ToolSchema schema = ToolSchema.of(tool.inputSchema(), value -> value);
            ToolParameters<String> parameters = new ToolParameters<>()
            {
                @Override
                public ToolSchema schema() { return schema; }

                @Override
                public String decode(ToolArguments arguments)
                {
                    try {
                        if (McpConnection.JSON.readTree(arguments.json()) instanceof ObjectNode) {
                            return arguments.json();
                        }
                    }
                    catch (JsonProcessingException ignored) {
                        // Refused below like any other value that is not an object.
                    }
                    throw new IllegalArgumentException("MCP tool arguments must be a JSON object");
                }
            };
            return ToolDefinitions.of(ToolDescriptor.builder(name, tool.description(), Integer.MAX_VALUE).build(), parameters, McpTool::output);
        }

        private static ToolOutput output(String text)
        {
            return new ToolOutput()
            {
                @Override
                public String text() { return text; }

                @Override
                public String mediaType() { return "text/plain"; }
            };
        }

        @Override
        public ToolRequirements requirements(String arguments, ToolPreparationContext context) { return HOST; }

        @Override
        public ToolExecution<String> execute(String arguments, ToolExecutionContext context)
        {
            Duration timeout = context.deadline().map(deadline -> Duration.between(Instant.now(), deadline))
                    .filter(left -> left.compareTo(McpConnection.CALL_TIMEOUT) < 0).orElse(McpConnection.CALL_TIMEOUT);
            CompletableFuture<ToolOutcome<String>> completion = new CompletableFuture<>();
            Thread worker = Thread.ofVirtual().name("codej-mcp-call").start(() -> completion.complete(call(arguments, timeout)));
            return new ToolExecution<>()
            {
                @Override
                public CompletionStage<ToolOutcome<String>> completion() { return completion.minimalCompletionStage(); }

                @Override
                public void cancel() { worker.interrupt(); }

                @Override
                public CompletionStage<ToolStopResult> stopAndVerify() { return completion.handle((_, _) -> ToolStopResult.verifiedStopped()); }
            };
        }

        private ToolOutcome<String> call(String arguments, Duration timeout)
        {
            try {
                if (timeout.isNegative() || timeout.isZero()) {
                    return ToolOutcome.cancelled(new ToolFailure("CANCELLED", "The turn's deadline passed before the MCP tool ran"));
                }
                ToolRegistration.Result result = connection.call(tool.name(), arguments, timeout);
                return result.error() ? ToolOutcome.failed(new ToolFailure("TOOL_FAILED", bounded(result.text(), "MCP tool " + name + " failed")))
                        : ToolOutcome.completed(result.text());
            }
            catch (InterruptedException failure) {
                return ToolOutcome.cancelled(new ToolFailure("CANCELLED", "MCP tool " + name + " was cancelled"));
            }
            catch (RuntimeException failure) {
                return ToolOutcome.failed(new ToolFailure("TOOL_FAILED", bounded(failure.getMessage(), "MCP tool " + name + " failed")));
            }
        }

        // ponytail: an error result keeps its first 1024 characters, the most a tool failure carries
        private static String bounded(String text, String fallback)
        {
            if (text == null || text.isBlank()) {
                return fallback;
            }
            return text.length() <= 1024 ? text : text.substring(0, 1021) + "...";
        }
    }
}
