package dev.kblang.jvm;

import dev.kblang.api.rpc.RpcServerRunner;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        RpcServerRunner.runWithCleanup(args, "kb-jvm-server", (in, out) -> {
            KbJvmLanguageServer server = new KbJvmLanguageServer();
            Launcher<LanguageClient> launcher = LSPLauncher.createServerLauncher(server, in, out);
            server.connect(launcher.getRemoteProxy());
            return new RpcServerRunner.Session<>(launcher, server::shutdown);
        });
    }
}
