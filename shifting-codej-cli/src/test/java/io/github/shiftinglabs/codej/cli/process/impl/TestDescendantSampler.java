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

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Each test is one way a process can escape being stopped with its launch, or be stopped with someone else's. */
class TestDescendantSampler
{
    private static final int INIT = 1;
    private static final int PAYLOAD = 100;
    private static final int OTHER = 50;
    private static final long VERSIONS = 1000;

    private final Map<Integer, ProcessBirth> births = new HashMap<>();
    private final Map<Integer, Integer> sessions = new HashMap<>();
    private final Set<Integer> starting = new HashSet<>();
    private final Set<Integer> unidentified = new HashSet<>();
    private final Set<Integer> marked = new HashSet<>();
    private final Set<Integer> unmarked = new HashSet<>();
    private final List<Integer> reads = new ArrayList<>();
    private final List<Integer> recorded = new ArrayList<>();
    private final DescendantSampler sampler;
    private long lastId;

    TestDescendantSampler()
    {
        start(INIT, 0, INIT);
        start(OTHER, INIT, OTHER);
        start(PAYLOAD, OTHER, PAYLOAD);
        sampler = new DescendantSampler(PAYLOAD, this::running, this::birthOf, this::sessionOf, pid -> marked.contains((int) pid), pid -> !unmarked.contains((int) pid));
        reads.clear();
    }

    @Test
    void readsEachProcessOnce()
    {
        start(101, PAYLOAD, PAYLOAD);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101);

        reads.clear();
        start(102, OTHER, 102);
        assertThat(sample()).isFalse();
        // Only the launch's own processes are looked at again.
        assertThat(reads).containsOnly(PAYLOAD, 101, 102);
        assertThat(recorded).containsExactly(101);
    }

    @Test
    void findsAChildThatLeftTheSession()
    {
        start(101, PAYLOAD, 101);
        assertThat(sample()).isTrue();
        // Its own children are linked to the launch only through it.
        start(102, 101, 101);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101, 102);
    }

    @Test
    void findsASessionMemberWhoseParentAlreadyExited()
    {
        start(101, INIT, PAYLOAD);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101);
    }

    @Test
    void findsAChildWhoseParentAlreadyExited()
    {
        start(101, PAYLOAD, 101);
        sample();
        start(102, 101, 102);
        exit(101);
        assertThat(sample()).isTrue();
        // The payload can be the parent that exited.
        start(103, PAYLOAD, 103);
        exit(PAYLOAD);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101, 102, 103);
    }

    @Test
    void findsAChildThatStartedAnotherProgramAfterItsParentExited()
    {
        start(101, PAYLOAD, 101);
        sample();
        // The parent becomes another program first, so its child carries a version that was not there at the first read.
        exec(101);
        assertThat(sample()).isFalse();
        start(102, 101, 102);
        exit(101);
        exec(102);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101, 102);
    }

    @Test
    void findsAChildInTheSessionOfAKnownToolWhoseParentWasNeverSeen()
    {
        start(101, PAYLOAD, 101);
        sample();
        start(102, 101, 101);
        start(103, 102, 101);
        exit(102);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101, 103);
    }

    @Test
    void findsAChildByTheMarkOfTheLaunch()
    {
        start(101, INIT, 101);
        marked.add(101);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101);
    }

    @Test
    void reportsAProcessStartedDuringTheStopByOneItNeverSaw()
    {
        start(60, OTHER, 60);
        start(61, 60, 61);
        exit(60);
        sample();
        // Whatever ran before the stop does not count, with or without its parent.
        sampler.beginStop();
        sample();
        start(62, 61, 62);
        exit(61);
        sample();
        exec(62);
        sample();
        start(63, 62, 63);
        exit(62);
        exec(63);
        sample();
        assertThat(sampler.unexplained()).isEmpty();

        start(70, PAYLOAD, 70);
        start(71, 70, 71);
        exit(70);
        sample();
        assertThat(sampler.unexplained()).map(ProcessBirth::pid).hasValue(71);
        // What it starts is just as unexplained when it exits.
        start(72, 71, 72);
        exit(71);
        exec(72);
        sample();
        assertThat(sampler.unexplained()).map(ProcessBirth::pid).hasValue(72);
        exit(72);
        start(72, OTHER, 72);
        assertThat(sampler.unexplained()).isEmpty();
        assertThat(recorded).isEmpty();
    }

    @Test
    void explainsAProcessStartedDuringTheStopByItsSessionOrItsMissingMark()
    {
        sampler.beginStop();
        sample();
        // The parents of 61 and 63 were never seen, but both are in the session of someone else's process.
        start(60, OTHER, OTHER);
        start(61, 60, OTHER);
        exit(60);
        start(62, OTHER, 62);
        sample();
        start(64, 62, 62);
        start(63, 64, 62);
        exit(62);
        exit(64);
        sample();
        // This one leads its own session, but shows that it has no mark.
        start(65, OTHER, 65);
        start(66, 65, 66);
        exit(65);
        unmarked.add(66);
        sample();
        assertThat(sampler.unexplained()).isEmpty();
        assertThat(recorded).isEmpty();
    }

    @Test
    void settlesAnUnexplainedProcessOnceItShowsItsMarkOrThatItHasNone()
    {
        sampler.beginStop();
        sample();
        start(60, PAYLOAD, 60);
        start(61, 60, 61);
        exit(60);
        start(70, OTHER, 70);
        start(71, 70, 71);
        exit(70);
        sample();
        marked.add(61);
        sample();
        assertThat(recorded).containsExactly(61);
        assertThat(sampler.unexplained()).map(ProcessBirth::pid).hasValue(71);
        unmarked.add(71);
        sample();
        assertThat(sampler.unexplained()).isEmpty();
        assertThat(recorded).containsExactly(61);
    }

    @Test
    void ignoresWhatRanBeforeALaterStopToo()
    {
        sampler.beginStop();
        start(60, OTHER, 60);
        sample();
        start(61, 60, 61);
        sample();
        start(62, 61, 62);
        exit(61);
        sampler.beginStop();
        sample();
        assertThat(sampler.unexplained()).isEmpty();
    }

    @Test
    void reportsNothingAsUnexplainedAfterAFailedSampleOfTheStop()
    {
        start(60, OTHER, 60);
        start(61, 60, 61);
        exit(60);
        sampler.beginStop();
        sample();
        start(62, INIT, 62);
        sessions.remove(62);
        assertThatThrownBy(this::sample).isInstanceOf(IllegalStateException.class);
        sessions.put(62, 62);
        sample();
        assertThat(sampler.unexplained()).isEmpty();
    }

    @Test
    void findsAWholeLineStartedSinceTheLastSample()
    {
        sample();
        // Process IDs wrap around, so a child can have a lower one than its parent.
        start(200, PAYLOAD, 200);
        start(20, 200, 200);
        start(30, 20, 30);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(200, 20, 30);
    }

    @Test
    void readsAProcessThatWasStillStartingAgain()
    {
        start(101, PAYLOAD, 101);
        starting.add(101);
        assertThat(sample()).isFalse();
        starting.clear();
        unidentified.add(101);
        assertThat(sample()).isFalse();
        unidentified.clear();
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101);
    }

    @Test
    void keepsAProcessWhoseSessionLeaderExitsBeforeItCanBeIdentified()
    {
        start(101, PAYLOAD, 101);
        sample();
        start(102, 101, 101);
        start(103, 102, 101);
        exit(102);
        unidentified.add(103);
        assertThat(sample()).isFalse();
        // Nothing but the last sample links it to the launch now.
        exit(101);
        unidentified.clear();
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101, 103);
    }

    @Test
    void findsAChildThatReusesAForeignProcessId()
    {
        start(70, OTHER, OTHER);
        sample();
        exit(70);
        sample();
        start(70, PAYLOAD, 70);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(70);
    }

    @Test
    void neverClaimsChildrenOfAForeignProcessThatReusesAnOwnedId()
    {
        start(101, PAYLOAD, 101);
        sample();
        exit(101);
        sample();
        start(101, OTHER, 101);
        start(102, 101, 101);
        assertThat(sample()).isFalse();
        assertThat(recorded).containsExactly(101);
    }

    @Test
    void reportsAnUnreadableProcessAndStillFindsTheOthers()
    {
        start(60, INIT, 60);
        sessions.remove(60);
        start(101, PAYLOAD, 101);
        assertThatThrownBy(this::sample).isInstanceOf(IllegalStateException.class).hasMessageContaining("60");
        assertThat(recorded).containsExactly(101);

        // It may turn out to be ours once it can be read.
        sessions.put(60, PAYLOAD);
        assertThat(sample()).isTrue();
        assertThat(recorded).contains(60);
    }

    @Test
    void readsEverythingAgainAfterAFailedSample()
    {
        start(60, PAYLOAD, 60);
        start(61, 60, 60);
        assertThatThrownBy(() -> sampler.sample(_ -> {
            throw new IllegalStateException("disk full");
        })).hasMessage("disk full");
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(60, 61);
    }

    private void start(int pid, int parent, int session)
    {
        lastId++;
        births.put(pid, parent == 0
                ? new ProcessBirth(pid, lastId, lastId + VERSIONS, 0, 0)
                : new ProcessBirth(pid, lastId, lastId + VERSIONS, births.get(parent).id(), births.get(parent).version()));
        sessions.put(pid, session);
    }

    /** Starts another program in the same process, which hides a parent that already exited. */
    private void exec(int pid)
    {
        ProcessBirth birth = births.get(pid);
        boolean orphan = births.values().stream().noneMatch(process -> process.id() == birth.parentId());
        births.put(pid, new ProcessBirth(pid, birth.id(), ++lastId + VERSIONS, orphan ? 0 : birth.parentId(), birth.parentVersion()));
    }

    private void exit(int pid)
    {
        births.remove(pid);
        sessions.remove(pid);
    }

    private boolean sample()
    {
        return sampler.sample(pid -> {
            if (unidentified.contains((int) pid)) {
                return false;
            }
            recorded.add((int) pid);
            return true;
        });
    }

    private BitSet running()
    {
        BitSet running = new BitSet();
        births.keySet().forEach(running::set);
        return running;
    }

    private Optional<ProcessBirth> birthOf(long pid)
    {
        reads.add((int) pid);
        return starting.contains((int) pid) ? Optional.empty() : Optional.ofNullable(births.get((int) pid));
    }

    private OptionalLong sessionOf(long pid)
    {
        return sessions.containsKey((int) pid) ? OptionalLong.of(sessions.get((int) pid)) : OptionalLong.empty();
    }
}
