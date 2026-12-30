package demo.v8;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@DefaultInterfaceApi.Tag("java8")
@DefaultInterfaceApi.Tag("stream")
public class StreamAndLambda implements DefaultInterfaceApi {

    @Override
    public String format(String prefix, int count) {
        return prefix + ":" + count;
    }

    public List<String> processNames(List<String> rawNames) {
        return rawNames.stream()
                .map(DefaultInterfaceApi::normalize)
                .filter(s -> !s.isEmpty())
                .map(s -> format(s, 3))
                .collect(Collectors.toList());
    }

    public String describeDate(int year, int month, int day) {
        LocalDate date = LocalDate.of(year, month, day);
        return Optional.of(date).map(LocalDate::toString).orElse("unknown");
    }

    public static void main(String[] args) {
        StreamAndLambda runner = new StreamAndLambda();
        String formatted = runner.format("demo", 42);
        List<String> items = runner.processNames(Arrays.asList(" alice ", "bob"));
        String dateText = runner.describeDate(2026, 12, 30);
        System.out.println(formatted + "|" + items.size() + "|" + dateText);
    }
}
