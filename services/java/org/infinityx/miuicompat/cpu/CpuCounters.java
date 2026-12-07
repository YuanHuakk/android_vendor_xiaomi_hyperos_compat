// SPDX-License-Identifier: Apache-2.0
package org.infinityx.miuicompat.cpu;

/** One online CPU core's cumulative counters in milliseconds. */
public final class CpuCounters {
    public final long activeMillis;
    public final long totalMillis;

    public CpuCounters(long activeMillis, long totalMillis) {
        this.activeMillis = activeMillis;
        this.totalMillis = totalMillis;
    }
}
