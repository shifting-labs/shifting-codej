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
package io.github.shiftinglabs.codej.cli.driver;

import com.google.common.collect.ImmutableList;
import io.github.shiftinglabs.codej.McpServer;
import io.github.shiftinglabs.codej.cli.TaskScopes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TestAgentSessionContext
{
    private static final AgentApprovalHandler DENY = (request, timeout) -> CompletableFuture.completedFuture(ProviderApprovalDecision.deny());
    private static final McpServer DOCS = new McpServer.Remote("docs", URI.create("https://mcp.example.com/mcp"));

    @TempDir
    Path directory;

    @Test
    void aProviderWithoutMcpSupportRefusesAContextThatNamesServers()
    {
        AgentSessionContext plain = context(SessionAccess.FULL, ImmutableList.of());
        AgentSessionContext withServers = context(SessionAccess.FULL, ImmutableList.of(DOCS));

        plain.requireNoMcpServers("Codex");
        assertThatThrownBy(() -> withServers.requireNoMcpServers("Codex"))
                .isInstanceOf(AgentUnavailableException.class)
                .hasMessage("Codex cannot connect to MCP servers");
        assertThat(withServers.withTaskScope(withServers.scope(), true).mcpServers()).containsExactly(DOCS);
        assertThatThrownBy(() -> context(SessionAccess.TEXT_ONLY, ImmutableList.of(DOCS))).isInstanceOf(IllegalArgumentException.class);
    }

    private AgentSessionContext context(SessionAccess access, ImmutableList<McpServer> servers)
    {
        return new AgentSessionContext("task", directory, directory, directory.resolve("provider"), TaskScopes.of(AgentPermissionPolicy.AUTO, access, false, false),
                Optional.empty(), DENY, Optional.empty(), Optional.empty(), "", ImmutableList.of(), false, servers);
    }
}
