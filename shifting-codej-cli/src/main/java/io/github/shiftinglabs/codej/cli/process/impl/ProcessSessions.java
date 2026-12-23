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
package io.github.shiftinglabs.codej.cli.process.impl;

import com.google.common.collect.ImmutableList;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongFunction;

/** Reads session membership even after a child changes process group and is reparented, and who started a process. */
final class ProcessSessions
{
    private static final Optional<MethodHandle> GET_SESSION = function(
            "getsid",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
            Linker.Option.captureCallState("errno"));
    // macOS only. ProcessHandle copies the full record of every process, twice, to answer the same questions.
    private static final Optional<MethodHandle> LIST_PIDS = function(
            "proc_listallpids",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
    private static final Optional<MethodHandle> PROCESS_INFO = function(
            "proc_pidinfo",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
    /** {@code PROC_PIDUNIQIDENTIFIERINFO}, which is readable for the processes of every user. */
    private static final int UNIQUE_IDS = 17;
    private static final int UNIQUE_IDS_BYTES = 56;
    private static final long UNIQUE_ID_OFFSET = 16;
    private static final long PARENT_UNIQUE_ID_OFFSET = 24;
    private static final long VERSION_OFFSET = 32;
    private static final long PARENT_VERSION_OFFSET = 36;
    private static final Optional<MethodHandle> SYSCTL = function(
            "sysctl",
            FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    /** {@code CTL_KERN} and {@code KERN_PROCARGS2}. */
    private static final int KERNEL = 1;
    private static final int ARGUMENTS = 49;
    /** {@code PROC_PIDCOALITIONINFO}. */
    private static final int COALITIONS = 20;
    private static final int COALITIONS_BYTES = 40;
    /** macOS keeps the original parent after it exits. Its public headers leave this out, so the answer for this process must make sense. */
    private static final boolean KEEPS_ORIGINAL_PARENT = uniqueIds(ProcessHandle.current().pid())
            .filter(birth -> birth.id() > birth.parentId() && birth.version() != 0 && birth.parentVersion() != 0)
            .isPresent();
    static final boolean LINUX = Files.isReadable(Path.of("/proc/self/environ"));
    /** Marks a launch: its processes inherit the variable, and the system shows it for all but Apple's own programs. */
    static final String LAUNCH_VARIABLE = "CODEJ_LAUNCH_ID";
    private static final Optional<String> OWN_GROUP = groupOf(ProcessHandle.current().pid());
    private static final long ERRNO_OFFSET = Linker.Option.captureStateLayout().byteOffset(MemoryLayout.PathElement.groupElement("errno"));
    private static final int NO_SUCH_PROCESS = 3;

    private ProcessSessions() {}

    static OptionalLong sessionOf(long pid)
    {
        if (GET_SESSION.isEmpty() || pid <= 0 || pid > Integer.MAX_VALUE) {
            return OptionalLong.empty();
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment state = arena.allocate(Linker.Option.captureStateLayout());
            int session = (int) GET_SESSION.orElseThrow().invokeExact(state, (int) pid);
            // Linux's kernel threads report session 0; no process the supervisor starts can be in it.
            if (session >= 0) {
                return OptionalLong.of(session);
            }
            // macOS retains zombies in ProcessHandle.allProcesses/isAlive, but getsid correctly
            // reports ESRCH: they can no longer execute or belong to a live session.
            return state.get(ValueLayout.JAVA_INT, ERRNO_OFFSET) == NO_SUCH_PROCESS ? OptionalLong.of(0) : OptionalLong.empty();
        }
        catch (Throwable failure) {
            return OptionalLong.empty();
        }
    }

    /** Returns every process ID on the machine, exited processes that were not reaped included. */
    static BitSet running()
    {
        BitSet running = new BitSet();
        if (LIST_PIDS.isPresent()) {
            for (int capacity = 4096; ; capacity *= 2) {
                try (Arena arena = Arena.ofConfined()) {
                    MemorySegment pids = arena.allocate(ValueLayout.JAVA_INT, capacity);
                    int count = (int) LIST_PIDS.orElseThrow().invokeExact(pids, (int) pids.byteSize());
                    if (count <= 0) {
                        break;
                    }
                    // A full buffer may have cut the list short.
                    if (count < capacity) {
                        for (int index = 0; index < count; index++) {
                            running.set(pids.getAtIndex(ValueLayout.JAVA_INT, index));
                        }
                        return running;
                    }
                }
                catch (Throwable failure) {
                    break;
                }
            }
        }
        try (var processes = ProcessHandle.allProcesses()) {
            processes.forEach(process -> running.set((int) process.pid()));
        }
        return running;
    }

    /** Returns who started a process, or empty when the process cannot be read. */
    static Optional<ProcessBirth> birthOf(long pid)
    {
        if (KEEPS_ORIGINAL_PARENT) {
            return uniqueIds(pid);
        }
        return ProcessHandle.of(pid).flatMap(process -> startOrder(process).map(id -> {
            long parentId = process.parent()
                    .filter(parent -> !mayHaveAdopted(parent))
                    .flatMap(ProcessSessions::startOrder)
                    .orElse(0L);
            return new ProcessBirth((int) pid, id, id, parentId, parentId);
        }));
    }

    private static Optional<ProcessBirth> uniqueIds(long pid)
    {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment info = arena.allocate(UNIQUE_IDS_BYTES, Long.BYTES);
            if (!readInfo(pid, UNIQUE_IDS, info)) {
                return Optional.empty();
            }
            long id = info.get(ValueLayout.JAVA_LONG, UNIQUE_ID_OFFSET);
            int version = info.get(ValueLayout.JAVA_INT, VERSION_OFFSET);
            long parentId = info.get(ValueLayout.JAVA_LONG, PARENT_UNIQUE_ID_OFFSET);
            int parentVersion = info.get(ValueLayout.JAVA_INT, PARENT_VERSION_OFFSET);
            // An orphan that starts another program gets the first process as its parent here, but keeps the version of the real one.
            boolean adopted = parentId == 1 && uniqueIds(1).filter(first -> first.version() == parentVersion).isEmpty();
            return Optional.of(new ProcessBirth((int) pid, id, version, adopted ? 0 : parentId, parentVersion));
        }
    }

    private static boolean readInfo(long pid, int kind, MemorySegment info)
    {
        try {
            // The third argument also finds an exited process that its parent has not reaped.
            return PROCESS_INFO.isPresent()
                    && (int) PROCESS_INFO.orElseThrow().invokeExact((int) pid, kind, 1L, info, (int) info.byteSize()) == info.byteSize();
        }
        catch (Throwable failure) {
            return false;
        }
    }

    /** Whether a process inherited the variable that marks one launch. */
    static boolean carriesLaunch(long pid, String launchId)
    {
        return sharesGroup(pid) && environmentOf(pid).contains("\0" + LAUNCH_VARIABLE + "=" + launchId + "\0");
    }

    /** Whether a process could belong to a launch although it does not show the mark: only when its environment is hidden or was emptied. */
    static boolean mayHideLaunch(long pid)
    {
        // macOS adds variables of its own to an empty environment.
        return sharesGroup(pid) && !environmentOf(pid).contains("\0PATH=");
    }

    /**
     * Whether a process may descend from this program. A child is in its parent's group and cannot
     * leave it by itself, so most other apps' and system services' processes are ruled out.
     */
    private static boolean sharesGroup(long pid)
    {
        Optional<String> group = groupOf(pid);
        return group.isEmpty() || OWN_GROUP.isEmpty() || group.equals(OWN_GROUP);
    }

    /** Linux's control group, or macOS's coalition. */
    private static Optional<String> groupOf(long pid)
    {
        if (LINUX) {
            return Optional.of(processFile(pid, "cgroup")).filter(group -> !group.isEmpty());
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment info = arena.allocate(COALITIONS_BYTES, Long.BYTES);
            return readInfo(pid, COALITIONS, info) ? Optional.of(Long.toString(info.get(ValueLayout.JAVA_LONG, 0))) : Optional.empty();
        }
    }

    /** Orders processes by start, which Linux counts in hundredths of a second. Its process IDs fit in 22 bits. */
    private static Optional<Long> startOrder(ProcessHandle process)
    {
        return process.info().startInstant().map(start -> start.toEpochMilli() / 10 << 22 | process.pid());
    }

    /** Whether a parent may only have taken over an orphan, which Linux gives to an ancestor of this program. */
    private static boolean mayHaveAdopted(ProcessHandle parent)
    {
        if (!LINUX) {
            return false;
        }
        Optional<ProcessHandle> ancestor = ProcessHandle.current().parent();
        while (ancestor.isPresent() && !ancestor.orElseThrow().equals(parent)) {
            ancestor = ancestor.orElseThrow().parent();
        }
        return ancestor.isPresent();
    }

    /** Returns the variables a process started with, each between zero characters; empty when they are hidden. */
    private static String environmentOf(long pid)
    {
        if (LINUX) {
            return "\0" + processFile(pid, "environ");
        }
        if (SYSCTL.isEmpty()) {
            return "";
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment name = arena.allocateFrom(ValueLayout.JAVA_INT, KERNEL, ARGUMENTS, (int) pid);
            MemorySegment size = arena.allocate(ValueLayout.JAVA_LONG);
            if ((int) SYSCTL.orElseThrow().invokeExact(name, 3, MemorySegment.NULL, size, MemorySegment.NULL, 0L) != 0) {
                return "";
            }
            MemorySegment content = arena.allocate(size.get(ValueLayout.JAVA_LONG, 0));
            if ((int) SYSCTL.orElseThrow().invokeExact(name, 3, content, size, MemorySegment.NULL, 0L) != 0) {
                return "";
            }
            // The number of arguments, the program's path and its padding, the arguments, and then the variables.
            String text = new String(content.asSlice(0, size.get(ValueLayout.JAVA_LONG, 0)).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.ISO_8859_1);
            int position = text.indexOf('\0', Integer.BYTES);
            while (text.charAt(position) == '\0') {
                position++;
            }
            for (int argument = 0; argument < content.get(ValueLayout.JAVA_INT, 0); argument++) {
                int end = text.indexOf('\0', position);
                if (end < 0) {
                    return "";
                }
                position = end + 1;
            }
            return "\0" + text.substring(position);
        }
        catch (Throwable failure) {
            return "";
        }
    }

    private static String processFile(long pid, String name)
    {
        try {
            return Files.readString(Path.of("/proc", Long.toString(pid), name), StandardCharsets.ISO_8859_1);
        }
        catch (IOException e) {
            return "";
        }
    }

    static Optional<List<Long>> members(long session)
    {
        return members(session, ProcessSessions::sessionOf);
    }

    static Optional<List<Long>> members(long session, LongFunction<OptionalLong> reader)
    {
        try (var processes = ProcessHandle.allProcesses()) {
            ImmutableList.Builder<Long> members = ImmutableList.builder();
            for (ProcessHandle process : processes.toList()) {
                if (process.pid() == 0) {
                    continue;
                }
                OptionalLong observed = reader.apply(process.pid());
                if (observed.isEmpty()) {
                    // A vanished process needs no cleanup; an unreadable live process is not proof.
                    if (process.isAlive()) {
                        return Optional.empty();
                    }
                }
                else if (observed.getAsLong() == session) {
                    members.add(process.pid());
                }
            }
            return Optional.of(members.build());
        }
        catch (RuntimeException failure) {
            return Optional.empty();
        }
    }

    private static Optional<MethodHandle> function(String name, FunctionDescriptor descriptor, Linker.Option... options)
    {
        try {
            Linker linker = Linker.nativeLinker();
            return linker.defaultLookup().find(name).map(symbol -> linker.downcallHandle(symbol, descriptor, options));
        }
        catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }
}
