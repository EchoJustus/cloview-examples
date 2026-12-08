// Quant Desk reference backend for cloview.bridge, protocol "cloview-bridge/1".
// Plain Java 11+, zero external dependencies. Runs directly from source:
//
//   java apps/quant/backend/java/QuantBackend.java
//
// All arithmetic uses 64-bit integer cents and basis points (1 bp = 0.01%) so
// results match the shared .cljc loopback stand-in (`quant.core/backend-contract`)
// identically on every host with zero floating-point drift.

import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public class QuantBackend {
    static final PrintStream OUT;
    static {
        try {
            OUT = new PrintStream(new FileOutputStream(FileDescriptor.out), false, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
    static final Set<String> cancelled = ConcurrentHashMap.newKeySet();
    static volatile boolean stopping = false;

    public static void main(String[] args) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "quant-backend-worker");
            t.setDaemon(true);
            return t;
        });
        String line;
        while ((line = in.readLine()) != null) {
            if (line.trim().isEmpty()) continue;
            Object parsed;
            try {
                parsed = Json.parse(line);
            } catch (RuntimeException e) {
                send(error(null, -32700, "parse error: " + e.getMessage()));
                continue;
            }
            if (!(parsed instanceof Map)) {
                send(error(null, -32600, "invalid request"));
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> msg = (Map<String, Object>) parsed;
            Object method = msg.get("method");
            if (!(method instanceof String)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> params = msg.get("params") instanceof Map
                    ? (Map<String, Object>) msg.get("params") : new LinkedHashMap<>();
            if (!msg.containsKey("id")) {
                if ("$/cancel".equals(method)) cancelled.add(String.valueOf(params.get("id")));
                continue;
            }
            Object id = msg.get("id");
            switch ((String) method) {
                case "$/initialize": {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("protocol", "cloview-bridge/1");
                    r.put("name", "quant-java-engine");
                    r.put("version", "1.0.0");
                    r.put("methods", Arrays.asList("quant/compound", "quant/monte-carlo", "quant/stress-report"));
                    send(result(id, r));
                    break;
                }
                case "$/ping":
                    send(result(id, "pong"));
                    break;
                case "$/shutdown":
                    stopping = true;
                    pool.shutdown();
                    pool.awaitTermination(2, TimeUnit.SECONDS);
                    send(result(id, null));
                    OUT.flush();
                    System.exit(0);
                    break;
                default:
                    final String m = (String) method;
                    pool.submit(() -> handle(id, m, params));
            }
        }
        System.exit(0);
    }

    static long longParam(Map<String, Object> p, String key, long def) {
        Object v = p.get(key);
        return (v instanceof Number) ? ((Number) v).longValue() : def;
    }

    static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static long compoundBalance(long principalCents, long monthlyCents, long rateBps, long months) {
        long balance = Math.max(0L, principalCents);
        for (long m = 0; m < months; m++) {
            long interest = (balance * rateBps) / 120000L;
            balance = Math.max(0L, balance + interest + monthlyCents);
        }
        return balance;
    }

    static boolean checkCancelled(Object id) {
        if (cancelled.remove(String.valueOf(id)) || stopping) {
            send(error(id, -32001, stopping ? "backend stopping" : "cancelled"));
            return true;
        }
        return false;
    }

    static void handle(Object id, String method, Map<String, Object> p) {
        try {
            switch (method) {
                case "quant/compound": {
                    long principal = Math.max(0L, longParam(p, "principal_cents", 2500000L));
                    long monthly = Math.max(0L, longParam(p, "monthly_cents", 50000L));
                    long rateBps = clamp(longParam(p, "rate_bps", 750L), -9500L, 10000L);
                    long years = clamp(longParam(p, "years", 10L), 1L, 50L);
                    long balance = principal;
                    long contributed = principal;
                    List<Map<String, Object>> yearly = new ArrayList<>((int) years);
                    for (long y = 1; y <= years; y++) {
                        for (int m = 0; m < 12; m++) {
                            long interest = (balance * rateBps) / 120000L;
                            balance = Math.max(0L, balance + interest + monthly);
                            contributed += monthly;
                        }
                        yearly.add(mapOf("year", y, "balance_cents", balance, "contributed_cents", contributed));
                    }
                    send(result(id, mapOf(
                            "final_cents", balance,
                            "contributed_cents", contributed,
                            "gain_cents", balance - contributed,
                            "yearly", yearly)));
                    break;
                }
                case "quant/monte-carlo": {
                    long principal = Math.max(0L, longParam(p, "principal_cents", 2500000L));
                    long monthly = Math.max(0L, longParam(p, "monthly_cents", 50000L));
                    long meanBps = clamp(longParam(p, "mean_bps", 750L), -9500L, 10000L);
                    long volBps = clamp(longParam(p, "vol_bps", 1600L), 0L, 10000L);
                    long years = clamp(longParam(p, "years", 10L), 1L, 50L);
                    long paths = clamp(longParam(p, "paths", 500L), 10L, 5000L);
                    long batchDelayMs = clamp(longParam(p, "batch_delay_ms", 60L), 0L, 2000L);
                    long seed = longParam(p, "seed", 42L);
                    long rem = seed % 2147483646L;
                    if (rem < 0) rem += 2147483646L;
                    long state = rem + 1L;
                    int batches = 5;
                    List<Long> terminals = new ArrayList<>((int) paths);
                    for (int b = 1; b <= batches; b++) {
                        if (checkCancelled(id)) return;
                        if (batchDelayMs > 0) {
                            Thread.sleep(batchDelayMs);
                            if (checkCancelled(id)) return;
                        }
                        long startIdx = (paths * (b - 1)) / batches;
                        long endIdx = (paths * b) / batches;
                        long lastTerminal = principal;
                        for (long idx = startIdx; idx < endIdx; idx++) {
                            long balance = principal;
                            for (long y = 0; y < years; y++) {
                                state = (state * 48271L) % 2147483647L;
                                long u1 = (state % 2001L) - 1000L;
                                state = (state * 48271L) % 2147483647L;
                                long u2 = (state % 2001L) - 1000L;
                                state = (state * 48271L) % 2147483647L;
                                long u3 = (state % 2001L) - 1000L;
                                long z = u1 + u2 + u3;
                                long annualBps = Math.max(-9500L, meanBps + (volBps * z) / 1000L);
                                for (int m = 0; m < 12; m++) {
                                    long interest = (balance * annualBps) / 120000L;
                                    balance = Math.max(0L, balance + interest + monthly);
                                }
                            }
                            terminals.add(balance);
                            lastTerminal = balance;
                        }
                        send(notification("$/progress", mapOf("id", id, "value", mapOf("done", endIdx, "total", paths))));
                        send(notification("$/stream", mapOf("id", id, "item", mapOf(
                                "batch", (long) b,
                                "done", endIdx,
                                "total", paths,
                                "sample_terminal_cents", lastTerminal))));
                    }
                    if (checkCancelled(id)) return;
                    Collections.sort(terminals);
                    long contributed = principal + 12L * years * monthly;
                    long losses = 0L;
                    for (long t : terminals) {
                        if (t < contributed) losses++;
                    }
                    long lossProbBps = (losses * 10000L) / paths;
                    int n = terminals.size();
                    long p10 = terminals.get((n * 10) / 100);
                    long p50 = terminals.get((n * 50) / 100);
                    long p90 = terminals.get(Math.min(n - 1, (n * 90) / 100));
                    send(result(id, mapOf(
                            "paths", paths,
                            "contributed_cents", contributed,
                            "p10_cents", p10,
                            "p50_cents", p50,
                            "p90_cents", p90,
                            "loss_prob_bps", lossProbBps)));
                    break;
                }
                case "quant/stress-report": {
                    long principal = Math.max(0L, longParam(p, "principal_cents", 2500000L));
                    long monthly = Math.max(0L, longParam(p, "monthly_cents", 50000L));
                    long rateBps = clamp(longParam(p, "rate_bps", 750L), -9500L, 10000L);
                    long years = clamp(longParam(p, "years", 10L), 1L, 50L);
                    long months = years * 12L;
                    String[][] defs = {
                            {"base", "Base Case"},
                            {"stagflation", "Stagflation Shock"},
                            {"rate-spike", "Rate Spike"},
                            {"recession", "Deep Recession"}
                    };
                    long[] rateDeltas = {0L, -300L, -150L, -450L};
                    long[] drawdowns = {0L, 1500L, 2200L, 3500L};
                    List<Map<String, Object>> scenarios = new ArrayList<>(4);
                    for (int i = 0; i < defs.length; i++) {
                        long scenRate = Math.max(-9500L, rateBps + rateDeltas[i]);
                        long dd = drawdowns[i];
                        long shockedPrincipal = (principal * (10000L - dd)) / 10000L;
                        long finalCents = compoundBalance(shockedPrincipal, monthly, scenRate, months);
                        scenarios.add(mapOf(
                                "id", defs[i][0],
                                "label", defs[i][1],
                                "rate_bps", scenRate,
                                "drawdown_bps", dd,
                                "final_cents", finalCents));
                    }
                    send(result(id, mapOf(
                            "contributed_cents", principal + months * monthly,
                            "scenarios", scenarios)));
                    break;
                }
                default:
                    send(error(id, -32601, "method not found: " + method));
            }
        } catch (Exception e) {
            send(error(id, -32603, e.toString()));
        }
    }

    static synchronized void send(Map<String, Object> msg) {
        OUT.print(Json.write(msg));
        OUT.print('\n');
        OUT.flush();
    }

    static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static Map<String, Object> result(Object id, Object result) {
        return mapOf("jsonrpc", "2.0", "id", id, "result", result);
    }

    static Map<String, Object> error(Object id, int code, String message) {
        return mapOf("jsonrpc", "2.0", "id", id, "error", mapOf("code", code, "message", message));
    }

    static Map<String, Object> notification(String method, Object params) {
        return mapOf("jsonrpc", "2.0", "method", method, "params", params);
    }

    /** Minimal JSON (RFC 8259): objects -> LinkedHashMap, arrays -> ArrayList, integers -> Long. */
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) { this.s = s; }

        static Object parse(String text) {
            Json p = new Json(text);
            Object v = p.value();
            p.ws();
            if (p.i != p.s.length()) throw new IllegalArgumentException("trailing content at " + p.i);
            return v;
        }

        private void ws() {
            while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++;
        }

        private Object value() {
            ws();
            if (i >= s.length()) throw new IllegalArgumentException("unexpected end");
            char c = s.charAt(i);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            return number();
        }

        private Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++;
            ws();
            if (s.charAt(i) == '}') { i++; return m; }
            while (true) {
                ws();
                String k = string();
                ws();
                if (s.charAt(i++) != ':') throw new IllegalArgumentException("expected : at " + (i - 1));
                m.put(k, value());
                ws();
                char c = s.charAt(i++);
                if (c == '}') return m;
                if (c != ',') throw new IllegalArgumentException("expected , or } at " + (i - 1));
            }
        }

        private List<Object> array() {
            List<Object> a = new ArrayList<>();
            i++;
            ws();
            if (s.charAt(i) == ']') { i++; return a; }
            while (true) {
                a.add(value());
                ws();
                char c = s.charAt(i++);
                if (c == ']') return a;
                if (c != ',') throw new IllegalArgumentException("expected , or ] at " + (i - 1));
            }
        }

        private String string() {
            if (s.charAt(i) != '"') throw new IllegalArgumentException("expected string at " + i);
            StringBuilder b = new StringBuilder();
            i++;
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') { b.append(c); continue; }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'u': b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                    default: b.append(e);
                }
            }
        }

        private Object number() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String t = s.substring(start, i);
            if (t.isEmpty()) throw new IllegalArgumentException("unexpected character at " + start);
            if (t.matches("-?\\d{1,18}")) return Long.parseLong(t);
            return Double.parseDouble(t);
        }

        static String write(Object v) {
            StringBuilder b = new StringBuilder();
            write(v, b);
            return b.toString();
        }

        private static void write(Object v, StringBuilder b) {
            if (v == null) b.append("null");
            else if (v instanceof String) quote((String) v, b);
            else if (v instanceof Number || v instanceof Boolean) b.append(v);
            else if (v instanceof Map) {
                b.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                    if (!first) b.append(',');
                    first = false;
                    quote(String.valueOf(e.getKey()), b);
                    b.append(':');
                    write(e.getValue(), b);
                }
                b.append('}');
            } else if (v instanceof Collection) {
                b.append('[');
                boolean first = true;
                for (Object x : (Collection<?>) v) {
                    if (!first) b.append(',');
                    first = false;
                    write(x, b);
                }
                b.append(']');
            } else quote(v.toString(), b);
        }

        private static void quote(String s, StringBuilder b) {
            b.append('"');
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                switch (c) {
                    case '"': b.append("\\\""); break;
                    case '\\': b.append("\\\\"); break;
                    case '\n': b.append("\\n"); break;
                    case '\r': b.append("\\r"); break;
                    case '\t': b.append("\\t"); break;
                    default:
                        if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                        else b.append(c);
                }
            }
            b.append('"');
        }
    }
}
