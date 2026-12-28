package com.github.mattiasgreen.wiremock.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Fast Ring 1 static contract tests for Vanilla ES6 purity, blocking dialogs ban,
 * ES6 module acyclicity, CSS custom properties, and Markdown/ADR integrity.
 */
class ContractRulesTest {

    private static final List<String> FORBIDDEN_JS_CORE_TOKENS =
            List.of("window.", "document.", "localStorage", "sessionStorage", "fetch(", "Date.now(");

    private static final Pattern BLOCKING_DIALOG_PATTERN =
            Pattern.compile("(?<![.\\w])(?:window\\.)?(?:alert|confirm)\\s*\\(");
    private static final Pattern ES_IMPORT_PATTERN =
            Pattern.compile("(?:import|export)\\s+[^'\"]*?from\\s+['\"](\\.[^'\"]+)['\"]");
    private static final Pattern CSS_DECL = Pattern.compile("(--[a-zA-Z0-9_-]+)\\s*:");
    private static final Pattern CSS_VAR_REF = Pattern.compile("var\\(\\s*(--[a-zA-Z0-9_-]+)");
    private static final Pattern DOM_GET_ELEMENT_BY_ID =
            Pattern.compile("document\\.getElementById\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final Pattern HTML_ID_ATTR = Pattern.compile("\\bid\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern MD_LINK = Pattern.compile("\\[[^\\]]+\\]\\(([^)]+)\\)");
    private static final Pattern ADR_FILE = Pattern.compile("^(\\d{4})-[a-z0-9-]+\\.md$");

    @Test
    void webCoreModulesRemainPureAndNeverImportShell() throws IOException {
        Path webCore = Path.of("src/main/resources/ui/modules/core");
        List<String> violations = new ArrayList<>();
        for (Path jsFile : filesWithExtension(webCore, ".js")) {
            String raw = Files.readString(jsFile, StandardCharsets.UTF_8);
            String code = stripJsComments(raw);
            for (String token : FORBIDDEN_JS_CORE_TOKENS) {
                if (code.contains(token)) {
                    violations.add(jsFile + " contains forbidden browser global/IO token: " + token);
                }
            }
            if (code.contains("../shell/") || code.contains("./shell/") || code.contains("../dom.js")) {
                violations.add(jsFile + " imports from UI shell/DOM modules");
            }
        }
        assertThat(violations).as("JS core purity violations").isEmpty();
    }

    @Test
    void polyglotLibraryModulesHaveZeroWireMockImports() throws IOException {
        Path modulesDir =
                Path.of("src/main/resources/ui/modules").toAbsolutePath().normalize();
        Set<String> standaloneLibraryModules = Set.of(
                "core/html-escape.js",
                "charset-codec.js",
                "pseudo-json.js",
                "highlighter.js",
                "polyglot-ast.js",
                "polyglot-viewer.js",
                "code-editor.js",
                "core/workspace-state.js");

        List<String> violations = new ArrayList<>();
        for (String relPath : standaloneLibraryModules) {
            Path jsFile = modulesDir.resolve(relPath).normalize();
            assertThat(Files.isRegularFile(jsFile))
                    .as("Standalone polyglot module must exist: " + relPath)
                    .isTrue();
            String code = stripJsComments(Files.readString(jsFile, StandardCharsets.UTF_8));
            Matcher m = ES_IMPORT_PATTERN.matcher(code);
            while (m.find()) {
                Path target = jsFile.getParent().resolve(m.group(1)).normalize();
                String targetRel = modulesDir.relativize(target).toString().replace('\\', '/');
                if (!standaloneLibraryModules.contains(targetRel)) {
                    violations.add(relPath + " imports WireMock-coupled module: " + targetRel);
                }
            }
        }
        assertThat(violations)
                .as("Standalone polyglot library modules must never import WireMock-specific modules")
                .isEmpty();
    }

    @Test
    void webJsNeverUsesBlockingAlertOrConfirm() throws IOException {
        Path uiRoot = Path.of("src/main/resources/ui");
        List<String> violations = new ArrayList<>();
        for (Path jsFile : filesWithExtension(uiRoot, ".js")) {
            if ("demo-snapshot.js".equals(jsFile.getFileName().toString())) {
                continue;
            }
            String code = stripJsComments(Files.readString(jsFile, StandardCharsets.UTF_8));
            Matcher m = BLOCKING_DIALOG_PATTERN.matcher(code);
            while (m.find()) {
                violations.add(
                        jsFile + " uses forbidden blocking dialog: " + m.group().trim());
            }
        }
        assertThat(violations).as("Blocking browser dialog violations").isEmpty();
    }

    @Test
    void es6ModuleGraphHasZeroCycles() throws IOException {
        Path uiRoot = Path.of("src/main/resources/ui").toAbsolutePath().normalize();
        List<Path> jsFiles = filesWithExtension(uiRoot, ".js");
        assertThat(jsFiles).isNotEmpty();

        Map<Path, List<Path>> graph = new HashMap<>();
        for (Path jsFile : jsFiles) {
            String content = Files.readString(jsFile, StandardCharsets.UTF_8);
            List<Path> deps = new ArrayList<>();
            Matcher m = ES_IMPORT_PATTERN.matcher(content);
            while (m.find()) {
                Path target = jsFile.getParent().resolve(m.group(1)).normalize();
                deps.add(target);
            }
            graph.put(jsFile, deps);
        }

        Set<Path> visited = new HashSet<>();
        Set<Path> onStack = new HashSet<>();
        List<String> cycles = new ArrayList<>();
        for (Path node : graph.keySet()) {
            if (!visited.contains(node)) {
                dfsCycles(node, graph, visited, onStack, new ArrayDeque<>(), cycles, uiRoot);
            }
        }
        assertThat(cycles).as("Circular ES6 module imports detected").isEmpty();
    }

    @Test
    void cssVariablesAllResolveToDeclaredCustomProperties() throws IOException {
        Path uiRoot = Path.of("src/main/resources/ui");
        List<Path> cssFiles = filesWithExtension(uiRoot, ".css");
        assertThat(cssFiles).isNotEmpty();

        Set<String> declared = new HashSet<>();
        for (Path css : cssFiles) {
            String content = Files.readString(css, StandardCharsets.UTF_8);
            Matcher m = CSS_DECL.matcher(content);
            while (m.find()) {
                declared.add(m.group(1));
            }
        }

        List<String> violations = new ArrayList<>();
        for (Path css : cssFiles) {
            String content = Files.readString(css, StandardCharsets.UTF_8);
            Matcher m = CSS_VAR_REF.matcher(content);
            while (m.find()) {
                if (!declared.contains(m.group(1))) {
                    violations.add(css + " references undefined CSS variable " + m.group(1));
                }
            }
        }
        assertThat(violations).as("Undefined CSS custom properties").isEmpty();
    }

    @Test
    void domIdContractsMatchIndexHtml() throws IOException {
        Path uiRoot = Path.of("src/main/resources/ui");
        Path indexHtml = uiRoot.resolve("index.html");
        Path domJs = uiRoot.resolve("modules/dom.js");
        assertThat(Files.isRegularFile(indexHtml)).as("index.html must exist").isTrue();
        assertThat(Files.isRegularFile(domJs)).as("modules/dom.js must exist").isTrue();

        String html = Files.readString(indexHtml, StandardCharsets.UTF_8);
        Set<String> htmlIds = new HashSet<>();
        List<String> duplicateHtmlIds = new ArrayList<>();
        Matcher idMatcher = HTML_ID_ATTR.matcher(html);
        while (idMatcher.find()) {
            String id = idMatcher.group(1);
            if (!htmlIds.add(id)) {
                duplicateHtmlIds.add(id);
            }
        }
        assertThat(duplicateHtmlIds).as("Duplicate id attributes in index.html").isEmpty();

        String domCode = stripJsComments(Files.readString(domJs, StandardCharsets.UTF_8));
        List<String> missingIds = new ArrayList<>();
        Matcher domMatcher = DOM_GET_ELEMENT_BY_ID.matcher(domCode);
        while (domMatcher.find()) {
            String id = domMatcher.group(1);
            if (!htmlIds.contains(id)) {
                missingIds.add("modules/dom.js references missing index.html id: " + id);
            }
        }
        assertThat(missingIds)
                .as("DOM IDs in modules/dom.js missing from index.html")
                .isEmpty();
    }

    @Test
    void markdownRelativeLinksAndSequentialAdrNumbersAreValid() throws IOException {
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        if (!Files.isRegularFile(repoRoot.resolve("AGENTS.md"))) {
            return;
        }

        Path adrDir = repoRoot.resolve("docs/adr");
        assertThat(Files.isDirectory(adrDir))
                .as("docs/adr directory must exist")
                .isTrue();
        List<Path> adrFiles = filesWithExtension(adrDir, ".md").stream()
                .filter(p -> !"README.md".equalsIgnoreCase(p.getFileName().toString()))
                .toList();
        assertThat(adrFiles).isNotEmpty();

        Set<Integer> seenNumbers = new TreeSet<>();
        List<String> adrViolations = new ArrayList<>();
        for (Path adr : adrFiles) {
            String name = adr.getFileName().toString();
            Matcher m = ADR_FILE.matcher(name);
            if (!m.matches()) {
                adrViolations.add("ADR filename does not match NNNN-slug.md: " + name);
                continue;
            }
            int num = Integer.parseInt(m.group(1));
            if (!seenNumbers.add(num)) {
                adrViolations.add("Duplicate ADR number: " + num + " (" + name + ")");
            }
        }
        assertThat(adrViolations).as("ADR numbering violations").isEmpty();

        List<Path> docsToCheck = new ArrayList<>(List.of(
                repoRoot.resolve("README.md"),
                repoRoot.resolve("AGENTS.md"),
                repoRoot.resolve("CODING_STANDARDS.md"),
                repoRoot.resolve("GLOSSARY.md"),
                repoRoot.resolve("docs/adr/0034-fcis-dmmf-humble-shell-architecture.md")));
        try (Stream<Path> children = Files.list(repoRoot)) {
            children.filter(Files::isDirectory)
                    .map(dir -> dir.resolve("AGENTS.md"))
                    .filter(Files::isRegularFile)
                    .sorted()
                    .forEach(docsToCheck::add);
        }
        docsToCheck.addAll(filesWithExtension(repoRoot.resolve("docs/agents"), ".md"));
        docsToCheck.addAll(filesWithExtension(repoRoot.resolve("docs/spec"), ".md"));

        List<String> linkViolations = new ArrayList<>();
        for (Path mdFile : docsToCheck) {
            if (!Files.isRegularFile(mdFile)) {
                continue;
            }
            String content = Files.readString(mdFile, StandardCharsets.UTF_8);
            String stripped = content.replaceAll("(?s)```.*?```", "");
            Matcher m = MD_LINK.matcher(stripped);
            while (m.find()) {
                String rawTarget = m.group(1).trim();
                if (rawTarget.isEmpty()
                        || rawTarget.startsWith("http://")
                        || rawTarget.startsWith("https://")
                        || rawTarget.startsWith("mailto:")
                        || rawTarget.startsWith("#")) {
                    continue;
                }
                int hashIdx = rawTarget.indexOf('#');
                String pathPart = hashIdx >= 0 ? rawTarget.substring(0, hashIdx) : rawTarget;
                if (pathPart.isEmpty()) {
                    continue;
                }
                Path resolved = mdFile.getParent().resolve(pathPart).normalize();
                if (!Files.exists(resolved)) {
                    linkViolations.add(repoRoot.relativize(mdFile) + " -> broken link: " + rawTarget);
                }
            }
        }
        assertThat(linkViolations).as("Broken relative Markdown links").isEmpty();
    }

    private static String stripJsComments(String raw) {
        return raw.replaceAll("/\\*[\\s\\S]*?\\*/", "").replaceAll("//.*", "");
    }

    private static void dfsCycles(
            Path node,
            Map<Path, List<Path>> graph,
            Set<Path> visited,
            Set<Path> onStack,
            Deque<Path> path,
            List<String> cycles,
            Path root) {
        visited.add(node);
        onStack.add(node);
        path.push(node);
        for (Path dep : graph.getOrDefault(node, List.of())) {
            if (onStack.contains(dep)) {
                String from = root.relativize(node).toString().replace('\\', '/');
                String to = root.relativize(dep).toString().replace('\\', '/');
                cycles.add(from + " -> " + to);
            } else if (!visited.contains(dep) && graph.containsKey(dep)) {
                dfsCycles(dep, graph, visited, onStack, path, cycles, root);
            }
        }
        path.pop();
        onStack.remove(node);
    }

    private static List<Path> filesWithExtension(Path dir, String ext) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(ext))
                    .sorted()
                    .toList();
        }
    }
}
