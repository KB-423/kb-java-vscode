package demo.v21;

public class SwitchPatternAndRecord {

    public sealed interface Shape permits Circle, Rect {}

    public record Point(int x, int y) {}

    public record Circle(Point center, double radius) implements Shape {}

    public record Rect(Point topLeft, int width, int height) implements Shape {}

    public String describe(Shape shape) {
        return switch (shape) {
            case Circle(Point(var cx, var cy), var r) when r > 0 ->
                    "circle@" + cx + "," + cy + ":" + r;
            case Rect(Point(var x, var y), var w, var h) when w > 0 && h > 0 ->
                    "rect@" + x + "," + y + ":" + w + "x" + h;
            case null -> "null-shape";
            default -> "empty-shape";
        };
    }

    public static void main(String[] args) {
        SwitchPatternAndRecord demo = new SwitchPatternAndRecord();
        Shape circle = new Circle(new Point(1, 2), 3.5);
        System.out.println(demo.describe(circle));
    }
}
