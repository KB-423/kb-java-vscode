package demo.sync.v8;

public class BrokenVarInJava8 {
    public String invalid() {
        var disallowed = "java10+";
        return disallowed;
    }
}
