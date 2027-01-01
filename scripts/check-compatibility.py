#!/usr/bin/env python3
"""Compare a published-style candidate jar with the 0.164.0-1 compatibility boundary."""

import argparse
import difflib
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile


PREFIX = "io/github/shiftinglabs/codej/"
CHECKSUMS = PREFIX + "sdk/impl/codex-checksums.properties"
BASE_VERSION = "0.164.0-1"
BASE_CODEX_VERSION = "0.164.0"
# Only reviewed runtime pins may change the version constant and download resource. A release that records more platforms
# of the same Codex adds its digest.
CODEX_CHECKSUMS = {
    "0.164.0": {"3efc76605c40eb62fc34a805658319fba9448d85862fb08616bb0b1d2bc8cdc7"},
    "0.169.0": {"0203a6692384a97dded1cc1267553c42c3d15ad040e4df0d7d7f5362d15182ce"},
    "0.174.0": {"0d9b4bfacd90888016c9a4431e9c20048952bef6d2b03f65f6b5a241237715b4",
                "ffa70c060b600b316ab8780abb2ee0331844276958f7d9478a495570bcb29090"},
    "0.179.0": {"940e4b7a326fde746d77203e65c731e5ee31df5fb8b46f9a9d1de77119e725b6"},
    "0.180.0": {"e662a4e317d595644556f0c4358688b70465b3f4e9dd2a685c64360f6420c00e"},
}


def run(command):
    result = subprocess.run(command, capture_output=True, text=True, timeout=120)
    if result.returncode:
        raise RuntimeError(f"Command failed: {command}\n{result.stdout}{result.stderr}")
    return result.stdout


def jdk_tool(name):
    home = os.environ.get("JAVA_HOME")
    executable = str(Path(home) / "bin" / name) if home else shutil.which(name)
    if not executable or not Path(executable).is_file():
        raise RuntimeError(f"JDK tool not found: {name}; set JAVA_HOME to JDK 25 or newer")
    return executable


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def compare(output, name, before, after):
    (output / f"{name}-baseline.txt").write_text(before)
    (output / f"{name}-candidate.txt").write_text(after)
    delta = "".join(difflib.unified_diff(
        before.splitlines(True), after.splitlines(True),
        fromfile="published-" + BASE_VERSION, tofile="candidate"))
    (output / f"{name}.diff").write_text(delta)
    if delta:
        raise RuntimeError(f"Compatibility mismatch: {output / (name + '.diff')}")


TURN_FAILURE_KIND = "io.github.shiftinglabs.codej.cli.driver.AgentTurnFailureKind"
# 0.169.0-3 reports a subagent stopped by its parent or the user as stopped, not failed.
CODEJ = "io.github.shiftinglabs.codej"
SESSION_OPTIONS_RECORD = 'io.github.shiftinglabs.codej.SessionOptions' + " record [" + ", ".join((
    'java.nio.file.Path workingDirectory',
    'io.github.shiftinglabs.codej.Access access',
    'boolean network',
    'java.util.Optional model',
    'java.util.Optional effort',
    'java.util.Optional instructions',
    'java.util.List tools',
    'io.github.shiftinglabs.codej.ApprovalHandler approvals',
    'java.time.Duration approvalTimeout',
    'java.util.Optional questions',
    'java.util.List writableRoots',
    'java.util.List deniedCommands',
    'java.util.List deniedReads',
    'boolean webSearch',
    'boolean commits',
    'io.github.shiftinglabs.codej.SessionOptions$Subagents subagents',
    'boolean approveEveryCommand',
    'boolean approveEveryEdit',
    'boolean fixedSandbox',
)) + "]"
SESSION_CONTEXT_RECORD = 'io.github.shiftinglabs.codej.cli.driver.AgentSessionContext' + " record [" + ", ".join((
    'java.lang.String taskId',
    'java.nio.file.Path worktree',
    'java.nio.file.Path runtimeDirectory',
    'java.nio.file.Path providerDirectory',
    'io.github.shiftinglabs.codej.cli.driver.AgentPermissionScope scope',
    'java.util.Optional sessionReference',
    'io.github.shiftinglabs.codej.cli.driver.AgentApprovalHandler approvals',
    'java.util.Optional model',
    'java.util.Optional effort',
    'java.lang.String managedInstructions',
    'java.util.List sessionTools',
    'boolean asksUser',
)) + "]"
ACTIVITY = "io.github.shiftinglabs.codej.AgentEvent$Activity"
ACTIVITY_STATE = "io.github.shiftinglabs.codej.cli.driver.ProviderAgentEvent$ActivityState"
LIFECYCLE_PHASE = "io.github.shiftinglabs.codej.cli.driver.ProviderAgentEvent$LifecyclePhase"

# Explicit additive members only: exact added text, or an exact (candidate, published) pair for a changed line.
# Keep every published descriptor, generic declaration, modifier, runtime constant and enum constant order exact.
ADDITIVE_API_MEMBERS = {
    "public-api": (
        "  public static <A> io.github.shiftinglabs.codej.Tool withParameters(java.lang.String, java.lang.String, "
        "io.github.shiftinglabs.codej.tool.ToolParameters<A>, io.github.shiftinglabs.codej.Tool$Handler<A>);\n"
        "    descriptor: (Ljava/lang/String;Ljava/lang/String;Lio/github/shiftinglabs/codej/tool/ToolParameters;"
        "Lio/github/shiftinglabs/codej/Tool$Handler;)Lio/github/shiftinglabs/codej/Tool;\n\n",
        "  public io.github.shiftinglabs.codej.Codex$Builder apiKey();\n"
        "    descriptor: ()Lio/github/shiftinglabs/codej/Codex$Builder;\n\n",
        "  public io.github.shiftinglabs.codej.Codex$Builder deepSeek();\n"
        "    descriptor: ()Lio/github/shiftinglabs/codej/Codex$Builder;\n\n",
        f"  public static final {ACTIVITY} STOPPED;\n"
        f"    descriptor: L{ACTIVITY.replace('.', '/')};\n",
        # 0.174.0-2 lets every session declare MCP servers and each agent report and change its sign-in to them.
        f"  public default java.util.List<{CODEJ}.McpServerStatus> mcpStatus(java.util.List<{CODEJ}.McpServer>);\n"
        "    descriptor: (Ljava/util/List;)Ljava/util/List;\n\n",
        f"  public default {CODEJ}.McpSignIn mcpSignIn({CODEJ}.McpServer);\n"
        "    descriptor: (Lio/github/shiftinglabs/codej/McpServer;)Lio/github/shiftinglabs/codej/McpSignIn;\n\n",
        f"  public default void mcpSignOut({CODEJ}.McpServer);\n"
        "    descriptor: (Lio/github/shiftinglabs/codej/McpServer;)V\n\n",
        # 0.179.0-4 deletes one saved conversation on request.
        f"  public default void deleteSession({CODEJ}.SessionRef);\n"
        "    descriptor: (Lio/github/shiftinglabs/codej/SessionRef;)V\n\n",
        f"  public {CODEJ}.SessionOptions(java.nio.file.Path, {CODEJ}.Access, boolean, java.util.Optional<java.lang.String>, "
        "java.util.Optional<java.lang.String>, java.util.Optional<java.lang.String>, "
        f"java.util.List<{CODEJ}.Tool>, {CODEJ}.ApprovalHandler, java.time.Duration, java.util.Optional<{CODEJ}.QuestionHandler>, "
        "java.util.List<java.nio.file.Path>, java.util.List<java.lang.String>, java.util.List<java.nio.file.Path>, boolean, boolean, "
        f"{CODEJ}.SessionOptions$Subagents, boolean, boolean, boolean, java.util.List<{CODEJ}.McpServer>);\n"
        "    descriptor: (Ljava/nio/file/Path;Lio/github/shiftinglabs/codej/Access;ZLjava/util/Optional;Ljava/util/Optional;Ljava/util/Optional;"
        "Ljava/util/List;Lio/github/shiftinglabs/codej/ApprovalHandler;Ljava/time/Duration;Ljava/util/Optional;Ljava/util/List;Ljava/util/List;"
        "Ljava/util/List;ZZLio/github/shiftinglabs/codej/SessionOptions$Subagents;ZZZLjava/util/List;)V\n\n",
        f"\n  public java.util.List<{CODEJ}.McpServer> mcpServers();\n"
        "    descriptor: ()Ljava/util/List;\n",
        f"  public {CODEJ}.SessionOptions$Builder mcpServer({CODEJ}.McpServer);\n"
        "    descriptor: (Lio/github/shiftinglabs/codej/McpServer;)Lio/github/shiftinglabs/codej/SessionOptions$Builder;\n\n",
        # 0.174.0-6 lets a session name the tools of connected apps its agent may call.
        f"  public {CODEJ}.SessionOptions(java.nio.file.Path, {CODEJ}.Access, boolean, java.util.Optional<java.lang.String>, "
        "java.util.Optional<java.lang.String>, java.util.Optional<java.lang.String>, "
        f"java.util.List<{CODEJ}.Tool>, {CODEJ}.ApprovalHandler, java.time.Duration, java.util.Optional<{CODEJ}.QuestionHandler>, "
        "java.util.List<java.nio.file.Path>, java.util.List<java.lang.String>, java.util.List<java.nio.file.Path>, boolean, boolean, "
        f"{CODEJ}.SessionOptions$Subagents, boolean, boolean, boolean, java.util.List<{CODEJ}.McpServer>, "
        "java.util.Map<java.lang.String, java.util.List<java.lang.String>>);\n"
        "    descriptor: (Ljava/nio/file/Path;Lio/github/shiftinglabs/codej/Access;ZLjava/util/Optional;Ljava/util/Optional;Ljava/util/Optional;"
        "Ljava/util/List;Lio/github/shiftinglabs/codej/ApprovalHandler;Ljava/time/Duration;Ljava/util/Optional;Ljava/util/List;Ljava/util/List;"
        "Ljava/util/List;ZZLio/github/shiftinglabs/codej/SessionOptions$Subagents;ZZZLjava/util/List;Ljava/util/Map;)V\n\n",
        "\n  public java.util.Map<java.lang.String, java.util.List<java.lang.String>> appTools();\n"
        "    descriptor: ()Ljava/util/Map;\n",
        f"  public {CODEJ}.SessionOptions$Builder appTools(java.lang.String, java.util.List<java.lang.String>);\n"
        "    descriptor: (Ljava/lang/String;Ljava/util/List;)Lio/github/shiftinglabs/codej/SessionOptions$Builder;\n\n",
    ),
    "legacy-driver-spi": (
        # 0.179.0-4: drivers may delete one saved session.
        f"\n  public default void deleteSession({CODEJ}.cli.driver.AgentSessionRef);\n"
        "    descriptor: (Lio/github/shiftinglabs/codej/cli/driver/AgentSessionRef;)V\n",
        # 0.174.0-2: drivers may report MCP status and sign-ins, and a session context carries its MCP servers.
        f"\n  public default java.util.List<{CODEJ}.McpServerStatus> mcpStatus(java.util.List<{CODEJ}.McpServer>);\n"
        "    descriptor: (Ljava/util/List;)Ljava/util/List;\n\n"
        f"  public default {CODEJ}.McpSignIn mcpSignIn({CODEJ}.McpServer);\n"
        "    descriptor: (Lio/github/shiftinglabs/codej/McpServer;)Lio/github/shiftinglabs/codej/McpSignIn;\n\n"
        f"  public default void mcpSignOut({CODEJ}.McpServer);\n"
        "    descriptor: (Lio/github/shiftinglabs/codej/McpServer;)V\n",
        f"  public {CODEJ}.cli.driver.AgentSessionContext(java.lang.String, java.nio.file.Path, java.nio.file.Path, "
        f"java.nio.file.Path, {CODEJ}.cli.driver.AgentPermissionScope, java.util.Optional<{CODEJ}.cli.driver.AgentSessionRef>, "
        f"{CODEJ}.cli.driver.AgentApprovalHandler, java.util.Optional<java.lang.String>, java.util.Optional<java.lang.String>, "
        f"java.lang.String, java.util.List<{CODEJ}.Tool>, boolean, java.util.List<{CODEJ}.McpServer>);\n"
        "    descriptor: (Ljava/lang/String;Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;"
        "Lio/github/shiftinglabs/codej/cli/driver/AgentPermissionScope;Ljava/util/Optional;"
        "Lio/github/shiftinglabs/codej/cli/driver/AgentApprovalHandler;Ljava/util/Optional;Ljava/util/Optional;Ljava/lang/String;"
        "Ljava/util/List;ZLjava/util/List;)V\n\n",
        f"\n  public java.util.List<{CODEJ}.McpServer> mcpServers();\n"
        "    descriptor: ()Ljava/util/List;\n",
        # 0.174.0-6: a session context carries the app tools its agent may call.
        f"  public {CODEJ}.cli.driver.AgentSessionContext(java.lang.String, java.nio.file.Path, java.nio.file.Path, "
        f"java.nio.file.Path, {CODEJ}.cli.driver.AgentPermissionScope, java.util.Optional<{CODEJ}.cli.driver.AgentSessionRef>, "
        f"{CODEJ}.cli.driver.AgentApprovalHandler, java.util.Optional<java.lang.String>, java.util.Optional<java.lang.String>, "
        f"java.lang.String, java.util.List<{CODEJ}.Tool>, boolean, java.util.List<{CODEJ}.McpServer>, "
        "java.util.Map<java.lang.String, java.util.List<java.lang.String>>);\n"
        "    descriptor: (Ljava/lang/String;Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;"
        "Lio/github/shiftinglabs/codej/cli/driver/AgentPermissionScope;Ljava/util/Optional;"
        "Lio/github/shiftinglabs/codej/cli/driver/AgentApprovalHandler;Ljava/util/Optional;Ljava/util/Optional;Ljava/lang/String;"
        "Ljava/util/List;ZLjava/util/List;Ljava/util/Map;)V\n\n",
        "\n  public java.util.Map<java.lang.String, java.util.List<java.lang.String>> appTools();\n"
        "    descriptor: ()Ljava/util/Map;\n",
        # 0.174.0-6: whether SessionAccess permits reading the checkout.
        "  public boolean hasCheckoutAccess();\n"
        "    descriptor: ()Z\n\n",
        f"  public static final {TURN_FAILURE_KIND} DELIVERY_UNCERTAIN;\n"
        f"    descriptor: L{TURN_FAILURE_KIND.replace('.', '/')};\n",
        f"  public static final {ACTIVITY_STATE} STOPPED;\n"
        f"    descriptor: L{ACTIVITY_STATE.replace('.', '/')};\n",
        f"  public static final {LIFECYCLE_PHASE} AGENT_STOPPED;\n"
        f"    descriptor: L{LIFECYCLE_PHASE.replace('.', '/')};\n",
    ),
    "records-enums-runtime-constants": (
        # 0.174.0-2 adds one component, mcpServers, at the end of both records, and 0.174.0-6 adds appTools after it.
        (SESSION_OPTIONS_RECORD[:-1] + ', java.util.List mcpServers, java.util.Map appTools' + "]\n", SESSION_OPTIONS_RECORD + "\n"),
        (SESSION_CONTEXT_RECORD[:-1] + ', java.util.List mcpServers, java.util.Map appTools' + "]\n", SESSION_CONTEXT_RECORD + "\n"),
        f"{TURN_FAILURE_KIND}.DELIVERY_UNCERTAIN=DELIVERY_UNCERTAIN\n",
        (f"{TURN_FAILURE_KIND} enum [AUTHENTICATION_REQUIRED, DELIVERY_UNCERTAIN]\n",
         f"{TURN_FAILURE_KIND} enum [AUTHENTICATION_REQUIRED]\n"),
        f"{ACTIVITY}.STOPPED=STOPPED\n",
        (f"{ACTIVITY} enum [STARTED, PROGRESS, COMPLETED, FAILED, STOPPED]\n",
         f"{ACTIVITY} enum [STARTED, PROGRESS, COMPLETED, FAILED]\n"),
        f"{ACTIVITY_STATE}.STOPPED=STOPPED\n",
        (f"{ACTIVITY_STATE} enum [STARTED, PROGRESS, COMPLETED, FAILED, STOPPED]\n",
         f"{ACTIVITY_STATE} enum [STARTED, PROGRESS, COMPLETED, FAILED]\n"),
        f"{LIFECYCLE_PHASE}.AGENT_STOPPED=AGENT_STOPPED\n",
        (f"{LIFECYCLE_PHASE} enum [SESSION_OPENED, TURN_STARTED, TURN_COMPLETED, RETRYING, RATE_LIMITED, INTERRUPTED, "
         "AGENT_STARTED, AGENT_COMPLETED, AGENT_FAILED, AGENT_STOPPED, BACKFILL_STARTED, BACKFILL_COMPLETED]\n",
         f"{LIFECYCLE_PHASE} enum [SESSION_OPENED, TURN_STARTED, TURN_COMPLETED, RETRYING, RATE_LIMITED, INTERRUPTED, "
         "AGENT_STARTED, AGENT_COMPLETED, AGENT_FAILED, BACKFILL_STARTED, BACKFILL_COMPLETED]\n"),
    ),
}


def published_surface(group, text):
    for member in ADDITIVE_API_MEMBERS.get(group, ()):
        member, published = member if isinstance(member, tuple) else (member, "")
        if text.count(member) > 1:
            raise RuntimeError("Duplicate allowed additive member")
        text = text.replace(member, published)
    return text


def codex_version(jar):
    declaration = run([jdk_tool("javap"), "-constants", "-classpath", str(jar), "io.github.shiftinglabs.codej.Codex"])
    version = re.search(r'^  public static final java\.lang\.String VERSION = "([^"]+)";$', declaration, re.MULTILINE)
    if not version or version.group(1) not in CODEX_CHECKSUMS:
        raise RuntimeError("Unreviewed Codex version constant")
    return version.group(1)


def check_codex_checksums(data, version):
    digest = hashlib.sha256(data).hexdigest()
    if digest not in CODEX_CHECKSUMS.get(version, set()):
        raise RuntimeError(f"Codex {version} checksum resource does not match the reviewed pin")
    return digest


def normalize_codex_version(group, text, version):
    if version not in CODEX_CHECKSUMS:
        raise RuntimeError("Unreviewed Codex version constant")
    if group == "public-api":
        prefix = "public final class io.github.shiftinglabs.codej.Codex {\n  public static final java.lang.String VERSION = "
        before, after = prefix + f'"{version}";', prefix + f'"{BASE_CODEX_VERSION}";'
    elif group == "records-enums-runtime-constants":
        prefix = "io.github.shiftinglabs.codej.Codex.VERSION="
        before, after = prefix + version + "\n", prefix + BASE_CODEX_VERSION + "\n"
    else:
        return text
    if text.count(before) != 1:
        raise RuntimeError("Codex version declaration changed or missing")
    return text.replace(before, after)


def check_shading(names):
    for sentinel in ("internal/google/common/base/Preconditions.class",):
        if PREFIX + sentinel not in names:
            raise RuntimeError(f"Missing relocated dependency class: {PREFIX + sentinel}")
    unrelocated = sorted(n for n in names if n.endswith(".class") and not n.startswith(PREFIX))
    if unrelocated:
        raise RuntimeError(f"Unrelocated dependency classes in candidate: {unrelocated[:5]}")
    # Jackson and the Anthropic SDK are dependencies the published POM names; only Guava is carried inside.
    bundled = sorted(n for n in names if n.startswith(PREFIX + "internal/") and n.endswith(".class")
                     and not n.startswith(PREFIX + "internal/google/"))
    if bundled:
        raise RuntimeError(f"Bundled dependency classes other than Guava in candidate: {bundled[:5]}")


# The jars every user gets from the published POM; the rest of the runtime classpath is Anthropic's optional SDK.
REQUIRED_JARS = ("jackson-annotations-", "jackson-core-", "jackson-databind-", "jackson-datatype-jdk8-")


def dependency_classpaths(candidate, listing):
    jars = [Path(p) for p in listing.read_text().strip().split(os.pathsep) if p]
    required = [jar for jar in jars if jar.name.startswith(REQUIRED_JARS)]
    if sorted(jar.name.rsplit("-", 1)[0] + "-" for jar in required) != sorted(REQUIRED_JARS):
        raise RuntimeError(f"{listing} does not list exactly one of each required Jackson jar")
    if not any(jar.name.startswith("anthropic-java-core-") for jar in jars):
        raise RuntimeError(f"{listing} does not list Anthropic's Java SDK")
    return (os.pathsep.join(map(str, [candidate, *required])), os.pathsep.join(map(str, [candidate, *jars])))


def verify(args, report):
    baseline, candidate, output = args.baseline.resolve(), args.candidate.resolve(), args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    report.update(baseline=str(baseline), candidate=str(candidate),
                  baseline_sha256=sha256(baseline), candidate_sha256=sha256(candidate))
    listing = (args.dependencies or candidate.parent / "runtime-classpath.txt").resolve()
    required_classpath, full_classpath = dependency_classpaths(candidate, listing)
    with zipfile.ZipFile(baseline) as old, zipfile.ZipFile(candidate) as new:
        check_shading(new.namelist())
        report["passed"].append("relocated Guava sentinel; no other bundled dependency; all classes under the SDK package")
        names = old.namelist()
        groups = {
            "public-api": sorted(n[:-6].replace("/", ".") for n in names
                                 if n.startswith(PREFIX) and "/" not in n[len(PREFIX):] and n.endswith(".class")),
            "legacy-driver-spi": sorted(n[:-6].replace("/", ".") for n in names
                                        if n.startswith(PREFIX + "cli/driver/") and n.endswith(".class")),
            "builder-tool-server": ["io.github.shiftinglabs.codej.cli.mcp.ToolServer"],
        }
        if not all(groups.values()):
            raise RuntimeError("Baseline is missing the expected compatibility surface")
        old_codex, new_codex = codex_version(baseline), codex_version(candidate)
        if old_codex != BASE_CODEX_VERSION:
            raise RuntimeError("Baseline has an unexpected Codex version")
        # Bytequay reads this exact path directly from the shaded artifact.
        report["baseline_codex_checksums_sha256"] = check_codex_checksums(old.read(CHECKSUMS), old_codex)
        report["candidate_codex_checksums_sha256"] = check_codex_checksums(new.read(CHECKSUMS), new_codex)
        report["candidate_codex_version"] = new_codex
        report["passed"].append("exact reviewed Codex version/checksum resource bytes/path")
        manifest = new.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "")
        version = re.search(r"^Implementation-Version: (.+)$", manifest, re.MULTILINE)
        if not version:
            raise RuntimeError("Candidate has no Implementation-Version")
        report["candidate_version"] = version.group(1).strip()
        if not re.search(r"^Implementation-Version: " + re.escape(BASE_VERSION) + r"\s*$",
                         old.read("META-INF/MANIFEST.MF").decode(), re.MULTILINE):
            raise RuntimeError("Baseline is not the published 0.164.0-1 version")
        for group, classes in groups.items():
            options = [jdk_tool("javap"), "-protected", "-s", "-constants"]
            before = run(options + ["-classpath", str(baseline), *classes])
            after = run(options + ["-classpath", str(candidate), *classes])
            (output / f"{group}-candidate-full.txt").write_text(after)
            compare(output, group, before, normalize_codex_version(group, published_surface(group, after), new_codex))
            report["passed"].append(f"{group}: {len(classes)} class signatures/constructors/constants")

    fixture = Path(__file__).parent / "compatibility" / "LegacyConsumer.java"
    with tempfile.TemporaryDirectory(prefix="codej-old-consumer-") as folder:
        classes = Path(folder) / "classes"
        classes.mkdir()
        # Compile ONCE with only the published artifact. Never compile against the candidate.
        run([jdk_tool("javac"), "--release", "25", "-cp", str(baseline), "-d", str(classes), str(fixture)])
        bytecode = {str(p.relative_to(classes)): sha256(p) for p in classes.rglob("*.class")}

        def consumer(classpath, *arguments):
            return run([jdk_tool("java"), "-cp", os.pathsep.join((str(classes), classpath)),
                        "LegacyConsumer", *arguments])

        inventory = sorted({name for group in groups.values() for name in group})
        runtime_group = "records-enums-runtime-constants"
        runtime_surface = consumer(required_classpath, "surface", *inventory)
        (output / f"{runtime_group}-candidate-full.txt").write_text(runtime_surface)
        compare(output, runtime_group, consumer(str(baseline), "surface", *inventory),
                normalize_codex_version(runtime_group, published_surface(runtime_group, runtime_surface), new_codex))
        report["passed"].append("record components, enum order, sealed status/permitted subclasses, runtime constants")
        for label, classpath in (("baseline", str(baseline)), ("candidate", required_classpath)):
            state = Path(folder) / label
            state.mkdir()
            result = consumer(classpath, "smoke", str(state),
                              BASE_VERSION if label == "baseline" else report["candidate_version"])
            (output / f"old-consumer-{label}.txt").write_text(result)
            report["passed"].append(f"unchanged baseline-compiled consumer/legacy connector on {label}; JDK, jar and its required dependencies")
        if bytecode != {str(p.relative_to(classes)): sha256(p) for p in classes.rglob("*.class")}:
            raise RuntimeError("Old consumer bytecode changed during execution")
        report["old_consumer_class_sha256"] = bytecode

        # ClaudeApi runs on the Anthropic SDK the published POM names as optional; without it, building says what to add.
        with zipfile.ZipFile(candidate) as artifact:
            has_claude_api = PREFIX + "ClaudeApi.class" in artifact.namelist()
        if has_claude_api:
            direct_fixture = Path(__file__).parent / "compatibility" / "ClaudeApiConsumer.java"
            run([jdk_tool("javac"), "--release", "25", "-cp", full_classpath, "-d", str(classes), str(direct_fixture)])
            result = run([jdk_tool("java"), "-cp", os.pathsep.join((str(classes), full_classpath)),
                          "ClaudeApiConsumer", str(Path(folder) / "claude-api")])
            (output / "claude-api-consumer.txt").write_text(result)
            report["passed"].append("ClaudeApi fake HTTP: Anthropic SDK, signed tool replay, durable resume and key rotation; JDK, jar and its dependencies")
            if sys.platform == "darwin":
                result = run([jdk_tool("java"), "-cp", os.pathsep.join((str(classes), full_classpath)),
                              "ClaudeApiConsumer", str(Path(folder) / "coding-api"), "coding"])
                (output / "coding-api-consumer.txt").write_text(result)
                report["passed"].append("Coding tools: record binding, file reads, native sandbox lifecycle and resume; JDK, jar and its dependencies")
            missing_fixture = Path(__file__).parent / "compatibility" / "MissingAnthropicSdkConsumer.java"
            run([jdk_tool("javac"), "--release", "25", "-cp", required_classpath, "-d", str(classes), str(missing_fixture)])
            result = run([jdk_tool("java"), "-cp", os.pathsep.join((str(classes), required_classpath)),
                          "MissingAnthropicSdkConsumer", str(Path(folder) / "missing-sdk")])
            (output / "missing-anthropic-sdk-consumer.txt").write_text(result)
            report["passed"].append("ClaudeApi without the optional Anthropic SDK names the dependency to add; JDK, jar and Jackson")

        with zipfile.ZipFile(candidate) as artifact:
            has_deepseek_api = PREFIX + "DeepSeekApi.class" in artifact.namelist()
        if has_deepseek_api:
            direct_fixture = Path(__file__).parent / "compatibility" / "DeepSeekApiConsumer.java"
            run([jdk_tool("javac"), "--release", "25", "-cp", required_classpath, "-d", str(classes), str(direct_fixture)])
            result = run([jdk_tool("java"), "-cp", os.pathsep.join((str(classes), required_classpath)),
                          "DeepSeekApiConsumer", str(Path(folder) / "deepseek-api")])
            (output / "deepseek-api-consumer.txt").write_text(result)
            report["passed"].append("DeepSeekApi fake HTTP: private reasoning, host tools, durable resume and key rotation; JDK, jar and Jackson, no Anthropic SDK")

        with zipfile.ZipFile(candidate) as artifact:
            has_tool_spi = PREFIX + "tool/ToolParameters.class" in artifact.namelist()
        if has_tool_spi:
            tool_fixture = Path(__file__).parent / "compatibility" / "ToolSpiConsumer.java"
            run([jdk_tool("javac"), "--release", "25", "-cp", required_classpath, "-d", str(classes), str(tool_fixture)])
            result = run([jdk_tool("java"), "-cp", os.pathsep.join((str(classes), required_classpath)), "ToolSpiConsumer"])
            (output / "tool-spi-consumer.txt").write_text(result)
            report["passed"].append("Tool SPI: interface-valued parameters, provider installation, typed results and verified shutdown; JDK, jar and Jackson")

        with zipfile.ZipFile(candidate) as artifact:
            has_compaction = PREFIX + "cli/spi/context/ContextCompactor.class" in artifact.namelist()
        if has_compaction:
            context_fixture = Path(__file__).parent / "compatibility" / "ContextCompactionConsumer.java"
            run([jdk_tool("javac"), "--release", "25", "-cp", full_classpath, "-d", str(classes), str(context_fixture)])
            result = run([jdk_tool("java"), "-cp", os.pathsep.join((str(classes), full_classpath)),
                          "ContextCompactionConsumer", str(Path(folder) / "context-api")])
            (output / "context-compaction-consumer.txt").write_text(result)
            report["passed"].append("Context compaction: local Claude/DeepSeek replay rewrite, full audit history and durable resume; JDK, jar and its dependencies")

        with zipfile.ZipFile(candidate) as artifact:
            has_summary = PREFIX + "cli/spi/context/ContextSummarizationPolicy.class" in artifact.namelist()
        if has_summary:
            summary_fixture = Path(__file__).parent / "compatibility" / "ContextSummarizationConsumer.java"
            classpath = os.pathsep.join((str(classes), full_classpath))
            run([jdk_tool("javac"), "--release", "25", "-cp", classpath, "-d", str(classes), str(summary_fixture)])
            result = run([jdk_tool("java"), "-cp", classpath, "ContextSummarizationConsumer", str(Path(folder) / "summary-api")])
            (output / "context-summarization-consumer.txt").write_text(result)
            report["passed"].append("LLM summarization: budgeted Claude/DeepSeek summary calls and durable replay; JDK, jar and its dependencies")

        with zipfile.ZipFile(candidate) as artifact:
            has_incremental = PREFIX + "cli/spi/model/ModelCompactionMemory.class" in artifact.namelist()
        if has_incremental:
            fixture = Path(__file__).parent / "compatibility" / "IncrementalSummaryConsumer.java"
            classpath = os.pathsep.join((str(classes), full_classpath))
            run([jdk_tool("javac"), "--release", "25", "-cp", classpath, "-d", str(classes), str(fixture)])
            result = run([jdk_tool("java"), "-cp", classpath, "IncrementalSummaryConsumer", str(Path(folder) / "incremental-api")])
            (output / "incremental-summary-consumer.txt").write_text(result)
            report["passed"].append("Incremental summaries: bounded Claude/DeepSeek chunks and durable memory; JDK, jar and its dependencies")

        with zipfile.ZipFile(candidate) as artifact:
            has_retention = PREFIX + "cli/spi/retention/AuditRetentionPolicy.class" in artifact.namelist()
        if has_retention:
            fixture = Path(__file__).parent / "compatibility" / "AuditRetentionConsumer.java"
            classpath = os.pathsep.join((str(classes), full_classpath))
            run([jdk_tool("javac"), "--release", "25", "-cp", classpath, "-d", str(classes), str(fixture)])
            fixture_root = Path(folder) / "retention-api"
            result = run([jdk_tool("java"), "-cp", classpath, "AuditRetentionConsumer", str(fixture_root)])
            (output / "audit-retention-consumer.txt").write_text(result)
            (output / "retained-checkpoint.json").write_bytes((fixture_root / "claude-retained-checkpoint.json").read_bytes())
            report["passed"].append("Audit retention: Claude/DeepSeek pruned format-3 history and durable resume; JDK, jar and its dependencies")

        with zipfile.ZipFile(candidate) as artifact:
            has_context_budget = PREFIX + "cli/spi/context/ContextBudget.class" in artifact.namelist()
        if has_context_budget:
            fixture = Path(__file__).parent / "compatibility" / "ContextBudgetConsumer.java"
            classpath = os.pathsep.join((str(classes), full_classpath))
            run([jdk_tool("javac"), "--release", "25", "-cp", classpath, "-d", str(classes), str(fixture)])
            result = run([jdk_tool("java"), "-cp", classpath, "ContextBudgetConsumer", str(Path(folder) / "context-budget-api")])
            (output / "context-budget-consumer.txt").write_text(result)
            report["passed"].append("Context budgets: provider sizing, output caps, pressured compaction and resume; JDK, jar and its dependencies")


        with zipfile.ZipFile(candidate) as artifact:
            has_command_tools = PREFIX + "cli/api/tools/CommandToolProvider.class" in artifact.namelist()
        if has_command_tools:
            fixture = Path(__file__).parent / "compatibility" / "CommandToolsConsumer.java"
            classpath = os.pathsep.join((str(classes), full_classpath))
            run([jdk_tool("javac"), "--release", "25", "-cp", classpath, "-d", str(classes), str(fixture)])
            result = run([jdk_tool("java"), "-cp", classpath, "CommandToolsConsumer", str(Path(folder) / "command-tools-api")])
            (output / "command-tools-consumer.txt").write_text(result)
            report["passed"].append("Command tools: Java host backend, shared admission, typed output and both API facades; JDK, jar and its dependencies")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, default=Path.home() / ".m2/repository/io/github/shifting-labs/shifting-codej/0.164.0-1/shifting-codej-0.164.0-1.jar")
    parser.add_argument("--candidate", type=Path, required=True, help="Fresh jar built with -Ppublish, not reactor classes")
    parser.add_argument("--output", type=Path, required=True, help="Evidence directory outside the source checkout")
    parser.add_argument("--dependencies", type=Path,
                        help="The runtime-classpath.txt the publish build writes; defaults to the one next to the candidate")
    args = parser.parse_args()
    report = {"passed": [], "limitations": [
        "A fixture proves only the behaviors it exercises, not all downstream behavior.",
        "Rerun on the final coordinator-integrated shaded jar and run affected unmodified Bytequay tests.",
        "No live inference, Codex download, credentials, database, or default-home behavior is exercised.",
    ]}
    try:
        verify(args, report)
        report["success"] = True
    except (OSError, RuntimeError, KeyError, zipfile.BadZipFile, subprocess.TimeoutExpired) as failure:
        report.update(success=False, failure=str(failure))
    args.output.mkdir(parents=True, exist_ok=True)
    (args.output / "summary.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))
    return 0 if report["success"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
