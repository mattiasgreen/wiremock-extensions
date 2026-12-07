package com.github.mattiasgreen.wiremock.cli;

import java.io.File;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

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
    private static final Set<String> VALUE_FLAGS = Set.of("-s", "--server", "-n", "--limit", "--interval");

    private WireMockCli() {}

    public static void main(String[] args) {
        int exitCode = run(args, System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        CliCommand command = CliCommand.parse(args);
        return switch (command) {
            case CliCommand.Help ignored -> {
                printUsage(out);
                yield 0;
            }
            case CliCommand.Version ignored -> {
                out.println("wiremock-cli v0.1.0 (JDK 21)");
                yield 0;
            }
            case CliCommand.Unknown u -> {
                err.println("Unknown command: '" + sanitize(u.rawCommand()) + "'. Run 'wm --help' for usage.");
                yield 1;
            }
            case CliCommand.Proxy p -> executeProxy(p.proxyArgs().toArray(String[]::new), out, err);
            case CliCommand.Info i -> executeWithClient(
                    i.serverUrl(), out, err, client -> executeInfo(client, i, out, err));
            case CliCommand.Stubs s -> executeWithClient(
                    s.serverUrl(), out, err, client -> executeStubs(client, s, out, err));
            case CliCommand.Tail t -> executeWithClient(
                    t.serverUrl(), out, err, client -> executeTail(client, t, out, err));
            case CliCommand.Toxics tx -> executeWithClient(
                    tx.serverUrl(), out, err, client -> executeToxics(client, tx, out, err));
        };
    }

    @FunctionalInterface
    private interface ClientAction {
        int run(HttpClient client) throws Exception;
    }

    private static int executeWithClient(String serverUrl, PrintStream out, PrintStream err, ClientAction action) {
        HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        try {
            return action.run(client);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.println("\nOperation cancelled.");
            return 130;
        } catch (Exception e) {
            err.println("Error: " + formatErrorMessage(e, serverUrl));
            return 1;
        }
    }

    // =========================================================================
    // DMMF Sealed ADTs: CliCommand, TailMode, QueryExpr, JsonValue, Domain Rows
    // =========================================================================

    public sealed interface TailMode permits TailMode.Snapshot, TailMode.Follow {
        int limit();

        record Snapshot(int limit) implements TailMode {
            public Snapshot {
                if (limit <= 0) {
                    throw new IllegalArgumentException("limit must be positive: " + limit);
                }
            }
        }

        record Follow(int limit, long intervalMs) implements TailMode {
            public Follow {
                if (limit <= 0) {
                    throw new IllegalArgumentException("limit must be positive: " + limit);
                }
                if (intervalMs <= 0) {
                    throw new IllegalArgumentException("intervalMs must be positive: " + intervalMs);
                }
            }
        }
    }

    public sealed interface CliCommand
            permits CliCommand.Help,
                    CliCommand.Version,
                    CliCommand.Unknown,
                    CliCommand.Info,
                    CliCommand.Stubs,
                    CliCommand.Tail,
                    CliCommand.Toxics,
                    CliCommand.Proxy {

        record Help() implements CliCommand {}

        record Version() implements CliCommand {}

        record Unknown(String rawCommand) implements CliCommand {
            public Unknown {
                Objects.requireNonNull(rawCommand, "rawCommand");
            }
        }

        record Info(String serverUrl, boolean colorsEnabled) implements CliCommand {
            public Info {
                Objects.requireNonNull(serverUrl, "serverUrl");
            }
        }

        record Stubs(String serverUrl, boolean colorsEnabled, boolean jsonOutput, String rawFilter, QueryExpr filter)
                implements CliCommand {
            public Stubs {
                Objects.requireNonNull(serverUrl, "serverUrl");
                Objects.requireNonNull(rawFilter, "rawFilter");
                Objects.requireNonNull(filter, "filter");
            }
        }

        record Tail(
                String serverUrl,
                boolean colorsEnabled,
                TailMode mode,
                boolean unmatchedOnly,
                boolean showDiff,
                String rawFilter,
                QueryExpr filter)
                implements CliCommand {
            public Tail {
                Objects.requireNonNull(serverUrl, "serverUrl");
                Objects.requireNonNull(mode, "mode");
                Objects.requireNonNull(rawFilter, "rawFilter");
                Objects.requireNonNull(filter, "filter");
            }
        }

        record Toxics(String serverUrl, boolean colorsEnabled, boolean jsonOutput) implements CliCommand {
            public Toxics {
                Objects.requireNonNull(serverUrl, "serverUrl");
            }
        }

        record Proxy(List<String> proxyArgs) implements CliCommand {
            public Proxy {
                proxyArgs = List.copyOf(Objects.requireNonNull(proxyArgs, "proxyArgs"));
            }
        }

        Map<String, String> COMMAND_ALIASES = Map.ofEntries(
                Map.entry("--version", "version"),
                Map.entry("-v", "version"),
                Map.entry("info", "info"),
                Map.entry("status", "info"),
                Map.entry("stubs", "stubs"),
                Map.entry("list", "stubs"),
                Map.entry("ls", "stubs"),
                Map.entry("tail", "tail"),
                Map.entry("traffic", "tail"),
                Map.entry("journal", "tail"),
                Map.entry("toxics", "toxics"),
                Map.entry("chaos", "toxics"),
                Map.entry("netem", "toxics"),
                Map.entry("proxy", "proxy"),
                Map.entry("ui", "proxy"));

        static CliCommand parse(String[] args) {
            return parse(args, System.getenv());
        }

        static CliCommand parse(String[] args, Map<String, String> env) {
            if (args == null || args.length == 0 || isHelpArg(args[0])) {
                return new Help();
            }
            String command = args[0].toLowerCase(Locale.ROOT);
            String canonical = COMMAND_ALIASES.get(command);
            if (canonical == null) {
                return new Unknown(command);
            }
            String serverUrl = resolveServerUrl(args, env);
            boolean colorsEnabled = !hasFlag(args, "--no-color") && (env == null || !env.containsKey("NO_COLOR"));

            return switch (canonical) {
                case "version" -> new Version();
                case "info" -> new Info(serverUrl, colorsEnabled);
                case "stubs" -> parseStubs(args, serverUrl, colorsEnabled);
                case "tail" -> parseTail(args, serverUrl, colorsEnabled);
                case "toxics" -> new Toxics(serverUrl, colorsEnabled, hasFlag(args, "--json"));
                case "proxy" -> new Proxy(List.of(stripFirstArg(args)));
                default -> new Unknown(command);
            };
        }

        private static Stubs parseStubs(String[] args, String serverUrl, boolean colorsEnabled) {
            boolean jsonOutput = hasFlag(args, "--json");
            String rawFilter = extractFilterExpression(args, "stubs", "list", "ls");
            return new Stubs(serverUrl, colorsEnabled, jsonOutput, rawFilter, QueryExpr.compile(rawFilter));
        }

        private static Tail parseTail(String[] args, String serverUrl, boolean colorsEnabled) {
            boolean follow = hasFlag(args, "-f", "--follow");
            boolean unmatchedOnly = hasFlag(args, "-u", "--unmatched");
            boolean showDiff = hasFlag(args, "--diff");
            int limit = parsePositiveIntOption(args, "-n", "--limit", follow ? 10 : 20);
            TailMode mode = follow
                    ? new TailMode.Follow(limit, parsePositiveLongOption(args, "--interval", 1000L))
                    : new TailMode.Snapshot(limit);
            String rawFilter = extractFilterExpression(args, "tail", "traffic", "journal");
            return new Tail(
                    serverUrl, colorsEnabled, mode, unmatchedOnly, showDiff, rawFilter, QueryExpr.compile(rawFilter));
        }
    }

    public sealed interface JsonValue
            permits JsonValue.JsonNull,
                    JsonValue.JsonBool,
                    JsonValue.JsonNumber,
                    JsonValue.JsonString,
                    JsonValue.JsonArray,
                    JsonValue.JsonObject {

        default Optional<JsonObject> asObject() {
            return this instanceof JsonObject o ? Optional.of(o) : Optional.empty();
        }

        default Optional<JsonArray> asArray() {
            return this instanceof JsonArray a ? Optional.of(a) : Optional.empty();
        }

        default Optional<String> asString() {
            return this instanceof JsonString s ? Optional.of(s.value()) : Optional.empty();
        }

        default Optional<Boolean> asBool() {
            return this instanceof JsonBool b ? Optional.of(b.value()) : Optional.empty();
        }

        default Optional<Number> asNumber() {
            return this instanceof JsonNumber n ? Optional.of(n.value()) : Optional.empty();
        }

        default String asDisplayString() {
            return switch (this) {
                case JsonNull ignored -> "";
                case JsonBool b -> Boolean.toString(b.value());
                case JsonNumber n -> n.value().toString();
                case JsonString s -> s.value();
                case JsonArray a -> MiniJson.toJson(a);
                case JsonObject o -> MiniJson.toJson(o);
            };
        }

        default Object toRaw() {
            return switch (this) {
                case JsonNull ignored -> null;
                case JsonBool b -> b.value();
                case JsonNumber n -> n.value();
                case JsonString s -> s.value();
                case JsonArray a -> {
                    List<Object> list = new ArrayList<>(a.elements().size());
                    for (JsonValue el : a.elements()) {
                        list.add(el.toRaw());
                    }
                    yield list;
                }
                case JsonObject o -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    for (Map.Entry<String, JsonValue> entry : o.fields().entrySet()) {
                        map.put(entry.getKey(), entry.getValue().toRaw());
                    }
                    yield map;
                }
            };
        }

        static JsonValue fromRaw(Object obj) {
            if (obj == null) {
                return JsonNull.INSTANCE;
            }
            return switch (obj) {
                case JsonValue jv -> jv;
                case Boolean b -> new JsonBool(b);
                case Number n -> new JsonNumber(n);
                case String s -> new JsonString(s);
                case List<?> list -> fromRawList(list);
                case Map<?, ?> map -> fromRawMap(map);
                default -> new JsonString(obj.toString());
            };
        }

        private static JsonArray fromRawList(List<?> list) {
            List<JsonValue> elements = new ArrayList<>(list.size());
            for (Object item : list) {
                elements.add(fromRaw(item));
            }
            return new JsonArray(elements);
        }

        private static JsonObject fromRawMap(Map<?, ?> map) {
            Map<String, JsonValue> fields = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    fields.put(entry.getKey().toString(), fromRaw(entry.getValue()));
                }
            }
            return new JsonObject(fields);
        }

        record JsonNull() implements JsonValue {
            public static final JsonNull INSTANCE = new JsonNull();
        }

        record JsonBool(boolean value) implements JsonValue {}

        record JsonNumber(Number value) implements JsonValue {
            public JsonNumber {
                Objects.requireNonNull(value, "value");
            }

            public int intValue() {
                return value.intValue();
            }

            public long longValue() {
                return value.longValue();
            }

            public double doubleValue() {
                return value.doubleValue();
            }
        }

        record JsonString(String value) implements JsonValue {
            public JsonString {
                Objects.requireNonNull(value, "value");
            }
        }

        record JsonArray(List<JsonValue> elements) implements JsonValue {
            public static final JsonArray EMPTY = new JsonArray(List.of());

            public JsonArray {
                Objects.requireNonNull(elements, "elements");
                elements = List.copyOf(elements);
            }

            public int size() {
                return elements.size();
            }

            public boolean isEmpty() {
                return elements.isEmpty();
            }

            public JsonValue get(int index) {
                return elements.get(index);
            }

            public List<JsonObject> objectElements() {
                List<JsonObject> result = new ArrayList<>();
                for (JsonValue el : elements) {
                    if (el instanceof JsonObject obj) {
                        result.add(obj);
                    }
                }
                return result;
            }
        }

        record JsonObject(Map<String, JsonValue> fields) implements JsonValue {
            public static final JsonObject EMPTY = new JsonObject(Map.of());

            public JsonObject {
                Objects.requireNonNull(fields, "fields");
                Map<String, JsonValue> copy = new LinkedHashMap<>();
                for (Map.Entry<String, JsonValue> entry : fields.entrySet()) {
                    String key = Objects.requireNonNull(entry.getKey(), "key");
                    JsonValue val = entry.getValue() == null ? JsonNull.INSTANCE : entry.getValue();
                    copy.put(key, val);
                }
                fields = Collections.unmodifiableMap(copy);
            }

            public JsonValue get(String key) {
                return fields.getOrDefault(key, JsonNull.INSTANCE);
            }

            public Optional<JsonObject> getObject(String key) {
                return get(key).asObject();
            }

            public Optional<JsonArray> getArray(String key) {
                return get(key).asArray();
            }

            public Optional<String> getString(String key) {
                return get(key).asString();
            }

            public Optional<Boolean> getBool(String key) {
                return get(key).asBool();
            }

            public Optional<Number> getNumber(String key) {
                return get(key).asNumber();
            }

            public String getStringOrDefault(String key, String defaultVal) {
                String text = get(key).asDisplayString();
                return text.isEmpty() ? defaultVal : text;
            }
        }
    }

    public record QueryTarget(String method, String url, String name, String status, boolean disabled, String source) {
        public QueryTarget {
            method = method == null ? "" : method;
            url = url == null ? "" : url;
            name = name == null ? "" : name;
            status = status == null ? "" : status;
            source = source == null ? "" : source;
        }
    }

    public enum QueryField {
        METHOD,
        STATUS,
        PATH,
        NAME,
        SOURCE
    }

    public sealed interface QueryExpr
            permits QueryExpr.MatchAll,
                    QueryExpr.MatchNone,
                    QueryExpr.Or,
                    QueryExpr.And,
                    QueryExpr.Not,
                    QueryExpr.FieldMatch,
                    QueryExpr.RegexPath,
                    QueryExpr.HttpMethod,
                    QueryExpr.LifecycleStatus,
                    QueryExpr.StatusCode,
                    QueryExpr.FreeText {

        Pattern OR_SPLIT = Pattern.compile("(?i)\\s+(or|\\|\\|)\\s+");
        Pattern AND_SPLIT = Pattern.compile("(?i)\\s+(and|&&)\\s+");
        Pattern STATUS_CODE_PATTERN = Pattern.compile("^\\d{3}$");
        Set<String> HTTP_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD");

        default boolean matches(QueryTarget target) {
            return switch (this) {
                case MatchAll ignored -> true;
                case MatchNone ignored -> false;
                case Or or -> matchesAny(or.branches(), target);
                case And and -> matchesAll(and.terms(), target);
                case Not not -> !not.inner().matches(target);
                case FieldMatch fm -> evaluateField(fm, target);
                case RegexPath rp -> rp.pattern().matcher(target.url()).find();
                case HttpMethod hm -> target.method().equalsIgnoreCase(hm.methodUpper());
                case LifecycleStatus ls -> target.disabled() == ls.expectDisabled();
                case StatusCode sc -> target.status().equals(sc.code());
                case FreeText ft -> matchesFreeText(ft.needleLower(), target);
            };
        }

        static QueryExpr compile(String raw) {
            if (raw == null || raw.isBlank()) {
                return MatchAll.INSTANCE;
            }
            String clean = raw.trim();
            String[] orParts = OR_SPLIT.split(clean);
            if (orParts.length > 1) {
                List<QueryExpr> branches = new ArrayList<>(orParts.length);
                for (String part : orParts) {
                    branches.add(compileAnd(part));
                }
                return new Or(branches);
            }
            return compileAnd(clean);
        }

        private static QueryExpr compileAnd(String expr) {
            String[] andParts = AND_SPLIT.split(expr.trim());
            if (andParts.length == 1) {
                return compileTerm(andParts[0].trim());
            }
            List<QueryExpr> terms = new ArrayList<>(andParts.length);
            for (String part : andParts) {
                terms.add(compileTerm(part.trim()));
            }
            return new And(terms);
        }

        private static QueryExpr compileTerm(String term) {
            if (term.isEmpty()) {
                return MatchAll.INSTANCE;
            }
            if (term.toLowerCase(Locale.ROOT).startsWith("not ")) {
                return new Not(compileTerm(term.substring(4).trim()));
            }
            if (term.startsWith("!")) {
                return new Not(compileTerm(term.substring(1).trim()));
            }
            if (term.contains("=") || term.contains(":")) {
                return compileKeyValue(term);
            }
            if (term.contains("~")) {
                return compileRegex(term);
            }
            return compileToken(term);
        }

        Map<String, QueryField> FIELD_ALIASES = Map.of(
                "method", QueryField.METHOD,
                "status", QueryField.STATUS,
                "path", QueryField.PATH,
                "url", QueryField.PATH,
                "name", QueryField.NAME,
                "src", QueryField.SOURCE,
                "source", QueryField.SOURCE,
                "ip", QueryField.SOURCE,
                "host", QueryField.SOURCE,
                "clientip", QueryField.SOURCE);

        private static QueryExpr compileKeyValue(String term) {
            String[] kv = term.split("[=:]", 2);
            String key = kv[0].trim().toLowerCase(Locale.ROOT);
            String val = kv[1].trim();
            String valLower = val.toLowerCase(Locale.ROOT);
            QueryField field = FIELD_ALIASES.get(key);
            if (field == null) {
                return MatchNone.INSTANCE;
            }
            if (field == QueryField.STATUS) {
                return compileStatusValue(val, valLower);
            }
            if (field == QueryField.SOURCE && valLower.isEmpty()) {
                return MatchNone.INSTANCE;
            }
            return new FieldMatch(field, valLower);
        }

        private static QueryExpr compileStatusValue(String val, String valLower) {
            if ("disabled".equals(valLower)) {
                return new LifecycleStatus(true);
            }
            if ("active".equals(valLower)) {
                return new LifecycleStatus(false);
            }
            return new FieldMatch(QueryField.STATUS, val);
        }

        private static QueryExpr compileRegex(String term) {
            String[] kv = term.split("~", 2);
            try {
                return new RegexPath(Pattern.compile(kv[1].trim(), Pattern.CASE_INSENSITIVE));
            } catch (PatternSyntaxException e) {
                return MatchNone.INSTANCE;
            }
        }

        private static QueryExpr compileToken(String term) {
            String upper = term.toUpperCase(Locale.ROOT);
            if (HTTP_METHODS.contains(upper)) {
                return new HttpMethod(upper);
            }
            if ("disabled".equalsIgnoreCase(term)) {
                return new LifecycleStatus(true);
            }
            if ("active".equalsIgnoreCase(term)) {
                return new LifecycleStatus(false);
            }
            if (STATUS_CODE_PATTERN.matcher(term).matches()) {
                return new StatusCode(term);
            }
            return new FreeText(term.toLowerCase(Locale.ROOT));
        }

        private static boolean matchesAny(List<QueryExpr> branches, QueryTarget target) {
            for (QueryExpr branch : branches) {
                if (branch.matches(target)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean matchesAll(List<QueryExpr> terms, QueryTarget target) {
            for (QueryExpr term : terms) {
                if (!term.matches(target)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean evaluateField(FieldMatch fm, QueryTarget target) {
            return switch (fm.field()) {
                case METHOD -> target.method().equalsIgnoreCase(fm.valueLower());
                case STATUS -> target.status().equalsIgnoreCase(fm.valueLower());
                case PATH -> target.url().toLowerCase(Locale.ROOT).contains(fm.valueLower());
                case NAME -> target.name().toLowerCase(Locale.ROOT).contains(fm.valueLower());
                case SOURCE -> target.source().toLowerCase(Locale.ROOT).contains(fm.valueLower());
            };
        }

        private static boolean matchesFreeText(String needleLower, QueryTarget target) {
            return target.url().toLowerCase(Locale.ROOT).contains(needleLower)
                    || target.name().toLowerCase(Locale.ROOT).contains(needleLower)
                    || target.method().toLowerCase(Locale.ROOT).contains(needleLower)
                    || target.source().toLowerCase(Locale.ROOT).contains(needleLower);
        }

        record MatchAll() implements QueryExpr {
            public static final MatchAll INSTANCE = new MatchAll();
        }

        record MatchNone() implements QueryExpr {
            public static final MatchNone INSTANCE = new MatchNone();
        }

        record Or(List<QueryExpr> branches) implements QueryExpr {
            public Or {
                branches = List.copyOf(Objects.requireNonNull(branches, "branches"));
            }
        }

        record And(List<QueryExpr> terms) implements QueryExpr {
            public And {
                terms = List.copyOf(Objects.requireNonNull(terms, "terms"));
            }
        }

        record Not(QueryExpr inner) implements QueryExpr {
            public Not {
                Objects.requireNonNull(inner, "inner");
            }
        }

        record FieldMatch(QueryField field, String valueLower) implements QueryExpr {
            public FieldMatch {
                Objects.requireNonNull(field, "field");
                Objects.requireNonNull(valueLower, "valueLower");
            }
        }

        record RegexPath(Pattern pattern) implements QueryExpr {
            public RegexPath {
                Objects.requireNonNull(pattern, "pattern");
            }
        }

        record HttpMethod(String methodUpper) implements QueryExpr {
            public HttpMethod {
                Objects.requireNonNull(methodUpper, "methodUpper");
            }
        }

        record LifecycleStatus(boolean expectDisabled) implements QueryExpr {}

        record StatusCode(String code) implements QueryExpr {
            public StatusCode {
                Objects.requireNonNull(code, "code");
            }
        }

        record FreeText(String needleLower) implements QueryExpr {
            public FreeText {
                Objects.requireNonNull(needleLower, "needleLower");
            }
        }
    }

    public record StubRow(
            String id,
            String name,
            String method,
            String url,
            String responseStatus,
            boolean disabled,
            JsonValue.JsonObject rawJson) {

        public StubRow {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(responseStatus, "responseStatus");
            Objects.requireNonNull(rawJson, "rawJson");
        }

        public static StubRow fromJson(JsonValue.JsonObject obj) {
            JsonValue.JsonObject req = obj.getObject("request").orElse(JsonValue.JsonObject.EMPTY);
            JsonValue.JsonObject res = obj.getObject("response").orElse(JsonValue.JsonObject.EMPTY);
            String id = obj.getStringOrDefault("id", "");
            String name = obj.getStringOrDefault("name", "");
            String method = req.getStringOrDefault("method", "ANY");
            String url = extractStubUrl(req);
            String status = res.getStringOrDefault("status", "200");
            boolean disabled = obj.getBool("_disabled").orElse(false)
                    || obj.getNumber("priority").map(n -> n.intValue() >= 100).orElse(false);
            return new StubRow(id, name, method, url, status, disabled, obj);
        }

        public static List<StubRow> listFromMappingsResponse(JsonValue parsed) {
            List<StubRow> rows = new ArrayList<>();
            parsed.asObject().flatMap(map -> map.getArray("mappings")).ifPresent(arr -> {
                for (JsonValue.JsonObject item : arr.objectElements()) {
                    rows.add(fromJson(item));
                }
            });
            return rows;
        }

        public String displayName() {
            if (!name.isEmpty()) {
                return name;
            }
            if (!id.isEmpty()) {
                return id.length() >= 8 ? id.substring(0, 8) + "..." : id;
            }
            return "-";
        }

        public QueryTarget toQueryTarget() {
            return new QueryTarget(method, url, name, responseStatus, disabled, "");
        }
    }

    public record RequestSource(String ip, String host) {
        public static final RequestSource EMPTY = new RequestSource("", "");

        public RequestSource {
            ip = ip == null ? "" : ip;
            host = host == null ? "" : host;
        }

        public String combinedText() {
            return (ip + " " + host).trim();
        }

        public String displayLabel() {
            String shortHost = !host.isEmpty() ? host.split("\\.", 2)[0] : "";
            if (!shortHost.isEmpty()) {
                return shortHost;
            }
            return !ip.isEmpty() ? ip : "-";
        }
    }

    public record JournalRow(
            String id,
            Optional<Instant> loggedDate,
            String method,
            String url,
            String responseStatus,
            String latency,
            boolean wasMatched,
            RequestSource source) {

        public JournalRow {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(loggedDate, "loggedDate");
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(responseStatus, "responseStatus");
            Objects.requireNonNull(latency, "latency");
            Objects.requireNonNull(source, "source");
        }

        public static JournalRow fromJson(JsonValue.JsonObject entry) {
            JsonValue.JsonObject req = entry.getObject("request").orElse(JsonValue.JsonObject.EMPTY);
            JsonValue.JsonObject res = entry.getObject("response").orElse(JsonValue.JsonObject.EMPTY);
            JsonValue.JsonObject timing = entry.getObject("timing").orElse(JsonValue.JsonObject.EMPTY);

            String id = entry.getStringOrDefault("id", "");
            Optional<Instant> loggedDate = parseEpochInstant(req.get("loggedDate"));
            String method = req.getStringOrDefault("method", "GET");
            String url = req.getStringOrDefault("url", "/");
            boolean wasMatched = entry.getBool("wasMatched").orElse(true);
            String status = res.getStringOrDefault("status", wasMatched ? "200" : "404");
            String totalTime = timing.get("totalTime").asDisplayString();
            String latency = totalTime.isEmpty() ? "-" : totalTime + "ms";
            RequestSource source = extractRequestSource(entry);
            return new JournalRow(id, loggedDate, method, url, status, latency, wasMatched, source);
        }

        public static List<JournalRow> listFromResponse(JsonValue parsed) {
            List<JournalRow> rows = new ArrayList<>();
            parsed.asObject().flatMap(map -> map.getArray("requests")).ifPresent(arr -> {
                for (JsonValue.JsonObject item : arr.objectElements()) {
                    rows.add(fromJson(item));
                }
            });
            return rows;
        }

        public QueryTarget toQueryTarget() {
            return new QueryTarget(method, url, "", responseStatus, false, source.combinedText());
        }
    }

    public record ToxicRow(String type, String name, String stream, String attributesJson) {
        public ToxicRow {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(stream, "stream");
            Objects.requireNonNull(attributesJson, "attributesJson");
        }

        public static ToxicRow fromJson(JsonValue.JsonObject obj) {
            String type = obj.getStringOrDefault("type", "-");
            String name = obj.getStringOrDefault("name", "-");
            String stream = obj.getStringOrDefault("stream", "DOWNSTREAM");
            JsonValue attrs = obj.get("attributes");
            String attrStr = attrs instanceof JsonValue.JsonNull ? "-" : MiniJson.toJson(attrs);
            return new ToxicRow(type, name, stream, attrStr);
        }
    }

    public record ProxyRow(String name, String listenPort, String targetPort, List<ToxicRow> toxics) {
        public ProxyRow {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(listenPort, "listenPort");
            Objects.requireNonNull(targetPort, "targetPort");
            toxics = List.copyOf(Objects.requireNonNull(toxics, "toxics"));
        }

        public static ProxyRow fromJson(JsonValue.JsonObject obj) {
            String name = obj.getStringOrDefault("name", "default");
            String listen = obj.getStringOrDefault("listenPort", "null");
            String target = obj.getStringOrDefault("targetPort", "null");
            List<ToxicRow> toxics = new ArrayList<>();
            obj.getArray("toxics").ifPresent(arr -> {
                for (JsonValue.JsonObject toxicObj : arr.objectElements()) {
                    toxics.add(ToxicRow.fromJson(toxicObj));
                }
            });
            return new ProxyRow(name, listen, target, toxics);
        }

        public static List<ProxyRow> listFromJson(JsonValue parsed) {
            List<JsonValue.JsonObject> proxyObjects =
                    switch (parsed) {
                        case JsonValue.JsonArray arr -> arr.objectElements();
                        case JsonValue.JsonObject obj -> obj.getArray("proxies")
                                .map(JsonValue.JsonArray::objectElements)
                                .orElse(List.of());
                        default -> List.of();
                    };
            List<ProxyRow> rows = new ArrayList<>(proxyObjects.size());
            for (JsonValue.JsonObject proxyObj : proxyObjects) {
                rows.add(fromJson(proxyObj));
            }
            return rows;
        }
    }

    // =========================================================================
    // Subcommand: info
    // =========================================================================

    private static int executeInfo(HttpClient client, CliCommand.Info cmd, PrintStream out, PrintStream err)
            throws Exception {
        ConsoleFormatter fmt = new ConsoleFormatter(cmd.colorsEnabled());
        out.println(fmt.bold("WireMock Instance Probe: ") + cmd.serverUrl());
        out.println();

        HttpResponse<String> coreResp = sendGet(client, cmd.serverUrl(), "/__admin/mappings");
        if (coreResp.statusCode() != 200) {
            err.println(fmt.red(
                    "✗ Server unreachable or not a valid WireMock instance (status: " + coreResp.statusCode() + ")"));
            return 1;
        }

        out.println(fmt.bold("Core Capabilities:"));
        out.println("  " + fmt.green("✓") + " Stubs Catalog        " + fmt.dim("/__admin/mappings"));
        out.println("  " + fmt.green("✓") + " Request Journal      " + fmt.dim("/__admin/requests"));
        out.println("  " + fmt.green("✓") + " FSM Scenarios        " + fmt.dim("/__admin/scenarios"));
        out.println();

        out.println(fmt.bold("Extensions Suite Matrix:"));
        probeExtension(client, cmd.serverUrl(), "tcp-netem", "/__admin/tcp-netem/proxies", fmt, out);
        probeExtension(client, cmd.serverUrl(), "otel metrics", "/__admin/metrics/prometheus", fmt, out);
        probeExtension(client, cmd.serverUrl(), "console ui", "/__admin/ui/", fmt, out);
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
        } catch (Exception e) {
            out.printf("  %s %-20s %s%n", fmt.dim("✗"), name, fmt.dim("(Probe error)"));
        }
    }

    // =========================================================================
    // Subcommand: stubs
    // =========================================================================

    private static int executeStubs(HttpClient client, CliCommand.Stubs cmd, PrintStream out, PrintStream err)
            throws Exception {
        ConsoleFormatter fmt = new ConsoleFormatter(cmd.colorsEnabled());
        HttpResponse<String> resp = sendGet(client, cmd.serverUrl(), "/__admin/mappings");
        if (resp.statusCode() != 200) {
            err.println(fmt.red("Failed to fetch stubs from " + cmd.serverUrl() + " (HTTP " + resp.statusCode() + ")"));
            return 1;
        }

        List<StubRow> stubs = StubRow.listFromMappingsResponse(MiniJson.parseValue(resp.body()));
        List<StubRow> matched = filterStubs(stubs, cmd.filter());

        if (cmd.jsonOutput()) {
            List<JsonValue> rawMatched = new ArrayList<>(matched.size());
            for (StubRow row : matched) {
                rawMatched.add(row.rawJson());
            }
            out.println(MiniJson.toJson(new JsonValue.JsonArray(rawMatched)));
            return 0;
        }

        if (matched.isEmpty()) {
            printEmptyStubsNotice(stubs.size(), cmd, fmt, out);
            return 0;
        }

        printStubsTable(matched, stubs.size(), fmt, out);
        return 0;
    }

    private static List<StubRow> filterStubs(List<StubRow> stubs, QueryExpr filter) {
        List<StubRow> matched = new ArrayList<>();
        for (StubRow stub : stubs) {
            if (filter.matches(stub.toQueryTarget())) {
                matched.add(stub);
            }
        }
        return matched;
    }

    private static void printEmptyStubsNotice(
            int totalStubs, CliCommand.Stubs cmd, ConsoleFormatter fmt, PrintStream out) {
        if (totalStubs == 0) {
            out.println(fmt.dim("No stubs registered at " + cmd.serverUrl()));
        } else {
            out.println(fmt.dim(
                    "No stubs matched query: '" + cmd.rawFilter() + "' (total registered: " + totalStubs + ")"));
        }
    }

    private static void printStubsTable(List<StubRow> matched, int totalStubs, ConsoleFormatter fmt, PrintStream out) {
        out.println(fmt.bold(
                String.format("%-10s %-7s %-6s %-40s %s", "STATUS", "METHOD", "RESP", "URL / PATTERN", "NAME / ID")));
        out.println(fmt.dim("─".repeat(85)));

        for (StubRow stub : matched) {
            String statusBadge = stub.disabled() ? fmt.dim("[DISABLED]") : fmt.green("[ACTIVE]  ");
            out.println(String.format(
                    "%s %s %-6s %-40s %s",
                    statusBadge,
                    fmt.methodBadge(stub.method()),
                    fmt.statusBadge(stub.responseStatus()),
                    truncate(stub.url(), 40),
                    fmt.dim(truncate(stub.displayName(), 30))));
        }

        out.println();
        out.println(fmt.dim("Showing " + matched.size() + " of " + totalStubs + " stubs."));
    }

    private static String extractStubUrl(JsonValue.JsonObject req) {
        for (String key : List.of("url", "urlPattern", "urlPath", "urlPathPattern")) {
            String val = req.get(key).asDisplayString();
            if (!val.isEmpty()) {
                return val;
            }
        }
        return "/";
    }

    // =========================================================================
    // Subcommand: tail
    // =========================================================================

    private static int executeTail(HttpClient client, CliCommand.Tail cmd, PrintStream out, PrintStream err)
            throws Exception {
        ConsoleFormatter fmt = new ConsoleFormatter(cmd.colorsEnabled());
        return switch (cmd.mode()) {
            case TailMode.Snapshot snapshot -> executeTailSnapshot(client, cmd, snapshot, fmt, out, err);
            case TailMode.Follow follow -> executeTailFollow(client, cmd, follow, fmt, out, err);
        };
    }

    private static int executeTailSnapshot(
            HttpClient client,
            CliCommand.Tail cmd,
            TailMode.Snapshot snapshot,
            ConsoleFormatter fmt,
            PrintStream out,
            PrintStream err)
            throws Exception {
        JournalFetchResult fetched =
                fetchJournalBatch(client, cmd.serverUrl(), snapshot.limit(), cmd.rawFilter(), true);
        if (fetched.statusCode() != 200) {
            err.println(fmt.red("Failed to fetch journal: HTTP " + fetched.statusCode()));
            return 1;
        }
        renderJournalBatch(fetched.rows(), cmd, null, fmt, out);
        return 0;
    }

    private static int executeTailFollow(
            HttpClient client,
            CliCommand.Tail cmd,
            TailMode.Follow follow,
            ConsoleFormatter fmt,
            PrintStream out,
            PrintStream err)
            throws Exception {
        printFollowHeader(cmd, fmt, out);
        Set<String> seenIds = new HashSet<>();
        boolean useUiEndpoint = true;

        while (!Thread.currentThread().isInterrupted()) {
            JournalFetchResult fetched =
                    fetchJournalBatch(client, cmd.serverUrl(), follow.limit(), cmd.rawFilter(), useUiEndpoint);
            useUiEndpoint = fetched.usedUiEndpoint();
            if (fetched.statusCode() != 200) {
                err.println(fmt.red("Failed to fetch journal: HTTP " + fetched.statusCode()));
            } else {
                renderJournalBatch(fetched.rows(), cmd, seenIds, fmt, out);
            }
            Thread.sleep(follow.intervalMs());
        }
        return 0;
    }

    private static void printFollowHeader(CliCommand.Tail cmd, ConsoleFormatter fmt, PrintStream out) {
        out.println(fmt.bold("Streaming traffic from: ") + cmd.serverUrl() + fmt.dim(" (Ctrl+C to stop)"));
        if (cmd.unmatchedOnly()) {
            out.println(fmt.yellow("Filtering: Unmatched (404) requests only"));
        }
        if (!cmd.rawFilter().isBlank()) {
            out.println(fmt.cyan("Filter: " + cmd.rawFilter()));
        }
        out.println();
    }

    private record JournalFetchResult(int statusCode, boolean usedUiEndpoint, List<JournalRow> rows) {}

    private static JournalFetchResult fetchJournalBatch(
            HttpClient client, String serverUrl, int limit, String rawFilter, boolean useUiEndpoint) throws Exception {
        String summarySuffix = rawFilter.isBlank() ? "&summary=true" : "";
        String endpoint = useUiEndpoint
                ? "/__admin/ui/api/requests?limit=" + limit + summarySuffix
                : "/__admin/requests?limit=" + limit;
        HttpResponse<String> resp = sendGet(client, serverUrl, endpoint);
        boolean nextUseUi = useUiEndpoint;
        if (useUiEndpoint && resp.statusCode() == 404) {
            nextUseUi = false;
            resp = sendGet(client, serverUrl, "/__admin/requests?limit=" + limit);
        }
        if (resp.statusCode() != 200) {
            return new JournalFetchResult(resp.statusCode(), nextUseUi, List.of());
        }
        List<JournalRow> rows = new ArrayList<>(JournalRow.listFromResponse(MiniJson.parseValue(resp.body())));
        Collections.reverse(rows);
        return new JournalFetchResult(200, nextUseUi, rows);
    }

    private static void renderJournalBatch(
            List<JournalRow> rows, CliCommand.Tail cmd, Set<String> seenIds, ConsoleFormatter fmt, PrintStream out) {
        for (JournalRow row : rows) {
            if (seenIds != null && !seenIds.add(row.id())) {
                continue;
            }
            if (cmd.unmatchedOnly() && row.wasMatched()) {
                continue;
            }
            if (!cmd.filter().matches(row.toQueryTarget())) {
                continue;
            }
            renderJournalEntry(row, cmd.showDiff(), fmt, out);
        }
    }

    private static void renderJournalEntry(JournalRow row, boolean showDiff, ConsoleFormatter fmt, PrintStream out) {
        String timestamp = TIME_FORMATTER.format(row.loggedDate().orElseGet(Instant::now));
        String matchBadge = row.wasMatched() ? "" : "  " + fmt.red(fmt.bold("⚠️ UNMATCHED"));
        String sourceCol = String.format("%-18s", truncate(row.source().displayLabel(), 18));

        out.printf(
                "[%s] %s %s %-6s %6s  %-35s%s%n",
                fmt.dim(timestamp),
                fmt.cyan(sourceCol),
                fmt.methodBadge(row.method()),
                fmt.statusBadge(row.responseStatus()),
                fmt.dim(row.latency()),
                row.url(),
                matchBadge);

        if (!row.wasMatched() && showDiff) {
            out.println(fmt.dim("       └─ Nearest stub match candidate / diff available in Web UI"));
        }
    }

    private static Optional<Instant> parseEpochInstant(JsonValue val) {
        String text = val.asDisplayString();
        if (text.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.ofEpochMilli(Long.parseLong(text)));
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
    }

    static String[] extractRequestSource(Map<String, Object> entry) {
        if (entry == null) {
            return new String[] {"", ""};
        }
        RequestSource source =
                extractRequestSource(JsonValue.fromRaw(entry).asObject().orElse(JsonValue.JsonObject.EMPTY));
        return new String[] {source.ip(), source.host()};
    }

    static RequestSource extractRequestSource(JsonValue.JsonObject entry) {
        String srcIp = normalizeSourceIp(entry.get("sourceIp").asDisplayString());
        String srcHost = entry.get("sourceHost").asDisplayString().trim();

        if (srcIp.isEmpty()) {
            srcIp = extractIpFromRequest(entry.getObject("request").orElse(JsonValue.JsonObject.EMPTY));
        }
        if (srcHost.isEmpty() && isLoopbackIp(srcIp)) {
            srcHost = "localhost";
        }
        return new RequestSource(srcIp, srcHost);
    }

    private static String extractIpFromRequest(JsonValue.JsonObject req) {
        JsonValue.JsonObject headers = req.getObject("headers").orElse(JsonValue.JsonObject.EMPTY);
        String xff = extractHeaderFirstValue(headers, "x-forwarded-for");
        if (!xff.isEmpty()) {
            String normalized = normalizeSourceIp(xff.split(",", 2)[0]);
            if (!normalized.isEmpty()) {
                return normalized;
            }
        }
        String realIp = normalizeSourceIp(extractHeaderFirstValue(headers, "x-real-ip"));
        if (!realIp.isEmpty()) {
            return realIp;
        }
        return normalizeSourceIp(req.get("clientIp").asDisplayString());
    }

    private static String extractHeaderFirstValue(JsonValue.JsonObject headers, String targetLower) {
        for (Map.Entry<String, JsonValue> entry : headers.fields().entrySet()) {
            if (entry.getKey().toLowerCase(Locale.ROOT).equals(targetLower)) {
                return switch (entry.getValue()) {
                    case JsonValue.JsonArray arr -> arr.isEmpty()
                            ? ""
                            : arr.get(0).asDisplayString();
                    default -> entry.getValue().asDisplayString();
                };
            }
        }
        return "";
    }

    private static String normalizeSourceIp(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "unknown".equalsIgnoreCase(trimmed)) {
            return "";
        }
        String hostOnly = stripIpPort(trimmed);
        if (hostOnly.isEmpty()) {
            return "";
        }
        int zoneIdx = hostOnly.indexOf('%');
        if (zoneIdx > 0) {
            hostOnly = hostOnly.substring(0, zoneIdx);
        }
        return "0:0:0:0:0:0:0:1".equals(hostOnly) ? "::1" : hostOnly;
    }

    private static String stripIpPort(String ip) {
        if (ip.startsWith("[")) {
            int closeIdx = ip.indexOf(']');
            return closeIdx > 1 ? ip.substring(1, closeIdx) : "";
        }
        if (ip.indexOf('.') >= 0) {
            int firstColon = ip.indexOf(':');
            if (firstColon > 0 && ip.indexOf(':', firstColon + 1) < 0) {
                return ip.substring(0, firstColon);
            }
        }
        return ip;
    }

    private static boolean isLoopbackIp(String ip) {
        return "127.0.0.1".equals(ip)
                || "::1".equals(ip)
                || "0:0:0:0:0:0:0:1".equals(ip)
                || "localhost".equalsIgnoreCase(ip);
    }

    // =========================================================================
    // Subcommand: toxics
    // =========================================================================

    private static int executeToxics(HttpClient client, CliCommand.Toxics cmd, PrintStream out, PrintStream err)
            throws Exception {
        ConsoleFormatter fmt = new ConsoleFormatter(cmd.colorsEnabled());
        HttpResponse<String> resp = sendGet(client, cmd.serverUrl(), "/__admin/tcp-netem/proxies");
        if (resp.statusCode() == 404) {
            out.println(fmt.yellow("Notice: ")
                    + "wiremock-extension-tcp-netem is not installed on "
                    + cmd.serverUrl()
                    + fmt.dim(" (/__admin/tcp-netem/proxies returned 404)."));
            return 0;
        }
        if (resp.statusCode() != 200) {
            err.println(fmt.red("Failed to fetch NetEm toxics: HTTP " + resp.statusCode()));
            return 1;
        }
        if (cmd.jsonOutput()) {
            out.println(resp.body());
            return 0;
        }

        List<ProxyRow> proxies = ProxyRow.listFromJson(MiniJson.parseValue(resp.body()));
        if (proxies.isEmpty()) {
            out.println(fmt.dim("No NetEm proxies configured at " + cmd.serverUrl()));
            return 0;
        }
        for (ProxyRow proxy : proxies) {
            renderProxyRow(proxy, fmt, out);
        }
        return 0;
    }

    private static void renderProxyRow(ProxyRow proxy, ConsoleFormatter fmt, PrintStream out) {
        out.printf(
                "%s %s %s%n",
                fmt.bold("Proxy:"),
                fmt.cyan(proxy.name()),
                fmt.dim(String.format("[Listen: %s -> Target: %s]", proxy.listenPort(), proxy.targetPort())));

        if (proxy.toxics().isEmpty()) {
            out.println("  " + fmt.dim("No active toxics (normal traffic flow)."));
        } else {
            out.println(fmt.bold(String.format("  %-12s %-16s %-12s %s", "TYPE", "NAME", "STREAM", "ATTRIBUTES")));
            for (ToxicRow toxic : proxy.toxics()) {
                out.printf(
                        "  %-12s %-16s %-12s %s%n",
                        fmt.yellow(toxic.type()), toxic.name(), fmt.dim(toxic.stream()), toxic.attributesJson());
            }
        }
        out.println();
    }

    // =========================================================================
    // Subcommand: proxy
    // =========================================================================

    private static int executeProxy(String[] proxyArgs, PrintStream out, PrintStream err) {
        try {
            Class<?> proxyClass = Class.forName("com.github.mattiasgreen.wiremock.ui.WireMockConsoleProxy");
            Method mainMethod = proxyClass.getMethod("main", String[].class);
            mainMethod.invoke(null, (Object) proxyArgs);
            return 0;
        } catch (ClassNotFoundException e) {
            return launchProxyViaJep330(proxyArgs, err);
        } catch (Exception ex) {
            err.println("Failed to invoke WireMockConsoleProxy: " + sanitize(ex.getMessage()));
            return 1;
        }
    }

    private static int launchProxyViaJep330(String[] proxyArgs, PrintStream err) {
        try {
            Optional<File> sourceFile = locateConsoleProxySource();
            if (sourceFile.isEmpty()) {
                err.println("Could not locate WireMockConsoleProxy.java in "
                        + "wiremock-extension-ui/src/main/java/com/github/mattiasgreen/wiremock/ui/.");
                return 1;
            }
            List<String> cmd = new ArrayList<>();
            cmd.add("java");
            cmd.add(sourceFile.get().getPath());
            Collections.addAll(cmd, proxyArgs);
            Process proc = new ProcessBuilder(cmd).inheritIO().start();
            return proc.waitFor();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            err.println("Interrupted while running WireMockConsoleProxy: " + sanitize(ex.getMessage()));
            return 130;
        } catch (java.io.IOException ex) {
            err.println("Failed to start WireMockConsoleProxy: " + sanitize(ex.getMessage()));
            return 1;
        }
    }

    private static Optional<File> locateConsoleProxySource() {
        File candidate1 = new File(
                "wiremock-extension-ui/src/main/java/com/github/mattiasgreen/wiremock/ui/WireMockConsoleProxy.java");
        if (candidate1.isFile()) {
            return Optional.of(candidate1);
        }
        File candidate2 = new File(
                "../wiremock-extension-ui/src/main/java/com/github/mattiasgreen/wiremock/ui/WireMockConsoleProxy.java");
        return candidate2.isFile() ? Optional.of(candidate2) : Optional.empty();
    }

    // =========================================================================
    // QueryEvaluator (Backward-Compatible Facade Over QueryExpr AST)
    // =========================================================================

    public static final class QueryEvaluator {
        private QueryEvaluator() {}

        public static QueryExpr compile(String query) {
            return QueryExpr.compile(query);
        }

        public static boolean matchesStub(String query, Map<String, Object> stub) {
            if (query == null || query.isBlank()) {
                return true;
            }
            JsonValue.JsonObject obj = JsonValue.fromRaw(stub).asObject().orElse(JsonValue.JsonObject.EMPTY);
            return QueryExpr.compile(query).matches(StubRow.fromJson(obj).toQueryTarget());
        }

        public static boolean matchesRequest(String query, Map<String, Object> reqEntry) {
            if (query == null || query.isBlank()) {
                return true;
            }
            JsonValue.JsonObject obj = JsonValue.fromRaw(reqEntry).asObject().orElse(JsonValue.JsonObject.EMPTY);
            return QueryExpr.compile(query).matches(JournalRow.fromJson(obj).toQueryTarget());
        }
    }

    // =========================================================================
    // MiniJson (Zero-Dependency JSON Scanner & Typed JsonValue AST)
    // =========================================================================

    public static final class MiniJson {
        private final String src;
        private int pos;
        private final int len;

        private MiniJson(String src) {
            this.src = src;
            this.len = src.length();
        }

        public static JsonValue parseValue(String json) {
            if (json == null || json.isBlank()) {
                return JsonValue.JsonNull.INSTANCE;
            }
            MiniJson parser = new MiniJson(json);
            parser.skipWhitespace();
            return parser.readValue();
        }

        public static Object parse(String json) {
            return parseValue(json).toRaw();
        }

        private JsonValue readValue() {
            skipWhitespace();
            if (pos >= len) {
                return JsonValue.JsonNull.INSTANCE;
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> new JsonValue.JsonString(readString());
                case 't', 'f' -> readBoolean();
                case 'n' -> readNull();
                default -> readNumberOrFail(c);
            };
        }

        private JsonValue readNumberOrFail(char c) {
            if (c == '-' || Character.isDigit(c)) {
                return readNumber();
            }
            throw new IllegalArgumentException("Unexpected JSON char '" + c + "' at pos " + pos);
        }

        private JsonValue.JsonObject readObject() {
            Map<String, JsonValue> map = new LinkedHashMap<>();
            pos++; // consume '{'
            skipWhitespace();
            if (consumeIf('}')) {
                return new JsonValue.JsonObject(map);
            }
            while (pos < len) {
                skipWhitespace();
                String key = readString();
                skipWhitespace();
                consumeIf(':');
                map.put(key, readValue());
                skipWhitespace();
                if (consumeIf(',')) {
                    continue;
                }
                if (consumeIf('}')) {
                    break;
                }
            }
            return new JsonValue.JsonObject(map);
        }

        private JsonValue.JsonArray readArray() {
            List<JsonValue> list = new ArrayList<>();
            pos++; // consume '['
            skipWhitespace();
            if (consumeIf(']')) {
                return new JsonValue.JsonArray(list);
            }
            while (pos < len) {
                list.add(readValue());
                skipWhitespace();
                if (consumeIf(',')) {
                    continue;
                }
                if (consumeIf(']')) {
                    break;
                }
            }
            return new JsonValue.JsonArray(list);
        }

        private boolean consumeIf(char expected) {
            if (pos < len && src.charAt(pos) == expected) {
                pos++;
                return true;
            }
            return false;
        }

        private String readString() {
            if (pos >= len || src.charAt(pos) != '"') {
                throw new IllegalArgumentException("Expected '\"' at pos " + pos);
            }
            pos++; // consume initial '"'
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    appendEscapedChar(sb);
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private void appendEscapedChar(StringBuilder sb) {
            if (pos >= len) {
                return;
            }
            char esc = src.charAt(pos++);
            switch (esc) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> appendUnicodeEscape(sb);
                default -> sb.append(esc);
            }
        }

        private void appendUnicodeEscape(StringBuilder sb) {
            if (pos + 4 <= len) {
                String hex = src.substring(pos, pos + 4);
                sb.append((char) Integer.parseInt(hex, 16));
                pos += 4;
            }
        }

        private JsonValue.JsonBool readBoolean() {
            if (src.startsWith("true", pos)) {
                pos += 4;
                return new JsonValue.JsonBool(true);
            }
            if (src.startsWith("false", pos)) {
                pos += 5;
                return new JsonValue.JsonBool(false);
            }
            throw new IllegalArgumentException("Expected boolean at pos " + pos);
        }

        private JsonValue.JsonNull readNull() {
            if (src.startsWith("null", pos)) {
                pos += 4;
                return JsonValue.JsonNull.INSTANCE;
            }
            throw new IllegalArgumentException("Expected null at pos " + pos);
        }

        private JsonValue.JsonNumber readNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            while (pos < len && isNumberChar(src.charAt(pos))) {
                pos++;
            }
            String numStr = src.substring(start, pos);
            if (isFloatingLiteral(numStr)) {
                return new JsonValue.JsonNumber(Double.parseDouble(numStr));
            }
            return new JsonValue.JsonNumber(Long.parseLong(numStr));
        }

        private static boolean isNumberChar(char c) {
            return Character.isDigit(c) || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-';
        }

        private static boolean isFloatingLiteral(String numStr) {
            return numStr.indexOf('.') >= 0 || numStr.indexOf('e') >= 0 || numStr.indexOf('E') >= 0;
        }

        private void skipWhitespace() {
            while (pos < len && isJsonWhitespace(src.charAt(pos))) {
                pos++;
            }
        }

        private static boolean isJsonWhitespace(char c) {
            return c == ' ' || c == '\t' || c == '\r' || c == '\n';
        }

        public static String toJson(JsonValue value) {
            JsonValue safe = value == null ? JsonValue.JsonNull.INSTANCE : value;
            return switch (safe) {
                case JsonValue.JsonNull ignored -> "null";
                case JsonValue.JsonBool b -> Boolean.toString(b.value());
                case JsonValue.JsonNumber n -> n.value().toString();
                case JsonValue.JsonString s -> "\"" + escapeJson(s.value()) + "\"";
                case JsonValue.JsonArray a -> serializeArray(a);
                case JsonValue.JsonObject o -> serializeObject(o);
            };
        }

        public static String toJson(Object obj) {
            return toJson(JsonValue.fromRaw(obj));
        }

        private static String serializeObject(JsonValue.JsonObject obj) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, JsonValue> entry : obj.fields().entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                sb.append("\"").append(escapeJson(entry.getKey())).append("\": ");
                sb.append(toJson(entry.getValue()));
                first = false;
            }
            sb.append("}");
            return sb.toString();
        }

        private static String serializeArray(JsonValue.JsonArray arr) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (JsonValue item : arr.elements()) {
                if (!first) {
                    sb.append(", ");
                }
                sb.append(toJson(item));
                first = false;
            }
            sb.append("]");
            return sb.toString();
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
            String upper = method.toUpperCase(Locale.ROOT);
            String m = String.format("%-7s", upper);
            return switch (upper) {
                case "GET" -> cyan(m);
                case "POST" -> green(m);
                case "PUT" -> yellow(m);
                case "DELETE" -> red(m);
                case "PATCH" -> magenta(m);
                default -> bold(m);
            };
        }

        public String statusBadge(String status) {
            if (status.startsWith("2")) {
                return green(status);
            }
            if (status.startsWith("3")) {
                return cyan(status);
            }
            if (status.equals("404")) {
                return red(bold(status));
            }
            if (status.startsWith("4")) {
                return yellow(status);
            }
            if (status.startsWith("5")) {
                return red(status);
            }
            return status;
        }
    }

    // =========================================================================
    // Utilities & Helpers
    // =========================================================================

    private static HttpResponse<String> sendGet(HttpClient client, String serverUrl, String path) throws Exception {
        String base = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(base + path))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String resolveServerUrl(String[] args, Map<String, String> env) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("-s".equals(args[i]) || "--server".equals(args[i])) {
                return args[i + 1];
            }
        }
        String envUrl = env != null ? env.get("WIREMOCK_URL") : null;
        return (envUrl != null && !envUrl.isBlank()) ? envUrl : DEFAULT_SERVER_URL;
    }

    private static boolean hasFlag(String[] args, String... flags) {
        Set<String> flagSet = Set.of(flags);
        for (String arg : args) {
            if (flagSet.contains(arg)) {
                return true;
            }
        }
        return false;
    }

    private static int parsePositiveIntOption(String[] args, String shortFlag, String longFlag, int defaultVal) {
        for (int i = 0; i < args.length - 1; i++) {
            if (shortFlag.equals(args[i]) || longFlag.equals(args[i])) {
                return parsePositiveIntOrDefault(args[i + 1], defaultVal);
            }
        }
        return defaultVal;
    }

    private static int parsePositiveIntOrDefault(String raw, int defaultVal) {
        try {
            int parsed = Integer.parseInt(raw);
            return parsed > 0 ? parsed : defaultVal;
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }

    private static long parsePositiveLongOption(String[] args, String flag, long defaultVal) {
        for (int i = 0; i < args.length - 1; i++) {
            if (flag.equals(args[i])) {
                return parsePositiveLongOrDefault(args[i + 1], defaultVal);
            }
        }
        return defaultVal;
    }

    private static long parsePositiveLongOrDefault(String raw, long defaultVal) {
        try {
            long parsed = Long.parseLong(raw);
            return parsed > 0 ? parsed : defaultVal;
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }

    private static String extractFilterExpression(String[] args, String... subcommands) {
        Set<String> subSet = Set.of(subcommands);
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("-")) {
                if (VALUE_FLAGS.contains(arg)) {
                    i++;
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

    private static String[] stripFirstArg(String[] args) {
        if (args.length <= 1) {
            return new String[0];
        }
        return Arrays.copyOfRange(args, 1, args.length);
    }

    private static boolean isHelpArg(String arg) {
        return "-h".equals(arg) || "--help".equals(arg) || "help".equalsIgnoreCase(arg);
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

    private static String formatErrorMessage(Throwable e, String serverUrl) {
        if (isConnectionFailure(e)) {
            return "Cannot connect to WireMock server at " + sanitize(serverUrl) + ".\n"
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
            if (isConnectionExceptionType(cur) || hasConnectionFailureMessage(cur.getMessage())) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean isConnectionExceptionType(Throwable t) {
        return t instanceof java.net.ConnectException
                || t instanceof java.net.http.HttpConnectTimeoutException
                || t instanceof java.net.http.HttpTimeoutException
                || t instanceof java.nio.channels.ClosedChannelException
                || t instanceof java.net.NoRouteToHostException
                || t instanceof java.net.UnknownHostException;
    }

    private static boolean hasConnectionFailureMessage(String message) {
        if (message == null) {
            return false;
        }
        String m = message.toLowerCase(Locale.ROOT);
        return m.contains("connection refused")
                || m.contains("connect timed out")
                || m.contains("failed to connect")
                || m.contains("unreachable");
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
