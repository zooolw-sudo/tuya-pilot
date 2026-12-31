package pl.zooolw.tuyapilot.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Operacje na urządzeniach wywoływane z interfejsu. Wynik ma postać, której oczekuje strona:
 * {ok:true, data} albo {ok:false, kind, error}. Wspólne dla telefonu i komputera.
 */
public final class DeviceOps {

    private DeviceOps() { }

    /** Jedno połączenie naraz na urządzenie – Tuya źle znosi równoległe. */
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();

    static Object lockFor(String id) { return LOCKS.computeIfAbsent(String.valueOf(id), k -> new Object()); }

    static List<String> knownDps(Map<String, Object> dev) {
        Map<String, Object> m = Json.obj(dev, "mapping");
        List<String> out = new ArrayList<>();
        if (m != null) for (String k : m.keySet()) if (k.matches("\\d+")) out.add(k);
        return out;
    }

    private interface Op {
        Map<String, Object> run(TuyaDevice d) throws TuyaException;
    }

    public static Map<String, Object> status(Map<String, Object> dev) { return with(dev, TuyaDevice::status); }

    public static Map<String, Object> set(Map<String, Object> dev, Map<String, Object> dps) { return with(dev, d -> d.set(dps)); }

    private static Map<String, Object> with(Map<String, Object> dev, Op op) {
        String ip = Json.str(dev, "ip");
        if (ip == null || ip.isEmpty()) {
            return fail("NO_IP", "Brak adresu IP. Połącz się z domowym Wi-Fi i użyj „Szukaj w sieci”, albo wpisz adres ręcznie.");
        }
        String id = Json.str(dev, "id");
        synchronized (lockFor(id)) {
            TuyaDevice d = null;
            try {
                d = new TuyaDevice(id, ip, TuyaDevice.PORT, Json.str(dev, "key"), Json.str(dev, "version", "3.3"))
                        .setDevice22(Json.bool(dev, "device22", false))
                        .setKnownDps(knownDps(dev));
                Map<String, Object> dps = op.run(d);
                return ok(Json.map("dps", dps, "device22", d.isDevice22()));
            } catch (TuyaException e) {
                return error(e);
            } catch (IllegalArgumentException e) {
                return fail("BAD_KEY", e.getMessage());
            } catch (Exception e) {
                return fail("PROTOCOL", "Błąd: " + e);
            } finally {
                if (d != null) d.close();
            }
        }
    }

    /** Rozpoznaje wersję protokołu urządzenia. */
    public static Map<String, Object> detect(Map<String, Object> dev) {
        String id = Json.str(dev, "id");
        synchronized (lockFor(id)) {
            try {
                Object[] r = TuyaDevice.detect(id, Json.str(dev, "ip"), TuyaDevice.PORT, Json.str(dev, "key"), knownDps(dev));
                return ok(Json.map("version", r[0], "dps", r[1], "device22", r[2]));
            } catch (TuyaException e) {
                return error(e);
            } catch (Exception e) {
                return fail("PROTOCOL", String.valueOf(e.getMessage()));
            }
        }
    }

    public static Map<String, Object> scan(int millis, String ip, String broadcast) {
        try {
            List<Object> list = new ArrayList<>();
            for (TuyaDiscovery.Found f : new TuyaDiscovery().scan(Math.max(2000, Math.min(millis, 20000)), ip, broadcast, null).values()) list.add(f.toMap());
            return ok(list);
        } catch (Exception e) {
            return fail("PROTOCOL", String.valueOf(e.getMessage()));
        }
    }

    public static Map<String, Object> cloudImport(String region, String accessId, String secret) {
        try {
            return ok(new TuyaCloud(region, accessId, secret).importAll());
        } catch (TuyaException e) {
            return error(e);
        } catch (IllegalArgumentException e) {
            return fail("CLOUD", e.getMessage());
        } catch (Exception e) {
            return fail("CLOUD", "Błąd: " + e);
        }
    }

    public static Map<String, Object> meterRead(MeterService meter) {
        Map<String, Object> s = meter.refresh();
        String err = Json.str(s, "error");
        return err == null ? ok(s) : fail("METER", err);
    }

    public static Map<String, Object> meterBackfill(MeterService meter) {
        try {
            return ok(meter.backfill());
        } catch (TuyaException e) {
            return error(e);
        } catch (Exception e) {
            return fail("CLOUD", "Błąd: " + e);
        }
    }

    public static Map<String, Object> ok(Object data) { return Json.map("ok", true, "data", data); }

    public static Map<String, Object> fail(String kind, String error) { return Json.map("ok", false, "kind", kind, "error", error); }

    private static Map<String, Object> error(TuyaException e) {
        return Json.map("ok", false, "kind", e.kind.name(), "error", e.userMessage(), "detail", String.valueOf(e.getMessage()));
    }
}
