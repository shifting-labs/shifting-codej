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

import java.util.List;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/**
 * What an agent found when it connected to one {@link McpServer}, read with {@link Agent#mcpStatus(List)}.
 *
 * @param name the server's name
 * @param state whether the agent can use it
 * @param detail the agent's own words about a failure, when it gave any
 * @param tools the tools the server offers, when the agent connected and reports them
 */
public record McpServerStatus(String name, State state, Optional<String> detail, List<String> tools)
{
    /** Whether the agent can use a server. */
    public enum State
    {
        /** It connected, signed in where the server needs it. */
        CONNECTED,
        /** The server needs a browser sign-in this agent has not made; see {@link Agent#mcpSignIn(McpServer)}. */
        SIGN_IN_NEEDED,
        /** It could not connect; {@link McpServerStatus#detail()} says why when the agent did. */
        FAILED,
        /** This agent cannot check a server outside a session. */
        UNKNOWN
    }

    /** Creates a status; copies {@code tools}. */
    public McpServerStatus
    {
        requireNonNull(name, "name is null");
        requireNonNull(state, "state is null");
        requireNonNull(detail, "detail is null");
        tools = ImmutableList.copyOf(tools);
    }

    /**
     * A status for a server this agent cannot check.
     *
     * @param name the server's name
     * @return the status
     */
    public static McpServerStatus unknown(String name)
    {
        return new McpServerStatus(name, State.UNKNOWN, Optional.empty(), ImmutableList.of());
    }
}
