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
 * @test id=mpsc-nopool
 * @summary MPSC scheduler, one carrier and no pool thread: the jdk.FileRead and
 *          jdk.FileWrite events of subprocess pipe reads and writes count each byte once,
 *          and a pipeline through a child completes with and without recording
 * @requires vm.continuations & vm.hasJFR & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm/native --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=1 MpscPipeRecordingTest
 */

/*
 * @test id=fjp
 * @summary ForkJoinPool, the control
 * @requires vm.continuations & vm.hasJFR & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.parallelism=2 MpscPipeRecordingTest
 */

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MpscPipeRecordingTest {
    // more than the pipes and cat hold
    private static final int SIZE = 4 * 1024 * 1024;
    private static final int CHUNK = 256 * 1024;

    /**
     * While jdk.FileWrite and jdk.FileRead are recorded, a virtual thread writes SIZE bytes
     * to a child that discards them, and another reads the SIZE bytes a child makes: the
     * events of each thread count each byte once. The children drain and fill their pipes
     * on their own, so neither thread waits for the other, wherever its waits run. The
     * source stays until the reader has all SIZE bytes: when a child exits, the process
     * reaper reads what is left in its stdout pipe in its own thread.
     */
    @Test
    void eventsCountEachByteOnce() throws Exception {
        Process sink = new ProcessBuilder("cat").redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        // writes SIZE bytes, then exits once its stdin ends
        Process source = new ProcessBuilder("sh", "-c",
                "head -c \"$0\" /dev/zero && exec cat > /dev/null", String.valueOf(SIZE)).start();
        Path file = Files.createTempFile(Path.of("."), "pipe", ".jfr");
        Thread writer;
        Thread reader;
        try (Recording recording = new Recording()) {
            recording.enable("jdk.FileWrite").withThreshold(Duration.ZERO);
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO);
            recording.start();
            var w = MpscTestSupport.VirtualTask.run(() -> writeAll(sink));
            var r = MpscTestSupport.VirtualTask.start(() -> readSize(source));
            writer = w.thread;
            reader = r.thread;
            w.joinWithin("the writer");
            assertEquals(SIZE, (long) r.joinWithin("the reader"), "bytes read");
            source.getOutputStream().close();
            assertTrue(source.waitFor(MpscTestSupport.DEADLINE_MS, TimeUnit.MILLISECONDS),
                    "the source did not exit");
            assertEquals(-1, source.getInputStream().read(), "bytes after SIZE");
            recording.stop();
            recording.dump(file);
        } finally {
            kill(sink);
            kill(source);
        }
        List<RecordedEvent> events = RecordingFile.readAllEvents(file);
        assertEquals(SIZE, bytes(events, "jdk.FileWrite", "bytesWritten", writer),
                "bytes in the writer's jdk.FileWrite events");
        assertEquals(SIZE, bytes(events, "jdk.FileRead", "bytesRead", reader),
                "bytes in the reader's jdk.FileRead events");
    }

    /**
     * A virtual thread writes SIZE bytes to cat's stdin while another reads its stdout,
     * first unrecorded, then while jdk.FileWrite and jdk.FileRead are recorded: both times
     * every byte comes back. On MPSC, with one carrier and no pool thread, the writer must
     * wait off the carrier: it parks between no-wait attempts, so the test needs a kernel
     * that takes them. A write the kernel refuses waits on the carrier and holds up the
     * reader.
     */
    @Test
    void pipelineCompletesWithAndWithoutRecording() throws Exception {
        assumeTrue(!MpscTestSupport.MPSC || MpscTestSupport.kernelTakesNoWaitPipeWrites(),
                "the kernel refuses no-wait pipe writes");
        pipeline(false);
        pipeline(true);
    }

    private static void pipeline(boolean recorded) throws Exception {
        Process cat = new ProcessBuilder("cat").start();
        try (Recording recording = recorded ? new Recording() : null) {
            if (recording != null) {
                recording.enable("jdk.FileWrite").withThreshold(Duration.ZERO);
                recording.enable("jdk.FileRead").withThreshold(Duration.ZERO);
                recording.start();
            }
            var writer = MpscTestSupport.VirtualTask.run(() -> writeAll(cat));
            var reader = MpscTestSupport.VirtualTask.start(() -> readAll(cat));
            // on failure, killing cat ends the writer's and the reader's waits
            long read = reader.joinWithin("the pipeline did not complete, recorded=" + recorded);
            writer.joinWithin("the writer, recorded=" + recorded);
            assertEquals(SIZE, read, "bytes back, recorded=" + recorded);
        } finally {
            kill(cat);
        }
    }

    /**
     * Kills the child with a signal and waits for it to exit, within the deadline.
     * Process.destroyForcibly would also close the child's stdin, which waits for a
     * writer that holds the stream.
     */
    private static void kill(Process p) throws InterruptedException {
        p.toHandle().destroyForcibly();
        p.waitFor(MpscTestSupport.DEADLINE_MS, TimeUnit.MILLISECONDS);
    }

    /** Writes SIZE bytes to the child's stdin, in chunks, and closes it. */
    private static void writeAll(Process p) throws IOException {
        byte[] data = new byte[SIZE];
        try (OutputStream out = p.getOutputStream()) {
            for (int off = 0; off < SIZE; off += CHUNK) {
                out.write(data, off, CHUNK);
            }
        }
    }

    /** Reads SIZE bytes of the child's stdout, or up to its end; returns the bytes read. */
    private static long readSize(Process p) throws IOException {
        InputStream in = p.getInputStream();
        byte[] buf = new byte[CHUNK];
        long read = 0;
        int n;
        while (read < SIZE && (n = in.read(buf, 0, (int) Math.min(CHUNK, SIZE - read))) > 0) {
            read += n;
        }
        return read;
    }

    /** Reads the child's stdout to its end; returns the bytes read. */
    private static long readAll(Process p) throws IOException {
        long read = 0;
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[CHUNK];
            int n;
            while ((n = in.read(buf)) > 0) {
                read += n;
            }
        }
        return read;
    }

    private static long bytes(List<RecordedEvent> events, String type, String field, Thread thread) {
        return events.stream()
                .filter(e -> e.getEventType().getName().equals(type))
                .filter(e -> e.getThread() != null && e.getThread().getJavaThreadId() == thread.threadId())
                .mapToLong(e -> e.getLong(field))
                .sum();
    }
}
