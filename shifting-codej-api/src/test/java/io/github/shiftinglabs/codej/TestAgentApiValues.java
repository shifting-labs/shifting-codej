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
package io.github.shiftinglabs.codej;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestAgentApiValues
{
    @Test
    void sessionRefsRoundTripThroughText()
    {
        SessionRef ref = new SessionRef("codex", "thread:123");

        assertThat(SessionRef.parse(ref.asString())).isEqualTo(ref);
        assertThatThrownBy(() -> SessionRef.parse("no-colon")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionRef("codex", " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sessionOptionsStartFromTheSafeChoices()
    {
        SessionOptions options = SessionOptions.in(Path.of(".")).build();

        assertThat(options.workingDirectory().isAbsolute()).isTrue();
        assertThat(options.access()).isEqualTo(Access.READ_ONLY);
        assertThat(options.network()).isFalse();
        assertThat(options.approvals()).isSameAs(ApprovalHandler.DENY_ALL);
        assertThat(options.approvalTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(options.questions()).isEmpty();
        Approval request = new Approval.Other(Source.root(), "wider access", ImmutableSet.of(Decision.Kind.ALLOW_ONCE, Decision.Kind.DENY), "network");
        assertThat(ApprovalHandler.DENY_ALL.decide(request).toCompletableFuture().join()).isEqualTo(Decision.DENY);
    }

    @Test
    void sessionOptionsRejectTwoToolsWithOneNameAndNoTimeout()
    {
        Tool tool = tool("read_issue");

        assertThatThrownBy(() -> SessionOptions.in(Path.of(".")).tool(tool).tool(tool.forSubagents()).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("read_issue");
        assertThatThrownBy(() -> SessionOptions.in(Path.of(".")).approvalTimeout(Duration.ZERO).build()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void appToolsKeepTheLastToolsNamedForEachApp()
    {
        SessionOptions options = SessionOptions.in(Path.of(".")).appTools("asdk_app_slack", ImmutableList.of("slack.slack_send_message"))
                .appTools("asdk_app_slack", ImmutableList.of("slack.slack_read_channel")).build();

        assertThat(options.appTools()).containsExactly(Map.entry("asdk_app_slack", ImmutableList.of("slack.slack_read_channel")));
        assertThat(SessionOptions.in(Path.of(".")).build().appTools()).isEmpty();
        assertThatThrownBy(() -> SessionOptions.in(Path.of(".")).appTools("asdk_app_slack", ImmutableList.of()).build()).hasMessageContaining("names no tools");
        assertThatThrownBy(() -> SessionOptions.in(Path.of(".")).appTools(" ", ImmutableList.of("tool")).build()).hasMessageContaining("blank");
    }

    @Test
    void mcpServersCheckTheirNamesAndKeepTheirSettings()
    {
        McpServer docs = new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"), ImmutableMap.of("X-Api-Key", "secret"),
                Optional.of("client"), Optional.of(5555));
        McpServer data = new McpServer.Local("data-catalog", "/usr/local/bin/catalog", ImmutableList.of("--stdio"), ImmutableMap.of("CATALOG_TOKEN", "t"));

        SessionOptions options = SessionOptions.in(Path.of(".")).mcpServer(docs).mcpServer(data).build();

        assertThat(options.mcpServers()).containsExactly(docs, data);
        assertThat(SessionOptions.in(Path.of(".")).build().mcpServers()).isEmpty();
        assertThatThrownBy(() -> SessionOptions.in(Path.of(".")).mcpServer(docs).mcpServer(new McpServer.Remote("docs", URI.create("http://127.0.0.1/mcp"))).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("docs");
        assertThatThrownBy(() -> new McpServer.Remote("my docs", URI.create("https://mcp.example.com"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Remote("x".repeat(65), URI.create("https://mcp.example.com"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Remote("docs", URI.create("file:///tmp/mcp"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Remote("docs", URI.create("/mcp"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Remote("docs", URI.create("https://mcp.example.com"), ImmutableMap.of("X-Key", "a\nb"), Optional.empty(), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Remote("docs", URI.create("https://mcp.example.com"), ImmutableMap.of("X Key", "a"), Optional.empty(), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Remote("docs", URI.create("https://mcp.example.com"), ImmutableMap.of(), Optional.of(" "), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Remote("docs", URI.create("https://mcp.example.com"), ImmutableMap.of(), Optional.empty(), Optional.of(70000)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Local("data", " ", ImmutableList.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpServer.Local("data", "catalog", ImmutableList.of(), ImmutableMap.of("1TOKEN", "t"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aClientSecretNeedsItsClientAndStaysOutOfTheServersText()
    {
        McpServer.Remote confidential = new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"), ImmutableMap.of(), Optional.of("client"),
                Optional.of("client-secret-value"), Optional.of(5555), ImmutableList.of());

        assertThat(confidential.clientSecret()).contains("client-secret-value");
        assertThat(confidential.withDeniedTools(ImmutableList.of("drop")).clientSecret()).contains("client-secret-value");
        assertThat(confidential.toString()).doesNotContain("client-secret-value").contains("clientSecret=set");
        assertThat(new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp")).clientSecret()).isEmpty();
        assertThatThrownBy(() -> new McpServer.Remote("docs", URI.create("https://mcp.example.com"), ImmutableMap.of(), Optional.empty(), Optional.of("secret"),
                Optional.empty(), ImmutableList.of())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("client ID");
        assertThatThrownBy(() -> new McpServer.Remote("docs", URI.create("https://mcp.example.com"), ImmutableMap.of(), Optional.of("client"), Optional.of(" "),
                Optional.empty(), ImmutableList.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void mcpServersDenyOnlyToolsClaudeCanName()
    {
        McpServer docs = new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"), ImmutableMap.of("X-Api-Key", "secret"),
                Optional.of("client"), Optional.of(5555));
        McpServer data = new McpServer.Local("data", "/usr/local/bin/catalog", ImmutableList.of("--stdio"));
        List<String> denied = new ArrayList<>(ImmutableList.of("send_message", "send-draft"));

        McpServer readOnlyDocs = docs.withDeniedTools(denied);
        denied.clear();

        assertThat(docs.deniedTools()).isEmpty();
        assertThat(data.deniedTools()).isEmpty();
        assertThat(readOnlyDocs).isEqualTo(new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"), ImmutableMap.of("X-Api-Key", "secret"),
                Optional.of("client"), Optional.of(5555), ImmutableList.of("send_message", "send-draft")));
        assertThat(readOnlyDocs.withDeniedTools(ImmutableList.of())).isEqualTo(docs);
        assertThat(data.withDeniedTools(ImmutableList.of("drop")).deniedTools()).containsExactly("drop");
        assertThatThrownBy(() -> docs.withDeniedTools(ImmutableList.of("send.message"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("send.message");
        assertThatThrownBy(() -> data.withDeniedTools(ImmutableList.of(""))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> data.withDeniedTools(ImmutableList.of("x".repeat(129)))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void mcpServerStatusesCopyTheirToolsAndNameAnUnknownServer()
    {
        List<String> tools = new ArrayList<>(ImmutableList.of("search"));
        McpServerStatus status = new McpServerStatus("docs", McpServerStatus.State.CONNECTED, Optional.empty(), tools);
        tools.clear();

        assertThat(status.tools()).containsExactly("search");
        assertThat(McpServerStatus.unknown("docs")).isEqualTo(new McpServerStatus("docs", McpServerStatus.State.UNKNOWN, Optional.empty(), ImmutableList.of()));
    }

    @Test
    void toolsCheckTheirNameAndCallTheirHandler()
            throws Exception
    {
        Tool tool = Tool.withSchema("echo", "Returns its arguments", "{\"type\":\"object\"}", arguments -> "echo " + arguments);

        assertThat(tool.call("{}")).isEqualTo("echo {}");
        assertThat(tool.subagents()).isFalse();
        assertThat(tool.forSubagents().subagents()).isTrue();
        assertThatThrownBy(() -> tool("Read-Issue")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tool("a".repeat(65))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void valuesRejectWhatTheirJavadocRulesOut()
    {
        assertThatThrownBy(() -> Input.text(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Input.text("look").withAttachment(Path.of("relative.png"), "image/png")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TurnOptions.defaults().withTimeLimit(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Usage(1, 2, 0, Optional.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Usage(1, 0, 0, Optional.of(new BigDecimal("-0.01")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Question(Source.root(), ImmutableList.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Approval.Command(Source.root(), "build", ImmutableSet.of(Decision.Kind.ALLOW_ONCE), "mvn -q verify", Path.of("/work"), true,
                ImmutableList.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Decision(Decision.Kind.ALLOW_ONCE, Optional.of("why"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Decision.deny(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Source(Optional.of("agent-1"), Optional.empty(), Optional.empty()).isRoot()).isFalse();
        assertThat(Source.root().isRoot()).isTrue();
        assertThat(new Source(Optional.empty(), Optional.of("agent-1"), Optional.empty()).isRoot()).isFalse();
    }

    @Test
    void runInterruptsATurnItCanNoLongerWaitFor()
    {
        WaitInterruptedTurn turn = new WaitInterruptedTurn();

        assertThatThrownBy(() -> new OneTurnSession(turn).run(Input.text("work"))).isInstanceOf(InterruptedException.class);
        assertThat(turn.interrupted).isTrue();
    }

    private static Tool tool(String name)
    {
        return Tool.withSchema(name, "A test tool", "{}", arguments -> arguments);
    }

    private static final class WaitInterruptedTurn
            implements Turn
    {
        private boolean interrupted;

        @Override
        public CompletionStage<TurnResult> result()
        {
            return new CompletableFuture<>();
        }

        @Override
        public TurnResult await()
                throws InterruptedException
        {
            throw new InterruptedException();
        }

        @Override
        public void steer(Input input)
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletionStage<TurnResult> interrupt()
        {
            interrupted = true;
            return result();
        }
    }

    private record OneTurnSession(Turn turn)
            implements Session
    {
        @Override
        public Optional<SessionRef> ref()
        {
            return Optional.of(new SessionRef("test", "1"));
        }

        @Override
        public boolean keepsProcess()
        {
            return false;
        }

        @Override
        public Turn start(Input input, TurnOptions options, Consumer<AgentEvent> listener)
        {
            return turn;
        }

        @Override
        public void close() {}
    }
}
