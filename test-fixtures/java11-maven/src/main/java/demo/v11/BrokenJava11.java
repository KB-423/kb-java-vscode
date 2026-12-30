package demo.v11;

public class BrokenJava11 {
    public record RecordNotAllowedInJava11(String name) {}

    public void invalidVar() {
        var nothing = null;
    }
}
