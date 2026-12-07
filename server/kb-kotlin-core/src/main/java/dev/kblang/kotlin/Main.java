package dev.kblang.kotlin;

import dev.kblang.api.rpc.RpcServerRunner;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        RpcServerRunner.run(args, "kb-kotlin-server", (in, out) -> {
            KbKotlinLanguageServer server = new KbKotlinLanguageServer();
            Launcher<LanguageClient> launcher = LSPLauncher.createServerLauncher(server, in, out);
            server.connect(launcher.getRemoteProxy());
            return launcher;
        });
    }
}
