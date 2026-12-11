package demo.maven.service;

import demo.maven.api.GreetingService;

/**
 * 默认问候服务 🚀（包含中文与 UTF-16 Emoji 代理对边界）
 */
public class DefaultGreetingService implements GreetingService {
    @Override
    public String greet(String name) {
        String prefix = "你好🚀:";
        return prefix + (name == null ? "guest" : name);
    }

    public static void main(String[] args) {
        DefaultGreetingService service = new DefaultGreetingService();
        System.out.println(service.greet("KB"));
    }
}
