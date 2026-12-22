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
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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

    private final Map<Integer, Integer> parents = new HashMap<>();
    private final Map<Integer, Integer> sessions = new HashMap<>();
    private final Set<Integer> unidentified = new HashSet<>();
    private final List<Integer> reads = new ArrayList<>();
    private final List<Integer> recorded = new ArrayList<>();
    private final DescendantSampler sampler = new DescendantSampler(PAYLOAD, this::running, this::parentOf, this::sessionOf);

    TestDescendantSampler()
    {
        start(INIT, 0, INIT);
        start(OTHER, INIT, OTHER);
        start(PAYLOAD, OTHER, PAYLOAD);
    }

    @Test
    void readsEachProcessOnce()
    {
        start(101, PAYLOAD, PAYLOAD);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101);
        assertThat(reads).containsExactlyInAnyOrder(INIT, OTHER, 101);

        reads.clear();
        start(102, OTHER, OTHER);
        assertThat(sample()).isFalse();
        assertThat(reads).containsExactly(102);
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
    void findsAWholeLineStartedSinceTheLastSample()
    {
        sample();
        // Process IDs wrap around, so a child can have a lower one than its parent.
        start(30, 20, 30);
        start(20, 200, 200);
        start(200, PAYLOAD, 200);
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(200, 20, 30);
    }

    @Test
    void readsAProcessThatWasStillStartingAgain()
    {
        // Listed, but its parent cannot be read yet.
        start(101, PAYLOAD, 101);
        parents.remove(101);
        sessions.put(101, 0);
        assertThat(sample()).isFalse();
        parents.put(101, PAYLOAD);
        unidentified.add(101);
        assertThat(sample()).isFalse();
        unidentified.clear();
        assertThat(sample()).isTrue();
        assertThat(recorded).containsExactly(101);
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
        assertThat(recorded).containsExactly(101, 60);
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

    @Test
    @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void endsWhenADebuggerAndItsTargetAreEachOthersParent()
    {
        start(60, 61, 60);
        start(61, 60, 60);
        assertThat(sample()).isFalse();
        assertThat(recorded).isEmpty();
    }

    private void start(int pid, int parent, int session)
    {
        parents.put(pid, parent);
        sessions.put(pid, session);
    }

    private void exit(int pid)
    {
        parents.remove(pid);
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
        parents.keySet().forEach(running::set);
        sessions.keySet().forEach(running::set);
        return running;
    }

    private OptionalLong parentOf(long pid)
    {
        reads.add((int) pid);
        return parents.containsKey((int) pid) ? OptionalLong.of(parents.get((int) pid)) : OptionalLong.empty();
    }

    private OptionalLong sessionOf(long pid)
    {
        return sessions.containsKey((int) pid) ? OptionalLong.of(sessions.get((int) pid)) : OptionalLong.empty();
    }
}
