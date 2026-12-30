package demo.v8;

import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

public interface DefaultInterfaceApi {
    String format(String prefix, int count);

    default String greetWithDefault(String user) {
        return format("hello-" + user, 1);
    }

    static String normalize(String input) {
        return input == null ? "" : input.trim();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @interface Tags {
        Tag[] value();
    }

    @Repeatable(Tags.class)
    @Retention(RetentionPolicy.RUNTIME)
    @interface Tag {
        String value();
    }
}
