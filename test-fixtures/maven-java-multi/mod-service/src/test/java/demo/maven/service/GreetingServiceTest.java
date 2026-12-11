package demo.maven.service;

public class GreetingServiceTest {
    public void verifyGreet() {
        DefaultGreetingService service = new DefaultGreetingService();
        String output = service.greet("Test");
        if (!output.contains("Test")) {
            throw new AssertionError("Expected Test in greeting");
        }
    }
}
