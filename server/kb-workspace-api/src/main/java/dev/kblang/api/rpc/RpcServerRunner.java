package dev.kblang.api.rpc;

import org.eclipse.lsp4j.jsonrpc.Launcher;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.function.BiFunction;

/**
 * Shared JSON-RPC 2.0 server runner supporting both {@code --stdio} and {@code --socket <port>}.
 */
public final class RpcServerRunner {

    private RpcServerRunner() {
    }

    public record Session<T>(Launcher<T> launcher, Runnable onClose) {
    }

    /**
     * Runs a JSON-RPC server using the specified transport arguments.
     *
     * @param args CLI arguments ({@code --stdio} or {@code --socket <port>})
     * @param serverName human-readable name for stderr logging
     * @param launcherFactory creates an lsp4j {@link Launcher} given input/output streams
     */
    public static <T> void run(
            String[] args,
            String serverName,
            BiFunction<InputStream, OutputStream, Launcher<T>> launcherFactory
    ) throws Exception {
        runWithCleanup(args, serverName, (in, out) -> new Session<>(launcherFactory.apply(in, out), null));
    }

    /**
     * Runs a JSON-RPC server with a per-session cleanup callback invoked when the client disconnects or hits EOF.
     */
    public static <T> void runWithCleanup(
            String[] args,
            String serverName,
            BiFunction<InputStream, OutputStream, Session<T>> sessionFactory
    ) throws Exception {
        TransportConfig config = TransportConfig.parse(args);
        if (config.mode() == TransportConfig.Mode.STDIO) {
            InputStream in = System.in;
            PrintStream rpcOut = System.out;
            // Redirect System.out to System.err so accidental library prints never corrupt JSON-RPC framing.
            System.setOut(System.err);
            System.err.println("[" + serverName + "] Listening on stdio");
            Session<T> session = sessionFactory.apply(in, rpcOut);
            try {
                session.launcher().startListening().get();
            } finally {
                runQuietly(session.onClose());
            }
        } else {
            InetAddress loopback = InetAddress.getLoopbackAddress();
            try (ServerSocket serverSocket = new ServerSocket(config.port(), 1, loopback)) {
                System.err.println("[" + serverName + "] Listening on " + loopback.getHostAddress() + ":" + config.port());
                while (!Thread.currentThread().isInterrupted()) {
                    Socket client = serverSocket.accept();
                    System.err.println("[" + serverName + "] Client connected: " + client.getRemoteSocketAddress());
                    Thread connectionThread = new Thread(() -> handleSocketClient(serverName, client, sessionFactory),
                            serverName + "-socket-client");
                    connectionThread.setDaemon(true);
                    connectionThread.start();
                }
            }
        }
    }

    private static <T> void handleSocketClient(
            String serverName,
            Socket client,
            BiFunction<InputStream, OutputStream, Session<T>> sessionFactory
    ) {
        Session<T> session = null;
        try (client) {
            session = sessionFactory.apply(client.getInputStream(), client.getOutputStream());
            session.launcher().startListening().get();
        } catch (IOException e) {
            System.err.println("[" + serverName + "] Socket I/O error: " + e.getMessage());
        } catch (Exception e) {
            System.err.println("[" + serverName + "] Client session ended: " + e.getMessage());
        } finally {
            if (session != null) {
                runQuietly(session.onClose());
            }
        }
    }

    private static void runQuietly(Runnable onClose) {
        if (onClose != null) {
            try {
                onClose.run();
            } catch (Exception ignored) {
            }
        }
    }
}
