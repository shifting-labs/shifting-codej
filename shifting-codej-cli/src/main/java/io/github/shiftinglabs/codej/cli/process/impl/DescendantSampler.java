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

import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * Finds the processes one launch started, by reading each process on the machine once.
 *
 * <p>A fork decides who owns a process: its parent and its session are the launch's then, or never
 * will be. So a sample lists every process ID but reads only those that were not there before. It
 * must still come often: a process that left the session is recognized by its parent or by the
 * launch's mark, and not every process shows the mark.
 */
final class DescendantSampler
{
    private final long payload;
    private final long payloadId;
    private final Supplier<BitSet> running;
    private final LongFunction<Optional<ProcessBirth>> birthOf;
    private final LongFunction<OptionalLong> sessionOf;
    private final LongPredicate marked;
    private final LongPredicate mayBeUnmarked;
    /** Processes whose owner is known, whether that is this launch or not. */
    private final BitSet read = new BitSet();
    /** Every process of this launch. An exited one stays: it is still the parent of what it started. */
    private final Known owned = new Known();
    /** Every other process that ran since the stop began; empty until then. */
    private final Known foreign = new Known();
    /** The sessions those are in or may lead. Whatever else is in one descends from its leader, so it is not this launch's either. */
    private final BitSet foreignSessions = new BitSet();
    /** Processes of this launch, and others that started during the stop, whose version may still change. */
    private final BitSet changing = new BitSet();
    /** Started during the stop by a process that no sample saw, or by another one of these. */
    private final Set<ProcessBirth> unexplained = new HashSet<>();
    private boolean stopping;

    /**
     * @param payload root process, which leads the launch's session and is still running
     * @param running lists every process ID on the machine
     * @param birthOf reads who started a process; empty when it is gone or still starting
     * @param sessionOf reads a session ID; empty when it cannot be read
     * @param marked whether a process carries the launch's own mark
     * @param mayBeUnmarked whether a process without that mark can still be the launch's
     */
    DescendantSampler(
            long payload,
            Supplier<BitSet> running,
            LongFunction<Optional<ProcessBirth>> birthOf,
            LongFunction<OptionalLong> sessionOf,
            LongPredicate marked,
            LongPredicate mayBeUnmarked)
    {
        this.payload = payload;
        this.running = requireNonNull(running, "running is null");
        this.birthOf = requireNonNull(birthOf, "birthOf is null");
        this.sessionOf = requireNonNull(sessionOf, "sessionOf is null");
        this.marked = requireNonNull(marked, "marked is null");
        this.mayBeUnmarked = requireNonNull(mayBeUnmarked, "mayBeUnmarked is null");
        ProcessBirth birth = birthOf.apply(payload).orElseThrow(() -> new IllegalStateException("Unable to read process " + payload));
        this.payloadId = birth.id();
        owned.add(birth);
        watchVersion(birth);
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
            changing.and(current);
            boolean firstOfStop = stopping && foreign.isEmpty();
            for (int pid = changing.nextSetBit(0); pid >= 0; pid = changing.nextSetBit(pid + 1)) {
                Optional<ProcessBirth> birth = birthOf.apply(pid);
                if (birth.filter(owned::contains).isPresent()) {
                    owned.add(birth.orElseThrow());
                }
                else if (birth.filter(foreign::contains).isPresent()) {
                    foreign.add(birth.orElseThrow());
                }
                else {
                    changing.clear(pid);
                    read.clear(pid);
                }
            }
            // Starting another program can reveal a mark, or its absence.
            unexplained.removeIf(process -> {
                boolean settled = marked.test(process.pid()) || !mayBeUnmarked.test(process.pid());
                if (settled) {
                    read.clear(process.pid());
                }
                return settled;
            });
            BitSet started = (BitSet) current.clone();
            started.andNot(read);
            // A parent comes before what it started: it decides for its children.
            List<ProcessBirth> births = started.stream()
                    .filter(pid -> pid > 0)
                    .mapToObj(birthOf::apply)
                    .flatMap(Optional::stream)
                    .sorted(Comparator.comparingLong(ProcessBirth::id))
                    .toList();
            boolean found = false;
            OptionalLong unreadable = OptionalLong.empty();
            for (ProcessBirth birth : births) {
                int pid = birth.pid();
                read.set(pid);
                if (birth.id() == payloadId) {
                    continue;
                }
                OptionalLong session = sessionOf.apply(pid);
                if (owned.contains(birth)
                        || owned.started(birth)
                        || session.isPresent() && ledByOwned(session.getAsLong())
                        || marked.test(pid)) {
                    owned.add(birth);
                    watchVersion(birth);
                    if (record.test(pid)) {
                        found = true;
                    }
                    else {
                        read.clear(pid);
                    }
                    continue;
                }
                if (session.isEmpty() && birthOf.apply(pid).isPresent()) {
                    unreadable = OptionalLong.of(pid);
                }
                if (!stopping) {
                    continue;
                }
                if (firstOfStop
                        || foreign.started(birth)
                        || session.isPresent() && foreignSessions.get((int) session.getAsLong())
                        || !mayBeUnmarked.test(pid)) {
                    foreign.add(birth);
                    foreignSessions.set(pid);
                    session.ifPresent(value -> foreignSessions.set((int) value));
                    if (!firstOfStop) {
                        watchVersion(birth);
                    }
                }
                else {
                    unexplained.add(birth);
                }
            }
            if (unreadable.isPresent()) {
                throw new IllegalStateException("Unable to read the session of process " + unreadable.getAsLong());
            }
            return found;
        }
        catch (RuntimeException failure) {
            // The sample may have stopped halfway, so the next one reads every process again.
            readAgain();
            throw failure;
        }
    }

    /**
     * Makes the next sample read every process again, and the ones after it notice what was started
     * by a process they never saw. That could be this launch's, and nothing would show it.
     */
    void beginStop()
    {
        stopping = true;
        readAgain();
    }

    private void readAgain()
    {
        read.clear();
        foreign.clear();
        foreignSessions.clear();
    }

    /** Whether a session is this launch's own, or one that a running process of this launch started. */
    private boolean ledByOwned(long session)
    {
        return session == payload || session > 0 && birthOf.apply(session).filter(owned::contains).isPresent();
    }

    private void watchVersion(ProcessBirth birth)
    {
        if (birth.version() != birth.id()) {
            changing.set(birth.pid());
        }
    }

    /** Returns a running process that may be this launch's although nothing shows whose it is. */
    Optional<ProcessBirth> unexplained()
    {
        unexplained.removeIf(process -> birthOf.apply(process.pid()).filter(now -> now.id() == process.id()).isEmpty());
        return unexplained.stream().findAny();
    }

    /** Processes, exited ones included, with every version they were seen to have. */
    private static final class Known
    {
        private final Set<Long> ids = new HashSet<>();
        private final Set<Long> versions = new HashSet<>();

        void add(ProcessBirth process)
        {
            ids.add(process.id());
            versions.add(process.version());
        }

        boolean contains(ProcessBirth process)
        {
            return ids.contains(process.id());
        }

        /** The version is all that stays when a process starts another program after its parent exited. */
        boolean started(ProcessBirth process)
        {
            return ids.contains(process.parentId()) || versions.contains(process.parentVersion());
        }

        boolean isEmpty()
        {
            return ids.isEmpty();
        }

        void clear()
        {
            ids.clear();
            versions.clear();
        }
    }
}
