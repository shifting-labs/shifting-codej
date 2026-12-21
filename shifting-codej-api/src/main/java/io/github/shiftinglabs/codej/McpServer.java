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
     * Tools of this server the agent may never call, by the names the server lists them under. Claude CLI refuses every call to them;
     * Codex, Antigravity and the direct API engine refuse a session with a server that denies any. A name the server does not list
     * denies nothing, so take the names from {@link McpServerStatus#tools()}.
     *
     * @return the denied tools' names
     */
    List<String> deniedTools();

    /**
     * This server with {@code tools} denied, in place of the tools it denied before.
     *
     * @param tools tool names of letters, digits, {@code _} and {@code -}, at most 128
     * @return a copy of this server
     * @throws IllegalArgumentException when a name breaks that rule
     */
    McpServer withDeniedTools(List<String> tools);

    /**
     * A server reached over Streamable HTTP.
     *
     * @param name its name in the session
     * @param url its {@code http} or {@code https} endpoint
     * @param headers sent with every request, such as an {@code Authorization} token
     * @param clientId the OAuth client the agent signs in as, for a server that accepts only clients registered with it
     * @param clientSecret that client's secret, for a client registered with one; only Claude CLI signs in with it
     * @param callbackPort the loopback port the agent's sign-in listens on, for that client's registered redirect address
     * @param deniedTools tools of this server the agent may never call; see {@link McpServer#deniedTools()}
     */
    record Remote(String name, URI url, Map<String, String> headers, Optional<String> clientId, Optional<String> clientSecret, Optional<Integer> callbackPort,
            List<String> deniedTools)
            implements McpServer
    {
        private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

        /**
         * Creates a remote server; copies {@code headers} and {@code deniedTools}.
         *
         * @throws IllegalArgumentException when the name breaks {@link McpServer#name()}'s rule, the URL is not absolute
         *         {@code http} or {@code https}, a header name is invalid or a value holds a line break, the client ID or secret is blank,
         *         a secret comes without a client ID, the port is outside 1 to 65535, or a denied tool's name breaks
         *         {@link McpServer#withDeniedTools(List)}'s rule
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
            requireNonNull(clientSecret, "clientSecret is null").ifPresent(value -> checkArgument(!value.isBlank() && value.indexOf(0) < 0, "clientSecret is blank"));
            checkArgument(clientSecret.isEmpty() || clientId.isPresent(), "A client secret needs the client ID it belongs to");
            requireNonNull(callbackPort, "callbackPort is null").ifPresent(port -> checkArgument(port >= 1 && port <= 65535, "callbackPort is out of range: %s", port));
            deniedTools = checkTools(deniedTools);
        }

        /**
         * Creates a remote server whose client has no secret; copies {@code headers} and {@code deniedTools}.
         *
         * @param name its name in the session
         * @param url its {@code http} or {@code https} endpoint
         * @param headers sent with every request, such as an {@code Authorization} token
         * @param clientId the OAuth client the agent signs in as, for a server that accepts only clients registered with it
         * @param callbackPort the loopback port the agent's sign-in listens on, for that client's registered redirect address
         * @param deniedTools tools of this server the agent may never call; see {@link McpServer#deniedTools()}
         */
        public Remote(String name, URI url, Map<String, String> headers, Optional<String> clientId, Optional<Integer> callbackPort, List<String> deniedTools)
        {
            this(name, url, headers, clientId, Optional.empty(), callbackPort, deniedTools);
        }

        /**
         * Creates a remote server whose tools the agent may all call; copies {@code headers}.
         *
         * @param name its name in the session
         * @param url its {@code http} or {@code https} endpoint
         * @param headers sent with every request, such as an {@code Authorization} token
         * @param clientId the OAuth client the agent signs in as, for a server that accepts only clients registered with it
         * @param callbackPort the loopback port the agent's sign-in listens on, for that client's registered redirect address
         */
        public Remote(String name, URI url, Map<String, String> headers, Optional<String> clientId, Optional<Integer> callbackPort)
        {
            this(name, url, headers, clientId, Optional.empty(), callbackPort, ImmutableList.of());
        }

        /**
         * Creates a remote server with no headers, signed in with whatever client the agent uses.
         *
         * @param name its name in the session
         * @param url its endpoint
         */
        public Remote(String name, URI url)
        {
            this(name, url, ImmutableMap.of(), Optional.empty(), Optional.empty(), Optional.empty(), ImmutableList.of());
        }

        @Override
        public Remote withDeniedTools(List<String> tools)
        {
            return new Remote(name, url, headers, clientId, clientSecret, callbackPort, tools);
        }

        /** Names the headers and tells whether a secret is set, without their values. */
        @Override
        public String toString()
        {
            return "Remote[name=" + name + ", url=" + url + ", headers=" + headers.keySet() + ", clientId=" + clientId + ", clientSecret="
                    + (clientSecret.isPresent() ? "set" : "none") + ", callbackPort=" + callbackPort + ", deniedTools=" + deniedTools + "]";
        }
    }

    /**
     * A server the agent starts as a local command and talks to over its standard input and output.
     *
     * @param name its name in the session
     * @param command the program
     * @param arguments its arguments
     * @param environment variables set for the command
     * @param deniedTools tools of this server the agent may never call; see {@link McpServer#deniedTools()}
     */
    record Local(String name, String command, List<String> arguments, Map<String, String> environment, List<String> deniedTools)
            implements McpServer
    {
        private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

        /**
         * Creates a local server; copies {@code arguments}, {@code environment} and {@code deniedTools}.
         *
         * @throws IllegalArgumentException when the name breaks {@link McpServer#name()}'s rule, the command is blank, a variable
         *         name is invalid, or a denied tool's name breaks {@link McpServer#withDeniedTools(List)}'s rule
         */
        public Local
        {
            checkName(name);
            requireNonNull(command, "command is null");
            checkArgument(!command.isBlank(), "command is blank");
            arguments = ImmutableList.copyOf(arguments);
            environment = ImmutableMap.copyOf(environment);
            environment.keySet().forEach(variable -> checkArgument(VARIABLE.matcher(variable).matches(), "Invalid variable name: %s", variable));
            deniedTools = checkTools(deniedTools);
        }

        /**
         * Creates a local server whose tools the agent may all call; copies {@code arguments} and {@code environment}.
         *
         * @param name its name in the session
         * @param command the program
         * @param arguments its arguments
         * @param environment variables set for the command
         */
        public Local(String name, String command, List<String> arguments, Map<String, String> environment)
        {
            this(name, command, arguments, environment, ImmutableList.of());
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
            this(name, command, arguments, ImmutableMap.of(), ImmutableList.of());
        }

        @Override
        public Local withDeniedTools(List<String> tools)
        {
            return new Local(name, command, arguments, environment, tools);
        }
    }

    private static void checkName(String name)
    {
        requireNonNull(name, "name is null");
        checkArgument(name.matches("[A-Za-z0-9_-]{1,64}"), "An MCP server name has letters, digits, _ and - only, at most 64: %s", name);
    }

    // Claude names a tool mcp__<server>__<tool> after replacing other characters, so a name with them could never be denied.
    private static List<String> checkTools(List<String> tools)
    {
        List<String> copy = ImmutableList.copyOf(tools);
        copy.forEach(tool -> checkArgument(tool.matches("[A-Za-z0-9_-]{1,128}"), "A denied tool name has letters, digits, _ and - only, at most 128: %s", tool));
        return copy;
    }
}
