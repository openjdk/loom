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
 * @summary MPSC scheduler, Mode 4: a subprocess pipe read or write that waits parks its
 *          thread, and the operation's outcome is as on ForkJoinPool
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=17 MpscPipeWaitTest
 */

/*
 * @test id=mpsc-p4
 * @summary Parallelism 4: readers on several carriers, with stealing
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=4
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=20 MpscPipeWaitTest
 */

/*
 * @test id=mpsc-nopool
 * @summary No pool thread allowed: the waits still leave the only carrier free
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=1 MpscPipeWaitTest
 */

/*
 * @test id=mpsc-mode2
 * @summary Mode 2, no local poller: the waits are Blocker sections on the offload pool
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.useMpsc=true -Djdk.pollerMode=2
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=17 MpscPipeWaitTest
 */

/*
 * @test id=fjp
 * @summary ForkJoinPool, the control
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm/native -esa --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.parallelism=1 MpscPipeWaitTest
 */

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import jdk.test.lib.thread.VThreadPinner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MpscPipeWaitTest {
    private static final boolean MPSC = MpscTestSupport.MPSC;
    private static final boolean MODE4 = MPSC && System.getProperty("jdk.pollerMode", "4").equals("4");
    private static final int PARALLELISM = MpscTestSupport.PARALLELISM;
    private static final int CAP = MpscTestSupport.POOL_CAP;
    // more than a pipe holds: 16 pages, 64 KiB with 4 KiB pages, 1 MiB with 64 KiB pages,
    // and at most /proc/sys/fs/pipe-max-size (1 MiB by default) after F_SETPIPE_SZ
    private static final int MORE_THAN_A_PIPE = 2 * 1024 * 1024;
    // a Mode 4 pipe write parks between no-wait attempts, which the kernel may refuse
    private static final boolean NO_WAIT_PIPE_WRITES =
            MODE4 && MpscTestSupport.kernelTakesNoWaitPipeWrites();

    private final List<Process> children = new ArrayList<>();

    // a signal, not Process.destroyForcibly, which would also close the child's stdin and
    // so wait for a writer that holds the stream
    @AfterEach
    void cleanup() throws Exception {
        for (Process p : children) {
            p.toHandle().destroyForcibly();
            p.waitFor(MpscTestSupport.DEADLINE_MS, TimeUnit.MILLISECONDS);
        }
        children.clear();
    }

    private Process start(String... cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).start();
        children.add(p);
        return p;
    }

    /**
     * Returns once a pipe read waits: in Mode 4 it parks on the carrier's poller; elsewhere
     * it waits in a Blocker section, on a pool thread or a compensating ForkJoinPool
     * carrier, which shows as the only carrier being free.
     */
    private static void awaitWaitingRead(MpscTestSupport.VirtualTask<?> reader) throws Exception {
        if (MODE4) {
            MpscTestSupport.awaitParked(reader.thread);
        } else {
            assumeTrue(PARALLELISM == 1, "a read that waits in a section shows with one carrier");
            MpscTestSupport.assertCarrierFree("a pipe read that waits");
        }
    }

    /** Whether awaitWaitingWrite can see a write wait. */
    private static boolean writeWaitShows() {
        return NO_WAIT_PIPE_WRITES || (PARALLELISM == 1 && (CAP > 0 || !MPSC));
    }

    /**
     * Returns once a write of more than a pipe holds waits for room: in Mode 4, on a kernel
     * that takes no-wait writes, it parks between attempts; elsewhere it waits in a Blocker
     * section, which shows as the only carrier being free while the write is outstanding.
     */
    private static void awaitWaitingWrite(MpscTestSupport.VirtualTask<?> writer) throws Exception {
        if (NO_WAIT_PIPE_WRITES) {
            MpscTestSupport.awaitParked(writer.thread);
        } else {
            MpscTestSupport.assertCarrierFree("a pipe write that waits");
            if (!writer.thread.isAlive()) {
                writer.join();   // the write's failure, if it ended with one
                assumeTrue(false, "the pipe took the whole write");
            }
        }
    }

    /** A virtual thread that reads up to 100 bytes once. */
    private static MpscTestSupport.VirtualTask<byte[]> reader(InputStream in, boolean pinned)
            throws InterruptedException {
        return MpscTestSupport.startCall(() -> {
            byte[] buf = new byte[100];
            int[] n = new int[1];
            if (pinned) {
                VThreadPinner.runPinned(() -> n[0] = in.read(buf, 0, buf.length));
            } else {
                n[0] = in.read(buf, 0, buf.length);
            }
            return (n[0] < 0) ? null : Arrays.copyOf(buf, n[0]);
        });
    }

    // ---- reads ----

    /**
     * A read of a child's stdout that waits leaves the only carrier free, and returns the
     * bytes the child writes later: fewer than asked for.
     */
    @Test
    void waitingReadFreesTheCarrier() throws Exception {
        Process cat = start("cat");
        var r = reader(cat.getInputStream(), false);
        awaitWaitingRead(r);
        if (PARALLELISM == 1) {
            MpscTestSupport.assertCarrierFree("a pipe read that waits");
        }
        OutputStream w = cat.getOutputStream();
        w.write("hi\n".getBytes());
        w.flush();
        assertEquals("hi\n", new String(r.join()));
    }

    /** The child exits without writing: the waiting read returns the end of stream. */
    @Test
    void endOfStream() throws Exception {
        Process p = start("sh", "-c", "read line");
        var r = reader(p.getInputStream(), false);
        awaitWaitingRead(r);
        try (OutputStream w = p.getOutputStream()) {
            w.write('\n');
        }
        assertNull(r.join(), "not the end of stream");
    }

    /**
     * In Mode 4, closing the stream while a read waits on the poller does not end the
     * read, as close(2) does not end a blocked read(2): other threads run meanwhile, and
     * the read takes the byte the child then writes, and throws "Stream closed". Another
     * read end of the child's stdout pipe, read once the child has exited, sees the end
     * of stream: the byte is gone. Elsewhere the read waits in read(2), and nothing shows
     * when it got there: a close that comes first ends it before it takes the byte.
     */
    @Test
    void closeDoesNotEndAWaitingRead() throws Exception {
        assumeTrue(MODE4, "a read that waits in read(2) does not show when it got there");
        Process cat = start("cat");
        try (InputStream other = new FileInputStream("/proc/" + cat.pid() + "/fd/1")) {
            var r = reader(cat.getInputStream(), false);
            awaitWaitingRead(r);
            cat.getInputStream().close();
            if (PARALLELISM == 1) {
                MpscTestSupport.assertCarrierFree("a pipe read that waits after a close");
            }
            OutputStream w = cat.getOutputStream();
            w.write('c');
            w.flush();
            assertThrows(IOException.class, () -> r.joinWithin("the read after the child wrote"));
            w.close();
            assertTrue(cat.waitFor(MpscTestSupport.DEADLINE_MS, TimeUnit.MILLISECONDS),
                    "cat did not exit");
            assertEquals(-1, other.read(), "the waiting read did not take the byte");
        }
    }

    /**
     * A close during a waiting read closes the stream's fd once the read returns: this
     * process's fd on the child's stdout pipe goes; in Mode 4 it stays open until then.
     */
    @Test
    void aDeferredCloseClosesTheFd() throws Exception {
        Process cat = start("cat");
        // "pipe:[inode]", as /proc shows the child's stdout and this process's end of it
        String stdout = Files.readSymbolicLink(Path.of("/proc/" + cat.pid() + "/fd/1")).toString();
        assertEquals(1, fdsOn(stdout).size(), "this process's fds on " + stdout + ": " + fdsOn(stdout));
        var r = reader(cat.getInputStream(), false);
        awaitWaitingRead(r);
        cat.getInputStream().close();
        // close returns after it closed the fd or deferred the close
        if (MODE4) {
            assertEquals(1, fdsOn(stdout).size(), "the fd was closed while a read waited on it");
        }
        OutputStream w = cat.getOutputStream();
        w.write('x');
        w.flush();
        assertThrows(IOException.class, r::join);
        assertEquals(List.of(), fdsOn(stdout), "the stream's fd was not closed");
    }

    /**
     * Parallelism above 1: 8 readers make 200 round trips each through a child cat, on
     * whichever carriers run them; every byte comes back.
     */
    @Test
    void readersOnSeveralCarriers() throws Exception {
        assumeTrue(PARALLELISM > 1, "parallelism above 1");
        List<MpscTestSupport.VirtualTask<Void>> readers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Process cat = start("cat");
            readers.add(MpscTestSupport.VirtualTask.run(() -> {
                InputStream in = cat.getInputStream();
                OutputStream out = cat.getOutputStream();
                byte[] b = new byte[1];
                for (int k = 0; k < 200; k++) {
                    out.write(k);
                    out.flush();
                    assertEquals(1, in.read(b, 0, 1));
                    assertEquals((byte) k, b[0]);
                }
            }));
        }
        for (var r : readers) {
            r.join();
        }
    }

    /** destroy while a read waits: the read returns the end of stream, as on ForkJoinPool. */
    @Test
    void destroyWhileAReadWaits() throws Exception {
        Process cat = start("cat");
        var r = reader(cat.getInputStream(), false);
        awaitWaitingRead(r);
        cat.destroy();
        assertNull(r.join(), "not the end of stream");
    }

    /**
     * A reader interrupted before its read: the read waits, the interrupt status stays
     * visible to other threads during the wait, and the read returns the byte written
     * later with the status still set. The read waits in a Blocker section, which shows
     * as the only carrier being free.
     */
    @Test
    void interruptedReaderWaitsAndKeepsItsStatus() throws Exception {
        assumeTrue(PARALLELISM == 1 && (CAP > 0 || !MPSC), "one carrier, and a pool or ForkJoinPool");
        Process cat = start("cat");
        InputStream in = cat.getInputStream();
        AtomicBoolean interruptedAfter = new AtomicBoolean();
        var r = MpscTestSupport.startCall(() -> {
            Thread.currentThread().interrupt();
            int n = in.read(new byte[10], 0, 10);
            interruptedAfter.set(Thread.currentThread().isInterrupted());
            return n;
        });
        MpscTestSupport.assertCarrierFree("an interrupted pipe read that waits");
        assertTrue(r.thread.isInterrupted(), "interrupt status not visible while the read waits");
        OutputStream w = cat.getOutputStream();
        w.write('z');
        w.flush();
        assertEquals(1, r.join());
        assertTrue(interruptedAfter.get(), "interrupt status lost");
    }

    /**
     * An interrupt during a waiting read does not end it: it returns the byte written
     * later, with the interrupt status set.
     */
    @Test
    void interruptDoesNotEndAWaitingRead() throws Exception {
        Process cat = start("cat");
        InputStream in = cat.getInputStream();
        AtomicBoolean interruptedAfter = new AtomicBoolean();
        var r = MpscTestSupport.startCall(() -> {
            int n = in.read(new byte[10], 0, 10);
            interruptedAfter.set(Thread.currentThread().isInterrupted());
            return n;
        });
        awaitWaitingRead(r);
        r.thread.interrupt();
        OutputStream w = cat.getOutputStream();
        w.write('z');
        w.flush();
        assertEquals(1, r.join());
        assertTrue(interruptedAfter.get(), "interrupt status lost");
    }

    /**
     * A pinned reader cannot unmount: its read still completes when the bytes come. In
     * Mode 4 it parks on the poller; elsewhere it waits in a Blocker section on its
     * carrier, which only ForkJoinPool compensates for.
     */
    @Test
    void pinnedRead() throws Exception {
        assumeTrue(MODE4 || !MPSC, "a pinned read in a section waits on the carrier");
        Process cat = start("cat");
        var r = reader(cat.getInputStream(), true);
        awaitWaitingRead(r);
        OutputStream w = cat.getOutputStream();
        w.write('p');
        w.flush();
        assertEquals("p", new String(r.join()));
    }

    // ---- writes ----

    /**
     * A write of more than a pipe holds waits for room, without holding the only carrier
     * where it can avoid it, and every byte arrives. In Mode 4 the writer parks if the
     * kernel takes no-wait attempts on a pipe; if it refuses them, the rest of the write
     * is a Blocker section.
     */
    @Test
    void writeWaitsForRoom() throws Exception {
        assumeTrue(writeWaitShows(), "a write that waits on the carrier");
        Path go = MpscTestSupport.mkfifo();
        Process p = start("sh", "-c", "read line < \"$0\"; exec wc -c", go.toString());
        var writer = MpscTestSupport.runCall(() -> {
            try (OutputStream out = p.getOutputStream()) {
                out.write(new byte[MORE_THAN_A_PIPE]);
            }
        });
        try {
            awaitWaitingWrite(writer);
            if (PARALLELISM == 1) {
                MpscTestSupport.assertCarrierFree("a pipe write that waits");
            }
        } finally {
            Files.writeString(go, "go\n");   // the child starts reading
        }
        writer.join();
        String count = new String(p.getInputStream().readAllBytes()).strip();
        assertEquals(String.valueOf(MORE_THAN_A_PIPE), count);
    }

    /**
     * The child is destroyed while a write waits for room: the writer wakes with an
     * IOException. A signal destroys it, as Process.destroy does before it closes the
     * child's stdin, which waits for the writer.
     */
    @Test
    void destroyWakesAWaitingWrite() throws Exception {
        assumeTrue(writeWaitShows(), "a write that waits on the carrier");
        Process p = start("sh", "-c", "exec sleep 3600");
        OutputStream out = p.getOutputStream();
        var writer = MpscTestSupport.runCall(() -> {
            out.write(new byte[MORE_THAN_A_PIPE]);
            out.flush();
        });
        try {
            awaitWaitingWrite(writer);
        } finally {
            p.toHandle().destroy();
        }
        assertThrows(IOException.class, () -> writer.joinWithin("the write after destroy"));
    }

    // ---- helpers ----

    /** The fds of this process whose /proc/self/fd link is target. */
    private static List<String> fdsOn(String target) throws IOException {
        List<String> fds = new ArrayList<>();
        try (var list = Files.list(Path.of("/proc/self/fd"))) {
            for (Path fd : list.toList()) {
                try {
                    if (Files.readSymbolicLink(fd).toString().equals(target)) {
                        fds.add(fd.getFileName().toString());
                    }
                } catch (IOException e) {
                    // closed meanwhile, or the listing's own fd
                }
            }
        }
        return fds;
    }
}
