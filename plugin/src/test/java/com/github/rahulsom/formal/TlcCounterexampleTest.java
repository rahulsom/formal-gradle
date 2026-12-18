package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class TlcCounterexampleTest {
    @Test
    void preservesOrderedStatesAndContinuationLines() {
        var log = frame(2110, "Invariant Safe is violated.")
                + frame(2217, "1: <Initial predicate>\n/\\ ids = <<1,\n    2>>")
                + frame(2217, "2: <Next>\n/\\ ids = <<>>");
        assertThat(TlcCounterexample.dump(log, "Safe")).isEqualTo("""
            State 1:
            /\\ ids = <<1,
                2>>

            State 2:
            /\\ ids = <<>>

            """);
    }

    @Test
    void ignoresAStateForADifferentInvariant() {
        var log = frame(2110, "Invariant Other is violated.") + frame(2217, "1: <Initial predicate>\ncount = 0");
        assertThatThrownBy(() -> TlcCounterexample.dump(log, "Safe"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No TLC counterexample states");
    }

    @Test
    void rejectsATruncatedFrameOrMissingState() {
        var violation = frame(2110, "Invariant Safe is violated.");
        assertThatThrownBy(() -> TlcCounterexample.dump(
                        violation + "@!@!@STARTMSG 2217:4 @!@!@\n1: <Initial predicate>\ncount = 0", "Safe"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Incomplete TLC counterexample message");
        assertThatThrownBy(() -> TlcCounterexample.dump(violation + frame(2217, "2: <Next>\ncount = 1"), "Safe"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Expected TLC counterexample state 1");
    }

    private String frame(int code, String message) {
        return "@!@!@STARTMSG %d:4 @!@!@\n%s\n@!@!@ENDMSG %d @!@!@\n".formatted(code, message, code);
    }
}
