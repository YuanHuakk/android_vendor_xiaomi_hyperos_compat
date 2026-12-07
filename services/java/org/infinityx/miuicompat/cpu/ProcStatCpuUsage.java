// SPDX-License-Identifier: Apache-2.0
package org.infinityx.miuicompat.cpu;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.BitSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses per-core cumulative counters for the 406 CPU usage calculation. */
public final class ProcStatCpuUsage {
    private static final Pattern CORE_NAME = Pattern.compile("cpu([0-9]+)");
    private static final Pattern CORE_RANGE = Pattern.compile("([0-9]+)(?:-([0-9]+))?");
    private static final int IDLE_COLUMN = 4;
    private static final int SOFTIRQ_COLUMN = 7;
    private static final long MILLIS_PER_SECOND = 1000;

    private ProcStatCpuUsage() {}

    /** Keeps the kernel CPU index and leaves unplugged cores null. */
    public static CpuCounters[] read(BufferedReader stat, String possibleCpus, long ticksPerSecond)
            throws IOException {
        if (ticksPerSecond <= 0) {
            throw new IllegalArgumentException("CPU clock tick frequency is unavailable");
        }

        try {
            BitSet possible = parsePossibleCpus(possibleCpus);
            CpuCounters[] result = new CpuCounters[possible.length()];
            boolean hasOnlineCore = false;
            for (String line; (line = stat.readLine()) != null;) {
                String[] columns = line.trim().split("\\s+");
                if (!columns[0].startsWith("cpu") || "cpu".equals(columns[0])) {
                    continue;
                }
                Matcher coreName = CORE_NAME.matcher(columns[0]);
                if (!coreName.matches()) {
                    throw new IOException("Invalid CPU name in /proc/stat");
                }
                int index = Integer.parseInt(coreName.group(1));
                if (!possible.get(index) || result[index] != null || columns.length <= SOFTIRQ_COLUMN) {
                    throw new IOException("Invalid per-core CPU row");
                }
                result[index] = parseCore(columns, ticksPerSecond);
                hasOnlineCore = true;
            }
            return hasOnlineCore ? result : new CpuCounters[0];
        } catch (ArithmeticException | NumberFormatException exception) {
            throw new IOException("Invalid cumulative CPU counters", exception);
        }
    }

    private static BitSet parsePossibleCpus(String cpuList) throws IOException {
        BitSet possible = new BitSet();
        for (String entry : cpuList.trim().split(",", -1)) {
            Matcher range = CORE_RANGE.matcher(entry);
            if (!range.matches()) {
                throw new IOException("Invalid kernel CPU list");
            }
            int first = Integer.parseInt(range.group(1));
            int last = range.group(2) == null ? first : Integer.parseInt(range.group(2));
            int overlapping = possible.nextSetBit(first);
            if (last < first || last == Integer.MAX_VALUE || (overlapping >= 0 && overlapping <= last)) {
                throw new IOException("Invalid kernel CPU range");
            }
            possible.set(first, last + 1);
        }
        return possible;
    }

    private static CpuCounters parseCore(String[] columns, long ticksPerSecond) throws IOException {
        long total = 0;
        long idle = 0;
        // 406 sums user, nice, system, idle, iowait, irq and softirq. Guest time is
        // already part of user and nice. Steal is outside this stock calculation.
        for (int column = 1; column <= SOFTIRQ_COLUMN; column++) {
            long value = Long.parseLong(columns[column]);
            if (value < 0) {
                throw new IOException("Negative cumulative CPU counter");
            }
            total = Math.addExact(total, value);
            if (column == IDLE_COLUMN) {
                idle = value;
            }
        }
        return new CpuCounters(toMillis(total - idle, ticksPerSecond), toMillis(total, ticksPerSecond));
    }

    private static long toMillis(long ticks, long ticksPerSecond) {
        long millis = Math.multiplyExact(ticks / ticksPerSecond, MILLIS_PER_SECOND);
        long fractionalMillis = Math.multiplyExact(ticks % ticksPerSecond, MILLIS_PER_SECOND)
                / ticksPerSecond;
        return Math.addExact(millis, fractionalMillis);
    }
}
