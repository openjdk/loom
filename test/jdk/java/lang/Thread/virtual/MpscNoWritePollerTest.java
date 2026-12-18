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
 * @summary MPSC scheduler with carrier-local pollers and no write poller thread: a
 *          virtual thread's write that waits for room completes
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm -Djdk.virtualThreadScheduler.useMpsc=true -Djdk.writePollers=0
 *                    MpscNoWritePollerTest
 */

/*
 * @test id=fjp
 * @summary ForkJoinPool with no write poller thread, the control
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm -Djdk.pollerMode=1 -Djdk.writePollers=0 MpscNoWritePollerTest
 */

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MpscNoWritePollerTest {
    private static final int CHUNK = 64 * 1024;

    /**
     * A writer that writes until it waits for room, whatever the pipe holds, then
     * completes its last write as the pipe is read: every byte written is read.
     */
    @Test
    void testWriteThatWaits() throws Exception {
        Pipe pipe = Pipe.open();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong written = new AtomicLong();
        var writer = MpscTestSupport.VirtualTask.run(() -> {
            try (Pipe.SinkChannel sink = pipe.sink()) {
                ByteBuffer bb = ByteBuffer.allocate(CHUNK);
                while (!stop.get()) {
                    bb.clear();
                    while (bb.hasRemaining()) {
                        written.addAndGet(sink.write(bb));
                    }
                }
            }
        });
        long read;
        try (Pipe.SourceChannel source = pipe.source()) {
            // nothing is read until the writer waits for room
            try {
                MpscTestSupport.awaitParked(writer.thread);
            } catch (Throwable e) {
                stop.set(true);
                if (!writer.thread.isAlive()) {
                    writer.join();   // the failure that ended the writer
                }
                throw e;   // closing the source ends a write that waits
            }
            stop.set(true);
            // a platform thread reads to the end of stream, which comes once the writer
            // completes its last write and closes the sink; closing the source ends it
            var drain = new FutureTask<Long>(() -> drain(source));
            Thread drainer = Thread.ofPlatform().daemon().start(drain);
            if (!drainer.join(Duration.ofMillis(MpscTestSupport.DEADLINE_MS))) {
                source.close();
                fail("the write that waited did not complete as the pipe was read: written "
                        + written.get());
            }
            read = drain.get();
        }
        writer.join();
        assertEquals(written.get(), read);
    }

    private static long drain(Pipe.SourceChannel source) throws IOException {
        long read = 0;
        ByteBuffer bb = ByteBuffer.allocate(CHUNK);
        int n;
        while ((n = source.read(bb.clear())) > 0) {
            read += n;
        }
        return read;
    }
}
