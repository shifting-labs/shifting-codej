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

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

/**
 * An MCP server the agent connects to with its own client. Add one with {@link SessionOptions.Builder#mcpServer(McpServer)}.
 *
 * <p>A server that needs a browser sign-in is signed in by the agent itself, which keeps the sign-in in its own profile. Every call
 * to a server's tools is approved like the agent's other actions: its own reviewer decides, and a call it passes on reaches the
 * session's {@link ApprovalHandler} as an {@link Approval.ToolUse}. Header values and variables never reach a command line.
 */
public sealed interface McpServer
        permits McpServer.Remote, McpServer.Local
{
    /**
     * Its name in the session: letters, digits, {@code _} and {@code -}, at most 64. The agent names its tools after it.
     *
     * @return the name
     */
    String name();

    /**
     * A server reached over Streamable HTTP.
     *
     * @param name its name in the session
     * @param url its {@code http} or {@code https} endpoint
     * @param headers sent with every request, such as an {@code Authorization} token
     * @param clientId the OAuth client the agent signs in as, for a server that accepts only clients registered with it
     * @param callbackPort the loopback port the agent's sign-in listens on, for that client's registered redirect address
     */
    record Remote(String name, URI url, Map<String, String> headers, Optional<String> clientId, Optional<Integer> callbackPort)
            implements McpServer
    {
        private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

        /**
         * Creates a remote server; copies {@code headers}.
         *
         * @throws IllegalArgumentException when the name breaks {@link McpServer#name()}'s rule, the URL is not absolute
         *         {@code http} or {@code https}, a header name is invalid or a value holds a line break, the client ID is blank,
         *         or the port is outside 1 to 65535
         */
        public Remote
        {
            checkName(name);
            requireNonNull(url, "url is null");
            checkArgument(url.isAbsolute() && ("http".equals(url.getScheme()) || "https".equals(url.getScheme())) && url.getHost() != null,
                    "An MCP server URL must be absolute http or https: %s", url);
            headers = ImmutableMap.copyOf(headers);
            headers.forEach((header, value) -> {
                checkArgument(HEADER_NAME.matcher(header).matches(), "Invalid header name: %s", header);
                checkArgument(value.chars().noneMatch(c -> c == '\r' || c == '\n' || c == 0), "Header %s holds a line break", header);
            });
            requireNonNull(clientId, "clientId is null").ifPresent(value -> checkArgument(!value.isBlank(), "clientId is blank"));
            requireNonNull(callbackPort, "callbackPort is null").ifPresent(port -> checkArgument(port >= 1 && port <= 65535, "callbackPort is out of range: %s", port));
        }

        /**
         * Creates a remote server with no headers, signed in with whatever client the agent uses.
         *
         * @param name its name in the session
         * @param url its endpoint
         */
        public Remote(String name, URI url)
        {
            this(name, url, ImmutableMap.of(), Optional.empty(), Optional.empty());
        }
    }

    /**
     * A server the agent starts as a local command and talks to over its standard input and output.
     *
     * @param name its name in the session
     * @param command the program
     * @param arguments its arguments
     * @param environment variables set for the command
     */
    record Local(String name, String command, List<String> arguments, Map<String, String> environment)
            implements McpServer
    {
        private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

        /**
         * Creates a local server; copies {@code arguments} and {@code environment}.
         *
         * @throws IllegalArgumentException when the name breaks {@link McpServer#name()}'s rule, the command is blank, or a variable
         *         name is invalid
         */
        public Local
        {
            checkName(name);
            requireNonNull(command, "command is null");
            checkArgument(!command.isBlank(), "command is blank");
            arguments = ImmutableList.copyOf(arguments);
            environment = ImmutableMap.copyOf(environment);
            environment.keySet().forEach(variable -> checkArgument(VARIABLE.matcher(variable).matches(), "Invalid variable name: %s", variable));
        }

        /**
         * Creates a local server with no variables of its own.
         *
         * @param name its name in the session
         * @param command the program
         * @param arguments its arguments
         */
        public Local(String name, String command, List<String> arguments)
        {
            this(name, command, arguments, ImmutableMap.of());
        }
    }

    private static void checkName(String name)
    {
        requireNonNull(name, "name is null");
        checkArgument(name.matches("[A-Za-z0-9_-]{1,64}"), "An MCP server name has letters, digits, _ and - only, at most 64: %s", name);
    }
}
