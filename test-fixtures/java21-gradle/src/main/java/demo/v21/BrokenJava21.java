package demo.v21;

public class BrokenJava21 {
    public String brokenSwitch(Object value) {
        return switch (value) {
            case String s -> s.toUpperCase();
        };
    }
}
