package demo.v8;

public class BrokenJava8 {
    public String invalidUnderJava8() {
        var notAllowedInJava8 = "nope";
        return notAllowedInJava8;
    }
}
