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

import com.google.common.collect.ImmutableList;
import io.github.shiftinglabs.codej.cli.driver.AgentPermissionScope;
import io.github.shiftinglabs.codej.cli.driver.AgentSessionContext;
import io.github.shiftinglabs.codej.cli.driver.AgentUnavailableException;
import io.github.shiftinglabs.codej.cli.driver.SessionAccess;
import io.github.shiftinglabs.codej.cli.process.GitWorktreeWriteRoots;
import io.github.shiftinglabs.codej.cli.process.ProcessSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

/** Seatbelt profiles for the credentialed CLI and the workspace commands it requests. */
final class AntigravitySandbox
{
    private static final Path SANDBOX = Path.of("/usr/bin/sandbox-exec");
    private static final List<String> PROTECTED_GIT_FILES = ImmutableList.<String>builder().addAll(GitWorktreeWriteRoots.PROTECTED_METADATA).add("HEAD").build();
    private static final String PROTECTED_READS = """
            (deny file-read* file-read-data (regex #"/[._][aA][gG][eE][nN][tT][sS]?(/|$)" #"/[.]ssh(/|$)" #"/[.]config/gh(/|$)" #"/[.]git-credentials$" #"/[.]netrc$"))
            (deny mach-lookup (global-name "com.apple.securityd") (global-name "com.apple.securityd.xpc"))
            """;

    // The provider needs its own network connection and local session store. Only the writer gets checkout writes.
    private static final String PROVIDER_PROFILE = """
            (version 1)
            (allow default)
            (deny file-read-data)
            (allow file-read-data
                %s(subpath (param "PROFILE")) (literal (param "EXECUTABLE"))
                (literal "/") (subpath "/System/Library") (subpath "/System/Cryptexes") (subpath "/usr/lib") (subpath "/usr/share")
                (subpath "/usr/bin") (subpath "/bin") (subpath "/sbin") (subpath "/dev")
                (subpath "/private/etc") (subpath "/Library/Preferences") (subpath "/private/var/run"))
            (deny file-write*)
            (allow file-write* (subpath (param "PROFILE")) (literal "/dev/null"))
            %s
            (deny file-write-unlink (literal (param "PROFILE")) (literal (param "GEMINI")) (literal (param "CLI")))
            (deny file-write* (literal (param "SETTINGS")) (subpath (param "CONFIG")))
            (deny file-link)
            %s
            """;

    private static final String COMMAND_PROFILE = """
            (version 1)
            (allow default)
            (deny file-read-data)
            (allow file-read-data (literal "/") (subpath "/System/Library") (subpath "/System/Cryptexes")
                (subpath "/usr/lib") (subpath "/usr/share") (subpath "/usr/bin") (subpath "/bin") (subpath "/sbin")
                (subpath "/dev") (subpath "/private/etc") (subpath "/Library/Preferences")
                (subpath "/Library/Java/JavaVirtualMachines") (subpath "/Library/Developer/CommandLineTools")
                (subpath "/Applications/Xcode.app/Contents") (literal "/private/var/db/xcode_select_link")
                (subpath "/opt/homebrew/bin") (subpath "/opt/homebrew/Cellar") (subpath "/opt/homebrew/opt")
                (subpath "/usr/local/bin") (subpath "/usr/local/Cellar") (subpath "/usr/local/opt"))
            (deny file-write*)
            (allow file-write* (literal "/dev/null"))
            (deny signal (target others))
            """;

    private AntigravitySandbox() {}

    static List<String> probeCommand(String binary, String argument, Path home)
            throws IOException
    {
        return providerCommand(ImmutableList.of(binary, argument), home, home, SessionAccess.READ_ONLY, ImmutableList.of());
    }

    static List<String> sessionCommand(List<String> argv, Path home, Path worktree, AgentPermissionScope scope)
            throws IOException
    {
        checkDirectories(home, worktree);
        return providerCommand(argv, home, worktree, scope.access(), scope.sessionDeniedReads());
    }

    private static List<String> providerCommand(List<String> argv, Path home, Path worktree, SessionAccess access, List<String> deniedReads)
            throws IOException
    {
        if (!Files.isExecutable(SANDBOX)) {
            throw new AgentUnavailableException("Antigravity CLI requires macOS Seatbelt for checkout access");
        }
        Path profile = home.toAbsolutePath().normalize().toRealPath();
        Path workspace = worktree.toRealPath();
        Path executable = Path.of(argv.getFirst());
        if (!executable.isAbsolute()) {
            throw new AgentUnavailableException("Antigravity CLI requires a resolved executable path");
        }
        Path gemini = profile.resolve(".gemini");
        Path cli = gemini.resolve("antigravity-cli");
        String workspaceWrites = access == SessionAccess.FULL ? """
                (allow file-write* (subpath (param "WORKTREE")))
                (deny file-write* (literal (param "WORKTREE")) (subpath (param "GIT_DIR")) (regex #"/[.][gG][iI][tT](/|$)"))
                """ : "";
        String workspaceReads = access.hasCheckoutAccess() ? "(subpath (param \"WORKTREE\")) " : "";
        String profileRules = PROVIDER_PROFILE.formatted(workspaceReads, workspaceWrites, PROTECTED_READS) + denyReads(deniedReads);
        return ImmutableList.<String>builder()
                .add(SANDBOX.toString(), "-D", "PROFILE=" + profile, "-D", "WORKTREE=" + workspace,
                        "-D", "GIT_DIR=" + workspace.resolve(".git"), "-D", "GEMINI=" + gemini, "-D", "CLI=" + cli, "-D", "CONFIG=" + gemini.resolve("config"),
                        "-D", "SETTINGS=" + cli.resolve("settings.json"), "-D", "EXECUTABLE=" + executable.toRealPath(),
                        "-p", profileRules)
                .addAll(argv)
                .build();
    }

    static List<String> workspaceCommand(List<String> argv, ProcessSpec provider, AgentSessionContext context, Path scratch)
            throws IOException
    {
        var scope = context.scope();
        Path worktree = provider.workingDirectory();
        boolean localGit = scope.commits() && argv.size() > 1 && Path.of(argv.getFirst()).endsWith("git") &&
                (argv.get(1).equals("add") || argv.get(1).equals("commit"));
        Path home = Path.of(provider.environment().get("HOME"));
        Path runtimePath = canonicalPath(context.runtimeDirectory());
        StringBuilder rules = new StringBuilder(COMMAND_PROFILE);
        allowSelectedXcode(rules);
        directoryRules(rules, worktree);
        directoryRules(rules, scratch);
        for (Path root : scope.writableRoots()) {
            directoryRules(rules, writableRoot(root, home, runtimePath));
        }
        rules.append("(deny file-read* file-read-data file-write* (subpath ").append(quote(home)).append(") (subpath ").append(quote(runtimePath)).append("))\n")
                .append("(deny file-write* (regex #\"/[.][gG][iI][tT](/|$)\"))\n");
        if (localGit) {
            gitRules(rules, worktree);
        }
        if (!scope.network() || localGit) {
            rules.append("(deny network*)\n");
        }
        rules.append("(deny file-link)\n").append(PROTECTED_READS)
                .append(denyReads(scope.sessionDeniedReads()));
        return ImmutableList.<String>builder().add(SANDBOX.toString(), "-p", rules.toString(), "--").addAll(argv).build();
    }

    private static void allowSelectedXcode(StringBuilder rules)
    {
        try {
            Path developer = Path.of("/private/var/db/xcode_select_link").toRealPath();
            if (developer.toString().matches("/Applications/Xcode[^/]*\\.app/Contents/Developer")) {
                rules.append("(allow file-read-data (subpath ").append(quote(developer.getParent())).append("))\n");
            }
        }
        catch (IOException ignored) {
            // macOS can use its default tools without an explicit developer directory selection.
        }
    }

    static void validatePaths(AgentSessionContext context, Path providerHome)
            throws IOException
    {
        var scope = context.scope();
        if (!scope.writableRoots().isEmpty()) {
            Path home = canonicalPath(providerHome);
            Path runtime = canonicalPath(context.runtimeDirectory());
            for (Path root : scope.writableRoots()) {
                writableRoot(root, home, runtime);
            }
        }
        if (scope.commits()) {
            gitRoots(context.worktree());
        }
    }

    private static Path writableRoot(Path root, Path home, Path runtime)
            throws IOException
    {
        Path path = canonicalPath(root);
        if (overlap(path, home) || overlap(path, runtime)) {
            throw new AgentUnavailableException("Antigravity writable roots cannot overlap provider or session state");
        }
        return path;
    }

    private static void directoryRules(StringBuilder rules, Path directory)
    {
        String root = quote(directory);
        rules.append("(allow file-read-data file-write* (subpath ").append(root).append("))\n")
                .append("(deny file-write-unlink (literal ").append(root).append("))\n");
    }

    private static void gitRules(StringBuilder rules, Path worktree)
    {
        List<String> roots = gitRoots(worktree);
        Path privateGit = Path.of(roots.get(1));
        rules.append("(allow file-read-data (subpath ").append(quote(privateGit.getParent().getParent())).append("))\n")
                .append("(allow file-write* (subpath ").append(quote(privateGit)).append(") (subpath ")
                .append(quote(Path.of(roots.get(2)))).append(")");
        roots.subList(3, roots.size()).forEach(path -> rules.append(" (literal ").append(quote(Path.of(path))).append(")"));
        rules.append(")\n");
        for (String file : PROTECTED_GIT_FILES) {
            rules.append("(deny file-write* (subpath ").append(quote(privateGit.resolve(file))).append("))\n");
        }
        rules.append("(deny file-write-unlink (literal ").append(quote(privateGit)).append("))\n");
    }

    private static List<String> gitRoots(Path worktree)
    {
        try {
            List<String> roots = GitWorktreeWriteRoots.writableRoots(worktree);
            if (roots.size() > 3) {
                return roots;
            }
        }
        catch (IllegalStateException failure) {
            throw new AgentUnavailableException("Antigravity commits require a linked worktree on a named local branch", failure);
        }
        throw new AgentUnavailableException("Antigravity commits require a linked worktree on a named local branch");
    }

    static void checkDirectories(Path home, Path worktree)
            throws IOException
    {
        Path workspace = worktree.toRealPath();
        Path profile = canonicalPath(home);
        if (overlap(profile, workspace)) {
            throw new AgentUnavailableException("Antigravity CLI needs its private profile outside the checkout");
        }
    }

    private static boolean overlap(Path first, Path second)
    {
        return first.startsWith(second) || second.startsWith(first);
    }

    private static Path canonicalPath(Path path)
            throws IOException
    {
        Path absolute = path.toAbsolutePath().normalize();
        Path parent = absolute;
        while (true) {
            try {
                return parent.toRealPath().resolve(parent.relativize(absolute));
            }
            catch (NoSuchFileException e) {
                if (Files.isSymbolicLink(parent) || parent.getParent() == null) {
                    throw e;
                }
                parent = parent.getParent();
            }
        }
    }

    private static String denyReads(List<String> deniedReads)
            throws IOException
    {
        StringBuilder rules = new StringBuilder();
        for (String denied : deniedReads) {
            Path path = Path.of(denied);
            if (!path.isAbsolute()) {
                throw new AgentUnavailableException("Antigravity denyRead requires an absolute path");
            }
            Path target = canonicalPath(path);
            rules.append("(deny file-read* file-read-data file-write* (subpath ").append(quote(target)).append("))\n");
            // A writable ancestor could otherwise be renamed, moving a denied file out of the rule.
            for (Path parent = target.getParent(); parent != null; parent = parent.getParent()) {
                rules.append("(deny file-write-unlink (literal ").append(quote(parent)).append("))\n");
            }
        }
        return rules.toString();
    }

    private static String quote(Path path)
    {
        String value = path.toString();
        if (value.chars().anyMatch(character -> character < 32 || character == 127)) {
            throw new AgentUnavailableException("Control characters are unsupported in Antigravity sandbox paths");
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
