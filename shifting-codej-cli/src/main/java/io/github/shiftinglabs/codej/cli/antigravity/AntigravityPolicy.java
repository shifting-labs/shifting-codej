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
package io.github.shiftinglabs.codej.cli.antigravity;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.github.shiftinglabs.codej.cli.driver.AgentPermissionPolicy;
import io.github.shiftinglabs.codej.cli.driver.AgentSessionContext;
import io.github.shiftinglabs.codej.cli.driver.AgentUnavailableException;
import io.github.shiftinglabs.codej.cli.driver.SessionAccess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_ABSENT;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.util.Objects.requireNonNull;

/** Agent configuration and supported permissions for the Antigravity CLI. */
final class AntigravityPolicy
{
    static final String READER = "codej-reader";
    static final String TOOL_SERVER = "codej_session";
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new Jdk8Module());
    private static final String AGENT = """
            ---
            name: %s
            description: CodeJ checkout agent
            mainAgent: true
            subagent: false
            model: inherit
            inheritMcp: false
            inheritCustomizations: false
            commandExecutionPolicy: off
            tools:%s
            ---
            %s
            """;

    private AntigravityPolicy() {}

    static void validate(AgentSessionContext context)
    {
        requireNonNull(context, "context is null");
        var scope = context.scope();
        boolean needsWorkspaceWrite = scope.network() || scope.commits() || !scope.writableRoots().isEmpty() || scope.approveEveryCommand() || scope.approveEveryEdit();
        boolean needsReviewer = context.access() == SessionAccess.REVIEW_READ_ONLY || scope.review() || scope.reviewSandboxedCommands() ||
                !scope.reviewerRules().isEmpty() || !scope.reviewerContext().isEmpty();
        if (scope.policy() != AgentPermissionPolicy.AUTO || (context.restricted() && needsWorkspaceWrite) || needsReviewer ||
                scope.webSearch() || !scope.unsandboxedCommands().isEmpty() || !scope.unixSockets().isEmpty() || scope.publicationProtected()) {
            throw new AgentUnavailableException("Antigravity CLI does not support the requested permission scope");
        }
        if (!context.restricted() && context.sessionTools().stream().anyMatch(tool -> tool.name().equals(AntigravityCommands.NAME))) {
            throw new AgentUnavailableException("Antigravity workspace-write reserves the tool name " + AntigravityCommands.NAME);
        }
    }

    static Map<String, String> environment(Path home, Map<String, String> overrides)
            throws IOException
    {
        Path profile = privateDirectory(home.toAbsolutePath().normalize()).toRealPath();
        Path gemini = privateDirectory(profile.resolve(".gemini"));
        Path cli = privateDirectory(gemini.resolve("antigravity-cli"));
        Path config = privateDirectory(gemini.resolve("config"));
        privateDirectory(config.resolve("codej-sessions"));
        Path scratch = privateDirectory(profile.resolve("tmp"));
        ToolPermissions permissions = new ToolPermissions(
                ImmutableList.of("command(*)", "read_url(*)", "execute_url(*)", "read_file(" + profile + ")", "write_file(" + profile + ")"),
                ImmutableList.of("mcp(" + TOOL_SERVER + "/*)"));
        var environment = ImmutableMap.<String, String>builder()
                .put("HOME", profile.toString())
                .put("TMPDIR", scratch.toString())
                .put("PATH", overrides.getOrDefault("PATH", "/usr/bin:/bin"))
                .put("LANG", overrides.getOrDefault("LANG", "en_US.UTF-8"))
                .put("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
                // The private HOME has no login keychain, so a Keychain write makes macOS offer to reset the user's own.
                .put("AGY_CLI_FORCE_FILE_TOKEN_STORAGE", "true");
        Optional<String> key = Optional.ofNullable(overrides.get("GEMINI_API_KEY"));
        key.ifPresent(value -> environment.put("GEMINI_API_KEY", value));
        CliSettings settings = new CliSettings("", "request-review", false, true, permissions, key.map(_ -> "gemini"));
        writeAgent(profile, READER, ImmutableList.of("read_file"), "Read files in the checkout to answer the user's request.");
        writePolicy(cli.resolve("settings.json"), JSON.writeValueAsBytes(settings));
        return environment.buildOrThrow();
    }

    static String agentName(AgentSessionContext context)
    {
        if (!context.access().hasCheckoutAccess()) {
            return "codej-tools";
        }
        String role = context.restricted() ? READER : "codej-writer";
        return context.asksUser() ? role + "-questions" : role;
    }

    static void prepareAgent(Path home, AgentSessionContext context)
            throws IOException
    {
        String name = agentName(context);
        if (name.equals(READER)) {
            return;
        }
        if (!context.access().hasCheckoutAccess()) {
            writeAgent(home.toRealPath(), name, ImmutableList.of(), "Answer using the conversation and any tools provided by the host.");
            return;
        }
        var tools = ImmutableList.<String>builder().add("read_file");
        String instructions = "Read files in the checkout.";
        if (!context.restricted()) {
            tools.add("write_file", "edit_file");
            instructions = "Read and edit files in the checkout. Use the " + AntigravityCommands.NAME + " tool to run build and test commands.";
        }
        if (context.asksUser()) {
            tools.add("ask_question");
        }
        writeAgent(home.toRealPath(), name, tools.build(), instructions);
    }

    private static void writeAgent(Path home, String name, List<String> tools, String instructions)
            throws IOException
    {
        Path agents = privateDirectory(home.resolve(".gemini/config/agents"));
        Path agent = privateDirectory(agents.resolve(name));
        String toolList = tools.isEmpty() ? " []" : "\n  - " + String.join("\n  - ", tools);
        writePolicy(agent.resolve("agent.md"), AGENT.formatted(name, toolList, instructions).getBytes(StandardCharsets.UTF_8));
    }

    private static void writePolicy(Path file, byte[] contents)
            throws IOException
    {
        // A running CLI only sees complete policies. Login state and conversations live in separate files.
        Path temporary = Files.createTempFile(file.getParent(), "codej-policy-", ".tmp");
        try {
            Files.write(temporary, contents);
            Files.move(temporary, file, ATOMIC_MOVE);
        }
        finally {
            Files.deleteIfExists(temporary);
        }
    }

    static List<String> acpCommand(String binary, AgentSessionContext context)
    {
        var command = ImmutableList.<String>builder()
                .add(binary, "acp", "--sandbox", "--agent", agentName(context), "--include-default-customizations=false", "--disable-telemetry");
        if (usesToolServer(context)) {
            // Antigravity only connects to editor-supplied HTTP MCP servers in this mode.
            command.add("--process-per-session");
        }
        return command.build();
    }

    static boolean usesToolServer(AgentSessionContext context)
    {
        return !context.sessionTools().isEmpty() || !context.restricted();
    }

    private static Path privateDirectory(Path path)
            throws IOException
    {
        Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
            throw new IOException("Antigravity profile directory is a symbolic link: " + path);
        }
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        return path;
    }

    @JsonInclude(NON_ABSENT)
    private record CliSettings(String agentMode, String toolPermission, boolean allowNonWorkspaceAccess, boolean enableTerminalSandbox,
            ToolPermissions permissions, Optional<String> modelProvider)
    {
        private CliSettings
        {
            requireNonNull(agentMode, "agentMode is null");
            requireNonNull(toolPermission, "toolPermission is null");
            requireNonNull(permissions, "permissions is null");
            requireNonNull(modelProvider, "modelProvider is null");
        }
    }

    private record ToolPermissions(List<String> deny, List<String> allow)
    {
        private ToolPermissions
        {
            deny = ImmutableList.copyOf(deny);
            allow = ImmutableList.copyOf(allow);
        }
    }
}
