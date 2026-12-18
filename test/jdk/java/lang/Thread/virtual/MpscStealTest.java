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
 * @summary MPSC scheduler: a thread queued on the carrier of a pinned thread that waits for
 *          it runs on another carrier
 * @requires vm.continuations
 * @library /test/lib
 * @run junit/othervm/native --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.useMpsc=true
 *                    -Djdk.virtualThreadScheduler.parallelism=2 MpscStealTest
 */

/*
 * @test id=mode2
 * @summary An idle carrier that parks, as without a carrier-local poller
 * @requires vm.continuations & os.family == "linux"
 * @library /test/lib
 * @run junit/othervm/native --enable-native-access=ALL-UNNAMED
 *                    -Djdk.virtualThreadScheduler.useMpsc=true -Djdk.pollerMode=2
 *                    -Djdk.virtualThreadScheduler.parallelism=2 MpscStealTest
 */

import java.util.concurrent.CountDownLatch;

import jdk.test.lib.thread.VThreadPinner;
import jdk.test.lib.thread.VThreadRunner;
import org.junit.jupiter.api.Test;

class MpscStealTest {

    /**
     * A pinned thread starts a thread and waits for it. The started thread is queued on
     * the pinned thread's carrier, which cannot run it until the wait ends: it completes
     * only if the other carrier takes it.
     */
    @Test
    void testThreadQueuedOnAPinnedCarrierRuns() throws Exception {
        for (int round = 0; round < 100; round++) {
            VThreadRunner.run(() -> VThreadPinner.runPinned(() -> {
                CountDownLatch ran = new CountDownLatch(1);
                Thread.ofVirtual().start(ran::countDown);
                ran.await();
            }));
        }
    }
}
