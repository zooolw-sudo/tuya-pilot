package pl.zooolw.tuyapilot.core;

import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Odczyt licznika energii i zapis zużycia, wspólny dla telefonu i komputera:
 * najpierw lokalnie (sieć domowa albo VPN), a gdy się nie da – z chmury Tuya.
 */
public final class MeterService {

    /** Pamięć programu i stan sieci; każda platforma ma własne. */
    public interface Store {
        /** Zapisana wartość albo null. */
        String get(String key);
        void put(String key, String value);
        /** Czy jest sieć, przez którą urządzenia mogą być osiągalne. */
        boolean lanPossible();
    }

    private final Store store;

    public MeterService(Store store) { this.store = store; }

    /** Wybrany licznik i cena 1 kWh. */
    public Map<String, Object> config() { return parse(store.get("k_widget")); }

    /** Ostatni odczyt i liczniki zużycia. */
    public Map<String, Object> state() { return parse(store.get("meter_state")); }

    private static Map<String, Object> parse(String s) {
        Map<String, Object> m = s == null ? null : Json.tryParseObject(s);
        return m == null ? new LinkedHashMap<>() : m;
    }

    /** Licznik wybrany w ustawieniach albo najlepszy kandydat z listy urządzeń. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> device() {
        Object list = null;
        try { list = Json.parse(String.valueOf(store.get("k_devices"))); } catch (Exception ignored) { }
        if (!(list instanceof List)) return null;
        String want = Json.str(config(), "id", "");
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

    /** Odczytuje licznik i zapisuje wynik. Blokuje wątek na czas połączenia. */
    public synchronized Map<String, Object> refresh() {
        Map<String, Object> dev = device();
        if (dev == null) return fail(null, "Nie ma licznika na liście urządzeń");
        String err = null;
        if (!Json.str(dev, "ip", "").isEmpty() && !Json.str(dev, "key", "").isEmpty() && store.lanPossible()) {
            try {
                return accept(dev, local(dev), "lokalnie");
            } catch (Exception e) {
                err = message(e);
            }
        }
        Map<String, Object> cfg = parse(store.get("k_cloud"));
        String id = Json.str(cfg, "accessId", "");
        String secret = Json.str(cfg, "secret", "");
        if (!id.isEmpty() && !secret.isEmpty()) {
            try {
                TuyaCloud cloud = new TuyaCloud(Json.str(cfg, "region", "eu"), id, secret);
                cloud.useToken(store.get("cloud_token"));
                Map<String, Object> dps = EnergyMeter.fromCloud(dev, cloud.status(Json.str(dev, "id")));
                store.put("cloud_token", cloud.token());
                return accept(dev, dps, "z chmury");
            } catch (Exception e) {
                err = message(e);
            }
        } else if (err == null) {
            err = "Poza domem potrzebny jest Tailscale albo dane do chmury Tuya";
        }
        return fail(dev, err);
    }

    private static Map<String, Object> local(Map<String, Object> dev) throws TuyaException {
        String id = Json.str(dev, "id");
        String ip = Json.str(dev, "ip");
        String version = Json.str(dev, "version", "auto");
        synchronized (DeviceOps.lockFor(id)) {
            if (version.isEmpty() || version.equals("auto")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> dps = (Map<String, Object>) TuyaDevice.detect(id, ip, TuyaDevice.PORT, Json.str(dev, "key"), DeviceOps.knownDps(dev))[1];
                return dps;
            }
            TuyaDevice d = new TuyaDevice(id, ip, TuyaDevice.PORT, Json.str(dev, "key"), version)
                    .setTimeouts(4000, 5000)
                    .setDevice22(Json.bool(dev, "device22", false))
                    .setKnownDps(DeviceOps.knownDps(dev));
            try {
                return d.status();
            } finally {
                d.close();
            }
        }
    }

    /** Zapisuje udany odczyt (także ten z otwartej aplikacji). */
    private synchronized Map<String, Object> accept(Map<String, Object> dev, Map<String, Object> dps, String source) throws TuyaException {
        EnergyMeter.Reading r = EnergyMeter.read(dev, dps);
        if (r.isEmpty()) throw new TuyaException(TuyaException.Kind.PROTOCOL, "Licznik nie podał żadnego znanego pomiaru");
        long now = System.currentTimeMillis();
        Map<String, Object> s = forDevice(dev);
        s.put("at", now);
        s.put("source", source);
        s.put("error", null);
        s.put("power", r.powerW);
        s.put("voltage", r.voltage);
        s.put("current", r.current);
        if (r.totalKwh != null) {
            Map<String, Object> log = Json.obj(s, "log");
            if (log == null) log = new LinkedHashMap<>();
            Map<String, Object> h = history(dev);
            EnergyHistory.seed(h, log);
            EnergyHistory.add(h, r.totalKwh, now, ZoneId.systemDefault());
            saveHistory(h);
            EnergyLog.add(log, r.totalKwh, now, ZoneId.systemDefault());
            s.put("log", log);
        }
        save(s);
        return s;
    }

    /** Zużycie dzień po dniu; każdy licznik ma osobną historię. */
    public Map<String, Object> history(Map<String, Object> dev) {
        return parse(store.get("meter_history_" + Json.str(dev, "id")), dev);
    }

    private static Map<String, Object> parse(String s, Map<String, Object> dev) {
        Map<String, Object> h = parse(s);
        h.put("id", Json.str(dev, "id"));
        h.put("name", Json.str(dev, "name", "Licznik"));
        return h;
    }

    private void saveHistory(Map<String, Object> h) {
        store.put("meter_history_" + Json.str(h, "id"), Json.write(h));
    }

    /** Zapisane dni wybranego licznika albo null, gdy nie ma licznika. */
    public Map<String, Object> history() {
        Map<String, Object> dev = device();
        return dev == null ? null : history(dev);
    }

    /** Odczyt zrobiony przez interfejs trafia też do historii, jeśli to wybrany licznik. */
    public boolean feed(Map<String, Object> dev, Map<String, Object> dps) {
        try {
            Map<String, Object> meter = device();
            if (meter == null || dps == null || !Json.str(meter, "id", "").equals(Json.str(dev, "id"))) return false;
            accept(meter, dps, "lokalnie");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Dołącza historię z kopii innego programu Tuya Pilot. Zwraca liczbę dodanych lub poprawionych dni. */
    public synchronized int importHistory(Map<String, Object> other) {
        String id = Json.str(other, "id", "");
        if (id.isEmpty()) return 0;
        Map<String, Object> h = parse(store.get("meter_history_" + id), other);
        int n = EnergyHistory.merge(h, other, ZoneId.systemDefault());
        saveHistory(h);
        return n;
    }

    /** Dociąga ostatnie dni z dziennika chmury. Zwraca liczbę uzupełnionych dni. */
    public synchronized int backfill() throws TuyaException {
        Map<String, Object> dev = device();
        String dp = dev == null ? null : EnergyMeter.totalDp(dev);
        if (dp == null) throw new TuyaException(TuyaException.Kind.CLOUD, "Ten licznik nie podaje stanu kWh");
        Map<String, Object> cfg = parse(store.get("k_cloud"));
        if (Json.str(cfg, "accessId", "").isEmpty() || Json.str(cfg, "secret", "").isEmpty())
            throw new TuyaException(TuyaException.Kind.CLOUD, "Najpierw wpisz w ustawieniach dane do chmury Tuya");
        refresh();
        String id = Json.str(dev, "id");
        TuyaCloud cloud = new TuyaCloud(Json.str(cfg, "region", "eu"), Json.str(cfg, "accessId"), Json.str(cfg, "secret"));
        cloud.useToken(store.get("cloud_token"));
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
        Map<String, Object> h = history(dev);
        final double total = h.get("last") instanceof Number ? ((Number) h.get("last")).doubleValue() : 0;
        TreeMap<Long, Double> points = new TreeMap<>();
        for (long m : EnergyHistory.midnights(System.currentTimeMillis(), ZoneId.systemDefault())) {
            Double raw = cloud.valueAt(id, codes, m, v -> {
                Double k = EnergyMeter.read(dev, Json.map(dp, v)).totalKwh;
                return k != null && k <= total + 0.01 && k >= total * 0.5;
            });
            if (raw != null) points.put(m, EnergyMeter.read(dev, Json.map(dp, raw)).totalKwh);
        }
        store.put("cloud_token", cloud.token());
        if (points.isEmpty()) throw new TuyaException(TuyaException.Kind.CLOUD, "Dziennik działa, ale nie ma w nim stanu licznika. "
                + (cloud.seenCodes.isEmpty() ? "Jest pusty." : "Zawiera tylko: " + String.join(", ", cloud.seenCodes)));
        int n = EnergyHistory.backfill(h, points, ZoneId.systemDefault());
        saveHistory(h);
        return n;
    }

    private Map<String, Object> fail(Map<String, Object> dev, String error) {
        Map<String, Object> s = dev == null ? new LinkedHashMap<>() : forDevice(dev);
        s.put("error", error);
        save(s);
        return s;
    }

    /** Poprzedni stan, o ile dotyczy tego samego licznika. */
    private Map<String, Object> forDevice(Map<String, Object> dev) {
        Map<String, Object> s = state();
        if (!Json.str(dev, "id", "").equals(Json.str(s, "id"))) s = new LinkedHashMap<>();
        s.put("id", Json.str(dev, "id"));
        s.put("name", Json.str(dev, "name", "Licznik"));
        return s;
    }

    private void save(Map<String, Object> s) { store.put("meter_state", Json.write(s)); }

    private static String message(Exception e) {
        return e instanceof TuyaException ? ((TuyaException) e).userMessage() : String.valueOf(e.getMessage());
    }
}
