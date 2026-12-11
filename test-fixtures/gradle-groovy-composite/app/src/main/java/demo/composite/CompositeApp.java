package demo.composite;

import demo.included.IncludedUtil;

public class CompositeApp {
    public static String run(String name) {
        return IncludedUtil.decorate(name);
    }
}
