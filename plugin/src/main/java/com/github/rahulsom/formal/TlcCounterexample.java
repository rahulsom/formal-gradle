package com.github.rahulsom.formal;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Pattern;

/** Converts TLC tool-mode invariant witnesses to the state dump format used by the conformance reader. */
final class TlcCounterexample {
    private static final String MESSAGE_MARKER = "@!@!@";
    private static final String INITIAL_VIOLATION = "2107";
    private static final String INVARIANT_VIOLATION = "2110";
    private static final String TRACE_STATE = "2217";
    private static final Pattern START = Pattern.compile(
            "^@!@!@STARTMSG (" + INITIAL_VIOLATION + "|" + INVARIANT_VIOLATION + "|" + TRACE_STATE + "):[0-9]+ @!@!@$");
    private static final Pattern STATE_HEADER = Pattern.compile("([1-9][0-9]*):(?: .*)?");

    private TlcCounterexample() {}

    static String dump(String log, String invariant) {
        var trace = new StringBuilder();
        var lines = log.lines().iterator();
        boolean matchingViolation = false;
        int nextState = 1;
        while (lines.hasNext()) {
            var start = START.matcher(lines.next());
            if (!start.matches()) continue;
            var code = start.group(1);
            var body = readFrame(lines, code);
            if (code.equals(INITIAL_VIOLATION)
                    && body.get(0).equals("Invariant " + invariant + " is violated by the initial state:")) {
                append(trace, 1, body.subList(1, body.size()));
                return trace.toString();
            }
            if (code.equals(INVARIANT_VIOLATION)) {
                if (nextState > 1) break;
                matchingViolation = body.get(0).equals("Invariant " + invariant + " is violated.");
            } else if (code.equals(TRACE_STATE) && matchingViolation) {
                var header = STATE_HEADER.matcher(body.get(0));
                if (!header.matches() || !header.group(1).equals(Integer.toString(nextState))) {
                    throw new IllegalArgumentException("Expected TLC counterexample state " + nextState);
                }
                append(trace, nextState++, body.subList(1, body.size()));
            }
        }
        if (nextState == 1) {
            throw new IllegalArgumentException("No TLC counterexample states found for invariant " + invariant);
        }
        return trace.toString();
    }

    private static List<String> readFrame(Iterator<String> lines, String code) {
        var body = new ArrayList<String>();
        var end = MESSAGE_MARKER + "ENDMSG " + code + " " + MESSAGE_MARKER;
        while (lines.hasNext()) {
            var line = lines.next();
            if (line.equals(end) && !body.isEmpty()) return body;
            if (line.startsWith(MESSAGE_MARKER)) break;
            body.add(line);
        }
        throw new IllegalArgumentException("Incomplete TLC counterexample message " + code);
    }

    private static void append(StringBuilder trace, int number, List<String> values) {
        if (values.stream().allMatch(String::isBlank)) {
            throw new IllegalArgumentException("No variables in TLC counterexample state " + number);
        }
        trace.append("State ")
                .append(number)
                .append(":\n")
                .append(String.join("\n", values).stripTrailing())
                .append("\n\n");
    }
}
