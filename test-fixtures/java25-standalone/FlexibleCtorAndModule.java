import module java.base;

public class FlexibleCtorAndModule {

    private final String label;
    private final int level;

    public FlexibleCtorAndModule(String label, int level) {
        if (label == null || label.isBlank()) {
            throw new IllegalArgumentException("label must not be blank");
        }
        int clamped = Math.max(1, level);
        super();
        this.label = label;
        this.level = clamped;
    }

    public Map<String, Object> snapshot() {
        List<String> keys = List.of("label", "level");
        return Map.of(keys.getFirst(), label, keys.getLast(), level);
    }

    public static void main(String[] args) {
        FlexibleCtorAndModule sample = new FlexibleCtorAndModule("mod", 25);
        System.out.println(sample.snapshot());
    }
}
