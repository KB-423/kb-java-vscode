package demo.sync.v8;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

public class LegacyJava8Service {
    public List<String> upper(String... items) {
        return Arrays.stream(items).map(String::toUpperCase).collect(Collectors.toList());
    }
}
