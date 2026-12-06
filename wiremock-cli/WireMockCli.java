package com.github.mattiasgreen.wiremock.cli;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Lightweight, zero-compile CLI for WireMock Standalone &amp; Extensions suite.
 *
 * <p>Can be run directly via JDK 21 JEP 330:
 * <pre>{@code
 * java WireMockCli.java [command] [options]
 * }</pre>
 * or via the companion shell wrapper {@code bin/wm}.
 */
public final class WireMockCli {

    public static final String DEFAULT_SERVER_URL = "http://localhost:8080";
    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault());

    public static void main(String[] args) {
        int exitCode = run(args, System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0 || CliArgs.isHelpArg(args[0])) {
            printUsage(out);
            return 0;
        }

        String rawCommand = args[0].toLowerCase(Locale.ROOT);
        CliArgs.Command command = CliArgs.resolveCommand(rawCommand);
        String serverUrl = CliArgs.resolveServerUrl(args);
        boolean noColor = CliArgs.hasFlag(args, "--no-color") || System.getenv("NO_COLOR") != null;
        ConsoleFormatter fmt = new ConsoleFormatter(!noColor);
        HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        try {
            return dispatchCommand(command, rawCommand, client, serverUrl, args, fmt, out, err);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.println("\nOperation cancelled.");
            return 130;
        } catch (Exception e) {
            err.println("Error: " + ErrorFormatter.formatErrorMessage(e, serverUrl));
            return 1;
        }
    }

    private static int dispatchCommand(
            CliArgs.Command command,
            String rawCommand,
            HttpClient client,
            String serverUrl,
            String[] args,
            ConsoleFormatter fmt,
            PrintStream out,
            PrintStream err)
            throws Exception {
        return switch (command) {
            case INFO -> InfoCommand.execute(client, serverUrl, fmt, out, err);
            case STUBS -> StubsCommand.execute(client, serverUrl, args, fmt, out, err);
            case TAIL -> TailCommand.execute(client, serverUrl, args, fmt, out, err);
            case TOXICS -> ToxicsCommand.execute(client, serverUrl, args, fmt, out, err);
            case PROXY -> executeProxy(CliArgs.stripFirstArg(args), err);
            case VERSION -> printVersion(out);
            case UNKNOWN -> {
                err.println("Unknown command: '" + sanitize(rawCommand) + "'. Run 'wm --help' for usage.");
                yield 1;
            }
        };
    }

    private static int printVersion(PrintStream out) {
        String ver = WireMockCli.class.getPackage().getImplementationVersion();
        String resolvedVer = (ver != null && !ver.isBlank()) ? ver : "1.5.1-dev";
        String javaVer = System.getProperty("java.version", "21");
        String osName = System.getProperty("os.name", "unknown");
        out.println("wiremock-cli v" + resolvedVer + " (JDK " + javaVer + ", " + osName + ")");
        return 0;
    }

    // =========================================================================
    // Subcommand: info
    // =========================================================================

    private static final class InfoCommand {
        static int execute(HttpClient client, String serverUrl, ConsoleFormatter fmt, PrintStream out, PrintStream err)
                throws Exception {
            out.println(fmt.bold("WireMock Instance Probe: ") + serverUrl);
            out.println();

            HttpResponse<String> coreResp = sendGet(client, serverUrl, "/__admin/mappings");
            if (coreResp.statusCode() != 200) {
                err.println(fmt.red("✗ Server unreachable or not a valid WireMock instance (status: "
                        + coreResp.statusCode()
                        + ")"));
                return 1;
            }

            out.println(fmt.bold("Core Capabilities:"));
            out.println("  " + fmt.green("✓") + " Stubs Catalog        " + fmt.dim("/__admin/mappings"));
            out.println("  " + fmt.green("✓") + " Request Journal      " + fmt.dim("/__admin/requests"));
            out.println("  " + fmt.green("✓") + " FSM Scenarios        " + fmt.dim("/__admin/scenarios"));
            out.println();

            out.println(fmt.bold("Extensions Suite Matrix:"));
            probeExtension(client, serverUrl, "tcp-netem", "/__admin/tcp-netem/proxies", fmt, out);
            probeExtension(client, serverUrl, "stateful", "/__admin/stateful/models", fmt, out);
            probeExtension(client, serverUrl, "otel metrics", "/__admin/metrics/prometheus", fmt, out);
            probeExtension(client, serverUrl, "console ui", "/__admin/ui/", fmt, out);
            out.println();
            return 0;
        }

        private static void probeExtension(
                HttpClient client, String serverUrl, String name, String path, ConsoleFormatter fmt, PrintStream out) {
            try {
                HttpResponse<String> resp = sendGet(client, serverUrl, path);
                boolean available = resp.statusCode() == 200 || resp.statusCode() == 302;
                if (available) {
                    out.printf("  %s %-20s %s%n", fmt.green("✓"), name, fmt.dim(path));
                } else {
                    out.printf("  %s %-20s %s%n", fmt.dim("✗"), name, fmt.dim("(Not installed - returned 404)"));
                }
            } catch (IOException | InterruptedException | RuntimeException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                out.printf("  %s %-20s %s%n", fmt.dim("✗"), name, fmt.dim("(Probe error)"));
            }
        }
    }

    // =========================================================================
    // Subcommand: stubs
    // =========================================================================

    private static final class StubsCommand {
        static int execute(
                HttpClient client,
                String serverUrl,
                String[] args,
                ConsoleFormatter fmt,
                PrintStream out,
                PrintStream err)
                throws Exception {
            boolean jsonOutput = CliArgs.hasFlag(args, "--json");
            String filterExpr = CliArgs.extractFilterExpression(args, "stubs", "list", "ls");

            HttpResponse<String> resp = sendGet(client, serverUrl, "/__admin/mappings");
            if (resp.statusCode() != 200) {
                err.println(fmt.red("Failed to fetch stubs from " + serverUrl + " (HTTP " + resp.statusCode() + ")"));
                return 1;
            }

            List<Map<String, Object>> stubs = new ArrayList<>(parseActiveStubs(resp.body()));
            stubs.addAll(fetchDisabledStubs(client, serverUrl));

            List<Map<String, Object>> matched = filterStubs(stubs, filterExpr);
            if (jsonOutput) {
                out.println(MiniJson.toJson(matched));
                return 0;
            }
            if (matched.isEmpty()) {
                printEmptyStubsMessage(stubs.size(), serverUrl, filterExpr, fmt, out);
                return 0;
            }

            renderStubTable(matched, stubs.size(), fmt, out);
            return 0;
        }

        private static List<Map<String, Object>> parseActiveStubs(String body) {
            Object parsed = MiniJson.parse(body);
            if (parsed instanceof Map<?, ?> map) {
                return extractMapList(map.get("mappings"));
            }
            return List.of();
        }

        private static List<Map<String, Object>> fetchDisabledStubs(HttpClient client, String serverUrl)
                throws InterruptedException {
            try {
                HttpResponse<String> resp = sendGet(client, serverUrl, "/__admin/stubs/disabled");
                if (resp.statusCode() != 200) {
                    return List.of();
                }
                List<Map<String, Object>> raw = extractMapList(MiniJson.parse(resp.body()));
                List<Map<String, Object>> marked = new ArrayList<>(raw.size());
                for (Map<String, Object> item : raw) {
                    Map<String, Object> copy = new HashMap<>(item);
                    copy.put("_disabled", Boolean.TRUE);
                    marked.add(copy);
                }
                return marked;
            } catch (IOException | RuntimeException ignored) {
                // Disabled stubs endpoint is optional
                return List.of();
            }
        }

        private static List<Map<String, Object>> filterStubs(List<Map<String, Object>> stubs, String filterExpr) {
            if (filterExpr.isBlank()) {
                return stubs;
            }
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> stub : stubs) {
                if (QueryEvaluator.matchesStub(filterExpr, stub)) {
                    matched.add(stub);
                }
            }
            return matched;
        }

        private static void printEmptyStubsMessage(
                int totalStubs, String serverUrl, String filterExpr, ConsoleFormatter fmt, PrintStream out) {
            if (totalStubs == 0) {
                out.println(fmt.dim("No stubs registered at " + serverUrl));
            } else {
                out.println(
                        fmt.dim("No stubs matched query: '" + filterExpr + "' (total registered: " + totalStubs + ")"));
            }
        }

        private static void renderStubTable(
                List<Map<String, Object>> matched, int totalStubs, ConsoleFormatter fmt, PrintStream out) {
            out.println(fmt.bold(String.format(
                    "%-10s %-7s %-6s %-40s %s", "STATUS", "METHOD", "RESP", "URL / PATTERN", "NAME / ID")));
            out.println(fmt.dim("─".repeat(85)));
            for (Map<String, Object> stub : matched) {
                renderStubRow(stub, fmt, out);
            }
            out.println();
            out.println(fmt.dim("Showing " + matched.size() + " of " + totalStubs + " stubs."));
        }

        private static void renderStubRow(Map<String, Object> stub, ConsoleFormatter fmt, PrintStream out) {
            boolean isDisabled = Boolean.TRUE.equals(stub.get("_disabled"));
            String statusBadge = isDisabled ? fmt.dim("[DISABLED]") : fmt.green("[ACTIVE]  ");
            Map<String, Object> req = nestedMap(stub, "request");
            String method = stringField(req, "method", "ANY");
            String url = extractStubUrl(req);
            String respStatus = stringField(nestedMap(stub, "response"), "status", "200");
            String name = resolveStubName(stub);

            out.println(String.format(
                    "%s %s %-6s %-40s %s",
                    statusBadge,
                    fmt.methodBadge(method),
                    fmt.statusBadge(respStatus),
                    truncate(url, 40),
                    fmt.dim(truncate(name, 30))));
        }

        private static String resolveStubName(Map<String, Object> stub) {
            Object nameObj = stub.get("name");
            if (nameObj != null) {
                return nameObj.toString();
            }
            Object idObj = stub.get("id");
            if (idObj != null) {
                String id = idObj.toString();
                return id.substring(0, Math.min(8, id.length())) + "...";
            }
            return "-";
        }
    }

    // =========================================================================
    // Subcommand: tail
    // =========================================================================

    private static final class TailCommand {
        private record Options(
                boolean follow, boolean unmatchedOnly, boolean showDiff, int limit, long intervalMs, String filter) {}

        static int execute(
                HttpClient client,
                String serverUrl,
                String[] args,
                ConsoleFormatter fmt,
                PrintStream out,
                PrintStream err)
                throws Exception {
            Options opts = parseOptions(args);
            Set<String> seenIds = new HashSet<>();

            if (opts.follow()) {
                printFollowBanner(serverUrl, opts, fmt, out);
            }

            do {
                int status = fetchAndRenderBatch(client, serverUrl, opts, seenIds, fmt, out, err);
                if (status != 0 && !opts.follow()) {
                    return status;
                }
                if (opts.follow()) {
                    Thread.sleep(opts.intervalMs());
                }
            } while (opts.follow());

            return 0;
        }

        private static Options parseOptions(String[] args) {
            boolean follow = CliArgs.hasFlag(args, "-f", "--follow");
            boolean unmatchedOnly = CliArgs.hasFlag(args, "-u", "--unmatched");
            boolean showDiff = CliArgs.hasFlag(args, "--diff");
            int limit = CliArgs.parseIntOption(args, "-n", "--limit", follow ? 10 : 20);
            long intervalMs = CliArgs.parseLongOption(args, "--interval", 1000L);
            String filter = CliArgs.extractFilterExpression(args, "tail", "traffic", "journal");
            return new Options(follow, unmatchedOnly, showDiff, limit, intervalMs, filter);
        }

        private static void printFollowBanner(String serverUrl, Options opts, ConsoleFormatter fmt, PrintStream out) {
            out.println(fmt.bold("Streaming traffic from: ") + serverUrl + fmt.dim(" (Ctrl+C to stop)"));
            if (opts.unmatchedOnly()) {
                out.println(fmt.yellow("Filtering: Unmatched (404) requests only"));
            }
            if (!opts.filter().isBlank()) {
                out.println(fmt.cyan("Filter: " + opts.filter()));
            }
            out.println();
        }

        private static int fetchAndRenderBatch(
                HttpClient client,
                String serverUrl,
                Options opts,
                Set<String> seenIds,
                ConsoleFormatter fmt,
                PrintStream out,
                PrintStream err)
                throws Exception {
            HttpResponse<String> resp = sendGet(client, serverUrl, "/__admin/requests?limit=" + opts.limit());
            if (resp.statusCode() != 200) {
                err.println(fmt.red("Failed to fetch journal: HTTP " + resp.statusCode()));
                return 1;
            }

            List<Map<String, Object>> requests = new ArrayList<>(parseRequests(resp.body()));
            Collections.reverse(requests);
            for (Map<String, Object> reqEntry : requests) {
                renderIfEligible(reqEntry, opts, seenIds, fmt, out);
            }
            return 0;
        }

        private static List<Map<String, Object>> parseRequests(String body) {
            Object parsed = MiniJson.parse(body);
            if (parsed instanceof Map<?, ?> map) {
                return extractMapList(map.get("requests"));
            }
            return List.of();
        }

        private static void renderIfEligible(
                Map<String, Object> reqEntry,
                Options opts,
                Set<String> seenIds,
                ConsoleFormatter fmt,
                PrintStream out) {
            String id = stringField(reqEntry, "id", "");
            if (opts.follow() && seenIds.contains(id)) {
                return;
            }
            seenIds.add(id);

            boolean wasMatched = !Boolean.FALSE.equals(reqEntry.get("wasMatched"));
            if (opts.unmatchedOnly() && wasMatched) {
                return;
            }
            if (!opts.filter().isBlank() && !QueryEvaluator.matchesRequest(opts.filter(), reqEntry)) {
                return;
            }
            renderJournalEntry(reqEntry, wasMatched, opts.showDiff(), fmt, out);
        }

        private static void renderJournalEntry(
                Map<String, Object> entry,
                boolean wasMatched,
                boolean showDiff,
                ConsoleFormatter fmt,
                PrintStream out) {
            Map<String, Object> req = nestedMap(entry, "request");
            String timestamp = resolveTimestamp(req);
            String method = stringField(req, "method", "GET");
            String url = stringField(req, "url", "/");
            String status = stringField(nestedMap(entry, "response"), "status", "404");
            String latency = resolveLatency(nestedMap(entry, "timing"));
            String matchBadge = wasMatched ? "" : "  " + fmt.red(fmt.bold("⚠️ UNMATCHED"));

            out.printf(
                    "[%s] %s %-6s %6s  %-35s%s%n",
                    fmt.dim(timestamp),
                    fmt.methodBadge(method),
                    fmt.statusBadge(status),
                    fmt.dim(latency),
                    url,
                    matchBadge);

            if (!wasMatched && showDiff) {
                out.println(fmt.dim("       └─ Nearest stub match candidate / diff available in Web UI"));
            }
        }

        private static String resolveTimestamp(Map<String, Object> req) {
            if (req != null && req.get("loggedDate") != null) {
                try {
                    long epoch = Long.parseLong(req.get("loggedDate").toString());
                    return TIME_FORMATTER.format(Instant.ofEpochMilli(epoch));
                } catch (NumberFormatException ignored) {
                    // Fall back to current time on unparseable epoch
                }
            }
            return TIME_FORMATTER.format(Instant.now());
        }

        private static String resolveLatency(Map<String, Object> timing) {
            if (timing != null && timing.get("totalTime") != null) {
                return timing.get("totalTime") + "ms";
            }
            return "-";
        }
    }

    // =========================================================================
    // Subcommand: toxics
    // =========================================================================

    private static final class ToxicsCommand {
        static int execute(
                HttpClient client,
                String serverUrl,
                String[] args,
                ConsoleFormatter fmt,
                PrintStream out,
                PrintStream err)
                throws Exception {
            boolean jsonOutput = CliArgs.hasFlag(args, "--json");

            HttpResponse<String> resp = sendGet(client, serverUrl, "/__admin/tcp-netem/proxies");
            if (resp.statusCode() == 404) {
                out.println(fmt.yellow("Notice: ")
                        + "wiremock-extension-tcp-netem is not installed on "
                        + serverUrl
                        + fmt.dim(" (/__admin/tcp-netem/proxies returned 404)."));
                return 0;
            }
            if (resp.statusCode() != 200) {
                err.println(fmt.red("Failed to fetch NetEm toxics: HTTP " + resp.statusCode()));
                return 1;
            }
            if (jsonOutput) {
                out.println(resp.body());
                return 0;
            }

            List<Map<String, Object>> proxies = parseProxies(resp.body());
            if (proxies.isEmpty()) {
                out.println(fmt.dim("No NetEm proxies configured at " + serverUrl));
                return 0;
            }

            for (Map<String, Object> proxy : proxies) {
                renderProxy(proxy, fmt, out);
            }
            return 0;
        }

        private static List<Map<String, Object>> parseProxies(String body) {
            Object parsed = MiniJson.parse(body);
            if (parsed instanceof List<?>) {
                return extractMapList(parsed);
            }
            if (parsed instanceof Map<?, ?> map) {
                return extractMapList(map.get("proxies"));
            }
            return List.of();
        }

        private static void renderProxy(Map<String, Object> proxy, ConsoleFormatter fmt, PrintStream out) {
            String name = stringField(proxy, "name", "default");
            Object listen = proxy.get("listenPort");
            Object target = proxy.get("targetPort");

            out.printf(
                    "%s %s %s%n",
                    fmt.bold("Proxy:"),
                    fmt.cyan(name),
                    fmt.dim(String.format("[Listen: %s -> Target: %s]", listen, target)));

            List<Map<String, Object>> toxics = extractMapList(proxy.get("toxics"));
            if (toxics.isEmpty()) {
                out.println("  " + fmt.dim("No active toxics (normal traffic flow)."));
            } else {
                renderToxicsTable(toxics, fmt, out);
            }
            out.println();
        }

        private static void renderToxicsTable(List<Map<String, Object>> toxics, ConsoleFormatter fmt, PrintStream out) {
            out.println(fmt.bold(String.format("  %-12s %-16s %-12s %s", "TYPE", "NAME", "STREAM", "ATTRIBUTES")));
            for (Map<String, Object> toxic : toxics) {
                String type = stringField(toxic, "type", "-");
                String tName = stringField(toxic, "name", "-");
                String stream = stringField(toxic, "stream", "DOWNSTREAM");
                Object attrs = toxic.get("attributes");
                String attrStr = attrs != null ? MiniJson.toJson(attrs) : "-";
                out.printf("  %-12s %-16s %-12s %s%n", fmt.yellow(type), tName, fmt.dim(stream), attrStr);
            }
        }
    }

    // =========================================================================
    // Subcommand: proxy
    // =========================================================================

    private static int executeProxy(String[] proxyArgs, PrintStream err) {
        try {
            Class<?> proxyClass = Class.forName("com.github.mattiasgreen.wiremock.ui.WireMockConsoleProxy");
            Method mainMethod = proxyClass.getMethod("main", String[].class);
            mainMethod.invoke(null, (Object) proxyArgs);
            return 0;
        } catch (ClassNotFoundException e) {
            return launchProxyViaJep330(proxyArgs, err);
        } catch (ReflectiveOperationException | RuntimeException ex) {
            err.println("Failed to invoke WireMockConsoleProxy: " + sanitize(ex.getMessage()));
            return 1;
        }
    }

    private static int launchProxyViaJep330(String[] proxyArgs, PrintStream err) {
        File source = locateProxySource();
        if (source == null) {
            err.println("Could not locate WireMockConsoleProxy.java. Ensure it exists in wiremock-cli/.");
            return 1;
        }
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("java");
            cmd.add(source.getPath());
            Collections.addAll(cmd, proxyArgs);
            Process proc = new ProcessBuilder(cmd).inheritIO().start();
            return proc.waitFor();
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            err.println("Failed to start WireMockConsoleProxy: " + sanitize(ex.getMessage()));
            return 1;
        }
    }

    private static File locateProxySource() {
        File candidate1 = new File("wiremock-cli/WireMockConsoleProxy.java");
        if (candidate1.isFile()) {
            return candidate1;
        }
        File candidate2 = new File("WireMockConsoleProxy.java");
        if (candidate2.isFile()) {
            return candidate2;
        }
        File candidate3 = new File("../wiremock-cli/WireMockConsoleProxy.java");
        return candidate3.isFile() ? candidate3 : null;
    }

    // =========================================================================
    // QueryEvaluator (Supports AND / OR / Predicates)
    // =========================================================================

    public static final class QueryEvaluator {
        private static final Set<String> HTTP_METHODS =
                Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD");

        public static boolean matchesStub(String query, Map<String, Object> stub) {
            if (query == null || query.isBlank()) {
                return true;
            }
            Map<String, Object> req = nestedMap(stub, "request");
            String method = stringField(req, "method", "ANY");
            String url = extractStubUrl(req);
            String name = stringField(stub, "name", "");
            boolean isDisabled = Boolean.TRUE.equals(stub.get("_disabled"));
            String status = stringField(nestedMap(stub, "response"), "status", "200");
            return evaluateExpression(query, method, url, name, status, isDisabled);
        }

        public static boolean matchesRequest(String query, Map<String, Object> reqEntry) {
            if (query == null || query.isBlank()) {
                return true;
            }
            Map<String, Object> req = nestedMap(reqEntry, "request");
            String method = stringField(req, "method", "GET");
            String url = stringField(req, "url", "/");
            String status = stringField(nestedMap(reqEntry, "response"), "status", "200");
            return evaluateExpression(query, method, url, "", status, false);
        }

        static boolean evaluateExpression(
                String expr, String method, String url, String name, String status, boolean isDisabled) {
            String clean = expr.trim();
            String[] orParts = clean.split("(?i)\\s+(or|\\|\\|)\\s+");
            if (orParts.length > 1) {
                return evaluateOrParts(orParts, method, url, name, status, isDisabled);
            }
            String[] andParts = clean.split("(?i)\\s+(and|&&)\\s+");
            for (String part : andParts) {
                if (!evaluateSingleTerm(part.trim(), method, url, name, status, isDisabled)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean evaluateOrParts(
                String[] orParts, String method, String url, String name, String status, boolean isDisabled) {
            for (String part : orParts) {
                if (evaluateExpression(part, method, url, name, status, isDisabled)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean evaluateSingleTerm(
                String term, String method, String url, String name, String status, boolean isDisabled) {
            if (term.isEmpty()) {
                return true;
            }
            if (term.toLowerCase(Locale.ROOT).startsWith("not ")) {
                return !evaluateSingleTerm(term.substring(4).trim(), method, url, name, status, isDisabled);
            }
            if (term.startsWith("!")) {
                return !evaluateSingleTerm(term.substring(1).trim(), method, url, name, status, isDisabled);
            }
            if (term.contains("=") || term.contains(":")) {
                return matchKeyValue(term, method, url, name, status, isDisabled);
            }
            if (term.contains("~")) {
                return matchRegex(term, url);
            }
            return matchToken(term, method, url, name, status, isDisabled);
        }

        private static boolean matchKeyValue(
                String term, String method, String url, String name, String status, boolean isDisabled) {
            String[] kv = term.split("[=:]", 2);
            String key = kv[0].trim().toLowerCase(Locale.ROOT);
            String val = kv[1].trim();
            return switch (key) {
                case "method" -> method.equalsIgnoreCase(val);
                case "status" -> matchStatusValue(val, status, isDisabled);
                case "path", "url" -> url.toLowerCase(Locale.ROOT).contains(val.toLowerCase(Locale.ROOT));
                case "name" -> name.toLowerCase(Locale.ROOT).contains(val.toLowerCase(Locale.ROOT));
                default -> false;
            };
        }

        private static boolean matchStatusValue(String val, String status, boolean isDisabled) {
            if ("disabled".equalsIgnoreCase(val)) {
                return isDisabled;
            }
            if ("active".equalsIgnoreCase(val)) {
                return !isDisabled;
            }
            return status.equalsIgnoreCase(val);
        }

        private static boolean matchRegex(String term, String url) {
            String[] kv = term.split("~", 2);
            try {
                Pattern p = Pattern.compile(kv[1].trim(), Pattern.CASE_INSENSITIVE);
                return p.matcher(url).find();
            } catch (Exception e) {
                return false;
            }
        }

        private static boolean matchToken(
                String term, String method, String url, String name, String status, boolean isDisabled) {
            if (HTTP_METHODS.contains(term.toUpperCase(Locale.ROOT))) {
                return method.equalsIgnoreCase(term);
            }
            if ("disabled".equalsIgnoreCase(term)) {
                return isDisabled;
            }
            if ("active".equalsIgnoreCase(term)) {
                return !isDisabled;
            }
            if (term.matches("^\\d{3}$")) {
                return status.equals(term);
            }
            String lower = term.toLowerCase(Locale.ROOT);
            return url.toLowerCase(Locale.ROOT).contains(lower)
                    || name.toLowerCase(Locale.ROOT).contains(lower)
                    || method.toLowerCase(Locale.ROOT).contains(lower);
        }
    }

    // =========================================================================
    // MiniJson (Zero-Dependency JSON Scanner & AST)
    // =========================================================================

    public static final class MiniJson {
        private static final String WHITESPACE_CHARS = " \t\r\n";
        private static final String NUMBER_CHARS = "0123456789.eE+-";
        private static final Map<Character, Character> ESCAPE_MAP = Map.of(
                '"', '"',
                '\\', '\\',
                '/', '/',
                'b', '\b',
                'f', '\f',
                'n', '\n',
                'r', '\r',
                't', '\t');

        private final String src;
        private int pos = 0;
        private final int len;

        private MiniJson(String src) {
            this.src = src;
            this.len = src.length();
        }

        public static Object parse(String json) {
            if (json == null || json.isBlank()) {
                return null;
            }
            MiniJson parser = new MiniJson(json);
            parser.skipWhitespace();
            return parser.parseValue();
        }

        public static String toJson(Object obj) {
            return JsonSerializer.toJson(obj);
        }

        private Object parseValue() {
            skipWhitespace();
            if (pos >= len) {
                return null;
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't', 'f' -> parseBoolean();
                case 'n' -> parseNull();
                default -> parseNumberOrFail(c);
            };
        }

        private Object parseNumberOrFail(char c) {
            if (c == '-' || Character.isDigit(c)) {
                return parseNumber();
            }
            throw new IllegalArgumentException("Unexpected JSON char '" + c + "' at pos " + pos);
        }

        private Map<String, Object> parseObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // consume '{'
            skipWhitespace();
            if (consumeIf('}')) {
                return map;
            }
            while (pos < len) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                consumeIf(':');
                map.put(key, parseValue());
                skipWhitespace();
                if (consumeIf('}')) {
                    break;
                }
                consumeIf(',');
            }
            return map;
        }

        private List<Object> parseArray() {
            List<Object> list = new ArrayList<>();
            pos++; // consume '['
            skipWhitespace();
            if (consumeIf(']')) {
                return list;
            }
            while (pos < len) {
                list.add(parseValue());
                skipWhitespace();
                if (consumeIf(']')) {
                    break;
                }
                consumeIf(',');
            }
            return list;
        }

        private String parseString() {
            pos++; // consume initial '"'
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    appendEscape(sb);
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private void appendEscape(StringBuilder sb) {
            if (pos >= len) {
                return;
            }
            char esc = src.charAt(pos++);
            if (esc == 'u') {
                appendUnicodeEscape(sb);
                return;
            }
            sb.append(ESCAPE_MAP.getOrDefault(esc, esc));
        }

        private void appendUnicodeEscape(StringBuilder sb) {
            if (pos + 4 <= len) {
                String hex = src.substring(pos, pos + 4);
                sb.append((char) Integer.parseInt(hex, 16));
                pos += 4;
            }
        }

        private Boolean parseBoolean() {
            if (src.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (src.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            throw new IllegalArgumentException("Expected boolean at pos " + pos);
        }

        private Object parseNull() {
            if (src.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw new IllegalArgumentException("Expected null at pos " + pos);
        }

        private Number parseNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            while (pos < len && NUMBER_CHARS.indexOf(src.charAt(pos)) >= 0) {
                pos++;
            }
            String numStr = src.substring(start, pos);
            if (isFloatingPoint(numStr)) {
                return Double.parseDouble(numStr);
            }
            return Long.parseLong(numStr);
        }

        private static boolean isFloatingPoint(String numStr) {
            return numStr.indexOf('.') >= 0 || numStr.indexOf('e') >= 0 || numStr.indexOf('E') >= 0;
        }

        private boolean consumeIf(char expected) {
            if (pos < len && src.charAt(pos) == expected) {
                pos++;
                return true;
            }
            return false;
        }

        private void skipWhitespace() {
            while (pos < len && WHITESPACE_CHARS.indexOf(src.charAt(pos)) >= 0) {
                pos++;
            }
        }
    }

    private static final class JsonSerializer {
        static String toJson(Object obj) {
            if (obj == null) {
                return "null";
            }
            if (obj instanceof String s) {
                return "\"" + escapeJson(s) + "\"";
            }
            if (obj instanceof Number || obj instanceof Boolean) {
                return obj.toString();
            }
            if (obj instanceof Map<?, ?> map) {
                return mapToJson(map);
            }
            if (obj instanceof List<?> list) {
                return listToJson(list);
            }
            return "\"" + escapeJson(obj.toString()) + "\"";
        }

        private static String mapToJson(Map<?, ?> map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                sb.append("\"")
                        .append(escapeJson(entry.getKey().toString()))
                        .append("\": ")
                        .append(toJson(entry.getValue()));
                first = false;
            }
            return sb.append("}").toString();
        }

        private static String listToJson(List<?> list) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    sb.append(", ");
                }
                sb.append(toJson(item));
                first = false;
            }
            return sb.append("]").toString();
        }

        private static String escapeJson(String s) {
            return s.replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\b", "\\b")
                    .replace("\f", "\\f")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
                    .replace("\t", "\\t");
        }
    }

    // =========================================================================
    // ConsoleFormatter (Colors, Badges, Tables)
    // =========================================================================

    public static final class ConsoleFormatter {
        private final boolean colorsEnabled;

        public ConsoleFormatter(boolean colorsEnabled) {
            this.colorsEnabled = colorsEnabled;
        }

        public String color(String code, String text) {
            return colorsEnabled ? code + text + "\u001B[0m" : text;
        }

        public String bold(String text) {
            return color("\u001B[1m", text);
        }

        public String dim(String text) {
            return color("\u001B[2m", text);
        }

        public String green(String text) {
            return color("\u001B[32m", text);
        }

        public String red(String text) {
            return color("\u001B[31m", text);
        }

        public String yellow(String text) {
            return color("\u001B[33m", text);
        }

        public String cyan(String text) {
            return color("\u001B[36m", text);
        }

        public String magenta(String text) {
            return color("\u001B[35m", text);
        }

        public String methodBadge(String method) {
            String m = String.format("%-7s", method.toUpperCase(Locale.ROOT));
            return switch (method.toUpperCase(Locale.ROOT)) {
                case "GET" -> cyan(m);
                case "POST" -> green(m);
                case "PUT" -> yellow(m);
                case "DELETE" -> red(m);
                case "PATCH" -> magenta(m);
                default -> bold(m);
            };
        }

        public String statusBadge(String status) {
            if (status.startsWith("2")) return green(status);
            if (status.startsWith("3")) return cyan(status);
            if (status.equals("404")) return red(bold(status));
            if (status.startsWith("4")) return yellow(status);
            if (status.startsWith("5")) return red(status);
            return status;
        }
    }

    // =========================================================================
    // CLI Argument Parsing (Pure Core)
    // =========================================================================

    private static final class CliArgs {
        enum Command {
            INFO,
            STUBS,
            TAIL,
            TOXICS,
            PROXY,
            VERSION,
            UNKNOWN
        }

        private static final Map<String, Command> COMMAND_ALIASES = Map.ofEntries(
                Map.entry("info", Command.INFO),
                Map.entry("status", Command.INFO),
                Map.entry("stubs", Command.STUBS),
                Map.entry("list", Command.STUBS),
                Map.entry("ls", Command.STUBS),
                Map.entry("tail", Command.TAIL),
                Map.entry("traffic", Command.TAIL),
                Map.entry("journal", Command.TAIL),
                Map.entry("toxics", Command.TOXICS),
                Map.entry("chaos", Command.TOXICS),
                Map.entry("netem", Command.TOXICS),
                Map.entry("proxy", Command.PROXY),
                Map.entry("ui", Command.PROXY),
                Map.entry("--version", Command.VERSION),
                Map.entry("-v", Command.VERSION));

        private static final Set<String> VALUE_FLAGS = Set.of("-s", "--server", "-n", "--limit", "--interval");

        static Command resolveCommand(String rawCommand) {
            return COMMAND_ALIASES.getOrDefault(rawCommand, Command.UNKNOWN);
        }

        static String resolveServerUrl(String[] args) {
            String fromFlag = findFlagValue(args, "-s", "--server");
            if (fromFlag != null) {
                return fromFlag;
            }
            String env = System.getenv("WIREMOCK_URL");
            return (env != null && !env.isBlank()) ? env : DEFAULT_SERVER_URL;
        }

        static boolean hasFlag(String[] args, String... flags) {
            Set<String> flagSet = Set.of(flags);
            for (String arg : args) {
                if (flagSet.contains(arg)) {
                    return true;
                }
            }
            return false;
        }

        static int parseIntOption(String[] args, String shortFlag, String longFlag, int defaultVal) {
            String raw = findFlagValue(args, shortFlag, longFlag);
            if (raw == null) {
                return defaultVal;
            }
            try {
                return Integer.parseInt(raw);
            } catch (NumberFormatException ignored) {
                // Fall back to default integer option
                return defaultVal;
            }
        }

        static long parseLongOption(String[] args, String flag, long defaultVal) {
            String raw = findFlagValue(args, flag, flag);
            if (raw == null) {
                return defaultVal;
            }
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException ignored) {
                // Fall back to default long option
                return defaultVal;
            }
        }

        static String extractFilterExpression(String[] args, String... subcommands) {
            Set<String> subSet = Set.of(subcommands);
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < args.length; i++) {
                String arg = args[i];
                if (arg.startsWith("-")) {
                    if (VALUE_FLAGS.contains(arg)) {
                        i++; // skip flag value
                    }
                    continue;
                }
                if (!subSet.contains(arg.toLowerCase(Locale.ROOT))) {
                    if (!sb.isEmpty()) {
                        sb.append(" ");
                    }
                    sb.append(arg);
                }
            }
            return sb.toString();
        }

        static String[] stripFirstArg(String[] args) {
            if (args.length <= 1) {
                return new String[0];
            }
            return Arrays.copyOfRange(args, 1, args.length);
        }

        static boolean isHelpArg(String arg) {
            return "-h".equals(arg) || "--help".equals(arg) || "help".equalsIgnoreCase(arg);
        }

        private static String findFlagValue(String[] args, String shortFlag, String longFlag) {
            for (int i = 0; i < args.length - 1; i++) {
                if (shortFlag.equals(args[i]) || longFlag.equals(args[i])) {
                    return args[i + 1];
                }
            }
            return null;
        }
    }

    // =========================================================================
    // Error Formatting (Pure Core)
    // =========================================================================

    private static final class ErrorFormatter {
        private static final List<String> CONNECTION_MESSAGE_HINTS =
                List.of("connection refused", "connect timed out", "failed to connect", "unreachable");

        static String formatErrorMessage(Throwable e, String serverUrl) {
            if (isConnectionFailure(e)) {
                return "Cannot connect to WireMock server at "
                        + sanitize(serverUrl)
                        + ".\n"
                        + "       Ensure the server is running, or specify a target server URL via:\n"
                        + "         --server <url> (-s <url>)\n"
                        + "         or WIREMOCK_URL environment variable.";
            }
            Throwable cur = e;
            while (cur != null) {
                if (cur.getMessage() != null && !cur.getMessage().isBlank()) {
                    return sanitize(cur.getMessage());
                }
                cur = cur.getCause();
            }
            return "Unknown error (" + e.getClass().getSimpleName() + ")";
        }

        private static boolean isConnectionFailure(Throwable t) {
            Throwable cur = t;
            while (cur != null) {
                if (isConnectionException(cur) || hasConnectionFailureMessage(cur)) {
                    return true;
                }
                cur = cur.getCause();
            }
            return false;
        }

        private static boolean isConnectionException(Throwable cur) {
            return cur instanceof java.net.ConnectException
                    || cur instanceof java.net.http.HttpConnectTimeoutException
                    || cur instanceof java.net.http.HttpTimeoutException
                    || cur instanceof java.nio.channels.ClosedChannelException
                    || cur instanceof java.net.NoRouteToHostException
                    || cur instanceof java.net.UnknownHostException;
        }

        private static boolean hasConnectionFailureMessage(Throwable cur) {
            if (cur.getMessage() == null) {
                return false;
            }
            String lower = cur.getMessage().toLowerCase(Locale.ROOT);
            for (String hint : CONNECTION_MESSAGE_HINTS) {
                if (lower.contains(hint)) {
                    return true;
                }
            }
            return false;
        }
    }

    // =========================================================================
    // Shared Utilities & HTTP Helper
    // =========================================================================

    private static HttpResponse<String> sendGet(HttpClient client, String serverUrl, String path)
            throws IOException, InterruptedException {
        String base = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(base + path))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String extractStubUrl(Map<String, Object> req) {
        if (req == null) {
            return "/";
        }
        for (String key : List.of("url", "urlPattern", "urlPath", "urlPathPattern")) {
            Object val = req.get(key);
            if (val != null) {
                return val.toString();
            }
        }
        return "/";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractMapList(Object candidate) {
        if (!(candidate instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> itemMap) {
                result.add((Map<String, Object>) itemMap);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nestedMap(Map<String, Object> parent, String key) {
        if (parent == null) {
            return null;
        }
        Object val = parent.get(key);
        return (val instanceof Map<?, ?>) ? (Map<String, Object>) val : null;
    }

    private static String stringField(Map<String, Object> map, String key, String defaultVal) {
        if (map == null || map.get(key) == null) {
            return defaultVal;
        }
        return map.get(key).toString();
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max - 3) + "...";
    }

    private static String sanitize(String str) {
        if (str == null) {
            return "";
        }
        return str.replace("\r", " ").replace("\n", " ");
    }

    private static void printUsage(PrintStream out) {
        out.println("wiremock-cli - Lightweight Terminal Observability for WireMock");
        out.println();
        out.println("Usage:");
        out.println("  wm <command> [options]");
        out.println();
        out.println("Commands:");
        out.println("  info                Probe server version and detected extension capabilities");
        out.println("  stubs [filter]      List registered stubs (supports AND/OR expressions)");
        out.println("  tail [options]      Stream or view recent request journal");
        out.println("  toxics              Inspect active TCP network impairments (NetEm extension)");
        out.println("  proxy [url] [port]  Launch standalone Web UI Console Proxy");
        out.println();
        out.println("Options:");
        out.println("  -s, --server <url>  Target WireMock URL (default: http://localhost:8080 or $WIREMOCK_URL)");
        out.println("  --no-color          Disable ANSI color styling");
        out.println("  -h, --help          Show this help message");
        out.println();
        out.println("Stubs Query Examples:");
        out.println("  wm stubs \"GET and /cases\"");
        out.println("  wm stubs \"POST or DELETE\"");
        out.println("  wm stubs \"status=disabled\"");
        out.println("  wm stubs --json");
        out.println();
        out.println("Tail Options:");
        out.println("  -f, --follow        Stream newly arriving requests continuously");
        out.println("  -u, --unmatched     Show unmatched (404) requests only");
        out.println("  -n, --limit <num>   Number of historical events to fetch (default: 10)");
        out.println("  --diff              Show candidate mismatch info for 404s");
        out.println();
    }
}
