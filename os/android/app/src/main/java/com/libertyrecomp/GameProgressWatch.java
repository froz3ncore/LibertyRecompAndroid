package com.libertyrecomp;

import java.util.Arrays;

/** Samples guest work independently of the game and renderer threads. */
final class GameProgressWatch {
    static final long REPORT_MS = 8_000;
    static final long RECOVER_MS = 60_000;
    private static final String[] STAGES = {
        "cutscene-prepare", "cutscene-blocking-prepare", "cutscene-stop", "tv-bink-bind"
    };
    private static final String[] INPUT_FLAGS = {
        "valid", "cutscene", "loading", "gameplay_allowed", "native_input_allowed",
        "title_input_owned", "touch_controls_active", "scoped"
    };
    private static final int INPUT = 1 + 2 * STAGES.length;
    private static final int CUTSCENE_STOP_ACTIVITY = 3;
    private final long[] lastChanged = new long[STAGES.length + 1];
    private long foreground = -1;
    private long[] previous;
    private long[] checkpoint;
    private long checkpointTime;
    private boolean checkpointStalled;

    void sample(long session, long now, long[] counts) {
        if (session >= 0 && foreground != session) {
            foreground = session;
            // Time spent outside the game cannot contribute to a stall.
            Arrays.fill(lastChanged, now);
        }
        if (previous == null || previous[0] != counts[0]) lastChanged[0] = now;
        for (int stage = 0; stage < STAGES.length; stage++) {
            int index = 1 + 2 * stage;
            if (previous == null || counts[index] != previous[index]
                    || counts[index + 1] != previous[index + 1]) {
                lastChanged[stage + 1] = now;
            }
        }
        previous = counts;
    }

    String stalled(long now, long limit) {
        for (int stage = 0; stage < STAGES.length; stage++) {
            int index = 1 + 2 * stage;
            long elapsed = now - lastChanged[stage + 1];
            if (previous[index] != previous[index + 1] && elapsed >= limit) {
                return STAGES[stage] + " has not returned for " + elapsed + " ms";
            }
        }
        long elapsed = now - lastChanged[0];
        if (previous[0] != 0 && elapsed >= limit) {
            return "no completed guest frame submission for " + elapsed + " ms";
        }
        return null;
    }

    boolean checkpointDue(long now, boolean stalled) {
        if (stalled != checkpointStalled) return true;
        if (checkpoint != null && now - checkpointTime < REPORT_MS) return false;
        // TV binding can change every frame. Capture it alongside cutscene
        // changes and stalls without writing a checkpoint for every TV frame.
        for (int index = 1; index < INPUT - 2; index++) {
            if (previous[index] != (checkpoint == null ? 0 : checkpoint[index])) return true;
        }
        // Scripted control and scoped aim can change right after the cutscene,
        // even when guest frames and video calls both keep moving.
        if (checkpoint != null && now - lastChanged[CUTSCENE_STOP_ACTIVITY] <= 3 * REPORT_MS) {
            return (int) previous[INPUT] != (int) checkpoint[INPUT];
        }
        return false;
    }

    void checkpointWritten(long now, boolean stalled) {
        checkpoint = previous;
        checkpointTime = now;
        checkpointStalled = stalled;
    }

    String describe(long now) {
        StringBuilder out = new StringBuilder("guest frame submissions completed: ")
                .append(previous[0]).append(", unchanged ms: ").append(now - lastChanged[0]);
        for (int stage = 0; stage < STAGES.length; stage++) {
            int index = 1 + 2 * stage;
            out.append('\n').append(STAGES[stage]).append(": entered=").append(previous[index])
                    .append(" returned=").append(previous[index + 1])
                    .append(" unchanged ms=").append(now - lastChanged[stage + 1]);
        }
        long input = previous[INPUT];
        out.append("\ninput poll epoch: ").append(input >>> 32);
        for (int bit = 0; bit < INPUT_FLAGS.length; bit++) {
            out.append(' ').append(INPUT_FLAGS[bit]).append('=').append((input >>> bit) & 1);
        }
        return out.append('\n').toString();
    }
}
