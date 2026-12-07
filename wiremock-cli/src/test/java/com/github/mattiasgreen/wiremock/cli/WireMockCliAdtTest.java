package com.github.mattiasgreen.wiremock.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.mattiasgreen.wiremock.cli.WireMockCli.CliCommand;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.JournalRow;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.JsonValue;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.MiniJson;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.ProxyRow;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.QueryExpr;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.QueryField;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.QueryTarget;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.StubRow;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.TailMode;
import com.github.mattiasgreen.wiremock.cli.WireMockCli.ToxicRow;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WireMockCliAdtTest {

    @Test
    @DisplayName("JsonValue: MiniJson.parseValue returns typed sealed ADT nodes and round-trips cleanly")
    void shouldParseTypedJsonValueAdt() {
        String json =
                """
                {
                    "name": "Hello\\n\\"World\\" \\u0041",
                    "count": 42,
                    "ratio": 3.5,
                    "enabled": true,
                    "nothing": null,
                    "items": [1, "two", false]
                }
                """;

        JsonValue root = MiniJson.parseValue(json);
        assertThat(root).isInstanceOf(JsonValue.JsonObject.class);

        JsonValue.JsonObject obj = root.asObject().orElseThrow();
        assertThat(obj.getString("name")).contains("Hello\n\"World\" A");
        assertThat(obj.getNumber("count").map(Number::longValue)).contains(42L);
        assertThat(obj.getNumber("ratio").map(Number::doubleValue)).contains(3.5);
        assertThat(obj.getBool("enabled")).contains(true);
        assertThat(obj.get("nothing")).isEqualTo(JsonValue.JsonNull.INSTANCE);
        assertThat(obj.get("missing")).isEqualTo(JsonValue.JsonNull.INSTANCE);
        assertThat(obj.getStringOrDefault("missing", "fallback")).isEqualTo("fallback");

        JsonValue.JsonArray items = obj.getArray("items").orElseThrow();
        assertThat(items.size()).isEqualTo(3);
        assertThat(items.get(0)).isEqualTo(new JsonValue.JsonNumber(1L));
        assertThat(items.get(1)).isEqualTo(new JsonValue.JsonString("two"));
        assertThat(items.get(2)).isEqualTo(new JsonValue.JsonBool(false));

        String serialized = MiniJson.toJson(root);
        assertThat(MiniJson.parseValue(serialized)).isEqualTo(root);
    }

    @Test
    @DisplayName("JsonValue: blank or null input parses to JsonNull and invalid tokens fail fast")
    void shouldHandleNullBlankAndInvalidJson() {
        assertThat(MiniJson.parseValue(null)).isEqualTo(JsonValue.JsonNull.INSTANCE);
        assertThat(MiniJson.parseValue("   ")).isEqualTo(JsonValue.JsonNull.INSTANCE);
        assertThat(JsonValue.JsonNull.INSTANCE.asDisplayString()).isEmpty();
        assertThat(JsonValue.JsonNull.INSTANCE.toRaw()).isNull();

        assertThatThrownBy(() -> MiniJson.parseValue("{bad}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MiniJson.parseValue("tru")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MiniJson.parseValue("nul")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("TailMode: Snapshot eliminates dead intervalMs state and validates bounds")
    void shouldEnforceTailModeInvariants() {
        TailMode.Snapshot snapshot = new TailMode.Snapshot(20);
        assertThat(snapshot.limit()).isEqualTo(20);

        TailMode.Follow follow = new TailMode.Follow(10, 500L);
        assertThat(follow.limit()).isEqualTo(10);
        assertThat(follow.intervalMs()).isEqualTo(500L);

        assertThatThrownBy(() -> new TailMode.Snapshot(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TailMode.Follow(-1, 500L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TailMode.Follow(10, 0L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("QueryExpr: pre-compiles boolean, field, regex, method, lifecycle, and status AST nodes")
    void shouldCompileAndEvaluateQueryExprAst() {
        assertThat(QueryExpr.compile(null)).isEqualTo(QueryExpr.MatchAll.INSTANCE);
        assertThat(QueryExpr.compile("   ")).isEqualTo(QueryExpr.MatchAll.INSTANCE);
        assertThat(QueryExpr.compile("unknown=foo")).isEqualTo(QueryExpr.MatchNone.INSTANCE);
        assertThat(QueryExpr.compile("ip=")).isEqualTo(QueryExpr.MatchNone.INSTANCE);
        assertThat(QueryExpr.compile("path~[unclosed")).isEqualTo(QueryExpr.MatchNone.INSTANCE);

        QueryExpr compound = QueryExpr.compile("GET and path:/cases or !active");
        assertThat(compound).isInstanceOf(QueryExpr.Or.class);
        QueryExpr.Or or = (QueryExpr.Or) compound;
        assertThat(or.branches()).hasSize(2);
        assertThat(or.branches().get(0)).isInstanceOf(QueryExpr.And.class);
        assertThat(or.branches().get(1)).isInstanceOf(QueryExpr.Not.class);

        QueryTarget activeGetCases = new QueryTarget("GET", "/api/v1/cases", "List Cases", "200", false, "10.0.0.1");
        QueryTarget activePostOrders =
                new QueryTarget("POST", "/api/v1/orders", "Create Order", "201", false, "10.0.0.2");
        QueryTarget disabledHealth = new QueryTarget("GET", "/health", "Health", "200", true, "127.0.0.1");

        assertThat(compound.matches(activeGetCases)).isTrue();
        assertThat(compound.matches(activePostOrders)).isFalse();
        assertThat(compound.matches(disabledHealth)).isTrue();

        QueryExpr regexExpr = QueryExpr.compile("path~/api/v\\d+/cases");
        assertThat(regexExpr).isInstanceOf(QueryExpr.RegexPath.class);
        assertThat(regexExpr.matches(activeGetCases)).isTrue();
        assertThat(regexExpr.matches(activePostOrders)).isFalse();

        QueryExpr statusCodeExpr = QueryExpr.compile("201");
        assertThat(statusCodeExpr).isEqualTo(new QueryExpr.StatusCode("201"));
        assertThat(statusCodeExpr.matches(activePostOrders)).isTrue();
        assertThat(statusCodeExpr.matches(activeGetCases)).isFalse();

        QueryExpr fieldExpr = QueryExpr.compile("name:order");
        assertThat(fieldExpr).isEqualTo(new QueryExpr.FieldMatch(QueryField.NAME, "order"));
        assertThat(fieldExpr.matches(activePostOrders)).isTrue();
        assertThat(fieldExpr.matches(activeGetCases)).isFalse();
    }

    @Test
    @DisplayName("CliCommand: parses all subcommands, aliases, env vars, and TailMode variants")
    void shouldParseAllCliCommands() {
        Map<String, String> env = Map.of("WIREMOCK_URL", "http://wm.internal:9090", "NO_COLOR", "1");

        assertThat(CliCommand.parse(new String[0], env)).isEqualTo(new CliCommand.Help());
        assertThat(CliCommand.parse(new String[] {"--help"}, env)).isEqualTo(new CliCommand.Help());
        assertThat(CliCommand.parse(new String[] {"-v"}, env)).isEqualTo(new CliCommand.Version());
        assertThat(CliCommand.parse(new String[] {"bogus"}, env)).isEqualTo(new CliCommand.Unknown("bogus"));

        CliCommand info = CliCommand.parse(new String[] {"status"}, env);
        assertThat(info).isEqualTo(new CliCommand.Info("http://wm.internal:9090", false));

        CliCommand stubs = CliCommand.parse(
                new String[] {"ls", "GET and /cases", "--json", "-s", "http://override:8081"}, Map.of());
        assertThat(stubs).isInstanceOf(CliCommand.Stubs.class);
        CliCommand.Stubs stubsCmd = (CliCommand.Stubs) stubs;
        assertThat(stubsCmd.serverUrl()).isEqualTo("http://override:8081");
        assertThat(stubsCmd.colorsEnabled()).isTrue();
        assertThat(stubsCmd.jsonOutput()).isTrue();
        assertThat(stubsCmd.rawFilter()).isEqualTo("GET and /cases");
        assertThat(stubsCmd.filter()).isInstanceOf(QueryExpr.And.class);

        CliCommand tailSnapshot = CliCommand.parse(
                new String[] {"tail", "-n", "15", "--interval", "250", "-u", "--diff", "-q", "ip:10.0.0.5"}, Map.of());
        assertThat(tailSnapshot).isInstanceOf(CliCommand.Tail.class);
        CliCommand.Tail snapCmd = (CliCommand.Tail) tailSnapshot;
        assertThat(snapCmd.mode()).isEqualTo(new TailMode.Snapshot(15));
        assertThat(snapCmd.unmatchedOnly()).isTrue();
        assertThat(snapCmd.showDiff()).isTrue();
        assertThat(snapCmd.rawFilter()).isEqualTo("ip:10.0.0.5");

        CliCommand tailFollow = CliCommand.parse(
                new String[] {"journal", "-f", "--limit", "5", "--interval", "250", "--no-color"}, Map.of());
        assertThat(tailFollow).isInstanceOf(CliCommand.Tail.class);
        CliCommand.Tail followCmd = (CliCommand.Tail) tailFollow;
        assertThat(followCmd.mode()).isEqualTo(new TailMode.Follow(5, 250L));
        assertThat(followCmd.colorsEnabled()).isFalse();

        CliCommand toxics = CliCommand.parse(new String[] {"netem", "--json"}, Map.of());
        assertThat(toxics).isEqualTo(new CliCommand.Toxics(WireMockCli.DEFAULT_SERVER_URL, true, true));

        CliCommand proxy = CliCommand.parse(new String[] {"ui", "http://localhost:8080", "9090"}, Map.of());
        assertThat(proxy).isEqualTo(new CliCommand.Proxy(List.of("http://localhost:8080", "9090")));
    }

    @Test
    @DisplayName("StubRow: derives disabled state from priority >= 100 without mutating rawJson")
    void shouldProjectStubRowsWithoutSentinelMutation() {
        String mappingsJson =
                """
                {
                    "mappings": [
                        {
                            "id": "12345678-aaaa-bbbb-cccc-1234567890ab",
                            "priority": 100,
                            "request": {"method": "GET", "urlPathPattern": "/api/v1/parked/.*"},
                            "response": {"status": 200}
                        },
                        {
                            "id": "abcdef12-0000-0000-0000-000000000000",
                            "name": "Active Case",
                            "priority": 5,
                            "request": {"method": "POST", "url": "/api/v1/cases"},
                            "response": {"status": 201}
                        }
                    ]
                }
                """;

        List<StubRow> rows = StubRow.listFromMappingsResponse(MiniJson.parseValue(mappingsJson));
        assertThat(rows).hasSize(2);

        StubRow parked = rows.get(0);
        assertThat(parked.disabled()).isTrue();
        assertThat(parked.url()).isEqualTo("/api/v1/parked/.*");
        assertThat(parked.displayName()).isEqualTo("12345678...");
        assertThat(parked.rawJson().fields()).doesNotContainKey("_disabled");

        StubRow active = rows.get(1);
        assertThat(active.disabled()).isFalse();
        assertThat(active.displayName()).isEqualTo("Active Case");
        assertThat(active.responseStatus()).isEqualTo("201");
    }

    @Test
    @DisplayName("JournalRow & ProxyRow: project typed rows from WireMock journal and NetEm JSON")
    void shouldProjectJournalAndProxyRows() {
        String journalJson =
                """
                {
                    "requests": [
                        {
                            "id": "req-1",
                            "wasMatched": false,
                            "request": {
                                "loggedDate": 1700000000000,
                                "method": "DELETE",
                                "url": "/api/missing",
                                "clientIp": "[0:0:0:0:0:0:0:1]:54321",
                                "headers": {"X-Real-IP": "127.0.0.1"}
                            },
                            "response": {"status": 404},
                            "timing": {"totalTime": 12}
                        }
                    ]
                }
                """;

        List<JournalRow> journalRows = JournalRow.listFromResponse(MiniJson.parseValue(journalJson));
        assertThat(journalRows).hasSize(1);
        JournalRow jr = journalRows.get(0);
        assertThat(jr.id()).isEqualTo("req-1");
        assertThat(jr.loggedDate()).contains(Instant.ofEpochMilli(1700000000000L));
        assertThat(jr.method()).isEqualTo("DELETE");
        assertThat(jr.url()).isEqualTo("/api/missing");
        assertThat(jr.responseStatus()).isEqualTo("404");
        assertThat(jr.latency()).isEqualTo("12ms");
        assertThat(jr.wasMatched()).isFalse();
        assertThat(jr.source().ip()).isEqualTo("127.0.0.1");
        assertThat(jr.source().host()).isEqualTo("localhost");
        assertThat(jr.source().displayLabel()).isEqualTo("localhost");

        String proxiesJson =
                """
                {
                    "proxies": [
                        {
                            "name": "db-proxy",
                            "listenPort": 15432,
                            "targetPort": 5432,
                            "toxics": [
                                {
                                    "type": "latency",
                                    "name": "slow-db",
                                    "stream": "DOWNSTREAM",
                                    "attributes": {"latency": 250}
                                }
                            ]
                        }
                    ]
                }
                """;

        List<ProxyRow> proxies = ProxyRow.listFromJson(MiniJson.parseValue(proxiesJson));
        assertThat(proxies).hasSize(1);
        ProxyRow proxy = proxies.get(0);
        assertThat(proxy.name()).isEqualTo("db-proxy");
        assertThat(proxy.listenPort()).isEqualTo("15432");
        assertThat(proxy.targetPort()).isEqualTo("5432");
        assertThat(proxy.toxics())
                .containsExactly(new ToxicRow("latency", "slow-db", "DOWNSTREAM", "{\"latency\": 250}"));
    }
}
