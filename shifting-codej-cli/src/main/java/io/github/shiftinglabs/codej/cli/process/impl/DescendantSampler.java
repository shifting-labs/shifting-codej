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

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Deque;
import java.util.OptionalLong;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * Finds the processes one launch started, by reading each process on the machine once.
 *
 * <p>A fork decides who owns a process: its parent and its session are the launch's then, or never
 * will be. So a sample lists every process ID but reads only those that were not there before. It
 * must still come often: a process that left the launch's session can only be recognized until its
 * parent exits.
 */
final class DescendantSampler
{
    private final long payload;
    private final Supplier<BitSet> running;
    private final LongFunction<OptionalLong> parentOf;
    private final LongFunction<OptionalLong> sessionOf;
    /** Processes whose owner is known, whether that is this launch or not. */
    private final BitSet read = new BitSet();
    private final BitSet owned = new BitSet();

    /**
     * @param payload root process, which leads the launch's session
     * @param running lists every process ID on the machine
     * @param parentOf reads a parent process ID; empty when the process is gone or still starting
     * @param sessionOf reads a session ID; empty when it cannot be read
     */
    DescendantSampler(long payload, Supplier<BitSet> running, LongFunction<OptionalLong> parentOf, LongFunction<OptionalLong> sessionOf)
    {
        this.payload = payload;
        this.running = requireNonNull(running, "running is null");
        this.parentOf = requireNonNull(parentOf, "parentOf is null");
        this.sessionOf = requireNonNull(sessionOf, "sessionOf is null");
        read.set((int) payload);
        owned.set((int) payload);
    }

    /**
     * Reads the processes that started since the last sample.
     *
     * @param record records an owned process; false when it cannot be identified yet, which leaves
     *         it for the next sample
     * @return whether an owned process was recorded
     * @throws IllegalStateException when a live process could not be read, so one may be missing
     */
    boolean sample(LongPredicate record)
    {
        try {
            BitSet current = running.get();
            // An ID that disappeared may come back as another process.
            read.and(current);
            owned.and(current);
            BitSet started = (BitSet) current.clone();
            started.andNot(read);
            boolean found = false;
            OptionalLong unreadable = OptionalLong.empty();
            for (int pid = started.nextSetBit(1); pid > 0; pid = started.nextSetBit(pid + 1)) {
                // A parent that started in the same sample is read first: it decides for its children.
                Deque<Integer> line = new ArrayDeque<>();
                int ancestor = pid;
                while (ancestor > 0 && !read.get(ancestor)) {
                    OptionalLong parent = parentOf.apply(ancestor);
                    if (parent.isEmpty()) {
                        break;
                    }
                    line.push(ancestor);
                    read.set(ancestor);
                    ancestor = (int) parent.getAsLong();
                }
                boolean ours = owned.get(ancestor);
                for (int process : line) {
                    if (!ours) {
                        OptionalLong session = sessionOf.apply(process);
                        if (session.isEmpty() && parentOf.apply(process).isPresent()) {
                            unreadable = OptionalLong.of(process);
                        }
                        ours = session.isPresent() && session.getAsLong() == payload;
                    }
                    if (ours && record.test(process)) {
                        owned.set(process);
                        found = true;
                    }
                    else if (ours) {
                        read.clear(process);
                    }
                }
            }
            if (unreadable.isPresent()) {
                throw new IllegalStateException("Unable to read the session of process " + unreadable.getAsLong());
            }
            return found;
        }
        catch (RuntimeException failure) {
            // The sample may have stopped halfway, so the next one reads every process again.
            read.and(owned);
            throw failure;
        }
    }
}
