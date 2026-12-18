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
 * @summary MPSC scheduler: while no offload pool thread can start (a child JVM whose
 *          cgroup pids.max is lowered), selects that wait complete on the carrier; once
 *          threads can start again, a select that waits leaves the carrier free
 * @requires vm.continuations & os.family == "linux"
 * @modules jdk.management
 * @library /test/lib
 * @run main/othervm/timeout=480 MpscOffloadStartFailureTest
 */

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import jdk.management.VirtualThreadSchedulerMXBean;

import jdk.test.lib.Utils;
import jdk.test.lib.process.ProcessTools;

public class MpscOffloadStartFailureTest {
    private static final long DEADLINE_MS = MpscTestSupport.DEADLINE_MS;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("child")) {
            child();
            return;
        }
        if (!scopeWorks()) {
            throw new jtreg.SkippedException("no systemd user scope with a writable pids.max");
        }
        ProcessBuilder java = ProcessTools.createTestJavaProcessBuilder(
                "-esa",
                "-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider",
                "-Djdk.virtualThreadScheduler.useMpsc=true",
                "-Djdk.virtualThreadScheduler.parallelism=1",
                "-Djdk.virtualThreadScheduler.maxPoolSize=2",
                "-Djdk.virtualThreadScheduler.mpscOffloadKeepAliveMillis=3600000",
                "-Dtest.timeout.factor=" + Utils.TIMEOUT_FACTOR,
                // the JVM's own threads exist before the limit
                "-XX:-UseDynamicNumberOfCompilerThreads",
                "-XX:-UseDynamicNumberOfGCThreads",
                MpscOffloadStartFailureTest.class.getName(), "child");
        List<String> cmd = new ArrayList<>(List.of("systemd-run", "--user", "--scope", "-q", "--"));
        cmd.addAll(java.command());
        File log = Files.createTempFile(Path.of("."), "child", ".log").toFile();
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(java.directory())
                .redirectErrorStream(true)
                .redirectOutput(log);
        pb.environment().putAll(java.environment());
        System.out.println(String.join(" ", cmd));
        Process p = pb.start();
        boolean ended = p.waitFor(Utils.adjustTimeout(120_000), TimeUnit.MILLISECONDS);
        if (!ended) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly().waitFor();
        }
        String output = Files.readString(log.toPath());
        System.out.println(output);
        if (!ended) {
            throw new RuntimeException("the child did not end");
        }
        if (p.exitValue() != 0 || !output.contains("RESULT PASS")) {
            throw new RuntimeException("the child failed, exit " + p.exitValue());
        }
    }

    private static boolean scopeWorks() throws Exception {
        Process p;
        try {
            p = new ProcessBuilder("systemd-run", "--user", "--scope", "-q", "--", "sh", "-c",
                    "test -w /sys/fs/cgroup$(sed -n 's/^0:://p' /proc/self/cgroup)/pids.max")
                    .inheritIO().start();
        } catch (IOException e) {
            return false;
        }
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly().waitFor();
            return false;
        }
        return p.exitValue() == 0;
    }

    // ---- the child ----

    private static void child() throws Exception {
        String cg = null;
        for (String l : Files.readAllLines(Path.of("/proc/self/cgroup"))) {
            if (l.startsWith("0::")) {
                cg = l.substring(3);
            }
        }
        Path dir = Path.of("/sys/fs/cgroup" + cg);
        Path pidsMax = dir.resolve("pids.max");
        // the scheduler's threads, and the timer thread of timed parks, start before the limit
        Thread.ofVirtual().start(() -> { }).join();
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) { }
        }).join();
        // the carriers and the live pool threads
        var scheduler = ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class);
        int carriers = scheduler.getParallelism();
        check(scheduler.getPoolSize() == carriers, "pool size before the limit: " + scheduler);

        // from here no thread or process can start until the scope's limit is back
        String limit = Files.readString(pidsMax).strip();
        Files.writeString(pidsMax, Files.readString(dir.resolve("pids.current")).strip());
        try {
            try {
                Thread.ofPlatform().start(() -> { }).join();
                throw new AssertionError("control: a thread started under the limit");
            } catch (OutOfMemoryError expected) {
                System.out.println("control: " + expected);
            }
            // nothing is ready: each select waits its 1 ms in a section, which tries to
            // start a pool thread
            try (Selector sel = Selector.open()) {
                for (int i = 0; i < 20; i++) {
                    check(MpscTestSupport.VirtualTask.start(() -> sel.select(1)).join() == 0, "select");
                    check(scheduler.getPoolSize() == carriers, "a pool thread under the limit: " + scheduler);
                }
            }
        } finally {
            Files.writeString(pidsMax, limit);
        }

        // a select that waits moves to a new pool thread, and a new virtual thread runs on
        // the carrier meanwhile and makes the select's key ready
        try (Selector sel = Selector.open()) {
            Pipe pipe = Pipe.open();
            pipe.source().configureBlocking(false);
            SelectionKey key = pipe.source().register(sel, SelectionKey.OP_READ);
            var select = MpscTestSupport.startCall(sel::select);
            try {
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MS);
                while (scheduler.getPoolSize() == carriers) {
                    if (!select.thread.isAlive()) {
                        throw new AssertionError("the select returned before its key was ready: "
                                + select.join());
                    }
                    check(System.nanoTime() - end < 0,
                            "after the limit, a select that waits started no pool thread");
                    Thread.sleep(1);
                }
                var waker = MpscTestSupport.VirtualTask.run(
                        () -> pipe.sink().write(ByteBuffer.wrap(new byte[] { 1 })));
                check(select.thread.join(Duration.ofMillis(DEADLINE_MS)),
                        "a new thread did not run to make the select's key ready");
                waker.join();
            } finally {
                sel.wakeup();
            }
            int n = select.join();
            check(n == 1 && sel.selectedKeys().equals(Set.of(key)),
                    "the select returned " + n + ", selected " + sel.selectedKeys());
            pipe.sink().close();
            pipe.source().close();
        }
        check(scheduler.getPoolSize() <= carriers + 1, "a pool past its bound: " + scheduler);
        System.out.println("RESULT PASS");
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }
}
