cd server

./gradlew installDist

ln -sf "$(pwd)/kb-semantic-core/build/install/kb-java-server/bin/kb-java-server" ~/.local/bin/
ln -sf "$(pwd)/kb-kotlin-core/build/install/kb-kotlin-server/bin/kb-kotlin-server" ~/.local/bin/
ln -sf "$(pwd)/kb-plugin-gradle/build/install/kb-gradle-server/bin/kb-gradle-server" ~/.local/bin/
ln -sf "$(pwd)/kb-plugin-maven/build/install/kb-maven-server/bin/kb-maven-server" ~/.local/bin/

cd ../extensions
for ext in kb-java kb-gradle kb-maven; do
    (cd "$ext" && npm install && npm run build && npx -y @vscode/vsce package --no-dependencies --allow-missing-repository && code --install-extension "./${ext}-0.1.0.vsix" --force)
done