package demo.mixed;

public class MixedJavaTest {
    public String verify() {
        MultiStringJava sample = new MultiStringJava("A", "B");
        return sample.renderSummary(50);
    }
}
