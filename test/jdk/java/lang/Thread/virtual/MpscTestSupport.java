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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jdk.test.lib.Utils;
import jdk.test.lib.thread.VThreadRunner;

/**
 * Helpers for the MPSC scheduler tests in this directory. Users need
 * {@code @library /test/lib}. Failures are thrown as AssertionError, so that main tests
 * and child JVMs can use the helpers too.
 */
final class MpscTestSupport {
    private MpscTestSupport() { }

    /** A hang guard: how long a wait for something that must happen may last. */
    static final long DEADLINE_MS = Utils.adjustTimeout(10_000);

    /** Whether the built-in scheduler is the MPSC one. */
    static final boolean MPSC = Boolean.getBoolean("jdk.virtualThreadScheduler.useMpsc");

    static final int PARALLELISM = Integer.getInteger("jdk.virtualThreadScheduler.parallelism",
            Runtime.getRuntime().availableProcessors());

    /** The offload pool's bound: maxPoolSize - parallelism. */
    static final int POOL_CAP = Integer.getInteger("jdk.virtualThreadScheduler.maxPoolSize",
            Math.max(PARALLELISM, 256)) - PARALLELISM;

    /** How long an idle offload pool thread lives. */
    static final long KEEP_ALIVE_MS =
            Long.getLong("jdk.virtualThreadScheduler.mpscOffloadKeepAliveMillis", 30_000L);

    /** The name prefix of the scheduler's offload pool threads. */
    static final String POOL_THREAD = "mpsc-helper-";

    /** Waits until the thread is parked (WAITING or TIMED_WAITING); fails at the deadline. */
    static void awaitParked(Thread thread) throws InterruptedException {
        if (!parkedWithin(thread, DEADLINE_MS)) {
            throw new AssertionError(thread + " did not park: " + thread.getState() + " "
                    + List.of(thread.getStackTrace()));
        }
    }

    /** Whether the thread parks within millis; fails if it ends first. */
    private static boolean parkedWithin(Thread thread, long millis) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (;;) {
            Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                return true;
            }
            if (state == Thread.State.TERMINATED) {
                throw new AssertionError(thread + " did not park: " + state);
            }
            if (System.nanoTime() - end > 0) {
                return false;
            }
            Thread.sleep(1);
        }
    }

    /** Fails unless a new virtual thread runs within the deadline. */
    static void assertRunsNow(String what) throws InterruptedException {
        CountDownLatch ran = new CountDownLatch(1);
        Thread.ofVirtual().start(ran::countDown);
        if (!ran.await(DEADLINE_MS, TimeUnit.MILLISECONDS)) {
            throw new AssertionError(what + ": a new thread did not run");
        }
    }

    /**
     * With one carrier: fails unless a new virtual thread runs, and then a socket reader
     * started after it parks and gets its byte. A thread that leaves the carrier and comes
     * back to wait on it can let the first thread through, not the second.
     */
    static void assertCarrierFree(String what) throws Exception {
        String failure = carrierFree(DEADLINE_MS);
        if (failure != null) {
            throw new AssertionError(what + ": " + failure);
        }
    }

    /**
     * As {@link #assertCarrierFree}, with each of its waits bounded by millis: returns
     * null if the carrier is free, else what did not happen in time. A thread it started
     * that did not get to run ends once it runs.
     */
    static String carrierFree(long millis) throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        Thread.ofVirtual().start(ran::countDown);
        if (!ran.await(millis, TimeUnit.MILLISECONDS)) {
            return "a new thread did not run";
        }
        // closing the pair ends the reader's read
        try (var pair = SocketPair.open()) {
            var reader = VirtualTask.start(() -> pair.in().read());
            if (!parkedWithin(reader.thread, millis)) {
                return "a socket reader did not park";
            }
            pair.out().write(7);
            if (!reader.thread.join(Duration.ofMillis(millis))) {
                return "a socket reader did not get its byte";
            }
            int b = reader.join();
            if (b != 7) {
                throw new AssertionError("the reader got " + b);
            }
        }
        return null;
    }

    /** Waits until the latch is counted down; fails at the deadline. */
    static void await(CountDownLatch latch, String what) throws InterruptedException {
        if (!latch.await(DEADLINE_MS, TimeUnit.MILLISECONDS)) {
            throw new AssertionError(what);
        }
    }

    /**
     * Starts op in a virtual thread, and returns once the thread is about to call it: op
     * may not wait yet. With one carrier, a thread started after this returns runs only
     * once op's thread leaves the carrier.
     */
    static <V> VirtualTask<V> startCall(Callable<V> op) throws InterruptedException {
        CountDownLatch calling = new CountDownLatch(1);
        var task = VirtualTask.start(() -> {
            calling.countDown();
            return op.call();
        });
        await(calling, task.thread + " did not run");
        return task;
    }

    /** As {@link #startCall}, for an op with no result. */
    static VirtualTask<Void> runCall(VThreadRunner.ThrowingRunnable<? extends Exception> op)
            throws InterruptedException {
        return startCall(() -> {
            op.run();
            return null;
        });
    }

    /** The offload pool threads alive now, as any thread enumeration shows them. */
    static List<Thread> poolThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith(POOL_THREAD))
                .toList();
    }

    /** Waits until every pool thread has exited after the keep-alive. */
    static void awaitNoPoolThreads() throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(KEEP_ALIVE_MS * 3 + DEADLINE_MS);
        while (!poolThreads().isEmpty()) {
            if (System.nanoTime() - end > 0) {
                throw new AssertionError("pool threads did not exit: " + poolThreads());
            }
            Thread.sleep(20);
        }
    }

    /**
     * Whether the kernel takes a one-byte write that must not wait to fd, made as the JDK
     * makes it (pwritev2 with RWF_NOWAIT, at the current position) by a test library built
     * like the JDK, so false where the JDK cannot make it. The MPSC scheduler tries such a
     * write before a write to a pipe or a character device waits; where the kernel refuses
     * it, the write waits in a Blocker section instead. Callers need the test's native
     * library path ({@code /native}) and --enable-native-access=ALL-UNNAMED.
     */
    static boolean kernelTakesNoWaitWrites(int fd) {
        return NoWaitProbe.write(fd) == 1;
    }

    /** As {@link #kernelTakesNoWaitWrites(int)}, to the write end of a new, empty pipe. */
    static boolean kernelTakesNoWaitPipeWrites() {
        int r = NoWaitProbe.pipeWrite();
        if (r < 0) {
            throw new AssertionError("pipe failed");
        }
        return r == 1;
    }

    /** The probe's natives, in libMpscNoWaitProbe. */
    private static final class NoWaitProbe {
        static {
            System.loadLibrary("MpscNoWaitProbe");
        }

        static native int write(int fd);

        static native int pipeWrite();
    }

    /** A new FIFO in a new directory under the current one. */
    static Path mkfifo() throws IOException, InterruptedException {
        Path fifo = Files.createTempDirectory(Path.of("."), "fifo").resolve("fifo");
        int rc = new ProcessBuilder("mkfifo", fifo.toString()).inheritIO().start().waitFor();
        if (rc != 0) {
            throw new IOException("mkfifo " + rc);
        }
        return fifo;
    }

    /** A connected loopback pair: a virtual thread reads, a platform thread writes. */
    record SocketPair(Socket readerSide, Socket writerSide) implements AutoCloseable {
        static SocketPair open() throws IOException {
            try (ServerSocket listener = new ServerSocket()) {
                InetAddress lb = InetAddress.getLoopbackAddress();
                listener.bind(new InetSocketAddress(lb, 0));
                Socket writerSide = new Socket(lb, listener.getLocalPort());
                return new SocketPair(listener.accept(), writerSide);
            }
        }
        InputStream in() throws IOException {
            return readerSide.getInputStream();
        }
        OutputStream out() throws IOException {
            return writerSide.getOutputStream();
        }
        @Override
        public void close() throws IOException {
            try (readerSide; writerSide) { }
        }
    }

    /** A started virtual thread whose join returns its task's result or rethrows its failure. */
    static final class VirtualTask<V> {
        private final java.util.concurrent.FutureTask<V> future;
        final Thread thread;

        private VirtualTask(java.util.concurrent.Callable<V> task) {
            future = new java.util.concurrent.FutureTask<>(task);
            thread = Thread.ofVirtual().start(future);
        }

        static <V> VirtualTask<V> start(java.util.concurrent.Callable<V> task) {
            return new VirtualTask<>(task);
        }

        static VirtualTask<Void> run(VThreadRunner.ThrowingRunnable<? extends Exception> task) {
            return new VirtualTask<>(() -> {
                task.run();
                return null;
            });
        }

        V join() throws Exception {
            try {
                return future.get();
            } catch (java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof Exception x) {
                    throw x;
                }
                if (e.getCause() instanceof Error x) {
                    throw x;
                }
                throw e;
            }
        }

        /** As {@link #join()}; fails with what if the thread has not ended at the deadline. */
        V joinWithin(String what) throws Exception {
            if (!thread.join(Duration.ofMillis(DEADLINE_MS))) {
                throw new AssertionError(what + ": " + thread + " did not end");
            }
            return join();
        }
    }
}
