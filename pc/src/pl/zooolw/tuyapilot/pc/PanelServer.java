package pl.zooolw.tuyapilot.pc;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import pl.zooolw.tuyapilot.core.DeviceOps;
import pl.zooolw.tuyapilot.core.Json;
import pl.zooolw.tuyapilot.core.MeterService;

/**
 * Panel w przeglądarce. Serwer słucha tylko na 127.0.0.1, więc nie widać go z sieci. Inne strony otwarte
 * w tej samej przeglądarce też nie mogą sterować domem: każde polecenie wymaga żetonu wpisanego w stronę panelu,
 * a nagłówki Host i Origin muszą wskazywać na ten serwer.
 */
final class PanelServer {

    static final String PING = "tuya-pilot";

    final int port;
    private final HttpServer http;
    private final FileStore store;
    private final MeterService meter;
    private final String version;
    private final Runnable quit;
    private final String token;

    PanelServer(int port, FileStore store, MeterService meter, String version, Runnable quit) throws IOException {
        this.store = store;
        this.meter = meter;
        this.version = version;
        this.quit = quit;
        byte[] r = new byte[24];
        new SecureRandom().nextBytes(r);
        StringBuilder t = new StringBuilder();
        for (byte b : r) t.append(String.format("%02x", b));
        token = t.toString();
        http = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port), 0);
        this.port = http.getAddress().getPort();
        http.setExecutor(Executors.newCachedThreadPool(x -> {
            Thread th = new Thread(x, "panel");
            th.setDaemon(true);
            return th;
        }));
        http.createContext("/", this::handle);
    }

    void start() { http.start(); }

    void stop() { http.stop(0); }

    String url() { return "http://127.0.0.1:" + port + "/"; }

    private void handle(HttpExchange x) throws IOException {
        try {
            String host = x.getRequestHeaders().getFirst("Host");
            String origin = x.getRequestHeaders().getFirst("Origin");
            if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port))
                    || origin != null && !origin.equals("http://" + host)) {
                send(x, 403, "text/plain", "Niedozwolony adres");
                return;
            }
            boolean get = x.getRequestMethod().equals("GET");
            String path = x.getRequestURI().getPath();
            if (get && path.equals("/")) send(x, 200, "text/html", page());
            else if (get && path.equals("/pc.js")) send(x, 200, "text/javascript", resource("pc.js"));
            else if (get && path.equals("/pc.css")) send(x, 200, "text/css", resource("pc.css"));
            else if (get && path.equals("/ping")) send(x, 200, "text/plain", PING);
            else if (x.getRequestMethod().equals("POST") && path.equals("/api")) api(x);
            else send(x, 404, "text/plain", "Nie ma takiej strony");
        } catch (RuntimeException e) {
            send(x, 500, "text/plain", String.valueOf(e.getMessage()));
        } finally {
            x.close();
        }
    }

    /** Interfejs z aplikacji na telefon; dane startowe są od razu w stronie, bo czyta je synchronicznie. */
    private String page() throws IOException {
        Map<String, Object> init = snapshot();
        init.put("token", token);
        init.put("version", version);
        init.put("store", store.page());
        init.put("autostart", Autostart.available() ? Autostart.enabled() : null);
        String json = Json.write(init).replace("<", "\\u003c").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        String html = resource("index.html");
        int at = html.indexOf("<script>"), end = html.indexOf("</head>");
        if (at < 0 || end < at) throw new IOException("Nieoczekiwana budowa index.html");
        return html.substring(0, at) + "<script>window.__PC=" + json + ";</script>\n<script src=\"pc.js\"></script>\n"
                + html.substring(at, end) + "<link rel=\"stylesheet\" href=\"pc.css\">\n" + html.substring(end);
    }

    private Map<String, Object> snapshot() {
        return Json.map("rev", store.rev(), "net", Net.info(), "histories", meter.histories());
    }

    private void api(HttpExchange x) throws IOException {
        String t = String.valueOf(x.getRequestHeaders().getFirst("X-Tuya-Pilot"));
        if (!MessageDigest.isEqual(t.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            send(x, 403, "text/plain", "Odśwież stronę");
            return;
        }
        Map<String, Object> req = Json.parseObject(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        @SuppressWarnings("unchecked") List<Object> a = (List<Object>) req.get("args");
        String method = Json.str(req, "method", "");
        Map<String, Object> r;
        try {
            r = call(method, a);
        } catch (RuntimeException e) {
            r = DeviceOps.fail("PROTOCOL", "Błąd: " + e.getMessage());
        }
        Map<String, Object> out = snapshot();
        out.put("result", r);
        send(x, 200, "application/json", Json.write(out));
        if (method.equals("quit")) quit.run();
    }

    private Map<String, Object> call(String method, List<Object> a) {
        switch (method) {
            case "sync":
            case "quit":
                return DeviceOps.ok(null);
            case "save": {
                String key = (String) a.get(0);
                if (!key.matches("[A-Za-z]{1,40}")) return DeviceOps.fail("PROTOCOL", "zła nazwa ustawienia");
                return store.savePage(key, (String) a.get(1), ((Number) a.get(2)).longValue())
                        ? DeviceOps.ok(null) : DeviceOps.fail("CONFLICT", "Ustawienia zmieniono w innej karcie");
            }
            case "status": {
                Map<String, Object> dev = Json.parseObject((String) a.get(0));
                Map<String, Object> r = DeviceOps.status(dev);
                if (Json.bool(r, "ok", false)) meter.feed(dev, Json.obj(Json.obj(r, "data"), "dps"));
                return r;
            }
            case "set":
                return DeviceOps.set(Json.parseObject((String) a.get(0)), Json.parseObject((String) a.get(1)));
            case "detect":
                return DeviceOps.detect(Json.parseObject((String) a.get(0)));
            case "scan": {
                Map<String, Object> n = Net.info();
                return DeviceOps.scan(((Number) a.get(0)).intValue(), Json.str(n, "ip"), Json.str(n, "broadcast"));
            }
            case "cloudImport":
                return DeviceOps.cloudImport((String) a.get(0), (String) a.get(1), (String) a.get(2));
            case "meterRead":
                return DeviceOps.meterRead(meter);
            case "meterBackfill":
                return DeviceOps.meterBackfill(meter);
            case "importHistory":
                return DeviceOps.ok(meter.importHistory(Json.parseObject((String) a.get(0))));
            case "autostart":
                return Autostart.set((Boolean) a.get(0)) ? DeviceOps.ok(Autostart.enabled())
                        : DeviceOps.fail("SYSTEM", "Windows nie pozwolił zmienić autostartu");
            default:
                return DeviceOps.fail("NO_APP", "Nieznane polecenie");
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = PanelServer.class.getResourceAsStream("/web/" + name)) {
            if (in == null) throw new IOException("Brak pliku " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void send(HttpExchange x, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.getResponseHeaders().set("X-Frame-Options", "DENY");
        x.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        x.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        x.getResponseBody().write(b);
    }
}
