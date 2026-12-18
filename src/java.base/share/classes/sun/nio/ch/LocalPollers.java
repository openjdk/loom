/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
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
package sun.nio.ch;

import java.io.IOException;
import java.util.List;
import jdk.internal.vm.ContinuationSupport;
import jdk.internal.vm.MpscScheduler;

/**
 * Whether carrier-local pollers (poller Mode 4) are in use, and their creation.
 * Decided once, when this class initializes: they are in use when the built-in
 * scheduler is the MPSC scheduler, {@code jdk.pollerMode} is absent or "4",
 * continuations are supported, and the platform's {@code PollerProvider} supports
 * local pollers. The MPSC scheduler creates one per carrier, and Poller selects
 * Mode 4, when {@link #enabled()} is true.
 *
 * <p>This class initializes no Poller: it names only PollerProvider (and through it
 * Poller.Mode), LocalPoller, ContinuationSupport and MpscScheduler.
 */
public final class LocalPollers {
    private LocalPollers() { }

    // the provider that creates local pollers, or null if they are not in use
    private static final PollerProvider PROVIDER = provider();

    // the carriers that own local pollers, for diagnostics; null until published
    private static volatile LocalPoller.Carrier[] owners;

    private static PollerProvider provider() {
        String mode = System.getProperty("jdk.pollerMode");
        if (!MpscScheduler.enabled()
                || (mode != null && !mode.equals("4"))
                || !ContinuationSupport.isSupported()) {
            return null;
        }
        PollerProvider provider = PollerProvider.createProvider();
        return provider.supportsLocalPoller() ? provider : null;
    }

    /**
     * Returns true if the MPSC scheduler is in use, poller Mode 4 is requested or no
     * mode is, and this platform can provide it.
     */
    public static boolean enabled() {
        return PROVIDER != null;
    }

    /**
     * Creates a local poller, for one carrier thread to own.
     * @throws IOException if the poller cannot be created
     * @throws UnsupportedOperationException if {@link #enabled()} is false
     */
    public static LocalPoller create() throws IOException {
        if (PROVIDER == null) {
            throw new UnsupportedOperationException();
        }
        return PROVIDER.localPoller();
    }

    /**
     * Publishes the carriers that own local pollers, for {@link #owners()}. Called once,
     * by the scheduler that created them, before it starts them; the array is not
     * changed after.
     */
    public static void setOwners(LocalPoller.Carrier[] carriers) {
        owners = carriers;
    }

    /**
     * Returns the carriers that own local pollers, started or about to start, or an
     * empty list if none is published.
     */
    public static List<LocalPoller.Carrier> owners() {
        LocalPoller.Carrier[] carriers = owners;
        return (carriers != null) ? List.of(carriers) : List.of();
    }
}
