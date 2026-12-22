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

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongFunction;

/** Reads session membership even after a child changes process group and is reparented, and process parents. */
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
    /** {@code PROC_PIDT_SHORTBSDINFO}, which is readable for the processes of every user. */
    private static final int SHORT_INFO = 13;
    private static final int SHORT_INFO_BYTES = 64;
    private static final long SHORT_INFO_PARENT_OFFSET = 4;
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

    /** Returns a process's current parent, 0 when it has none, or empty when the process cannot be read. */
    static OptionalLong parentOf(long pid)
    {
        if (PROCESS_INFO.isPresent()) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment info = arena.allocate(SHORT_INFO_BYTES, Integer.BYTES);
                // The third argument also finds an exited process that its parent has not reaped.
                int size = (int) PROCESS_INFO.orElseThrow().invokeExact((int) pid, SHORT_INFO, 1L, info, SHORT_INFO_BYTES);
                if (size == SHORT_INFO_BYTES) {
                    return OptionalLong.of(info.get(ValueLayout.JAVA_INT, SHORT_INFO_PARENT_OFFSET));
                }
            }
            catch (Throwable failure) {
                return OptionalLong.empty();
            }
        }
        return ProcessHandle.of(pid).stream()
                .mapToLong(process -> process.parent().map(ProcessHandle::pid).orElse(0L))
                .findFirst();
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
