package demo.mixed;

import demo.core.CoreUtil;

public class MultiStringJava {
    private String firstLabel;
    private String secondLabel;

    public MultiStringJava(String firstLabel, String secondLabel) {
        this.firstLabel = firstLabel;
        this.secondLabel = secondLabel;
    }

    public String renderSummary(int rawScore) {
        int clamped = KotlinMathExtKt.clampScore(rawScore);
        String badge = CoreUtil.formatBadge(firstLabel);
        return badge + ":" + secondLabel + "=" + clamped;
    }
}
