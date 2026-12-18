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
 * @summary MPSC scheduler: a reader on a carrier that always has another thread to run
 *          still receives its bytes
 * @requires vm.continuations
 * @library /test/lib
 * @run junit/othervm -esa -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1 MpscIoFairnessTest
 */

/*
 * @test id=mode1
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm -esa -Djdk.virtualThreadScheduler.useMpsc=true -Djdk.pollerMode=1
 *                    -Djdk.virtualThreadScheduler.parallelism=1 MpscIoFairnessTest
 */

/*
 * @test id=mode2
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm -esa -Djdk.virtualThreadScheduler.useMpsc=true -Djdk.pollerMode=2
 *                    -Djdk.virtualThreadScheduler.parallelism=1 MpscIoFairnessTest
 */

/*
 * @test id=no-interval
 * @summary The poll interval never expires: a poll that fills its event array is followed
 *          by another, and a lone yielder still lets the carrier poll
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.useMpsc=true -Djdk.pollerMode=4
 *                    -Djdk.virtualThreadScheduler.mpscMaxPollIntervalMicros=3600000000
 *                    -Djdk.virtualThreadScheduler.parallelism=1 MpscIoFairnessTest
 */

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import jdk.test.lib.thread.VThreadPinner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MpscIoFairnessTest {
    private static final int ROUNDS = 100;
    private static final String POLL_INTERVAL =
            System.getProperty("jdk.virtualThreadScheduler.mpscMaxPollIntervalMicros");

    /** Threads that keep the only carrier busy until stopped. */
    private interface Load extends AutoCloseable {
        @Override
        void close() throws Exception;
    }

    /** One thread that yields until stopped: it is alone in the carrier's queue. */
    private static Load loneYielder() {
        AtomicBoolean stop = new AtomicBoolean();
        var yielder = MpscTestSupport.VirtualTask.run(() -> {
            while (!stop.get()) {
                Thread.yield();
            }
        });
        return () -> {
            stop.set(true);
            yielder.join();
        };
    }

    /**
     * Two threads that unpark each other and park until stopped: the carrier's queue
     * never empties.
     */
    private static Load wakeChain() {
        AtomicBoolean stop = new AtomicBoolean();
        Thread[] chain = new Thread[2];
        CountDownLatch named = new CountDownLatch(1);
        List<MpscTestSupport.VirtualTask<Void>> tasks = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            int other = 1 - k;
            var task = MpscTestSupport.VirtualTask.run(() -> {
                named.await();
                while (!stop.get()) {
                    LockSupport.unpark(chain[other]);
                    LockSupport.park();
                }
                LockSupport.unpark(chain[other]);
            });
            chain[k] = task.thread;
            tasks.add(task);
        }
        named.countDown();
        return () -> {
            stop.set(true);
            for (Thread t : chain) {
                LockSupport.unpark(t);
            }
            for (var t : tasks) {
                t.join();
            }
        };
    }

    /**
     * ROUNDS round trips: this thread waits until the reader is parked in its read,
     * writes a byte, and reads it back from the reader, which echoes it. Without timedRead
     * the reader's wait has no timer, so a lost readiness wakeup fails its round at this
     * thread's echo timeout. With timedRead the reads have a timeout, longer than that
     * echo timeout: the case checks that timed reads get their bytes, not what ended their
     * wait (a read whose timer fires reads again).
     */
    private static void echoRounds(Load load, boolean timedRead) throws Exception {
        try (load; var pair = MpscTestSupport.SocketPair.open()) {
            if (timedRead) {
                pair.readerSide().setSoTimeout((int) (3 * MpscTestSupport.DEADLINE_MS));
            }
            pair.writerSide().setSoTimeout((int) MpscTestSupport.DEADLINE_MS);
            // the first failure on either side; it closes the pair, which ends the other's read
            var failure = new AtomicReference<Throwable>();
            var reader = MpscTestSupport.VirtualTask.run(() -> {
                try {
                    InputStream in = pair.in();
                    OutputStream echo = pair.readerSide().getOutputStream();
                    for (int i = 0; i < ROUNDS; i++) {
                        int b = in.read();
                        assertEquals(i, b);
                        echo.write(b);
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                    pair.close();
                    throw e;
                }
            });
            try {
                InputStream echoed = pair.writerSide().getInputStream();
                for (int i = 0; i < ROUNDS; i++) {
                    MpscTestSupport.awaitParked(reader.thread);
                    pair.out().write(i);
                    assertEquals(i, echoed.read(), "round " + i);
                }
            } catch (Throwable e) {
                failure.compareAndSet(null, e);
                pair.close();
                throw rethrow(failure.get());
            }
            reader.join();
        }
    }

    private static Exception rethrow(Throwable e) {
        if (e instanceof Error error) {
            throw error;
        }
        return (e instanceof Exception x) ? x : new RuntimeException(e);
    }

    /**
     * A reader started after a lone yielder receives every byte: the yielder's carrier
     * polls when it requeues the yielder.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void testReaderBehindALoneYielder(boolean timedRead) throws Exception {
        echoRounds(loneYielder(), timedRead);
    }

    /**
     * A reader started after a wake chain receives every byte: its carrier's queue never
     * empties, and the carrier polls when the poll interval expires.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void testReaderBehindAWakeChain(boolean timedRead) throws Exception {
        assumeTrue(POLL_INTERVAL == null, "needs the default poll interval");
        echoRounds(wakeChain(), timedRead);
    }

    /**
     * On the only carrier, held by a pinned thread while 200 fds become ready, so that its
     * first poll after the release fills the event array. Each served reader yields until
     * all are served: the queue never empties, and the poll interval never expires, so
     * only the poll that follows a full one serves the rest.
     */
    @Test
    void testFullPollIsFollowedByAnother() throws Exception {
        assumeTrue(POLL_INTERVAL != null
                && Long.parseLong(POLL_INTERVAL) >= 3_600_000_000L, "needs no interval poll");
        int count = 200;
        var pairs = new ArrayList<MpscTestSupport.SocketPair>();
        var readers = new ArrayList<MpscTestSupport.VirtualTask<Void>>();
        CountDownLatch served = new CountDownLatch(count);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean stop = new AtomicBoolean();
        // a reader's failure, which releases this thread from its wait for the readers
        var failure = new AtomicReference<Throwable>();
        MpscTestSupport.VirtualTask<Void> holder;
        try {
            for (int i = 0; i < count; i++) {
                pairs.add(MpscTestSupport.SocketPair.open());
            }
            for (var pair : pairs) {
                readers.add(MpscTestSupport.VirtualTask.run(() -> {
                    try {
                        assertEquals(42, pair.in().read());
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                        while (served.getCount() > 0) {
                            served.countDown();
                        }
                        throw e;
                    }
                    served.countDown();
                    while (served.getCount() > 0 && !stop.get()) {
                        Thread.yield();
                    }
                }));
            }
            for (var reader : readers) {
                MpscTestSupport.awaitParked(reader.thread);
            }
            holder = MpscTestSupport.VirtualTask.run(() -> VThreadPinner.runPinned(release::await));
            MpscTestSupport.awaitParked(holder.thread);
            for (var pair : pairs) {
                pair.out().write(42);
            }
            release.countDown();
            assertTrue(served.await(MpscTestSupport.DEADLINE_MS, TimeUnit.MILLISECONDS),
                    () -> served.getCount() + " readers not served");
        } catch (Throwable e) {
            // a reader that failed first, e.g. before it parked, is the cause
            failure.compareAndSet(null, e);
            throw rethrow(failure.get());
        } finally {
            release.countDown();
            stop.set(true);
            for (var pair : pairs) {
                pair.close();
            }
        }
        if (failure.get() != null) {
            throw rethrow(failure.get());
        }
        holder.join();
        for (var reader : readers) {
            reader.join();
        }
    }
}
