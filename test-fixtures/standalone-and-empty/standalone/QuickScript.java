public class QuickScript {
    public static String greet(String target) {
        return "Hello, " + target;
    }

    public static void main(String[] args) {
        String msg = greet("Standalone");
        System.out.println(msg);
    }
}
