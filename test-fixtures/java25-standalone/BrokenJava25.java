import module java.base;

public class BrokenJava25 {
    public BrokenJava25(int x) {
        int bad = this.hashCode();
        super();
    }
}
