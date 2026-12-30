package com.platform.core.domain.ncm;

import com.platform.core.domain.DomainException;

import java.util.ArrayList;
import java.util.List;

/** Line diff (Myers) rendered in unified format. Bounded in input size and edit distance. */
public final class UnifiedDiff {

    public static final int MAX_LINES = 40_000;
    private static final int MAX_EDIT_DISTANCE = 2_000;
    private static final int CONTEXT = 3;

    private UnifiedDiff() {
    }

    private record Op(char kind, String line) {
    }

    /** Returns an empty string when the two sides are equal. */
    public static String of(String oldName, List<String> a, String newName, List<String> b) {
        if (a.size() > MAX_LINES || b.size() > MAX_LINES) {
            throw new DomainException("QUERY_LIMIT_EXCEEDED", "Configuration has too many lines to diff");
        }
        List<Op> ops = ops(a, b);
        StringBuilder out = new StringBuilder();
        int i = 0;
        int oldLine = 1;
        int newLine = 1;
        while (i < ops.size()) {
            if (ops.get(i).kind() == ' ') {
                oldLine++;
                newLine++;
                i++;
                continue;
            }
            int start = i;
            int lead = 0;
            while (lead < CONTEXT && start > 0 && ops.get(start - 1).kind() == ' ') {
                start--;
                lead++;
            }
            int end = i;
            int equalRun = 0;
            while (end < ops.size()) {
                if (ops.get(end).kind() == ' ') {
                    equalRun++;
                    if (equalRun > 2 * CONTEXT) {
                        break;
                    }
                } else {
                    equalRun = 0;
                }
                end++;
            }
            // Keep at most CONTEXT trailing equal lines.
            int trailing = 0;
            while (end - 1 - trailing >= 0 && ops.get(end - 1 - trailing).kind() == ' ') {
                trailing++;
            }
            end -= Math.max(0, trailing - CONTEXT);
            int oldStart = oldLine - lead;
            int newStart = newLine - lead;
            int oldCount = 0;
            int newCount = 0;
            StringBuilder body = new StringBuilder();
            for (int k = start; k < end; k++) {
                Op op = ops.get(k);
                if (op.kind() != '+') {
                    oldCount++;
                }
                if (op.kind() != '-') {
                    newCount++;
                }
                body.append(op.kind()).append(op.line()).append('\n');
            }
            if (out.isEmpty()) {
                out.append("--- ").append(oldName).append('\n').append("+++ ").append(newName).append('\n');
            }
            out.append("@@ -").append(oldCount == 0 ? oldStart - 1 : oldStart).append(',').append(oldCount)
                    .append(" +").append(newCount == 0 ? newStart - 1 : newStart).append(',').append(newCount)
                    .append(" @@\n").append(body);
            for (int k = i; k < end; k++) {
                if (ops.get(k).kind() != '+') {
                    oldLine++;
                }
                if (ops.get(k).kind() != '-') {
                    newLine++;
                }
            }
            i = end;
        }
        return out.toString();
    }

    private static List<Op> ops(List<String> a, List<String> b) {
        int prefix = 0;
        while (prefix < a.size() && prefix < b.size() && a.get(prefix).equals(b.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < a.size() - prefix && suffix < b.size() - prefix
                && a.get(a.size() - 1 - suffix).equals(b.get(b.size() - 1 - suffix))) {
            suffix++;
        }
        List<Op> ops = new ArrayList<>(a.size() + b.size());
        for (int i = 0; i < prefix; i++) {
            ops.add(new Op(' ', a.get(i)));
        }
        ops.addAll(middle(a.subList(prefix, a.size() - suffix), b.subList(prefix, b.size() - suffix)));
        for (int i = a.size() - suffix; i < a.size(); i++) {
            ops.add(new Op(' ', a.get(i)));
        }
        return ops;
    }

    private static List<Op> middle(List<String> a, List<String> b) {
        int n = a.size();
        int m = b.size();
        int max = Math.min(n + m, MAX_EDIT_DISTANCE);
        List<int[]> trace = new ArrayList<>();
        int[] v = new int[2 * max + 3];
        int offset = max + 1;
        for (int d = 0; d <= max; d++) {
            for (int k = -d; k <= d; k += 2) {
                int x = k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])
                        ? v[offset + k + 1] : v[offset + k - 1] + 1;
                int y = x - k;
                while (x < n && y < m && a.get(x).equals(b.get(y))) {
                    x++;
                    y++;
                }
                v[offset + k] = x;
                if (x >= n && y >= m) {
                    trace.add(slice(v, offset, d));
                    return backtrack(a, b, trace);
                }
            }
            trace.add(slice(v, offset, d));
        }
        // Too different to align cheaply: show a full replacement.
        List<Op> ops = new ArrayList<>(n + m);
        a.forEach(line -> ops.add(new Op('-', line)));
        b.forEach(line -> ops.add(new Op('+', line)));
        return ops;
    }

    private static int[] slice(int[] v, int offset, int d) {
        int[] copy = new int[2 * d + 1];
        System.arraycopy(v, offset - d, copy, 0, copy.length);
        return copy;
    }

    private static List<Op> backtrack(List<String> a, List<String> b, List<int[]> trace) {
        List<Op> reversed = new ArrayList<>();
        int x = a.size();
        int y = b.size();
        for (int d = trace.size() - 1; d > 0; d--) {
            int[] previous = trace.get(d - 1);
            int k = x - y;
            int previousK = k == -d || (k != d && at(previous, d - 1, k - 1) < at(previous, d - 1, k + 1))
                    ? k + 1 : k - 1;
            int previousX = at(previous, d - 1, previousK);
            int previousY = previousX - previousK;
            while (x > previousX && y > previousY && a.get(x - 1).equals(b.get(y - 1))) {
                reversed.add(new Op(' ', a.get(--x)));
                y--;
            }
            if (x == previousX) {
                reversed.add(new Op('+', b.get(--y)));
            } else {
                reversed.add(new Op('-', a.get(--x)));
            }
        }
        while (x > 0 && y > 0) {
            reversed.add(new Op(' ', a.get(--x)));
            y--;
        }
        List<Op> ops = new ArrayList<>(reversed.size());
        for (int i = reversed.size() - 1; i >= 0; i--) {
            ops.add(reversed.get(i));
        }
        return ops;
    }

    private static int at(int[] slice, int d, int k) {
        return slice[k + d];
    }
}
