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
        TransportConfig config = TransportConfig.parse(args);
        if (config.mode() == TransportConfig.Mode.STDIO) {
            InputStream in = System.in;
            PrintStream rpcOut = System.out;
            // Redirect System.out to System.err so accidental library prints never corrupt JSON-RPC framing.
            System.setOut(System.err);
            System.err.println("[" + serverName + "] Listening on stdio");
            Launcher<T> launcher = launcherFactory.apply(in, rpcOut);
            launcher.startListening().get();
        } else {
            InetAddress loopback = InetAddress.getLoopbackAddress();
            try (ServerSocket serverSocket = new ServerSocket(config.port(), 1, loopback)) {
                System.err.println("[" + serverName + "] Listening on " + loopback.getHostAddress() + ":" + config.port());
                while (!Thread.currentThread().isInterrupted()) {
                    Socket client = serverSocket.accept();
                    System.err.println("[" + serverName + "] Client connected: " + client.getRemoteSocketAddress());
                    Thread connectionThread = new Thread(() -> handleSocketClient(serverName, client, launcherFactory),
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
            BiFunction<InputStream, OutputStream, Launcher<T>> launcherFactory
    ) {
        try (client) {
            Launcher<T> launcher = launcherFactory.apply(client.getInputStream(), client.getOutputStream());
            launcher.startListening().get();
        } catch (IOException e) {
            System.err.println("[" + serverName + "] Socket I/O error: " + e.getMessage());
        } catch (Exception e) {
            System.err.println("[" + serverName + "] Client session ended: " + e.getMessage());
        }
    }
}
