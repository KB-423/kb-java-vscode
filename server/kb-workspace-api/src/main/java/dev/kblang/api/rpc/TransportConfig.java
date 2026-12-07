package dev.kblang.api.rpc;

/**
 * CLI transport configuration supporting {@code --stdio} (default) and {@code --socket <port>}.
 */
public record TransportConfig(Mode mode, int port) {

    public enum Mode {
        STDIO,
        SOCKET
    }

    public static TransportConfig parse(String[] args) {
        if (args == null || args.length == 0) {
            return new TransportConfig(Mode.STDIO, -1);
        }
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--stdio".equals(arg)) {
                return new TransportConfig(Mode.STDIO, -1);
            }
            if ("--socket".equals(arg)) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("--socket requires a port number");
                }
                int port = Integer.parseInt(args[i + 1]);
                if (port <= 0 || port > 65535) {
                    throw new IllegalArgumentException("Invalid port: " + port);
                }
                return new TransportConfig(Mode.SOCKET, port);
            }
            if (arg.startsWith("--socket=")) {
                int port = Integer.parseInt(arg.substring("--socket=".length()));
                if (port <= 0 || port > 65535) {
                    throw new IllegalArgumentException("Invalid port: " + port);
                }
                return new TransportConfig(Mode.SOCKET, port);
            }
        }
        return new TransportConfig(Mode.STDIO, -1);
    }
}
