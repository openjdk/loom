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
 * @test id=default
 * @summary MPSC scheduler: Thread.yield and Thread.sleep(0) let a thread that waits for
 *          the carrier run, and threads that yield and pass a token by park and unpark
 *          complete
 * @requires vm.continuations
 * @library /test/lib
 * @run junit/othervm -esa -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=4 MpscYieldTest
 */

/*
 * @test id=one-carrier
 * @requires vm.continuations
 * @library /test/lib
 * @run junit/othervm -esa -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1 MpscYieldTest
 */

/*
 * @test id=no-local-poller
 * @summary Carriers without a local poller, whose yields do not poll
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm -esa -Djdk.virtualThreadScheduler.useMpsc=true -Djdk.pollerMode=1
 *                    -Djdk.virtualThreadScheduler.parallelism=4 MpscYieldTest
 */

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import jdk.test.lib.thread.VThreadRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class MpscYieldTest {
    private static final int YIELDS = 2_000;
    // more than the carriers of any @run line
    private static final int YIELDERS = 16;

    private static void yieldOnce(int i) throws InterruptedException {
        if ((i & 1) == 0) {
            Thread.yield();
        } else {
            Thread.sleep(0);
        }
    }

    private static void yieldBy(String op) throws InterruptedException {
        switch (op) {
            case "Thread.yield" -> Thread.yield();
            case "Thread.sleep(0)" -> Thread.sleep(0);
            default -> throw new IllegalArgumentException(op);
        }
    }

    /**
     * More yielders than carriers, started from one virtual thread and from a platform
     * thread, each yielding by op YIELDS times and until all have started: they end only
     * if that op lets a thread waiting for the carrier run. Then a lone yielder: every op
     * returns.
     */
    @ParameterizedTest
    @ValueSource(strings = { "Thread.yield", "Thread.sleep(0)" })
    void testYieldersComplete(String op) throws Exception {
        int carriers = Integer.getInteger("jdk.virtualThreadScheduler.parallelism",
                Runtime.getRuntime().availableProcessors());
        assertTrue(carriers < YIELDERS, "parallelism " + carriers);
        AtomicInteger started = new AtomicInteger();
        AtomicBoolean release = new AtomicBoolean();
        VThreadRunner.ThrowingRunnable<Exception> yielder = () -> {
            started.incrementAndGet();
            for (int i = 0; i < YIELDS || (started.get() < YIELDERS && !release.get()); i++) {
                yieldBy(op);
            }
        };
        List<MpscTestSupport.VirtualTask<Void>> yielders = new ArrayList<>();
        try {
            MpscTestSupport.VirtualTask.run(() -> {
                for (int k = 0; k < YIELDERS / 2; k++) {
                    yielders.add(MpscTestSupport.VirtualTask.run(yielder));
                }
            }).join();
            for (int k = YIELDERS / 2; k < YIELDERS; k++) {
                yielders.add(MpscTestSupport.VirtualTask.run(yielder));
            }
            for (var t : yielders) {
                assertTrue(t.thread.join(Duration.ofMillis(MpscTestSupport.DEADLINE_MS)),
                        () -> started.get() + " of " + YIELDERS + " yielders started");
                t.join();
            }
        } finally {
            release.set(true);
        }

        MpscTestSupport.VirtualTask.run(() -> {
            for (int i = 0; i < YIELDS; i++) {
                yieldBy(op);
            }
        }).join();
    }

    /**
     * A ring of threads passes a token: each waits in park until the token is its own,
     * yields, then hands the token to the next and unparks it. A lost unpark leaves the
     * ring stuck. Half the ring is started from one virtual thread, half from a platform
     * thread.
     */
    @Test
    void testYieldAndPassATokenByUnpark() throws Exception {
        int n = 6;
        AtomicInteger token = new AtomicInteger(-1);
        Thread[] ring = new Thread[n];
        List<MpscTestSupport.VirtualTask<Void>> members = new ArrayList<>();
        MpscTestSupport.VirtualTask.run(() -> {
            for (int k = 0; k < n; k += 2) {
                members.add(ringMember(k, ring, token));
            }
        }).join();
        for (int k = 1; k < n; k += 2) {
            members.add(ringMember(k, ring, token));
        }
        token.set(0);
        LockSupport.unpark(ring[0]);
        for (var m : members) {
            m.join();
        }
    }

    private static MpscTestSupport.VirtualTask<Void> ringMember(int me, Thread[] ring,
                                                                 AtomicInteger token) {
        int next = (me + 1) % ring.length;
        var member = MpscTestSupport.VirtualTask.run(() -> {
            for (int i = 0; i < YIELDS; i++) {
                while (token.get() != me) {
                    LockSupport.park();
                }
                yieldOnce(i);
                token.set(next);
                LockSupport.unpark(ring[next]);
            }
        });
        ring[me] = member.thread;
        return member;
    }
}
