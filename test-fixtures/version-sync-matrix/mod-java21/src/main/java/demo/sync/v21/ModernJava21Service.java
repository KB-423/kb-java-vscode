package demo.sync.v21;

public class ModernJava21Service {
    public record Pair(String key, int value) {}

    public String describe(Object input) {
        return switch (input) {
            case Pair(var k, var v) when v > 0 -> k + "=" + v;
            case null -> "null";
            default -> "other";
        };
    }
}
