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

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.github.shiftinglabs.codej.McpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestMcpConnection
{
    @TempDir
    Path directory;

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aLocalServerListsEveryPageCallsToolsAndStopsWithItsChildren()
            throws Exception
    {
        try (McpConnection connection = McpConnection.open(FakeMcpServers.stdio(directory), directory)) {
            assertThat(connection.tools()).extracting(McpConnection.McpTool::name).containsExactly("greet", "hang", "Fail-Now");
            assertThat(connection.tools().getFirst().inputSchema()).contains("$schema", "minLength");
            assertThat(connection.tools().getLast().description()).isEqualTo("Tool Fail-Now of MCP server fake");
            assertThat(connection.call("greet", "{\"who\":\"me\"}", Duration.ofSeconds(30)))
                    .isEqualTo(new ToolRegistration.Result("Hello from the fake server\n[image omitted]", false));
            assertThat(connection.call("Fail-Now", "{}", Duration.ofSeconds(30))).isEqualTo(new ToolRegistration.Result("It broke", true));

            assertThatThrownBy(() -> connection.call("hang", "{}", Duration.ofSeconds(1)))
                    .isInstanceOf(McpConnection.Failure.class)
                    .hasMessage("MCP server fake did not answer tools/call within 1 s");
            FakeMcpServers.await(directory.resolve("mcp.pid.hang"));
            Files.deleteIfExists(directory.resolve("mcp.pid.hang"));
            FutureTask<ToolRegistration.Result> hanging = new FutureTask<>(() -> connection.call("hang", "{}", Duration.ofSeconds(30)));
            Thread caller = Thread.ofVirtual().start(hanging);
            FakeMcpServers.await(directory.resolve("mcp.pid.hang"));
            caller.interrupt();
            assertThatThrownBy(() -> hanging.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(InterruptedException.class);
            assertThat(connection.call("greet", "{\"who\":\"me\"}", Duration.ofSeconds(30)).error()).isFalse();
        }
        assertThat(FakeMcpServers.stops(FakeMcpServers.pid(directory, "mcp.pid").orElseThrow())).isTrue();
        assertThat(FakeMcpServers.stops(FakeMcpServers.pid(directory, "mcp-child.pid").orElseThrow())).isTrue();
    }

    @Test
    void aCommandThatCannotStartNamesItsServer()
    {
        assertThatThrownBy(() -> McpConnection.open(new McpServer.Local("absent", directory.resolve("missing").toString(), List.of()), directory))
                .isInstanceOf(McpConnection.Failure.class)
                .hasMessageStartingWith("MCP server absent could not start");
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "sse"})
    void aRemoteServerTakesItsHeadersAndSessionAndAnswersInEitherForm(String mode)
            throws Exception
    {
        List<Headers> seen = new CopyOnWriteArrayList<>();
        HttpServer server = FakeMcpServers.http(mode, seen);
        try (McpConnection connection = McpConnection.open(new McpServer.Remote("web", FakeMcpServers.url(server), Map.of("Authorization", "Bearer token"),
                Optional.empty(), Optional.empty()), directory)) {
            assertThat(connection.tools()).extracting(McpConnection.McpTool::name).containsExactly("search");
            assertThat(connection.call("search", "{\"q\":\"docs\"}", Duration.ofSeconds(30))).isEqualTo(new ToolRegistration.Result("Found docs", false));
        }
        finally {
            server.stop(0);
        }
        assertThat(seen).hasSize(4).allSatisfy(headers -> {
            assertThat(headers.getFirst("Authorization")).isEqualTo("Bearer token");
            assertThat(headers.getFirst("Accept")).isEqualTo("application/json, text/event-stream");
            assertThat(headers.getFirst("Content-Type")).isEqualTo("application/json");
        });
        assertThat(seen.getFirst().containsKey("Mcp-Session-Id")).isFalse();
        assertThat(seen.subList(1, 4)).allSatisfy(headers -> {
            assertThat(headers.getFirst("Mcp-Session-Id")).isEqualTo("session-1");
            assertThat(headers.getFirst("MCP-Protocol-Version")).isEqualTo("2025-06-18");
        });
    }

    @Test
    void aRemoteServerThatAnswers401NeedsASignIn()
            throws Exception
    {
        HttpServer server = FakeMcpServers.http("401", new CopyOnWriteArrayList<>());
        try {
            assertThatThrownBy(() -> McpConnection.open(new McpServer.Remote("locked", FakeMcpServers.url(server)), directory))
                    .isInstanceOfSatisfying(McpConnection.Failure.class, failure -> assertThat(failure.signIn).isTrue())
                    .hasMessage("MCP server locked needs a sign-in, which the API engine cannot do; give it a token in a header");
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void toolNamesFollowTheEngineRuleAndStayDistinct()
    {
        assertThat(SessionMcpServers.toolName("docs", "search")).isEqualTo("docs__search");
        String renamed = SessionMcpServers.toolName("Docs", "Search-Pages");
        assertThat(renamed).matches("docs__search_pages_[0-9a-f]{8}").isNotEqualTo(SessionMcpServers.toolName("docs", "search_pages"));
        assertThat(SessionMcpServers.toolName("Docs", "Search-Pages")).isEqualTo(renamed);
        assertThat(SessionMcpServers.toolName("1docs", "x")).matches("mcp_1docs__x_[0-9a-f]{8}");
        String longName = SessionMcpServers.toolName("docs", "a".repeat(100));
        assertThat(longName).hasSize(64).matches("[a-z][a-z0-9_]{0,63}").isNotEqualTo(SessionMcpServers.toolName("docs", "a".repeat(101)));
    }
}
