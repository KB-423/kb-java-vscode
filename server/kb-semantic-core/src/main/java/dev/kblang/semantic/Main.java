package dev.kblang.semantic;

import dev.kblang.api.rpc.RpcServerRunner;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        RpcServerRunner.run(args, "kb-java-server", (in, out) -> {
            KbJavaLanguageServer server = new KbJavaLanguageServer();
            Launcher<LanguageClient> launcher = LSPLauncher.createServerLauncher(server, in, out);
            server.connect(launcher.getRemoteProxy());
            return launcher;
        });
    }
}
