package dev.kblang.gradle;

import dev.kblang.api.rpc.RemoteClient;
import dev.kblang.api.rpc.RpcServerRunner;
import org.eclipse.lsp4j.jsonrpc.Launcher;

public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        RpcServerRunner.run(args, "kb-gradle-server", (in, out) ->
                new Launcher.Builder<RemoteClient>()
                        .setLocalService(new GradleServerImpl())
                        .setRemoteInterface(RemoteClient.class)
                        .setInput(in)
                        .setOutput(out)
                        .create()
        );
    }
}
