plugins {
    `java-library`
}

dependencies {
    api("org.eclipse.lsp4j:org.eclipse.lsp4j:0.24.0")
    api("org.eclipse.lsp4j:org.eclipse.lsp4j.jsonrpc:0.24.0")
    compileOnly("org.vineflower:vineflower:1.11.1")
    testImplementation("org.vineflower:vineflower:1.11.1")
}
