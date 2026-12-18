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

#include "jni.h"

#if defined(__linux__)
#include <stdint.h>
#include <unistd.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#endif

/*
 * A one-byte write to fd that must not wait, made as the JDK's NoWaitWrite_md.c makes it:
 * the pwritev2 syscall with RWF_NOWAIT at the current position, only where the headers
 * the build uses define SYS_pwritev2. Returns 1 if the kernel took the byte, else 0.
 */
static jint writeNoWait(int fd) {
#if defined(__linux__) && defined(SYS_pwritev2)
#ifndef RWF_NOWAIT
#define RWF_NOWAIT 0x00000008
#endif
    char c = 0;
    struct iovec iov = { &c, 1 };
    long lo = -1L;
    long hi = (long) (((uint64_t) (int64_t) -1) >> 32);
    return (syscall(SYS_pwritev2, fd, &iov, 1, lo, hi, RWF_NOWAIT) == 1) ? 1 : 0;
#else
    return 0;
#endif
}

JNIEXPORT jint JNICALL
Java_MpscTestSupport_00024NoWaitProbe_write(JNIEnv *env, jclass cls, jint fd) {
    return writeNoWait(fd);
}

/* As write, to the write end of a new pipe; -1 if no pipe could be made. */
JNIEXPORT jint JNICALL
Java_MpscTestSupport_00024NoWaitProbe_pipeWrite(JNIEnv *env, jclass cls) {
#if defined(__linux__)
    int fds[2];
    jint r;
    if (pipe(fds) != 0) {
        return -1;
    }
    r = writeNoWait(fds[1]);
    close(fds[0]);
    close(fds[1]);
    return r;
#else
    return 0;
#endif
}
