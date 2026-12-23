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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class TestProcessSessions
{
    @Test
    void readsTheCurrentSessionAndFailsClosedForAnUnreadableLiveProcess()
    {
        long pid = ProcessHandle.current().pid();
        long session = ProcessSessions.sessionOf(pid).orElseThrow();
        assertThat(ProcessSessions.members(session).orElseThrow()).contains(pid);
        assertThat(ProcessSessions.members(session, ignored -> OptionalLong.empty())).isEmpty();
        assertThat(ProcessSessions.sessionOf(Long.MAX_VALUE)).isEmpty();
    }

    @Test
    void readsTheSameProcessesAndParentsAsTheJdk()
            throws Exception
    {
        Process child = new ProcessBuilder("/bin/sleep", "30").start();
        try {
            assertThat(ProcessSessions.running().get((int) child.pid())).isTrue();
            long own = ProcessSessions.birthOf(ProcessHandle.current().pid()).orElseThrow().id();
            ProcessBirth birth = ProcessSessions.birthOf(child.pid()).orElseThrow();
            assertThat(birth.parentId()).isEqualTo(own);
            assertThat(birth.parentVersion()).isEqualTo(ProcessSessions.birthOf(ProcessHandle.current().pid()).orElseThrow().version());
            assertThat(birth.id()).isGreaterThan(own);
            // The first process belongs to another user.
            assertThat(ProcessSessions.running().get(1)).isTrue();
            assertThat(ProcessSessions.birthOf(1).orElseThrow().parentId()).isZero();
        }
        finally {
            child.destroyForcibly().waitFor();
        }
        assertThat(ProcessSessions.running().get((int) child.pid())).isFalse();
        assertThat(ProcessSessions.birthOf(child.pid())).isEmpty();
    }

    /** macOS remembers the parent that exited. Linux does not, and leaves it to the mark. */
    @Test
    void stillKnowsWhoStartedAnOrphan()
            throws Exception
    {
        Process parent = new ProcessBuilder("/bin/sh", "-c", "/bin/sleep 30 >/dev/null 2>&1 & echo $!; read value").start();
        long child = Long.parseLong(parent.inputReader().readLine());
        try {
            ProcessBirth before = ProcessSessions.birthOf(child).orElseThrow();
            assertThat(before.parentId()).isEqualTo(ProcessSessions.birthOf(parent.pid()).orElseThrow().id());
            parent.destroyForcibly().waitFor();
            assertThat(ProcessHandle.of(child).orElseThrow().parent()).isNotEqualTo(Optional.of(parent.toHandle()));

            ProcessBirth after = ProcessSessions.birthOf(child).orElseThrow();
            assertThat(after.id()).isEqualTo(before.id());
            if (ProcessSessions.LINUX) {
                assertThat(after.parentId()).isZero();
            }
            else {
                // The kill can come before the child became sleep, which leaves only the version.
                assertThat(after.parentId()).isIn(before.parentId(), 0L);
                assertThat(after.parentVersion()).isEqualTo(before.parentVersion());
            }
        }
        finally {
            parent.destroyForcibly();
            ProcessHandle.of(child).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    void readsTheMarkOfALaunch()
            throws Exception
    {
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Waiting.class.getName(), ProcessSessions.LAUNCH_VARIABLE + "=argument");
        builder.environment().put(ProcessSessions.LAUNCH_VARIABLE, "launch-1");
        Process marked = builder.start();
        builder.environment().remove(ProcessSessions.LAUNCH_VARIABLE);
        Process unmarked = builder.start();
        builder.environment().clear();
        Process emptied = builder.start();
        // Apple's own programs hide their environment, unless System Integrity Protection is off, as on GitHub's Macs.
        ProcessBuilder system = new ProcessBuilder("/bin/sleep", "30");
        system.environment().put(ProcessSessions.LAUNCH_VARIABLE, "launch-1");
        Process hidden = system.start();
        try {
            assertThat(marked.inputReader().readLine()).isEqualTo("ready");
            assertThat(unmarked.inputReader().readLine()).isEqualTo("ready");
            assertThat(emptied.inputReader().readLine()).isEqualTo("ready");
            assertThat(ProcessSessions.carriesLaunch(marked.pid(), "launch-1")).isTrue();
            assertThat(ProcessSessions.carriesLaunch(marked.pid(), "launch-2")).isFalse();
            assertThat(ProcessSessions.carriesLaunch(marked.pid(), "argument")).isFalse();
            assertThat(ProcessSessions.carriesLaunch(unmarked.pid(), "launch-1")).isFalse();
            assertThat(ProcessSessions.mayHideLaunch(unmarked.pid())).isFalse();
            assertThat(ProcessSessions.mayHideLaunch(emptied.pid())).isTrue();
            assertThat(ProcessSessions.mayHideLaunch(hidden.pid())).isNotEqualTo(ProcessSessions.carriesLaunch(hidden.pid(), "launch-1"));
        }
        finally {
            marked.destroyForcibly();
            unmarked.destroyForcibly();
            emptied.destroyForcibly();
            hidden.destroyForcibly();
        }
    }

    static final class Waiting
    {
        public static void main(String[] args)
                throws IOException
        {
            System.out.println("ready");
            System.in.read();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void readsALinuxKernelThreadAsSessionZero()
            throws IOException
    {
        // kthreadd is pid 2 on a Linux host; a container's process list does not show it.
        Path kthreadd = Path.of("/proc/2/comm");
        assumeTrue(Files.exists(kthreadd) && Files.readString(kthreadd).strip().equals("kthreadd"));
        assertThat(ProcessSessions.sessionOf(2)).hasValue(0);
    }
}
