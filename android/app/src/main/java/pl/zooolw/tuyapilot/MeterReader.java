package pl.zooolw.tuyapilot;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import pl.zooolw.tuyapilot.core.EnergyHistory;
import pl.zooolw.tuyapilot.core.EnergyLog;
import pl.zooolw.tuyapilot.core.EnergyMeter;
import pl.zooolw.tuyapilot.core.Json;
import pl.zooolw.tuyapilot.core.TuyaCloud;
import pl.zooolw.tuyapilot.core.TuyaDevice;
import pl.zooolw.tuyapilot.core.TuyaException;

/** Odczyt licznika dla widgetu: najpierw lokalnie (Wi-Fi albo VPN), a gdy się nie da – z chmury Tuya. */
final class MeterReader {

    private MeterReader() { }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("tuya", Context.MODE_PRIVATE); }

    static Map<String, Object> config(Context c) { return parse(prefs(c).getString("k_widget", null)); }

    /** Ostatni odczyt i liczniki zużycia. */
    static Map<String, Object> state(Context c) { return parse(prefs(c).getString("meter_state", null)); }

    private static Map<String, Object> parse(String s) {
        Map<String, Object> m = s == null ? null : Json.tryParseObject(s);
        return m == null ? new LinkedHashMap<>() : m;
    }

    /** Licznik wybrany w ustawieniach albo najlepszy kandydat z listy urządzeń. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> device(Context c) {
        Object list = null;
        try { list = Json.parse(prefs(c).getString("k_devices", "[]")); } catch (Exception ignored) { }
        if (!(list instanceof List)) return null;
        String want = Json.str(config(c), "id", "");
        Map<String, Object> best = null;
        for (Object o : (List<Object>) list) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> d = (Map<String, Object>) o;
            if (!want.isEmpty() && want.equals(Json.str(d, "id"))) return d;
            int s = EnergyMeter.score(d);
            if (s > 0 && (best == null || s > EnergyMeter.score(best))) best = d;
        }
        return best;
    }

    static boolean online(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        return cm != null && cm.getActiveNetwork() != null;
    }

    private static boolean lanPossible(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc != null && (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return true;
        }
        return false;
    }

    /** Odczytuje licznik i zapisuje wynik. Blokuje wątek na czas połączenia. */
    static synchronized Map<String, Object> refresh(Context c) {
        Map<String, Object> dev = device(c);
        if (dev == null) return fail(c, null, "Nie ma licznika na liście urządzeń");
        String err = null;
        if (!Json.str(dev, "ip", "").isEmpty() && !Json.str(dev, "key", "").isEmpty() && lanPossible(c)) {
            try {
                return accept(c, dev, local(dev), "lokalnie");
            } catch (Exception e) {
                err = message(e);
            }
        }
        Map<String, Object> cfg = parse(prefs(c).getString("k_cloud", null));
        String id = Json.str(cfg, "accessId", "");
        String secret = Json.str(cfg, "secret", "");
        if (!id.isEmpty() && !secret.isEmpty()) {
            try {
                TuyaCloud cloud = new TuyaCloud(Json.str(cfg, "region", "eu"), id, secret);
                cloud.useToken(prefs(c).getString("cloud_token", null));
                Map<String, Object> dps = EnergyMeter.fromCloud(dev, cloud.status(Json.str(dev, "id")));
                prefs(c).edit().putString("cloud_token", cloud.token()).apply();
                return accept(c, dev, dps, "z chmury");
            } catch (Exception e) {
                err = message(e);
            }
        } else if (err == null) {
            err = "Poza domem potrzebny jest Tailscale albo dane do chmury Tuya";
        }
        return fail(c, dev, err);
    }

    private static Map<String, Object> local(Map<String, Object> dev) throws TuyaException {
        String id = Json.str(dev, "id");
        String ip = Json.str(dev, "ip");
        String version = Json.str(dev, "version", "auto");
        synchronized (MainActivity.lockFor(id)) {
            if (version.isEmpty() || version.equals("auto")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> dps = (Map<String, Object>) TuyaDevice.detect(id, ip, TuyaDevice.PORT, Json.str(dev, "key"), MainActivity.knownDps(dev))[1];
                return dps;
            }
            TuyaDevice d = new TuyaDevice(id, ip, TuyaDevice.PORT, Json.str(dev, "key"), version)
                    .setTimeouts(4000, 5000)
                    .setDevice22(Json.bool(dev, "device22", false))
                    .setKnownDps(MainActivity.knownDps(dev));
            try {
                return d.status();
            } finally {
                d.close();
            }
        }
    }

    /** Zapisuje udany odczyt (także ten z otwartej aplikacji). */
    static synchronized Map<String, Object> accept(Context c, Map<String, Object> dev, Map<String, Object> dps, String source) throws TuyaException {
        EnergyMeter.Reading r = EnergyMeter.read(dev, dps);
        if (r.isEmpty()) throw new TuyaException(TuyaException.Kind.PROTOCOL, "Licznik nie podał żadnego znanego pomiaru");
        long now = System.currentTimeMillis();
        Map<String, Object> s = forDevice(c, dev);
        s.put("at", now);
        s.put("source", source);
        s.put("error", null);
        s.put("power", r.powerW);
        s.put("voltage", r.voltage);
        s.put("current", r.current);
        if (r.totalKwh != null) {
            Map<String, Object> log = Json.obj(s, "log");
            if (log == null) log = new LinkedHashMap<>();
            Map<String, Object> h = history(c, dev);
            EnergyHistory.seed(h, log);
            EnergyHistory.add(h, r.totalKwh, now, ZoneId.systemDefault());
            saveHistory(c, h);
            EnergyLog.add(log, r.totalKwh, now, ZoneId.systemDefault());
            s.put("log", log);
        }
        save(c, s);
        return s;
    }

    /** Zużycie dzień po dniu; każdy licznik ma osobną historię. */
    static Map<String, Object> history(Context c, Map<String, Object> dev) {
        return parse(prefs(c).getString("meter_history_" + Json.str(dev, "id"), null), dev);
    }

    private static Map<String, Object> parse(String s, Map<String, Object> dev) {
        Map<String, Object> h = parse(s);
        h.put("id", Json.str(dev, "id"));
        h.put("name", Json.str(dev, "name", "Licznik"));
        return h;
    }

    private static void saveHistory(Context c, Map<String, Object> h) {
        prefs(c).edit().putString("meter_history_" + Json.str(h, "id"), Json.write(h)).apply();
    }

    /** Dociąga ostatnie dni z dziennika chmury. Zwraca liczbę uzupełnionych dni. */
    static synchronized int backfill(Context c) throws TuyaException {
        Map<String, Object> dev = device(c);
        String dp = dev == null ? null : EnergyMeter.totalDp(dev);
        if (dp == null) throw new TuyaException(TuyaException.Kind.CLOUD, "Ten licznik nie podaje stanu kWh");
        Map<String, Object> cfg = parse(prefs(c).getString("k_cloud", null));
        if (Json.str(cfg, "accessId", "").isEmpty() || Json.str(cfg, "secret", "").isEmpty())
            throw new TuyaException(TuyaException.Kind.CLOUD, "Najpierw wpisz w ustawieniach dane do chmury Tuya");
        refresh(c);
        String id = Json.str(dev, "id");
        TuyaCloud cloud = new TuyaCloud(Json.str(cfg, "region", "eu"), Json.str(cfg, "accessId"), Json.str(cfg, "secret"));
        cloud.useToken(prefs(c).getString("cloud_token", null));
        // w chmurze ten sam punkt może mieć inną nazwę
        String code = null;
        List<Object> all = null;
        try {
            all = cloud.status(id);
        } catch (TuyaException e) {
            if (String.valueOf(e.getMessage()).contains("Brak połączenia")) throw e;
        }
        if (all != null) for (Object o : all) {
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) o;
            if (dp.equals(String.valueOf(Json.num(m, "dp_id", -1)))) code = Json.str(m, "code");
        }
        // bez dostępu do nazw punktów: liczniki KWS nazywają stan „energy”
        if (code == null) code = dp.equals("105") ? "energy" : Json.str(Json.obj(Json.obj(dev, "mapping"), dp), "code");
        java.util.Set<String> codes = new java.util.LinkedHashSet<>();
        codes.add(code);
        if (dp.equals("105")) codes.add("add_ele"); // w KWS ten punkt powtarza stan licznika
        // stan z przeszłości nie może być większy niż obecny; odsiewa też punkty o innym znaczeniu
        Map<String, Object> h = history(c, dev);
        final double total = h.get("last") instanceof Number ? ((Number) h.get("last")).doubleValue() : 0;
        TreeMap<Long, Double> points = new TreeMap<>();
        for (long m : EnergyHistory.midnights(System.currentTimeMillis(), ZoneId.systemDefault())) {
            Double raw = cloud.valueAt(id, codes, m, v -> {
                Double k = EnergyMeter.read(dev, Json.map(dp, v)).totalKwh;
                return k != null && k <= total + 0.01 && k >= total * 0.5;
            });
            if (raw != null) points.put(m, EnergyMeter.read(dev, Json.map(dp, raw)).totalKwh);
        }
        prefs(c).edit().putString("cloud_token", cloud.token()).apply();
        if (points.isEmpty()) throw new TuyaException(TuyaException.Kind.CLOUD, "Dziennik działa, ale nie ma w nim stanu licznika. "
                + (cloud.seenCodes.isEmpty() ? "Jest pusty." : "Zawiera tylko: " + String.join(", ", cloud.seenCodes)));
        int n = EnergyHistory.backfill(h, points, ZoneId.systemDefault());
        saveHistory(c, h);
        return n;
    }

    private static Map<String, Object> fail(Context c, Map<String, Object> dev, String error) {
        Map<String, Object> s = dev == null ? new LinkedHashMap<>() : forDevice(c, dev);
        s.put("error", error);
        save(c, s);
        return s;
    }

    /** Poprzedni stan, o ile dotyczy tego samego licznika. */
    private static Map<String, Object> forDevice(Context c, Map<String, Object> dev) {
        Map<String, Object> s = state(c);
        if (!Json.str(dev, "id", "").equals(Json.str(s, "id"))) s = new LinkedHashMap<>();
        s.put("id", Json.str(dev, "id"));
        s.put("name", Json.str(dev, "name", "Licznik"));
        return s;
    }

    private static void save(Context c, Map<String, Object> s) { prefs(c).edit().putString("meter_state", Json.write(s)).apply(); }

    private static String message(Exception e) {
        return e instanceof TuyaException ? ((TuyaException) e).userMessage() : String.valueOf(e.getMessage());
    }
}
