import io.github.rahulsom.formal.support.StateTable;
import io.github.rahulsom.formal.support.TlcStates;
import java.io.StringReader;
import java.util.List;

public class SupportSmoke {
    public static void main(String[] args) {
        var table = StateTable.read(
                new StringReader("name\tfiles\nexample\t[\"one\",\"two\"]\n"), List.of("name", "files"));
        if (!StateTable.stringList(table.get(0).get("files")).equals(List.of("one", "two"))) {
            throw new AssertionError("Incorrect table fixture");
        }
        var dump = TlcStates.read(new StringReader("State 1:\n/\\ name = \"example\"\n"), List.of("name"));
        if (!dump.get(0).get("name").equals("example")) {
            throw new AssertionError("Incorrect TLC fixture");
        }
    }
}
