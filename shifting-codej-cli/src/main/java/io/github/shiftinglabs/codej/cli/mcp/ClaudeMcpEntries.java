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
package io.github.shiftinglabs.codej.cli.mcp;

import com.google.common.collect.ImmutableMap;
import io.github.shiftinglabs.codej.McpServer;

import java.util.Map;

/**
 * A server's entry in Claude's MCP configuration, in the shape {@code claude mcp add} saves. Claude keys a server's sign-in by its
 * entry, so a session's entry must match the one its sign-in was made for.
 */
public final class ClaudeMcpEntries
{
    private ClaudeMcpEntries() {}

    public static Map<String, Object> entry(McpServer server)
    {
        ImmutableMap.Builder<String, Object> entry = ImmutableMap.builder();
        switch (server) {
            case McpServer.Remote remote -> {
                entry.put("type", "http").put("url", remote.url().toString());
                if (!remote.headers().isEmpty()) {
                    entry.put("headers", remote.headers());
                }
                if (remote.clientId().isPresent() || remote.callbackPort().isPresent()) {
                    ImmutableMap.Builder<String, Object> oauth = ImmutableMap.builder();
                    remote.clientId().ifPresent(id -> oauth.put("clientId", id));
                    remote.callbackPort().ifPresent(port -> oauth.put("callbackPort", port));
                    entry.put("oauth", oauth.buildOrThrow());
                }
            }
            case McpServer.Local local -> entry.put("type", "stdio").put("command", local.command()).put("args", local.arguments()).put("env", local.environment());
        }
        return entry.buildOrThrow();
    }
}
