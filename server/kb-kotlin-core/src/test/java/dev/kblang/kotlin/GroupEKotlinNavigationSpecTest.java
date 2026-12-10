package dev.kblang.kotlin;

import dev.kblang.api.DependencyInfo;
import dev.kblang.api.ModuleInfo;
import dev.kblang.api.WorkspaceContext;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.ImplementationParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.TypeDefinitionParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Group E specification tests for {@code kb-kotlin-server}:
 * cross-module definition (E1), typeDefinition (E3), class & method implementation (E4), and references (E5).
 */
class GroupEKotlinNavigationSpecTest {

    private static final long TIMEOUT_SEC = 10;
    private KbKotlinLanguageServer activeServer;

    @AfterEach
    void tearDown() throws Exception {
        if (activeServer != null) {
            activeServer.shutdown().get(TIMEOUT_SEC, TimeUnit.SECONDS);
            activeServer = null;
        }
    }

    @Test
    @DisplayName("E1, E3, E4 & E5 (Kotlin): Cross-module definition, typeDefinition, class+method implementation, and references")
    void e1_e3_e4_e5_kotlinNavigationMatrix(@TempDir Path tempDir) throws Exception {
        Path sysRoot = tempDir.resolve("mod-system");
        Path appRoot = tempDir.resolve("mod-app");
        Path sysPkg = Files.createDirectories(sysRoot.resolve("src/main/kotlin/demo"));
        Path appPkg = Files.createDirectories(appRoot.resolve("src/main/kotlin/demo"));

        Path contract = sysPkg.resolve("Contract.kt");
        String contractSrc = """
                package demo
                interface Greeter {
                    fun greet(name: String): String
                }
                class DefaultGreeter : Greeter {
                    override fun greet(name: String): String = "hi $name"
                }
                """;
        Files.writeString(contract, contractSrc);

        Path caller = appPkg.resolve("Caller.kt");
        String callerSrc = """
                package demo
                fun run(g: Greeter): String {
                    return g.greet("kt")
                }
                """;
        Files.writeString(caller, callerSrc);

        ModuleInfo sys = new ModuleInfo("mod-system", sysRoot.toString());
        sys.setGroupId("dev.kblang.groupe");
        sys.setSourceRoots(List.of(sysRoot.resolve("src/main/kotlin").toString()));
        sys.setLanguages(List.of("kotlin"));

        ModuleInfo app = new ModuleInfo("mod-app", appRoot.toString());
        app.setGroupId("dev.kblang.groupe");
        app.setSourceRoots(List.of(appRoot.resolve("src/main/kotlin").toString()));
        app.setLanguages(List.of("kotlin"));
        app.getDependencies().add(new DependencyInfo(
                app.getGroupId(), sys.getName(), "1.0.0-SNAPSHOT", "compile",
                sysRoot.resolve("pom.xml").toString(), null
        ));

        WorkspaceContext ctx = new WorkspaceContext(tempDir.toString(), tempDir.toString(), "maven");
        ctx.setTargetJavaVersion("17");
        ctx.setModules(List.of(sys, app));

        KbKotlinLanguageServer server = new KbKotlinLanguageServer();
        server.updateWorkspace(ctx);
        this.activeServer = server;

        String contractUri = contract.toUri().toString();
        String callerUri = caller.toUri().toString();
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(contractUri, "kotlin", 1, contractSrc)
        ));
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(
                new TextDocumentItem(callerUri, "kotlin", 1, callerSrc)
        ));

        // E1: Definition across module
        Either<List<? extends Location>, List<? extends LocationLink>> defRes = server.getTextDocumentService()
                .definition(new DefinitionParams(new TextDocumentIdentifier(callerUri), new Position(2, 14)))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(defRes.isRight() && !defRes.getRight().isEmpty());
        assertTrue(defRes.getRight().get(0).getTargetUri().endsWith("Contract.kt"));

        // E3: TypeDefinition on `g`
        Either<List<? extends Location>, List<? extends LocationLink>> typeDef = server.getTextDocumentService()
                .typeDefinition(new TypeDefinitionParams(new TextDocumentIdentifier(callerUri), new Position(2, 11)))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(typeDef);

        // E4: Class implementation on `Greeter` -> `DefaultGreeter`
        Either<List<? extends Location>, List<? extends LocationLink>> classImpl = server.getTextDocumentService()
                .implementation(new ImplementationParams(new TextDocumentIdentifier(contractUri), new Position(1, 12)))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(classImpl.isLeft() && !classImpl.getLeft().isEmpty(),
                "Expected DefaultGreeter as implementation of Greeter");

        // E4: Method implementation on `Greeter.greet` -> `DefaultGreeter.greet`
        Either<List<? extends Location>, List<? extends LocationLink>> methodImpl = server.getTextDocumentService()
                .implementation(new ImplementationParams(new TextDocumentIdentifier(contractUri), new Position(2, 10)))
                .get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertTrue(methodImpl.isLeft() && !methodImpl.getLeft().isEmpty(),
                "Expected DefaultGreeter.greet as method implementation");
        assertEquals(5, methodImpl.getLeft().get(0).getRange().getStart().getLine());

        // E5: References with includeDeclaration
        List<? extends Location> refs = server.getTextDocumentService().references(new ReferenceParams(
                new TextDocumentIdentifier(contractUri), new Position(2, 10), new ReferenceContext(true)
        )).get(TIMEOUT_SEC, TimeUnit.SECONDS);
        assertFalse(refs.isEmpty());
    }
}
