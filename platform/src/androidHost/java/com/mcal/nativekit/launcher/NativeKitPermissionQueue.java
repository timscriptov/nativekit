package com.mcal.nativekit.launcher;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** An Android dialog keeps its slot until its result, even after its caller is cancelled. */
final class NativeKitPermissionQueue {
    static final class Request {
        final long token;
        final int mask;
        int code;
        boolean cancelled;
        Request(long token, int mask) { this.token = token; this.mask = mask; }
    }
    private final ArrayDeque<Request> waiting = new ArrayDeque<>();
    private Request current;
    private boolean enabled, closed;

    void add(long token, int mask) {
        if (closed || !enabled) throw new IllegalStateException("Permission owner is inactive");
        if (token <= 0 || mask <= 0 || (mask & ~3) != 0) throw new IllegalArgumentException("Invalid capture permission request");
        if (current != null && current.token == token) throw new IllegalArgumentException("Duplicate permission request");
        for (Request request : waiting) if (request.token == token) throw new IllegalArgumentException("Duplicate permission request");
        waiting.add(new Request(token, mask));
    }
    Request next() {
        if (closed || !enabled || current != null) return null;
        current = waiting.poll(); return current;
    }
    Request complete(int code) {
        if (current == null || current.code != code) return null;
        Request result = current; current = null; return result;
    }
    void cancel(long token) {
        waiting.removeIf(request -> request.token == token);
        if (current != null && current.token == token) current.cancelled = true;
    }
    List<Request> active(boolean value) {
        enabled = value && !closed;
        List<Request> cancelled = new ArrayList<>();
        if (!enabled) {
            cancelled.addAll(waiting); waiting.clear();
            if (current != null && !current.cancelled) { current.cancelled = true; cancelled.add(current); }
        }
        return cancelled;
    }
    List<Request> close() { closed = true; return active(false); }
}
