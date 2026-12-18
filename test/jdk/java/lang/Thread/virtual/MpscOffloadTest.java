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
 * @test id=mpsc
 * @summary MPSC scheduler: a blocking operation that waits runs on an offload pool thread
 *          and leaves its carrier free; operations that do not wait start no pool thread
 * @requires vm.continuations & os.family == "linux"
 * @modules java.base/jdk.internal.misc jdk.jfr
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=17
 *                    -Djdk.virtualThreadScheduler.mpscOffloadKeepAliveMillis=1000 MpscOffloadTest
 */

/*
 * @test id=mpsc-cap1
 * @summary A pool of one thread, which never exits for being idle: it is free again after
 *          each way a section can end
 * @requires vm.continuations & os.family == "linux"
 * @modules java.base/jdk.internal.misc jdk.jfr
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=2
 *                    -Djdk.virtualThreadScheduler.mpscOffloadKeepAliveMillis=3600000 MpscOffloadTest
 */

/*
 * @test id=mpsc-nopool
 * @summary maxPoolSize = parallelism: no pool thread, operations wait on the carrier
 * @requires vm.continuations & os.family == "linux"
 * @modules java.base/jdk.internal.misc jdk.jfr
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=1 MpscOffloadTest
 */

/*
 * @test id=fjp
 * @summary ForkJoinPool, the control: the same outcomes
 * @requires vm.continuations & os.family == "linux"
 * @modules java.base/jdk.internal.misc jdk.jfr
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider
 *                    -Djdk.virtualThreadScheduler.parallelism=1 MpscOffloadTest
 */

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import jdk.internal.misc.Blocker;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import jdk.test.lib.Utils;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.lib.thread.VThreadPinner;
import jdk.test.lib.thread.VThreadRunner;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MpscOffloadTest {
    private static final boolean MPSC = MpscTestSupport.MPSC;
    private static final boolean MODE4 = MPSC && System.getProperty("jdk.pollerMode", "4").equals("4");
    private static final int CAP = MpscTestSupport.POOL_CAP;
    private static final long KEEP_ALIVE_MS = MpscTestSupport.KEEP_ALIVE_MS;
    // more than a pipe holds: 16 pages, 64 KiB with 4 KiB pages, 1 MiB with 64 KiB pages,
    // and at most /proc/sys/fs/pipe-max-size (1 MiB by default) after F_SETPIPE_SZ
    private static final int MORE_THAN_A_PIPE = 2 * 1024 * 1024;

    /** Whether an operation that waits leaves the only carrier free. */
    private static boolean waitFreesTheCarrier() {
        return !MPSC || CAP > 0;
    }

    // ---- an operation that waits does not hold the carrier ----

    /**
     * A select with nothing ready, a lock that another process holds and an "rws" write of
     * more than a pipe holds to a FIFO each leave the only carrier free while they wait, and
     * complete once released.
     */
    @Test
    void waitingOperationsFreeTheCarrier() throws Exception {
        assumeTrue(waitFreesTheCarrier(), "needs an offload pool");
        try (HeldSelect select = HeldSelect.start()) {
            MpscTestSupport.assertCarrierFree("a select that waits");
            assertEquals(0, select.release());
        }

        Path f = Files.createTempFile(Path.of("."), "lock", ".bin");
        Process holder = ProcessTools.createTestJavaProcessBuilder(
                LockHolder.class.getName(), f.toString()).start();
        FileChannel fc = FileChannel.open(f, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            var lines = new BufferedReader(new InputStreamReader(holder.getInputStream()));
            assertEquals("locked", lines.readLine());
            var lock = MpscTestSupport.startCall(() -> {
                try (FileLock l = fc.lock(0, 1, false)) {
                    return l.isValid();
                }
            });
            MpscTestSupport.assertCarrierFree("a lock that another process holds");
            if (!lock.thread.isAlive()) {
                fail("the lock request ended while another process holds the lock: " + lock.join());
            }
            holder.getOutputStream().close();   // the holder exits, and its lock goes
            assertTrue(lock.join());
            assertEquals(0, holder.waitFor());
        } finally {
            // a lock request that still waits ends before the channel closes
            holder.destroyForcibly().waitFor();
            fc.close();
        }

        Path fifo = MpscTestSupport.mkfifo();
        // "rws" opens the FIFO read-write, which does not wait for a reader; the read-only
        // open then finds a writer, and its reads end once out is closed
        try (RandomAccessFile out = new RandomAccessFile(fifo.toFile(), "rws");
             FileInputStream in = new FileInputStream(fifo.toFile())) {
            FutureTask<Long> drain;
            try {
                var write = MpscTestSupport.runCall(() -> out.write(new byte[MORE_THAN_A_PIPE]));
                try {
                    MpscTestSupport.assertCarrierFree("an rws write to a full FIFO");
                    if (!write.thread.isAlive()) {
                        write.join();   // the write's failure, if it ended with one
                        assumeTrue(false, "the FIFO took the whole write");
                    }
                } finally {
                    drain = startDrain(in);
                }
                write.joinWithin("the rws write did not complete as the FIFO was read");
            } finally {
                out.close();
            }
            long read = drain.get(MpscTestSupport.DEADLINE_MS, TimeUnit.MILLISECONDS);
            assertEquals(MORE_THAN_A_PIPE, read);
        }
    }

    /** Reads the stream to its end in a platform thread; the result is the bytes read. */
    private static FutureTask<Long> startDrain(InputStream in) {
        var drain = new FutureTask<Long>(() -> in.transferTo(OutputStream.nullOutputStream()));
        Thread.ofPlatform().daemon().start(drain);
        return drain;
    }

    /** Holds a lock on the first byte of args[0] until its stdin ends. */
    public static final class LockHolder {
        public static void main(String[] args) throws Exception {
            try (FileChannel fc = FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE);
                 var lock = fc.lock(0, 1, false)) {
                System.out.println("locked");
                System.out.flush();
                while (System.in.read() >= 0) { }
            }
        }
    }

    /**
     * An interrupt ends a select that waits, with the interrupt status set, as on FJP. The
     * wait shows as the only carrier being free, so not with no pool.
     */
    @Test
    void interruptEndsAWaitingSelect() throws Exception {
        assumeTrue(waitFreesTheCarrier(), "needs an offload pool");
        try (Selector sel = Selector.open()) {
            var select = MpscTestSupport.startCall(() -> {
                int n = sel.select();
                return Thread.currentThread().isInterrupted() ? n : -1;
            });
            MpscTestSupport.assertCarrierFree("a select that waits");
            select.thread.interrupt();
            assertEquals(0, select.join(), "select returned without the interrupt status");
            assertTrue(sel.isOpen());
        }
    }

    /**
     * A pinned thread's socket read returns the byte written. Not in Mode 2, ForkJoinPool's
     * default, whose pollers are virtual threads that the pinned reader keeps off the only
     * carrier.
     */
    @Test
    void pinnedSocketRead() throws Exception {
        assumeTrue(MODE4, "MPSC, Mode 4");
        try (var pair = MpscTestSupport.SocketPair.open()) {
            var reader = MpscTestSupport.VirtualTask.start(() -> {
                int[] b = new int[1];
                VThreadPinner.runPinned(() -> b[0] = pair.in().read());
                return b[0];
            });
            MpscTestSupport.awaitParked(reader.thread);
            pair.out().write(9);
            assertEquals(9, reader.join());
        }
        MpscTestSupport.assertRunsNow("a new thread after the pinned read");
    }

    // ---- operations that do not wait start no pool thread ----

    /**
     * Subprocess pipe writes with room and reads, selects with a key ready, locks nobody
     * else holds, synchronous writes and syncs of a file on a local filesystem, and plain
     * yields, also after a pinned thread's select that waited, start no pool thread. A
     * select that waits starts one.
     */
    @Test
    void operationsThatDoNotWaitStartNoPoolThread() throws Exception {
        assumeTrue(MPSC && CAP > 0 && KEEP_ALIVE_MS <= 2_000, "MPSC, a pool, a short keep-alive");
        assumeTrue(FlightRecorder.isAvailable(), "JFR");
        Path dir = localDir();
        Path file = (dir != null) ? Files.createTempFile(dir, "disk", ".bin") : null;
        Path lockFile = Files.createTempFile(Path.of("."), "lock", ".bin");
        Process cat = new ProcessBuilder("cat").start();
        Pipe pipe = Pipe.open();
        try (FileChannel fc = (file != null) ? FileChannel.open(file, StandardOpenOption.READ,
                     StandardOpenOption.WRITE, StandardOpenOption.DSYNC) : null;
             RandomAccessFile raf = (file != null) ? new RandomAccessFile(file.toFile(), "rwd") : null;
             FileChannel lockChannel = FileChannel.open(lockFile, StandardOpenOption.READ,
                     StandardOpenOption.WRITE);
             Selector readySelector = Selector.open();
             var source = pipe.source();
             var sink = pipe.sink()) {
            source.configureBlocking(false);
            source.register(readySelector, SelectionKey.OP_READ);
            sink.write(ByteBuffer.wrap(new byte[] { 1 }));
            if (file == null) {
                System.err.println("no local filesystem: synchronous file I/O not checked");
            }

            // a file's kind is read in a section, at its first synchronous operation
            if (fc != null) {
                VThreadRunner.run(() -> {
                    fc.force(true);
                    raf.getFD().sync();
                });
            }
            MpscTestSupport.awaitNoPoolThreads();

            List<String> started = poolThreadsStartedDuring(() -> {
                VThreadRunner.run(() -> {
                    echoLines(cat, 100);
                    for (int i = 0; i < 500; i++) {
                        assertEquals(1, readySelector.select());
                        readySelector.selectedKeys().clear();
                    }
                    for (int i = 0; i < 200; i++) {
                        lockChannel.lock(0, 1, (i & 1) == 0).release();
                    }
                    if (fc != null) {
                        for (int i = 0; i < 100; i++) {
                            assertEquals(8, fc.write(ByteBuffer.allocate(8).putLong(0, i), 0));
                            fc.force(true);
                            raf.seek(8);
                            raf.write(i);
                            raf.getFD().sync();
                        }
                    }
                    for (int i = 0; i < 1000; i++) {
                        Thread.yield();
                    }
                });
                // a pinned thread's select that waits runs on its carrier; its yields after
                try (Selector sel = Selector.open()) {
                    VThreadRunner.run(() -> {
                        VThreadPinner.runPinned(() -> sel.select(1));
                        for (int i = 0; i < 1000; i++) {
                            Thread.yield();
                        }
                    });
                }
            });
            assertEquals(List.of(), started, "operations that do not wait started pool threads");
            if (fc != null) {
                assertEquals(99, ByteBuffer.wrap(Files.readAllBytes(file)).getLong(0));
            }

            List<String> control = poolThreadsStartedDuring(() -> {
                try (HeldSelect select = HeldSelect.start()) {
                    MpscTestSupport.assertRunsNow("a new thread while a select waits");
                    select.release();
                }
            });
            assertFalse(control.isEmpty(), "control: a select that waited started no pool thread");
        } finally {
            cat.destroyForcibly().waitFor();
            if (file != null) {
                Files.delete(file);
            }
        }
    }

    /** Writes count lines to the child cat, reading each one back before the next. */
    private static void echoLines(Process cat, int count) throws IOException {
        OutputStream toCat = cat.getOutputStream();
        InputStream fromCat = cat.getInputStream();
        byte[] line = "0123456789abcdef0123456789abcdef0123456789abcdef012345678901234\n".getBytes();
        for (int i = 0; i < count; i++) {
            toCat.write(line);
            toCat.flush();
            assertArrayEquals(line, fromCat.readNBytes(line.length));
        }
    }

    /**
     * Writes to System.out, in a child JVM whose stdout is /dev/null or a pipe, record one
     * jdk.FileWrite event each, with the write's size, and start no pool thread: to a pipe
     * a write with room does not wait; to /dev/null a no-wait write is taken where the
     * kernel takes one (elsewhere the write is a Blocker section).
     */
    @Test
    void stdoutWritesStartNoPoolThread() throws Exception {
        assumeTrue(MPSC && CAP > 0 && KEEP_ALIVE_MS <= 2_000, "MPSC, a pool, a short keep-alive");
        assumeTrue(FlightRecorder.isAvailable(), "JFR");
        for (String target : List.of("discard", "pipe")) {
            ProcessBuilder pb = ProcessTools.createTestJavaProcessBuilder(
                    "-esa",
                    "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED",
                    "--enable-native-access=ALL-UNNAMED",
                    "-Djava.library.path=" + System.getProperty("java.library.path"),
                    "-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider",
                    "-Djdk.virtualThreadScheduler.useMpsc=true",
                    "-Djdk.virtualThreadScheduler.parallelism=1",
                    "-Djdk.virtualThreadScheduler.maxPoolSize=17",
                    "-Djdk.virtualThreadScheduler.mpscOffloadKeepAliveMillis=1000",
                    "-Dtest.timeout.factor=" + Utils.TIMEOUT_FACTOR,
                    StdoutWriter.class.getName(), target);
            if (target.equals("discard")) {
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            }
            OutputAnalyzer output = ProcessTools.executeProcess(pb);
            output.shouldHaveExitValue(0);
            output.stderrShouldContain("RESULT PASS " + target);
        }
    }

    /** Writes to System.out, the child JVM of stdoutWritesStartNoPoolThread. */
    public static final class StdoutWriter {
        public static void main(String[] args) throws Exception {
            String target = args[0];
            boolean noWait = target.equals("pipe") || MpscTestSupport.kernelTakesNoWaitWrites(1);
            // less than a page in all to a pipe, which then never fills
            int[] sizes = target.equals("pipe")
                    ? new int[] { 1, 100, 127, 128, 1000, 7 }
                    : new int[] { 1, 100, 8191, 8192, 65536, MORE_THAN_A_PIPE, 7 };
            // System.out reads its fd's kind in a section, at its first write on a carrier
            VThreadRunner.run(() -> {
                System.out.write('\n');
                System.out.flush();
            });
            MpscTestSupport.awaitNoPoolThreads();

            Path file = Files.createTempFile(Path.of("."), "stdout", ".jfr");
            Thread writer;
            try (Recording r = new Recording()) {
                r.enable("jdk.ThreadStart");
                r.enable("jdk.FileWrite").withThreshold(Duration.ZERO);
                r.start();
                var task = MpscTestSupport.VirtualTask.run(() -> {
                    for (int n : sizes) {
                        System.out.write(new byte[n]);
                        System.out.flush();
                    }
                });
                writer = task.thread;
                task.join();
                r.stop();
                r.dump(file);
            }
            List<RecordedEvent> events = RecordingFile.readAllEvents(file);
            List<String> started = poolThreadsStarted(events);
            if (noWait) {
                check(started.isEmpty(), "writes to System.out started pool threads: " + started);
            } else {
                System.err.println("the kernel refuses no-wait writes to /dev/null: pool threads not checked");
            }
            List<Long> written = events.stream()
                    .filter(e -> e.getEventType().getName().equals("jdk.FileWrite"))
                    .filter(e -> e.getThread() != null
                            && e.getThread().getJavaThreadId() == writer.threadId())
                    .sorted(Comparator.comparing(RecordedEvent::getStartTime))
                    .map(e -> e.getLong("bytesWritten"))
                    .toList();
            List<Long> expected = Arrays.stream(sizes).mapToObj(n -> (long) n).toList();
            check(written.equals(expected), "bytesWritten of the writer's jdk.FileWrite events "
                    + written + ", expected " + expected);

            // writes the kernel refuses to take without waiting may have started one, which
            // the control's select could reuse
            MpscTestSupport.awaitNoPoolThreads();
            List<String> control = poolThreadsStartedDuring(() -> {
                try (HeldSelect select = HeldSelect.start()) {
                    MpscTestSupport.assertRunsNow("a new thread while a select waits");
                    select.release();
                }
            });
            check(!control.isEmpty(), "control: a select that waited started no pool thread");
            System.err.println("RESULT PASS " + target);
        }

        private static void check(boolean ok, String what) {
            if (!ok) {
                throw new AssertionError(what);
            }
        }
    }

    // ---- the pool's bound and keep-alive ----

    /**
     * A burst of as many selects as the pool's bound waits on that many pool threads and
     * leaves the only carrier free; one more select, of 1 ms, waits on the carrier, the
     * pool stays within its bound, and all complete once woken.
     */
    @Test
    void aBurstIsServedAndThePoolStaysBounded() throws Exception {
        assumeTrue(MPSC && CAP > 0 && CAP <= 16, "MPSC, a small pool");
        List<HeldSelect> burst = new ArrayList<>();
        try {
            for (int i = 0; i < CAP; i++) {
                burst.add(HeldSelect.start());
            }
            awaitPoolSize(CAP);
            MpscTestSupport.assertCarrierFree("a burst of " + CAP + " selects waits");

            try (Selector sel = Selector.open()) {
                assertEquals(0, MpscTestSupport.VirtualTask.start(() -> sel.select(1)).join());
            }
            assertTrue(MpscTestSupport.poolThreads().size() <= CAP,
                    "the pool went past its bound: " + MpscTestSupport.poolThreads());
            for (HeldSelect s : burst) {
                assertEquals(0, s.release());
            }
        } finally {
            for (HeldSelect s : burst) {
                s.close();
            }
        }
        assertTrue(MpscTestSupport.poolThreads().size() <= CAP,
                "the pool went past its bound: " + MpscTestSupport.poolThreads());
        try (HeldSelect select = HeldSelect.start()) {
            MpscTestSupport.assertCarrierFree("a select after the burst");
        }
    }

    /** A burst's pool threads exit after the keep-alive; then a select that waits still moves. */
    @Test
    void idlePoolThreadsExitAfterTheKeepAlive() throws Exception {
        assumeTrue(MPSC && CAP >= 8 && KEEP_ALIVE_MS <= 2_000, "MPSC, room for 8, a short keep-alive");
        List<HeldSelect> burst = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                burst.add(HeldSelect.start());
            }
            awaitPoolSize(8);
        } finally {
            for (HeldSelect s : burst) {
                s.close();
            }
        }
        MpscTestSupport.awaitNoPoolThreads();
        try (HeldSelect select = HeldSelect.start()) {
            MpscTestSupport.assertCarrierFree("a select after the pool emptied");
        }
    }

    /** No pool allowed: a select that waits 1 ms does so on the carrier, and completes. */
    @Test
    void noPoolWaitsOnTheCarrier() throws Exception {
        assumeTrue(MPSC && CAP == 0, "maxPoolSize = parallelism");
        try (Selector sel = Selector.open()) {
            assertEquals(0, MpscTestSupport.VirtualTask.start(() -> sel.select(1)).join());
        }
        assertEquals(List.of(), MpscTestSupport.poolThreads());
        MpscTestSupport.assertRunsNow("a new thread after the select");
    }

    // ---- the pool thread is free again after each way a section ends ----

    /**
     * With one pool thread: a section in which the thread parks, a section ended while
     * pinned and followed by a yield, and one ended while pinned at the end of the thread
     * each leave the pool thread free for the next select that waits. Each section first
     * holds the thread it runs on until the only carrier is seen free: it moved.
     */
    @Test
    void thePoolThreadIsFreeAfterEachSectionEnd() throws Exception {
        assumeTrue(MPSC && CAP == 1 && KEEP_ALIVE_MS >= 3_600_000L,
                "MPSC, a pool of one thread that does not exit when idle");
        assertPoolThreadFree("first");

        SectionHold hold = new SectionHold();
        CountDownLatch parking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var parker = MpscTestSupport.VirtualTask.run(() -> {
            boolean attempted = Blocker.begin();
            try {
                hold.hold();
                parking.countDown();
                release.await();
            } finally {
                Blocker.end(attempted);
            }
        });
        try {
            hold.assertMoved("a section that parks");
            MpscTestSupport.await(parking, "the section did not go on");
            MpscTestSupport.awaitParked(parker.thread);
        } finally {
            release.countDown();
        }
        parker.join();
        assertPoolThreadFree("after a section in which the thread parked");

        SectionHold hold2 = new SectionHold();
        var endedPinned = MpscTestSupport.VirtualTask.run(() -> {
            boolean attempted = Blocker.begin();
            VThreadPinner.runPinned(() -> {
                hold2.hold();
                Blocker.end(attempted);
            });
            Thread.yield();
        });
        hold2.assertMoved("a section ended pinned");
        endedPinned.join();
        assertPoolThreadFree("after a section ended pinned, then a yield");

        SectionHold hold3 = new SectionHold();
        var endedPinnedAtTheEnd = MpscTestSupport.VirtualTask.run(() -> {
            boolean attempted = Blocker.begin();
            VThreadPinner.runPinned(() -> {
                hold3.hold();
                Blocker.end(attempted);
            });
        });
        hold3.assertMoved("a section ended pinned at the end of the thread");
        endedPinnedAtTheEnd.join();
        assertPoolThreadFree("after a section ended pinned at the end of the thread");
    }

    /**
     * Held in a section: the section's thread waits pinned, which holds the thread the
     * section runs on, until the only carrier is seen free.
     */
    private static final class SectionHold {
        private final CountDownLatch holding = new CountDownLatch(1);
        private final CountDownLatch seen = new CountDownLatch(1);

        /** Called in the section. */
        void hold() throws InterruptedException {
            VThreadPinner.runPinned(() -> {
                holding.countDown();
                seen.await();
            });
        }

        /** Fails unless the only carrier is free while the section holds; then lets it go on. */
        void assertMoved(String what) throws Exception {
            try {
                MpscTestSupport.await(holding, what + ": not held");
                MpscTestSupport.assertCarrierFree(what + " that holds its thread");
            } finally {
                seen.countDown();
            }
        }
    }

    /** An interrupted idle pool thread clears its interrupt status, parks again and serves. */
    @Test
    void anInterruptedIdlePoolThreadParksAgain() throws Exception {
        assumeTrue(MPSC && CAP == 1 && KEEP_ALIVE_MS >= 3_600_000L,
                "MPSC, a pool of one thread that does not exit when idle");
        assertPoolThreadFree("first");
        List<Thread> pool = MpscTestSupport.poolThreads();
        assertEquals(1, pool.size(), pool.toString());
        Thread worker = pool.get(0);
        awaitIdle(worker);
        worker.interrupt();
        awaitIdle(worker);
        assertPoolThreadFree("after its interrupt");
        assertEquals(List.of(worker), MpscTestSupport.poolThreads());
    }

    /** Waits until the pool thread is idle: parked, with no interrupt status. */
    private static void awaitIdle(Thread worker) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MpscTestSupport.DEADLINE_MS);
        while (worker.isInterrupted() || (worker.getState() != Thread.State.WAITING
                && worker.getState() != Thread.State.TIMED_WAITING)) {
            assertTrue(System.nanoTime() - end < 0 && worker.isAlive(), worker + " not idle: "
                    + worker.getState() + ", interrupted=" + worker.isInterrupted());
            Thread.sleep(1);
        }
    }

    // ---- jdk.FileWrite ----

    /** With jdk.FileWrite enabled, each write to a subprocess pipe records one event with its size. */
    @Test
    void pipeWritesRecordOneFileWriteEach() throws Exception {
        assumeTrue(FlightRecorder.isAvailable(), "JFR");
        int[] sizes = { 1, 100, 8191, 8192, 65536, MORE_THAN_A_PIPE, 7 };
        Path file = Files.createTempFile(Path.of("."), "filewrite", ".jfr");
        Process cat = new ProcessBuilder("cat").redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        Thread writer;
        try (Recording r = new Recording()) {
            r.enable("jdk.FileWrite").withThreshold(Duration.ZERO);
            r.start();
            var task = MpscTestSupport.VirtualTask.run(() -> {
                try (OutputStream in = cat.getOutputStream()) {
                    for (int n : sizes) {
                        in.write(new byte[n]);
                        in.flush();
                    }
                }
            });
            writer = task.thread;
            task.join();
            r.stop();
            r.dump(file);
        }
        assertEquals(0, cat.waitFor());
        List<Long> written = RecordingFile.readAllEvents(file).stream()
                .filter(e -> e.getEventType().getName().equals("jdk.FileWrite"))
                .filter(e -> e.getThread() != null && e.getThread().getJavaThreadId() == writer.threadId())
                .sorted(Comparator.comparing(RecordedEvent::getStartTime))
                .map(e -> e.getLong("bytesWritten"))
                .toList();
        List<Long> expected = Arrays.stream(sizes).mapToObj(n -> (long) n).toList();
        assertEquals(expected, written, "bytesWritten of the writer's jdk.FileWrite events, in order");
    }

    /** A pinned thread's select that waits is recorded as a jdk.VirtualThreadPinned event. */
    @Test
    void aPinnedSelectThatWaitsIsRecorded() throws Exception {
        assumeTrue(MPSC && CAP > 0, "MPSC with a pool");
        assumeTrue(FlightRecorder.isAvailable(), "JFR");
        Path file = Files.createTempFile(Path.of("."), "pinned", ".jfr");
        Thread selecting;
        try (Recording r = new Recording(); Selector sel = Selector.open()) {
            r.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ZERO);
            r.start();
            // nothing is ready: the select waits its 1 ms on the carrier
            var task = MpscTestSupport.VirtualTask.run(() -> VThreadPinner.runPinned(() -> sel.select(1)));
            selecting = task.thread;
            task.join();
            r.stop();
            r.dump(file);
        }
        List<RecordedEvent> events = RecordingFile.readAllEvents(file).stream()
                .filter(e -> e.getEventType().getName().equals("jdk.VirtualThreadPinned"))
                .filter(e -> e.getThread() != null && e.getThread().getJavaThreadId() == selecting.threadId())
                .toList();
        assertEquals(1, events.size(), events.toString());
        assertEquals("Blocking operation", events.get(0).getString("blockingOperation"));
    }

    // ---- helpers ----

    /** A virtual thread in a select with nothing ready, until its selector is woken up. */
    private record HeldSelect(Selector selector, MpscTestSupport.VirtualTask<Integer> task)
            implements AutoCloseable {

        /** Starts the select and returns once the thread is about to call it. */
        static HeldSelect start() throws Exception {
            Selector sel = Selector.open();
            return new HeldSelect(sel, MpscTestSupport.startCall(sel::select));
        }

        /** Wakes the select up and returns its result. */
        int release() throws Exception {
            selector.wakeup();
            int n = task.join();
            selector.close();
            return n;
        }

        @Override
        public void close() throws Exception {
            if (selector.isOpen()) {
                release();
            }
        }
    }

    /**
     * With one carrier and a pool of one: fails unless a select that waits leaves the
     * carrier free by the deadline. The pool thread is free again once the thread it ran
     * has unmounted from it, which can be after that thread was woken, ran on its carrier
     * and ended; a select made before then waits on the carrier, as at the cap. So a
     * select that does not leave the carrier within its wait is woken up, and the next
     * one is given twice as long.
     */
    private static void assertPoolThreadFree(String what) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MpscTestSupport.DEADLINE_MS);
        long wait = 10;
        String failure;
        do {
            try (HeldSelect select = HeldSelect.start()) {
                failure = MpscTestSupport.carrierFree(wait);
            }
            long left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
            wait = Math.max(1, Math.min(2 * wait, left));
        } while (failure != null && System.nanoTime() - end < 0);
        if (failure != null) {
            fail(what + ": a select that waits: " + failure);
        }
    }

    /** Waits until the pool has the given number of threads alive. */
    private static void awaitPoolSize(int size) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MpscTestSupport.DEADLINE_MS);
        while (MpscTestSupport.poolThreads().size() < size) {
            assertTrue(System.nanoTime() - end < 0, "pool threads: " + MpscTestSupport.poolThreads());
            Thread.sleep(1);
        }
    }

    /** The names of the pool threads started while the action ran, from jdk.ThreadStart. */
    private static List<String> poolThreadsStartedDuring(VThreadRunner.ThrowingRunnable<Exception> action)
            throws Exception {
        Path file = Files.createTempFile(Path.of("."), "starts", ".jfr");
        try (Recording r = new Recording()) {
            r.enable("jdk.ThreadStart");
            r.start();
            action.run();
            r.stop();
            r.dump(file);
        }
        return poolThreadsStarted(RecordingFile.readAllEvents(file));
    }

    private static List<String> poolThreadsStarted(List<RecordedEvent> events) {
        return events.stream()
                .filter(e -> e.getEventType().getName().equals("jdk.ThreadStart"))
                .map(e -> e.getThread("thread").getJavaName())
                .filter(n -> n != null && n.startsWith(MpscTestSupport.POOL_THREAD))
                .toList();
    }

    /**
     * A directory on a local filesystem: /dev/shm if tmpfs, else the test's directory if of a
     * common local type, else null.
     */
    private static Path localDir() throws IOException {
        Path shm = Path.of("/dev/shm");
        if (Files.isDirectory(shm) && Files.getFileStore(shm).type().equals("tmpfs")) {
            return shm;
        }
        Path dot = Path.of(".");
        String type = Files.getFileStore(dot).type();
        return List.of("ext2", "ext3", "ext4", "xfs", "btrfs", "tmpfs").contains(type) ? dot : null;
    }
}
