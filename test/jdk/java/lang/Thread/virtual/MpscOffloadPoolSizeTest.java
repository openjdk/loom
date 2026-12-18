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
 * @summary MPSC scheduler: threads making selects that wait, one after another, start no
 *          more offload pool threads than there are threads
 * @requires vm.continuations & os.family != "windows"
 * @library /test/lib
 * @run junit/othervm -esa
 *                    -Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.PollSelectorProvider
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=1
 *                    -Djdk.virtualThreadScheduler.maxPoolSize=9
 *                    -Djdk.virtualThreadScheduler.mpscOffloadKeepAliveMillis=3600000
 *                    MpscOffloadPoolSizeTest
 */

import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MpscOffloadPoolSizeTest {

    /**
     * 1, then 2, then 4 threads each make 200 selects that wait 1 ms. The pool threads,
     * which do not exit when idle, are at most as many as the threads of the last step.
     */
    @Test
    void selectsInSequenceReusePoolThreads() throws Exception {
        for (int k : new int[] { 1, 2, 4 }) {
            List<MpscTestSupport.VirtualTask<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < k; i++) {
                tasks.add(MpscTestSupport.VirtualTask.run(() -> {
                    try (Selector sel = Selector.open()) {
                        for (int j = 0; j < 200; j++) {
                            sel.select(1);
                        }
                    }
                }));
            }
            for (var task : tasks) {
                task.join();
            }
            List<Thread> pool = MpscTestSupport.poolThreads();
            assertTrue(pool.size() <= k, k + " threads started " + pool);
            if (k == 1) {
                assertFalse(pool.isEmpty(), "no select moved: the test proves nothing");
            }
        }
    }
}
