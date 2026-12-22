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
            assertThat(ProcessSessions.parentOf(child.pid())).hasValue(ProcessHandle.current().pid());
            // The first process belongs to another user.
            assertThat(ProcessSessions.running().get(1)).isTrue();
            assertThat(ProcessSessions.parentOf(1)).hasValue(0);
        }
        finally {
            child.destroyForcibly().waitFor();
        }
        assertThat(ProcessSessions.running().get((int) child.pid())).isFalse();
        assertThat(ProcessSessions.parentOf(child.pid())).isEmpty();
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
