import * as vscode from 'vscode';
import { WorkspaceContext } from './gradleTreeProvider';

interface DslEntry {
  label: string;
  insertText: string;
  detail: string;
  documentation: string;
  kind: vscode.CompletionItemKind;
}

const TOP_LEVEL_DSL: DslEntry[] = [
  {
    label: 'plugins',
    insertText: 'plugins {\n\t$0\n}',
    detail: 'Gradle plugins block',
    documentation: 'Declares plugins applied to this project (e.g. `java`, `application`).',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'repositories',
    insertText: 'repositories {\n\tmavenCentral()\n}',
    detail: 'Gradle repositories block',
    documentation: 'Configures dependency resolution repositories such as `mavenCentral()`.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'dependencies',
    insertText: 'dependencies {\n\t$0\n}',
    detail: 'Gradle dependencies block',
    documentation: 'Declares compile, runtime, and test dependencies for this project.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'application',
    insertText: 'application {\n\tmainClass.set("$1")\n}',
    detail: 'Application plugin configuration',
    documentation: 'Configures `mainClass` and `applicationName` for the `application` plugin.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'java',
    insertText: 'java {\n\ttoolchain {\n\t\tlanguageVersion.set(JavaLanguageVersion.of(21))\n\t}\n}',
    detail: 'Java plugin extension',
    documentation: 'Configures Java toolchain, source/target compatibility, and Javadoc/sources jars.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'subprojects',
    insertText: 'subprojects {\n\t$0\n}',
    detail: 'Configure all subprojects',
    documentation: 'Applies configuration to every subproject in a multi-project build.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'allprojects',
    insertText: 'allprojects {\n\t$0\n}',
    detail: 'Configure root and all subprojects',
    documentation: 'Applies configuration to the root project and all subprojects.',
    kind: vscode.CompletionItemKind.Keyword,
  },
  {
    label: 'tasks.withType',
    insertText: 'tasks.withType<${1:JavaCompile}>().configureEach {\n\t$0\n}',
    detail: 'Configure tasks by type',
    documentation: 'Configures all tasks of a given type lazily.',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'include',
    insertText: 'include("$1")',
    detail: 'settings.gradle(.kts) subproject include',
    documentation: 'Includes one or more subprojects in `settings.gradle(.kts)`.',
    kind: vscode.CompletionItemKind.Function,
  },
];

const REPO_DSL: DslEntry[] = [
  {
    label: 'mavenCentral()',
    insertText: 'mavenCentral()',
    detail: 'Maven Central repository',
    documentation: 'Adds the Maven Central repository (`https://repo.maven.apache.org/maven2/`).',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'google()',
    insertText: 'google()',
    detail: 'Google Maven repository',
    documentation: 'Adds Google’s Maven repository (Android/Firebase/Jetpack).',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'gradlePluginPortal()',
    insertText: 'gradlePluginPortal()',
    detail: 'Gradle Plugin Portal',
    documentation: 'Adds the official Gradle Plugin Portal repository.',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'mavenLocal()',
    insertText: 'mavenLocal()',
    detail: 'Local ~/.m2 repository',
    documentation: 'Adds the local Maven cache (`~/.m2/repository`).',
    kind: vscode.CompletionItemKind.Method,
  },
  {
    label: 'maven',
    insertText: 'maven {\n\turl = uri("$1")\n}',
    detail: 'Custom Maven repository',
    documentation: 'Configures a custom Maven repository URL.',
    kind: vscode.CompletionItemKind.Method,
  },
];

const DEP_DSL: DslEntry[] = [
  {
    label: 'implementation',
    insertText: 'implementation("$1")',
    detail: 'Compile + runtime dependency (not exposed to consumers)',
    documentation: 'Declares an internal implementation dependency.',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'api',
    insertText: 'api("$1")',
    detail: 'Compile + runtime dependency (exposed to consumers, requires java-library)',
    documentation: 'Declares a transitive API dependency for `java-library` modules.',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'compileOnly',
    insertText: 'compileOnly("$1")',
    detail: 'Compile-time only dependency',
    documentation: 'Dependency available only during compilation (e.g. Lombok, annotations).',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'runtimeOnly',
    insertText: 'runtimeOnly("$1")',
    detail: 'Runtime only dependency',
    documentation: 'Dependency required only at runtime (e.g. JDBC drivers, SLF4J bindings).',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'testImplementation',
    insertText: 'testImplementation("$1")',
    detail: 'Test compile + runtime dependency',
    documentation: 'Declares a dependency for compiling and running tests.',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'testRuntimeOnly',
    insertText: 'testRuntimeOnly("$1")',
    detail: 'Test runtime only dependency',
    documentation: 'Declares a runtime-only test dependency (e.g. `junit-platform-launcher`).',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'annotationProcessor',
    insertText: 'annotationProcessor("$1")',
    detail: 'Annotation processor',
    documentation: 'Adds an annotation processor to the Java compiler processor path.',
    kind: vscode.CompletionItemKind.Function,
  },
  {
    label: 'project',
    insertText: 'project(":$1")',
    detail: 'Multi-module project dependency',
    documentation: 'References a sibling Gradle subproject in the same build.',
    kind: vscode.CompletionItemKind.Function,
  },
];

const PLUGIN_DSL: DslEntry[] = [
  {
    label: 'java',
    insertText: 'java',
    detail: 'Core Java plugin',
    documentation: 'Adds Java compilation, testing, and JAR packaging capabilities.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'java-library',
    insertText: '`java-library`',
    detail: 'Java Library plugin',
    documentation: 'Extends the Java plugin with the `api` configuration for library modules.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'application',
    insertText: 'application',
    detail: 'Application plugin',
    documentation: 'Adds `run`, `startScripts`, and `installDist` tasks for JVM applications.',
    kind: vscode.CompletionItemKind.Module,
  },
  {
    label: 'id',
    insertText: 'id("$1") version "$2"',
    detail: 'Apply community/external plugin by ID',
    documentation: 'Applies an external Gradle plugin with a specific version.',
    kind: vscode.CompletionItemKind.Function,
  },
];

const ALL_ENTRIES: DslEntry[] = [...TOP_LEVEL_DSL, ...REPO_DSL, ...DEP_DSL, ...PLUGIN_DSL];

function detectEnclosingBlock(doc: vscode.TextDocument, pos: vscode.Position): string | undefined {
  let depth = 0;
  for (let line = pos.line; line >= 0; line--) {
    const text = doc.lineAt(line).text;
    const end = line === pos.line ? pos.character : text.length;
    for (let i = end - 1; i >= 0; i--) {
      const ch = text[i];
      if (ch === '}') {
        depth++;
      } else if (ch === '{') {
        if (depth === 0) {
          const header = text.slice(0, i).trim();
          const m = /([A-Za-z0-9_.]+)\s*$/.exec(header);
          return m?.[1];
        }
        depth--;
      }
    }
  }
  return undefined;
}

function toCompletionItem(entry: DslEntry, isGroovy: boolean): vscode.CompletionItem {
  const item = new vscode.CompletionItem(entry.label, entry.kind);
  let snippet = entry.insertText;
  if (isGroovy) {
    snippet = snippet
      .replace(/^([a-zA-Z0-9_]+)\("(\$[0-9]+)"\)$/, "$1 '$2'")
      .replace(/^id\("(\$1)"\) version "(\$2)"$/, "id '$1' version '$2'")
      .replace(/^`java-library`$/, "id 'java-library'")
      .replace(/^tasks\.withType<\$\{1:JavaCompile\}>\(\)\.configureEach \{/, 'tasks.withType(${1:JavaCompile}).configureEach {')
      .replace(/url = uri\("\$1"\)/, "url = uri('$1')");
  }
  item.insertText = new vscode.SnippetString(snippet);
  item.detail = entry.detail;
  item.documentation = new vscode.MarkdownString(entry.documentation);
  return item;
}

export function registerGradleScriptIntellisense(
  context: vscode.ExtensionContext,
  getWorkspaces: () => WorkspaceContext[]
): void {
  const selector: vscode.DocumentSelector = [
    { pattern: '**/*.gradle.kts' },
    { pattern: '**/*.gradle' },
    { language: 'gradle-groovy' },
  ];

  const completionProvider: vscode.CompletionItemProvider = {
    provideCompletionItems(document, position) {
      const isGroovy = document.fileName.endsWith('.gradle') && !document.fileName.endsWith('.gradle.kts');
      const block = detectEnclosingBlock(document, position);
      const items: vscode.CompletionItem[] = [];

      if (block === 'repositories') {
        items.push(...REPO_DSL.map((e) => toCompletionItem(e, isGroovy)));
      } else if (block === 'dependencies') {
        items.push(...DEP_DSL.map((e) => toCompletionItem(e, isGroovy)));
        // Suggest subprojects from imported WorkspaceContext
        for (const ws of getWorkspaces()) {
          for (const mod of ws.modules) {
            if (mod.rootDir !== ws.projectRoot) {
              const label = isGroovy
                ? `implementation project(':${mod.name}')`
                : `implementation(project(":${mod.name}"))`;
              const pItem = new vscode.CompletionItem(
                label,
                vscode.CompletionItemKind.Reference
              );
              pItem.insertText = label;
              pItem.detail = `Subproject at ${mod.rootDir}`;
              items.push(pItem);
            }
          }
        }
      } else if (block === 'plugins') {
        items.push(...PLUGIN_DSL.map((e) => toCompletionItem(e, isGroovy)));
      } else {
        items.push(...TOP_LEVEL_DSL.map((e) => toCompletionItem(e, isGroovy)));
        items.push(...DEP_DSL.map((e) => toCompletionItem(e, isGroovy)));
      }
      return items;
    },
  };

  const hoverProvider: vscode.HoverProvider = {
    provideHover(document, position) {
      const range = document.getWordRangeAtPosition(position, /[A-Za-z0-9_.-]+/);
      if (!range) {
        return undefined;
      }
      const word = document.getText(range);
      const entry = ALL_ENTRIES.find(
        (e) => e.label === word || e.label === `${word}()`
      );
      if (!entry) {
        return undefined;
      }
      const isGroovy = document.fileName.endsWith('.gradle') && !document.fileName.endsWith('.gradle.kts');
      const md = new vscode.MarkdownString();
      md.appendCodeblock(entry.label, isGroovy ? 'groovy' : 'kotlin');
      md.appendMarkdown(`\n\n${entry.documentation}`);
      return new vscode.Hover(md, range);
    },
  };

  const symbolProvider: vscode.DocumentSymbolProvider = {
    provideDocumentSymbols(document) {
      const symbols: vscode.DocumentSymbol[] = [];
      const blockRegex = /^(\s*)([A-Za-z0-9_.<>()]+)\s*\{/;
      for (let i = 0; i < document.lineCount; i++) {
        const line = document.lineAt(i);
        const match = blockRegex.exec(line.text);
        if (match) {
          const name = match[2];
          symbols.push(
            new vscode.DocumentSymbol(
              name,
              'Gradle block',
              vscode.SymbolKind.Namespace,
              line.range,
              line.range
            )
          );
        }
      }
      return symbols;
    },
  };

  context.subscriptions.push(
    vscode.languages.registerCompletionItemProvider(selector, completionProvider, '.', '"', ':'),
    vscode.languages.registerHoverProvider(selector, hoverProvider),
    vscode.languages.registerDocumentSymbolProvider(selector, symbolProvider)
  );
}
