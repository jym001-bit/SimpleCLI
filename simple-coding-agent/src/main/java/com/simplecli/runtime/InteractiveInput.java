package com.simplecli.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Session-owned input. Only the execution thread drains supplements at model boundaries. */
public final class InteractiveInput {
    private record Entry(String taskId, String text) {}
    private final ArrayDeque<Entry> pending = new ArrayDeque<>();
    private final StringBuilder draft = new StringBuilder();
    private boolean lastWasCr;

    public synchronized String accept(int key, String taskId, boolean steeringEnabled) {
        if (key == 13 || key == 10) {
            if (key == 10 && lastWasCr) {
                lastWasCr = false;
                return null;
            }
            lastWasCr = key == 13;
            String line = draft.toString().strip();
            draft.setLength(0);
            if (line.isEmpty()) return null;
            boolean steer = line.startsWith("/steer ");
            String text = steer ? line.substring(7).strip()
                    : line.startsWith("/next ") ? line.substring(6).strip() : line;
            if (text.isEmpty()) return null;
            boolean current = steer && steeringEnabled;
            pending.addLast(new Entry(current ? taskId : null, text));
            return (current ? "已接收补充要求（下一次模型请求前）: " : "已排队下一轮: ") + text;
        }
        lastWasCr = false;
        if (key == 8 || key == 127) {
            if (!draft.isEmpty()) draft.delete(draft.offsetByCodePoints(draft.length(), -1), draft.length());
        } else if (key >= 32 && key != 127) {
            draft.appendCodePoint(key);
        }
        return null;
    }

    public synchronized void paste(String text) {
        draft.append(text);
    }

    public synchronized boolean hasDraft() { return !draft.isEmpty(); }

    public synchronized String takeDraft() {
        String text = draft.toString();
        draft.setLength(0);
        return text;
    }

    public synchronized String next() {
        Entry entry = pending.pollFirst();
        return entry == null ? null : entry.text();
    }

    public synchronized boolean hasSteering(String taskId) {
        return pending.stream().anyMatch(entry -> taskId.equals(entry.taskId()));
    }

    public synchronized List<String> drainSteering(String taskId) {
        List<String> result = new ArrayList<>();
        pending.removeIf(entry -> {
            if (!taskId.equals(entry.taskId())) return false;
            result.add(entry.text());
            return true;
        });
        return result;
    }
}
