/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

/*
 * @test
 * @summary MPSC scheduler behind a custom default scheduler that delegates to it: a
 *          blocking operation of the custom scheduler's thread stays on its carrier, and
 *          the custom scheduler sees each continuation
 * @requires vm.continuations & os.family != "windows"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib
 * @run junit/othervm -esa
 *                    -Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=17
 *                    -Djdk.virtualThreadScheduler.mpscOffloadKeepAliveMillis=3600000
 *                    -Djdk.virtualThreadScheduler.implClass=MpscOffloadCustomSchedulerTest$Delegating
 *                    MpscOffloadCustomSchedulerTest
 */

import java.lang.Thread.VirtualThreadScheduler;
import java.lang.Thread.VirtualThreadTask;
import java.nio.channels.Selector;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import jdk.internal.misc.Blocker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MpscOffloadCustomSchedulerTest {

    /** The default scheduler: records each thread's start, counts its continuations, delegates. */
    public static class Delegating implements VirtualThreadScheduler {
        static final Set<Thread> STARTED = ConcurrentHashMap.newKeySet();
        static final Map<Thread, AtomicInteger> CONTINUED = new ConcurrentHashMap<>();
        private final VirtualThreadScheduler builtin;

        public Delegating(VirtualThreadScheduler builtin) {
            this.builtin = builtin;
        }

        @Override
        public void onStart(VirtualThreadTask task) {
            STARTED.add(task.thread());
            builtin.onStart(task);
        }

        @Override
        public void onContinue(VirtualThreadTask task) {
            CONTINUED.computeIfAbsent(task.thread(), t -> new AtomicInteger()).incrementAndGet();
            builtin.onContinue(task);
        }
    }

    /**
     * A select with nothing ready that waits 1 ms, by a thread of the custom scheduler,
     * waits on its carrier: no pool thread starts (one would stay for the keep-alive).
     */
    @Test
    void aWaitingSelectStaysOnTheCarrier() throws Exception {
        try (Selector sel = Selector.open()) {
            var select = MpscTestSupport.VirtualTask.start(() -> sel.select(1));
            assertEquals(0, select.join());
            assertTrue(Delegating.STARTED.contains(select.thread),
                    "the thread is not the custom scheduler's: the test proves nothing");
            assertEquals(List.of(), MpscTestSupport.poolThreads(), "a pool thread started");
        }
    }

    /** 100 sections with a yield inside complete, and the custom scheduler sees every yield. */
    @Test
    void yieldsInsideSectionsReachTheCustomScheduler() throws Exception {
        var task = MpscTestSupport.VirtualTask.run(() -> {
            for (int i = 0; i < 100; i++) {
                boolean attempted = Blocker.begin();
                try {
                    Thread.yield();
                } finally {
                    Blocker.end(attempted);
                }
            }
        });
        task.join();
        assertTrue(Delegating.STARTED.contains(task.thread),
                "the thread is not the custom scheduler's: the test proves nothing");
        AtomicInteger counter = Delegating.CONTINUED.get(task.thread);
        int continued = (counter == null) ? 0 : counter.get();
        assertTrue(continued >= 100, "the custom scheduler saw " + continued + " continuations of the thread");
        assertEquals(List.of(), MpscTestSupport.poolThreads(), "a pool thread started");
    }
}
