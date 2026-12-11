package demo.gjava.cli;

import demo.gjava.lib.Formatter;

public class AppMain {
    public static void main(String[] args) {
        String label = Formatter.bracket("gradle-java");
        System.out.println(label);
    }
}
