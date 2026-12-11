package demo.maven.service;

public sealed interface MetricEvent permits MetricEvent.Counter, MetricEvent.Gauge {
    record Counter(String name, long delta) implements MetricEvent {}
    record Gauge(String name, double value) implements MetricEvent {}

    static String describe(MetricEvent event) {
        if (event instanceof Counter c) {
            return c.name() + "+" + c.delta();
        }
        if (event instanceof Gauge g) {
            return g.name() + "=" + g.value();
        }
        return "unknown";
    }
}
