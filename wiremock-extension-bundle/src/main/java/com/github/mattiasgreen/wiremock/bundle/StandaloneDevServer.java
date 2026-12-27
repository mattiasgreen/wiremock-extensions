package com.github.mattiasgreen.wiremock.bundle;

import com.github.mattiasgreen.wiremock.casual.CasualConfiguration;
import com.github.mattiasgreen.wiremock.casual.CasualRegistry;
import com.github.mattiasgreen.wiremock.casual.CasualWireMockGateway;
import com.github.mattiasgreen.wiremock.journal.store.CompressedStores;
import com.github.mattiasgreen.wiremock.netem.engine.NetEmEngine;
import com.github.mattiasgreen.wiremock.netem.model.NetEmProxyConfig;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.common.FileSource;
import com.github.tomakehurst.wiremock.common.SingleRootFileSource;
import com.github.tomakehurst.wiremock.core.Version;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.standalone.CommandLineOptions;
import java.util.ArrayList;
import java.util.List;

public class StandaloneDevServer {

    public static final String ENV_NETEM_PORT = "WIREMOCK_NETEM_PORT";
    public static final String PROP_NETEM_PORT = "wiremock.netem.port";
    public static final int DEFAULT_NETEM_PORT = 8081;

    record LaunchArgs(boolean help, String rootDir, Integer port, List<String> normalizedArgs) {

        static LaunchArgs parse(String[] args) {
            if (args == null || args.length == 0) {
                return new LaunchArgs(false, null, null, List.of());
            }
            boolean hasPortFlag = containsPortFlag(args);
            boolean help = containsHelpFlag(args);
            String rootDir = findOptionValue(args, "root-dir");
            Integer port = findPort(args);
            List<String> normalized = normalizeAll(args, hasPortFlag);
            return new LaunchArgs(help, rootDir, port, List.copyOf(normalized));
        }

        private static boolean containsHelpFlag(String[] args) {
            for (String arg : args) {
                if (isHelpArg(arg)) {
                    return true;
                }
            }
            return false;
        }

        private static String findOptionValue(String[] args, String optionName) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg == null) {
                    continue;
                }
                String next = i + 1 < args.length ? args[i + 1] : null;
                String value = extractOptionValue(arg, next, optionName);
                if (value != null) {
                    return value;
                }
            }
            return null;
        }

        private static Integer findPort(String[] args) {
            Integer explicit = parseOptionalInt(findOptionValue(args, "port"));
            if (explicit != null) {
                return explicit;
            }
            for (String arg : args) {
                if (arg != null && !arg.startsWith("-")) {
                    Integer bare = parseOptionalInt(arg);
                    if (bare != null) {
                        return bare;
                    }
                }
            }
            return null;
        }

        private static List<String> normalizeAll(String[] args, boolean hasPortFlag) {
            List<String> normalized = new ArrayList<>(args.length + 1);
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg != null) {
                    appendNormalizedArg(normalized, arg, i, hasPortFlag);
                }
            }
            return normalized;
        }

        private static boolean containsPortFlag(String[] args) {
            for (String arg : args) {
                if (isPortFlag(arg)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isPortFlag(String arg) {
            return "--port".equals(arg)
                    || "-port".equals(arg)
                    || (arg != null && (arg.startsWith("--port=") || arg.startsWith("-port=")));
        }

        private static boolean isHelpArg(String arg) {
            return "--help".equalsIgnoreCase(arg) || "-help".equalsIgnoreCase(arg) || "-h".equalsIgnoreCase(arg);
        }

        private static String extractOptionValue(String arg, String next, String optionName) {
            String doubleFlag = "--" + optionName;
            String singleFlag = "-" + optionName;
            if (doubleFlag.equals(arg) || singleFlag.equals(arg)) {
                return next;
            }
            if (arg.startsWith(doubleFlag + "=")) {
                return arg.substring(doubleFlag.length() + 1);
            }
            if (arg.startsWith(singleFlag + "=")) {
                return arg.substring(singleFlag.length() + 1);
            }
            return null;
        }

        private static void appendNormalizedArg(List<String> normalized, String arg, int index, boolean hasPortFlag) {
            String canonical = canonicalizeFlag(arg);
            if (canonical != null) {
                normalized.add(canonical);
            } else if (!hasPortFlag && index == 0 && parseOptionalInt(arg) != null) {
                normalized.add("--port");
                normalized.add(arg);
            } else {
                normalized.add(arg);
            }
        }

        private static String canonicalizeFlag(String arg) {
            if ("-port".equals(arg)) {
                return "--port";
            }
            if (arg.startsWith("-port=")) {
                return "--port=" + arg.substring("-port=".length());
            }
            if ("-root-dir".equals(arg)) {
                return "--root-dir";
            }
            if (arg.startsWith("-root-dir=")) {
                return "--root-dir=" + arg.substring("-root-dir=".length());
            }
            if ("-version".equalsIgnoreCase(arg)) {
                return "--version";
            }
            if (isHelpArg(arg)) {
                return "--help";
            }
            return null;
        }
    }

    public static void main(String[] args) {
        LaunchArgs launch = LaunchArgs.parse(args);
        if (launch.help()) {
            printHelp();
            return;
        }
        CommandLineOptions cli = new CommandLineOptions(launch.normalizedArgs().toArray(String[]::new));
        if (cli.version()) {
            System.out.println(Version.getCurrentVersion());
            return;
        }
        String rootDir = resolveRootDir(cli);
        WireMockServer server = startServer(cli);
        registerShutdownHook(server);
        printBanner(server.port(), rootDir);
    }

    private static void registerShutdownHook(WireMockServer server) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> stopAll(server), "wiremock-standalone-shutdown"));
    }

    private static void stopAll(WireMockServer server) {
        try {
            CasualRegistry.getInstance().getGateway().ifPresent(CasualWireMockGateway::close);
        } catch (Exception e) {
            System.err.println("Error stopping Casual TCP gateway: " + e.getMessage());
        }
        try {
            NetEmEngine.getDefault().closeAll();
        } catch (Exception e) {
            System.err.println("Error stopping TCP NetEm proxies: " + e.getMessage());
        }
        try {
            if (server.isRunning()) {
                server.stop();
            }
        } catch (Exception e) {
            System.err.println("Error stopping WireMockServer: " + e.getMessage());
        }
    }

    private static void printBanner(int serverPort, String rootDir) {
        int netemPort = resolveNetEmPort(serverPort);
        CasualRegistry casualRegistry = CasualRegistry.getInstance();
        CasualConfiguration casualConfig = casualRegistry.getConfig();

        System.out.println("=================================================================");
        System.out.println("🚀 WireMock Suite Server running at http://localhost:" + serverPort);
        System.out.println("👉 WireMock Console UI: http://localhost:" + serverPort + "/__admin/ui");
        System.out.println("👉 Root Directory:      " + rootDir);
        System.out.println(
                "👉 TCP NetEm Ingress:   http://localhost:" + netemPort + " (dual-ingress -> :" + serverPort + ")");
        if (casualConfig.isEnabled()) {
            int casualPort = casualRegistry
                    .getGateway()
                    .map(CasualWireMockGateway::getPort)
                    .orElse(casualConfig.getPort());
            System.out.println(
                    "👉 Casual TCP Gateway:  casual://127.0.0.1:" + casualPort + " (stub-driven proxy & 2PC enabled)");
            System.out.println("👉 Casual Config API:   http://localhost:" + serverPort + "/__admin/casual/config");
        } else {
            System.out.println("👉 Casual TCP Gateway:  DISABLED");
        }
        System.out.println("👉 NetEm Journal:       http://localhost:" + serverPort + "/__admin/tcp-netem/journal");
        System.out.println("👉 Prometheus Metrics:  http://localhost:" + serverPort + "/__admin/metrics/prometheus");
        System.out.println("👉 Log Levels API:      http://localhost:" + serverPort + "/__admin/logging/levels");
        System.out.println("👉 Tracing & Logging:   W3C Context Propagation & MDC Active");
        System.out.println("👉 Zstd Journal:        http://localhost:" + serverPort + "/__admin/journal/stats");
        System.out.println("👉 Async Engine:        http://localhost:" + serverPort + "/__admin/async/status");
        System.out.println("👉 Admin API:           http://localhost:" + serverPort + "/__admin/mappings");
        System.out.println("=================================================================");
        System.out.println("Press Ctrl+C to terminate the server.");
    }

    public static boolean hasHelpFlag(String[] args) {
        return LaunchArgs.parse(args).help();
    }

    public static void printHelp() {
        System.out.println("WireMock Standalone with All Extensions");
        System.out.println("Usage: java -jar wiremock-extension-bundle-standalone.jar [options]");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  --port <port>             HTTP port to bind (default: 8080)");
        System.out.println("  --root-dir <path>         Path for mappings and __files (default: .)");
        System.out.println("  --version                 Print WireMock version and exit");
        System.out.println("  --help, -h                Show this help message");
        System.out.println();
        System.out.println("Environment Variables:");
        System.out.println("  WIREMOCK_NETEM_PORT       Dedicated Layer 4 TCP proxy port (default: 8081)");
        System.out.println("  WIREMOCK_CASUAL_PORT      Dedicated TCP port for Casual / XATMI gateway (default: 7772)");
        System.out.println("  WIREMOCK_CASUAL_ENABLED   Enable/disable Casual TCP gateway (default: true)");
        System.out.println();
        System.out.println("Standard WireMock CLI options (such as --bind-address, --global-response-templating,");
        System.out.println(
                "--max-request-journal-entries, --no-request-journal, --enable-stub-cors) are also supported.");
    }

    public static String parseRootDir(String[] args, String defaultDir) {
        String parsed = LaunchArgs.parse(args).rootDir();
        return parsed != null ? parsed : defaultDir;
    }

    public static int parseMainPort(String[] args, int defaultPort) {
        Integer parsed = LaunchArgs.parse(args).port();
        return parsed != null ? parsed : defaultPort;
    }

    public static int resolveNetEmPort(int wireMockPort) {
        Integer envPort = parseOptionalInt(System.getenv(ENV_NETEM_PORT));
        if (envPort != null) {
            return envPort;
        }
        Integer propPort = parseOptionalInt(System.getProperty(PROP_NETEM_PORT));
        if (propPort != null) {
            return propPort;
        }
        return wireMockPort > 0 ? (wireMockPort == 8080 ? DEFAULT_NETEM_PORT : wireMockPort + 1) : 0;
    }

    public static WireMockServer startServer(int port) {
        return startServer(port, ".");
    }

    public static WireMockServer startServer(int port, String rootDir) {
        String effectiveRootDir = (rootDir != null && !rootDir.isBlank()) ? rootDir : ".";
        return startServer("--port", String.valueOf(port), "--root-dir", effectiveRootDir);
    }

    /**
     * Parses WireMock CLI options via {@link CommandLineOptions} and launches the bundled server
     * with Zstandard journal stores, extension scanning, TCP NetEm proxy, and Casual gateway.
     *
     * @param args CLI arguments (bare leading integer is normalized to {@code --port <port>})
     * @return started {@link WireMockServer} instance
     */
    public static WireMockServer startServer(String... args) {
        CommandLineOptions cli = new CommandLineOptions(normalizeArgs(args));
        return startServer(cli);
    }

    private static WireMockServer startServer(CommandLineOptions cli) {
        System.setProperty("wiremock.verbose.json", "true");

        WireMockConfiguration options = buildWireMockConfiguration(cli);
        WireMockServer server = new WireMockServer(options);
        server.start();

        startDefaultNetEmProxy(server.port());
        startCasualGatewayIfEnabled(server);
        return server;
    }

    private static WireMockConfiguration buildWireMockConfiguration(CommandLineOptions cli) {
        String effectiveRootDir = resolveRootDir(cli);
        WireMockConfiguration options = WireMockConfiguration.options()
                .port(cli.portNumber())
                .usingFilesUnderDirectory(effectiveRootDir)
                .withStores(new CompressedStores(new SingleRootFileSource(effectiveRootDir)))
                .extensionScanningEnabled(true)
                .templatingEnabled(cli.getResponseTemplatingEnabled())
                .globalTemplating(cli.getResponseTemplatingGlobal())
                .stubCorsEnabled(cli.getStubCorsEnabled())
                .gzipDisabled(cli.getGzipDisabled())
                .enableBrowserProxying(cli.browserProxySettings() != null
                        && cli.browserProxySettings().enabled());

        if (cli.bindAddress() != null && !cli.bindAddress().isBlank()) {
            options.bindAddress(cli.bindAddress());
        }
        if (cli.requestJournalDisabled()) {
            options.disableRequestJournal();
        }
        cli.maxRequestJournalEntries().ifPresent(options::maxRequestJournalEntries);
        return options;
    }

    private static void startDefaultNetEmProxy(int wireMockPort) {
        int netemPort = resolveNetEmPort(wireMockPort);
        try {
            NetEmEngine.getDefault()
                    .register(new NetEmProxyConfig("wiremock-netem", netemPort, "127.0.0.1", wireMockPort, true));
        } catch (Exception e) {
            System.err.println("Could not bind default TCP NetEm proxy on port " + netemPort + ": " + e.getMessage());
        }
    }

    private static void startCasualGatewayIfEnabled(WireMockServer server) {
        CasualConfiguration casualConfig = CasualConfiguration.fromEnvironment();
        CasualRegistry casualRegistry = CasualRegistry.getInstance();
        casualRegistry.setConfig(casualConfig);
        if (!casualConfig.isEnabled()) {
            return;
        }
        try {
            CasualWireMockGateway casualGateway = CasualWireMockGateway.builder()
                    .port(casualConfig.getPort())
                    .wireMockServer(server)
                    .build();
            casualGateway.start();
            casualRegistry.setGateway(casualGateway);
        } catch (Exception e) {
            System.err.println("Could not bind default Casual TCP gateway on port "
                    + casualConfig.getPort()
                    + ": "
                    + e.getMessage());
        }
    }

    static String[] normalizeArgs(String... args) {
        return LaunchArgs.parse(args).normalizedArgs().toArray(String[]::new);
    }

    private static String resolveRootDir(CommandLineOptions cli) {
        FileSource filesRoot = cli.filesRoot();
        if (filesRoot == null
                || filesRoot.getPath() == null
                || filesRoot.getPath().isBlank()) {
            return ".";
        }
        return filesRoot.getPath();
    }

    private static Integer parseOptionalInt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
