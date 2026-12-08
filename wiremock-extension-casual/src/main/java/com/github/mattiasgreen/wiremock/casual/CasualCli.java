package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualBufferType;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryReplyMessage;
import se.laz.casual.network.protocol.messages.domain.Service;

/**
 * Interactive terminal runner and CLI tool for inspecting and invoking Casual XATMI services.
 *
 * <p>Separated from {@link CasualClient} protocol mechanics to keep the wire engine focused and deep.
 */
public final class CasualCli {

    private static final Set<String> VALUE_OPTIONS = Set.of(
            "-H",
            "--host",
            "-p",
            "--port",
            "-t",
            "--timeout",
            "-b",
            "--buffer-type",
            "-f",
            "--file",
            "--hex",
            "-x",
            "--base64",
            "-o",
            "--output");

    private CasualCli() {}

    public static void main(String[] args) {
        System.exit(run(args, System.in, System.out, System.err));
    }

    public static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0 || hasFlag(args, "-h") || hasFlag(args, "--help")) {
            printUsage(out);
            return 0;
        }

        CliOptions opts = parseOptions(args);
        ConsoleColor color = new ConsoleColor(!opts.noColor());
        if (opts.positionals().isEmpty()) {
            err.println(color.red("Error: No command specified."));
            printUsage(err);
            return 1;
        }

        return dispatchCommand(opts, color, in, out, err);
    }

    private record CliOptions(
            boolean noColor,
            String host,
            int port,
            int timeout,
            boolean isBinary,
            String bufferType,
            String filePath,
            String hexPayload,
            String base64Payload,
            String outputFile,
            List<String> positionals) {}

    private static CliOptions parseOptions(String[] args) {
        boolean noColor = hasFlag(args, "--no-color") || System.getenv("NO_COLOR") != null;
        String host = getOption(args, "-H", "--host", CasualClient.DEFAULT_HOST);
        int port = getIntOption(args, "-p", "--port", CasualClient.DEFAULT_PORT);
        int timeout = getIntOption(args, "-t", "--timeout", CasualClient.resolveDefaultTimeout());
        boolean binaryFlag = hasFlag(args, "-B") || hasFlag(args, "--binary");
        String bufferType = getOption(args, "-b", "--buffer-type", binaryFlag ? "X_OCTET" : "JSON");
        CasualBufferType parsedType = CasualBufferUtils.parseBufferTypeOrJson(bufferType);
        boolean isBinary = binaryFlag || parsedType.isBinary() || parsedType.isFielded();
        return new CliOptions(
                noColor,
                host,
                port,
                timeout,
                isBinary,
                bufferType,
                getOption(args, "-f", "--file", null),
                getOption(args, "--hex", "-x", null),
                getOption(args, "--base64", null, null),
                getOption(args, "-o", "--output", null),
                extractPositionals(args));
    }

    private static List<String> extractPositionals(String[] args) {
        List<String> positionals = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("-")) {
                if (VALUE_OPTIONS.contains(arg)) {
                    i++;
                }
            } else {
                positionals.add(arg);
            }
        }
        return positionals;
    }

    private static int dispatchCommand(
            CliOptions opts, ConsoleColor color, InputStream in, PrintStream out, PrintStream err) {
        String command = opts.positionals().get(0).toLowerCase(Locale.ROOT);
        try (CasualClient client = new CasualClient(opts.host(), opts.port(), opts.timeout())) {
            return switch (command) {
                case "ping" -> executePing(client, opts.host(), opts.port(), color, out, err);
                case "discover" -> executeDiscover(
                        client,
                        opts.host(),
                        opts.port(),
                        opts.positionals().size() > 1
                                ? opts.positionals()
                                        .subList(1, opts.positionals().size())
                                : List.of(),
                        color,
                        out,
                        err);
                case "call" -> handleCallCommand(client, opts, color, in, out, err);
                default -> {
                    err.println(color.red("Error: Unknown command '" + command + "'."));
                    printUsage(err);
                    yield 1;
                }
            };
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            err.println(color.red("Execution failed: " + msg));
            return 1;
        }
    }

    private static int handleCallCommand(
            CasualClient client, CliOptions opts, ConsoleColor color, InputStream in, PrintStream out, PrintStream err)
            throws IOException {
        if (opts.positionals().size() < 2) {
            err.println(color.red("Error: Missing required argument <service> for call command."));
            printUsage(err);
            return 1;
        }
        String serviceName = opts.positionals().get(1);
        String positionalPayload =
                opts.positionals().size() > 2 ? opts.positionals().get(2) : null;
        String payload = resolvePayload(positionalPayload, opts, in);
        return executeCall(client, opts, serviceName, payload, color, out, err);
    }

    private static int executePing(
            CasualClient client, String host, int port, ConsoleColor c, PrintStream out, PrintStream err) {
        out.printf("Connecting to Casual domain at %s:%d...%n", host, port);
        try {
            client.connect();
            out.println(c.green("✓ Connected successfully!"));
            out.printf("  Negotiated Protocol Version: %s%n", client.getProtocolVersion());
            return 0;
        } catch (Exception e) {
            err.println(c.red(String.format(
                    Locale.ROOT, "✗ Failed to connect to Casual domain at %s:%d: %s", host, port, e.getMessage())));
            return 1;
        }
    }

    private static int executeDiscover(
            CasualClient client,
            String host,
            int port,
            List<String> requestedServices,
            ConsoleColor c,
            PrintStream out,
            PrintStream err) {
        try {
            client.connect();
            long startNanos = System.nanoTime();
            CasualDomainDiscoveryReplyMessage reply = client.discover(requestedServices);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            out.println(c.bold("=== Casual Domain Discovery Reply ==="));
            out.printf("Domain Name: %s%n", c.cyan(reply.getDomainName()));
            out.printf("Domain ID:   %s%n", reply.getDomainId());
            out.printf("Latency:     %d ms%n", elapsedMs);

            List<Service> services = reply.getServices();
            out.printf("Services:    %d found%n", services.size());
            for (Service s : services) {
                out.printf("  • %s (type=%s)%n", c.yellow(s.getName()), s.getTransactionType());
            }
            return 0;
        } catch (Exception e) {
            err.println(c.red(
                    String.format(Locale.ROOT, "Discovery failed against %s:%d: %s", host, port, e.getMessage())));
            return 1;
        }
    }

    private static int executeCall(
            CasualClient client,
            CliOptions opts,
            String serviceName,
            String payload,
            ConsoleColor c,
            PrintStream out,
            PrintStream err) {
        try {
            out.printf(
                    "Calling %s on %s:%d (buffer=%s)...%n",
                    c.cyan(serviceName), opts.host(), opts.port(), opts.bufferType());
            CasualCallResult result = client.call(serviceName, opts.bufferType(), payload);
            printCallHeader(result, c, out);
            byte[] payloadBytes = result.getBytes();
            printCallPayload(result, payloadBytes, c, out);
            writeOutputFileIfRequested(opts.outputFile(), payloadBytes, c, out, err);
            return result.isSuccess() ? 0 : 2;
        } catch (Exception e) {
            err.println(c.red(String.format(
                    Locale.ROOT,
                    "Call to service '%s' failed on %s:%d: %s",
                    serviceName,
                    opts.host(),
                    opts.port(),
                    e.getMessage())));
            return 1;
        }
    }

    private static void printCallHeader(CasualCallResult result, ConsoleColor c, PrintStream out) {
        out.println(c.bold("=== Casual Service Call Reply ==="));
        out.printf("Service:    %s%n", result.serviceName());
        String statusText =
                result.errorState().name() + " (code=" + result.errorState().getValue() + ")";
        out.printf("Status:     %s%n", result.isSuccess() ? c.green(statusText) : c.red(statusText));
        out.printf("User Code:  %d%n", result.userCode());
        out.printf("Duration:   %d ms%n", result.durationMs());
        if (result.execution() != null) {
            out.printf("Execution:  %s%n", result.execution());
        }
        out.printf("Buffer:     %s%n", result.bufferType());
    }

    private static void printCallPayload(
            CasualCallResult result, byte[] payloadBytes, ConsoleColor c, PrintStream out) {
        if (!result.isJson()) {
            out.printf("Size:       %d bytes%n", payloadBytes.length);
            out.println(c.bold("Hex Dump:"));
            out.print(result.toHexDump(256));
            out.println(c.bold("Base64:"));
            out.println(result.payload());
            return;
        }
        out.println(c.bold("Payload:"));
        if (result.payload() != null && !result.payload().isBlank()) {
            out.println(result.payload());
        } else {
            out.println(c.muted("(empty payload)"));
        }
    }

    private static void writeOutputFileIfRequested(
            String outputFile, byte[] payloadBytes, ConsoleColor c, PrintStream out, PrintStream err) {
        if (outputFile == null || outputFile.isBlank()) {
            return;
        }
        try {
            Files.write(Path.of(outputFile), payloadBytes);
            out.println(c.green(
                    String.format(Locale.ROOT, "✓ Saved %d binary bytes to %s", payloadBytes.length, outputFile)));
        } catch (IOException e) {
            err.println(c.red(
                    String.format(Locale.ROOT, "Failed saving output file '%s': %s", outputFile, e.getMessage())));
        }
    }

    private static String resolvePayload(String positionalPayload, CliOptions opts, InputStream in) throws IOException {
        if (opts.hexPayload() != null && !opts.hexPayload().isBlank()) {
            return Base64.getEncoder().encodeToString(CasualBufferUtils.fromHex(opts.hexPayload()));
        }
        if (opts.base64Payload() != null && !opts.base64Payload().isBlank()) {
            return opts.base64Payload().trim();
        }
        if (opts.filePath() != null && !opts.filePath().isBlank()) {
            return readFilePayload(opts.filePath(), opts.isBinary());
        }
        if (positionalPayload != null) {
            return resolvePositionalPayload(positionalPayload, opts.isBinary(), in);
        }
        return opts.isBinary() ? "" : "{}";
    }

    private static String resolvePositionalPayload(String positional, boolean isBinary, InputStream in)
            throws IOException {
        if (positional.startsWith("@")) {
            return readFilePayload(positional.substring(1), isBinary);
        }
        if (positional.equals("-")) {
            byte[] bytes = in.readAllBytes();
            return isBinary ? Base64.getEncoder().encodeToString(bytes) : new String(bytes, StandardCharsets.UTF_8);
        }
        if (isBinary) {
            byte[] hexBytes = CasualBufferUtils.fromHex(positional);
            byte[] bytes = hexBytes.length > 0 ? hexBytes : positional.getBytes(StandardCharsets.UTF_8);
            return Base64.getEncoder().encodeToString(bytes);
        }
        return positional;
    }

    private static String readFilePayload(String filePath, boolean isBinary) throws IOException {
        Path path = Path.of(filePath);
        if (isBinary) {
            return Base64.getEncoder().encodeToString(Files.readAllBytes(path));
        }
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    private static void printUsage(PrintStream out) {
        out.println(
                """
            CasualClient - Standalone client for testing Casual XATMI protocol services

            Usage:
              CasualClient <command> [options] [arguments]

            Commands:
              call <service> [payload]   Call a Casual service (tpcall)
              discover [services...]     Discover advertised services from Casual domain
              ping                       Check connection and protocol handshake

            Options:
              -H, --host <host>          Casual domain host (default: 127.0.0.1)
              -p, --port <port>          Casual domain TCP port (default: 7772)
              -t, --timeout <seconds>    Call timeout in seconds (default: 4)
              -b, --buffer-type <type>   Buffer type: JSON, STRING, X_OCTET, FIELDED (default: JSON)
              -B, --binary               Shorthand for --buffer-type X_OCTET with raw byte I/O
              -f, --file <path>          Read request payload from file (raw bytes if binary)
              --hex <hexString>          Send hex-encoded binary payload (e.g. "01 02 AA BB")
              --base64 <b64String>       Send Base64-encoded binary payload
              -o, --output <path>        Save reply payload bytes to a file
              --no-color                 Disable ANSI terminal colors
              -h, --help                 Display this help message

            Examples:
              CasualClient ping --port 7772
              CasualClient discover orderService paymentService --port 7772
              CasualClient call echoService '{"message":"hello"}' --port 7772
              CasualClient call createOrder --file order.json --port 7772
              CasualClient call uploadDocument --binary --file document.pdf --port 7772
              CasualClient call processData --hex "48 65 6C 6C 6F" -b X_OCTET --port 7772
            """);
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (String a : args) {
            if (flag.equalsIgnoreCase(a)) {
                return true;
            }
        }
        return false;
    }

    private static String getOption(String[] args, String shortFlag, String longFlag, String defaultValue) {
        for (int i = 0; i < args.length - 1; i++) {
            boolean matchesShort = shortFlag != null && args[i].equalsIgnoreCase(shortFlag);
            boolean matchesLong = longFlag != null && args[i].equalsIgnoreCase(longFlag);
            if (matchesShort || matchesLong) {
                return args[i + 1];
            }
        }
        return defaultValue;
    }

    private static int getIntOption(String[] args, String shortFlag, String longFlag, int defaultValue) {
        String val = getOption(args, shortFlag, longFlag, null);
        if (val != null) {
            try {
                return Integer.parseInt(val);
            } catch (NumberFormatException ignored) {
                // Fall back to defaultValue
            }
        }
        return defaultValue;
    }

    private static final class ConsoleColor {
        private final boolean enabled;

        ConsoleColor(boolean enabled) {
            this.enabled = enabled;
        }

        String green(String text) {
            return enabled ? "\u001B[32m" + text + "\u001B[0m" : text;
        }

        String red(String text) {
            return enabled ? "\u001B[31m" + text + "\u001B[0m" : text;
        }

        String cyan(String text) {
            return enabled ? "\u001B[36m" + text + "\u001B[0m" : text;
        }

        String yellow(String text) {
            return enabled ? "\u001B[33m" + text + "\u001B[0m" : text;
        }

        String bold(String text) {
            return enabled ? "\u001B[1m" + text + "\u001B[0m" : text;
        }

        String muted(String text) {
            return enabled ? "\u001B[90m" + text + "\u001B[0m" : text;
        }
    }
}
