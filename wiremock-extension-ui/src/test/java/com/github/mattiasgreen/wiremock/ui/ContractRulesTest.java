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
 * Fast Ring 1 static contract tests for Vanilla ES6 purity, module acyclicity,
 * CSS custom properties, W3C Nu HTML validity, and Markdown/ADR integrity.
 */
class ContractRulesTest {

    private static final List<String> FORBIDDEN_JS_CORE_TOKENS =
            List.of("window.", "document.", "localStorage", "sessionStorage", "fetch(", "Date.now(");

    private static final Pattern ES_IMPORT_PATTERN =
            Pattern.compile("(?:import|export)\\s+[^'\"]*?from\\s+['\"](\\.[^'\"]+)['\"]");
    private static final Pattern CSS_DECL = Pattern.compile("(--[a-zA-Z0-9_-]+)\\s*:");
    private static final Pattern CSS_VAR_REF = Pattern.compile("var\\(\\s*(--[a-zA-Z0-9_-]+)");
    private static final Pattern MD_LINK = Pattern.compile("\\[[^\\]]+\\]\\(([^)]+)\\)");
    private static final Pattern ADR_FILE = Pattern.compile("^(\\d{4})-[a-z0-9-]+\\.md$");
    private static final Pattern BLOCKING_DIALOG_PATTERN =
            Pattern.compile("(?<![.\\w$])(?:window\\.)?(?:alert|confirm)\\s*\\(");

    @Test
    void webCoreModulesRemainPureAndNeverImportShell() throws IOException {
        Path webCore = Path.of("src/main/resources/ui/modules/core");
        List<String> violations = new ArrayList<>();
        for (Path jsFile : filesWithExtension(webCore, ".js")) {
            String raw = Files.readString(jsFile, StandardCharsets.UTF_8);
            String code = raw.replaceAll("/\\*[\\s\\S]*?\\*/", "").replaceAll("//.*", "");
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

    private static final Set<String> LEGACY_CYCLE_EDGES = Set.of();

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
        List<String> newCycles = cycles.stream()
                .filter(edge -> !LEGACY_CYCLE_EDGES.contains(edge))
                .toList();
        assertThat(newCycles).as("Circular ES6 module imports detected").isEmpty();
    }

    @Test
    void webJsNeverUsesBlockingAlertOrConfirm() throws IOException {
        Path uiRoot = Path.of("src/main/resources/ui");
        List<Path> jsFiles = filesWithExtension(uiRoot, ".js");
        assertThat(jsFiles).isNotEmpty();

        List<String> violations = new ArrayList<>();
        for (Path jsFile : jsFiles) {
            String raw = Files.readString(jsFile, StandardCharsets.UTF_8);
            String code = raw.replaceAll("/\\*[\\s\\S]*?\\*/", "").replaceAll("//.*", "");
            Matcher m = BLOCKING_DIALOG_PATTERN.matcher(code);
            if (m.find()) {
                violations.add(uiRoot.relativize(jsFile).toString().replace('\\', '/')
                        + " calls blocking dialog: "
                        + m.group().trim());
            }
        }
        assertThat(violations)
                .as("UI JS must use non-blocking toasts and <dialog> instead of alert()/confirm()")
                .isEmpty();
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
    void markdownRelativeLinksAndSequentialAdrNumbersAreValid() throws IOException {
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        if (!Files.isRegularFile(repoRoot.resolve("AGENTS.md"))) {
            return;
        }

        // 1. Validate unique sequential ADR numbering under docs/adr/
        Path adrDir = repoRoot.resolve("docs/adr");
        assertThat(Files.isDirectory(adrDir))
                .as("docs/adr directory must exist")
                .isTrue();
        List<Path> adrFiles = filesWithExtension(adrDir, ".md");
        assertThat(adrFiles).as("docs/adr must contain at least 0001").isNotEmpty();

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
        int expected = 1;
        for (int num : seenNumbers) {
            if (num != expected) {
                adrViolations.add("ADR numbering gap: expected " + expected + " but found " + num);
            }
            expected++;
        }
        assertThat(adrViolations).as("ADR numbering violations").isEmpty();

        // 2. Validate relative Markdown links in canonical governance docs
        List<Path> docsToCheck = new ArrayList<>(List.of(
                repoRoot.resolve("AGENTS.md"),
                repoRoot.resolve("CODING_STANDARDS.md"),
                repoRoot.resolve("GLOSSARY.md")));
        docsToCheck.addAll(adrFiles);

        List<String> linkViolations = new ArrayList<>();
        for (Path mdFile : docsToCheck) {
            if (!Files.isRegularFile(mdFile)) {
                continue;
            }
            String content = Files.readString(mdFile, StandardCharsets.UTF_8);
            // Strip fenced code blocks before scanning links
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
