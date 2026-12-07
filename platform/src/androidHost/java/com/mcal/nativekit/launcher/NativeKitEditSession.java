package com.mcal.nativekit.launcher;

import java.util.Objects;

/** Editing protocol shared by the system editor and native scene. All indices are UTF-16. */
final class NativeKitEditSession {
    String key;
    long epoch, sequence, delivered, generation;
    boolean active = true;
    Snapshot last;
    private boolean submitPending;
    private long submitEpoch, submitGeneration;

    boolean open(String next) {
        if (Objects.equals(key, next)) return false;
        clear(); key = Objects.requireNonNull(next); return true;
    }

    boolean accept(String next, long nextEpoch, long acknowledged) {
        if (!Objects.equals(key, next) || key == null) return false;
        if (epoch == nextEpoch && acknowledged < sequence) return false;
        if (epoch != nextEpoch) { generation++; sequence = acknowledged; }
        else sequence = Math.max(sequence, acknowledged);
        epoch = nextEpoch; delivered = sequence; return true;
    }

    long changed(Snapshot value) {
        if (!active || key == null || value.equals(last)) return 0;
        sequence = Math.addExact(sequence, 1); last = value; return sequence;
    }

    boolean valid(long capturedEpoch, long capturedGeneration) {
        return active && key != null && epoch == capturedEpoch && generation == capturedGeneration;
    }

    void requestSubmit() {
        if (!active || key == null) return;
        submitPending = true; submitEpoch = epoch; submitGeneration = generation;
    }

    boolean takeSubmit() {
        if (!submitPending) return false;
        if (!valid(submitEpoch, submitGeneration)) { submitPending = false; return false; }
        if (sequence != delivered) return false;
        submitPending = false; return true;
    }

    void clear() { key = null; epoch = sequence = delivered = 0; generation++; last = null; submitPending = false; }

    static final class Snapshot {
        final String text;
        final int anchor, caret, from, to;
        Snapshot(String text, int anchor, int caret, int from, int to) {
            this.text = Objects.requireNonNull(text);
            if (anchor < 0 || caret < 0 || anchor > text.length() || caret > text.length() ||
                    !((from == -1 && to == -1) || (from >= 0 && to > from && to <= text.length())))
                throw new IllegalArgumentException("Invalid UTF-16 editor snapshot");
            this.anchor = anchor; this.caret = caret; this.from = from; this.to = to;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Snapshot)) return false;
            Snapshot v = (Snapshot) other;
            return text.equals(v.text) && anchor == v.anchor && caret == v.caret && from == v.from && to == v.to;
        }
        @Override public int hashCode() { return Objects.hash(text, anchor, caret, from, to); }
    }
}
