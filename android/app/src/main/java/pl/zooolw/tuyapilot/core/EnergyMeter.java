package pl.zooolw.tuyapilot.core;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Odczyt licznika energii z punktów danych (DP): moc, napięcie, prąd i stan licznika,
 * niezależnie od modelu (jednofazowy, trójfazowy, gniazdo z pomiarem).
 */
public final class EnergyMeter {

    private EnergyMeter() { }

    /** Wartości, których licznik nie podaje, są równe null. */
    public static final class Reading {
        public Double powerW;
        public Double voltage;
        public Double current;
        /** Stan licznika od początku pracy. */
        public Double totalKwh;
        public boolean isEmpty() { return powerW == null && voltage == null && current == null && totalKwh == null; }
    }

    private static final String[] TOTALS = {"forward_energy_total", "total_forward_energy", "energy_forword_a", "energy_forward_a"};

    /**
     * Na ile urządzenie wygląda na licznik: 0 – wcale, 1 – gniazdo z pomiarem mocy, 2 – licznik bez stanu, 3 – licznik ze stanem kWh.
     * „add_ele” w gniazdach to przyrost od ostatniego zgłoszenia, a nie stan licznika, dlatego się tu nie liczy.
     */
    public static int score(Map<String, Object> dev) {
        for (String c : TOTALS) if (dp(dev, c) != null) return 3;
        if (dp(dev, "phase_a") != null || dp(dev, "total_power") != null || dp(dev, "power_a") != null) return 2;
        return dp(dev, "cur_power") != null ? 1 : 0;
    }

    public static Reading read(Map<String, Object> dev, Map<String, Object> dps) {
        Reading r = new Reading();
        double[][] ph = {phase(dev, dps, "phase_a"), phase(dev, dps, "phase_b"), phase(dev, dps, "phase_c")};
        boolean three = value(dev, dps, "power_c", "W") != null;

        r.powerW = first(value(dev, dps, "total_power", "W"), value(dev, dps, "cur_power", "W"));
        if (r.powerW == null) {
            for (double[] p : ph) if (p != null) r.powerW = (r.powerW == null ? 0 : r.powerW) + p[2];
        }
        if (r.powerW == null) {
            r.powerW = directed(dev, dps, "a");
            if (three) for (String s : new String[]{"b", "c"}) {
                Double v = directed(dev, dps, s);
                if (v != null) r.powerW = (r.powerW == null ? 0 : r.powerW) + v;
            }
        }
        r.voltage = first(value(dev, dps, "cur_voltage", "V"), value(dev, dps, "voltage_a", "V"));
        if (r.voltage == null && ph[0] != null) r.voltage = ph[0][0];
        // prąd jednej fazy przy trzech fazach wprowadzałby w błąd
        if (!three && ph[1] == null && ph[2] == null) {
            r.current = first(value(dev, dps, "cur_current", "A"), value(dev, dps, "current_a", "A"));
            if (r.current == null && ph[0] != null) r.current = ph[0][1];
        }
        for (String c : TOTALS) {
            r.totalKwh = value(dev, dps, c, "kWh");
            if (r.totalKwh == null) continue;
            if (three && c.endsWith("_a")) for (String s : new String[]{"b", "c"}) {
                Double v = value(dev, dps, c.substring(0, c.length() - 1) + s, "kWh");
                if (v != null) r.totalKwh += v;
            }
            break;
        }
        // urządzenie bez opisu z chmury: typowe numery DP gniazda z pomiarem
        if (r.isEmpty() && dps.get("19") instanceof Number && dps.get("20") instanceof Number) {
            r.powerW = number(dps.get("19")) / 10;
            r.voltage = number(dps.get("20")) / 10;
            if (dps.get("18") instanceof Number) r.current = number(dps.get("18")) / 1000;
        }
        return r;
    }

    /** Nazwy punktów liczników KWS w chmurze, gdy projekt pokazuje wszystkie punkty („DP Instruction”). */
    private static final Map<String, String> KWS = Map.of("voltage", "101", "current", "102", "power", "103", "energy", "105");

    /** Stan z chmury (lista code/value) → mapa numer DP → wartość, taka jak przy odczycie lokalnym. */
    public static Map<String, Object> fromCloud(Map<String, Object> dev, List<Object> status) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (status == null) return out;
        boolean kws = "zndb".equals(Json.str(dev, "category")) && "105".equals(dp(dev, "energy_forword_a"));
        for (Object o : status) {
            if (!(o instanceof Map)) continue;
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) o;
            String code = Json.str(m, "code");
            if (code == null) continue;
            String dp = m.get("dp_id") instanceof Number ? String.valueOf(Json.num(m, "dp_id", 0)) : dp(dev, code);
            if (dp == null && kws) dp = KWS.get(code);
            out.put(dp == null ? code : dp, m.get("value"));
        }
        return out;
    }

    /** Numer DP ze stanem licznika albo null. */
    public static String totalDp(Map<String, Object> dev) {
        for (String c : TOTALS) if (dp(dev, c) != null) return dp(dev, c);
        return null;
    }

    // ---------- pomocnicze ----------

    static String dp(Map<String, Object> dev, String code) {
        Map<String, Object> map = Json.obj(dev, "mapping");
        if (map == null) return null;
        for (String k : map.keySet()) if (code.equals(Json.str(Json.obj(map, k), "code"))) return k;
        return null;
    }

    private static Double directed(Map<String, Object> dev, Map<String, Object> dps, String s) {
        Double v = value(dev, dps, "power_" + s, "W");
        String d = dp(dev, "direction_" + s);
        if (v != null && v > 0 && d != null && String.valueOf(dps.get(d)).toUpperCase(Locale.ROOT).startsWith("REVERSE")) return -v;
        return v;
    }

    /** Wartość przeliczona według skali i jednostki z opisu DP na podaną jednostkę. */
    private static Double value(Map<String, Object> dev, Map<String, Object> dps, String code, String want) {
        String dp = dp(dev, code);
        if (dp == null || !(dps.get(dp) instanceof Number)) return null;
        Map<String, Object> values = Json.obj(Json.obj(Json.obj(dev, "mapping"), dp), "values");
        double v = number(dps.get(dp)) / Math.pow(10, values == null ? 0 : Json.num(values, "scale", 0));
        String unit = values == null ? "" : Json.str(values, "unit", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
        switch (want) {
            case "W": return unit.equals("kw") ? v * 1000 : v;
            case "A": return unit.equals("a") ? v : v / 1000;
            case "kWh": return unit.equals("wh") ? v / 1000 : v;
            default: return v;
        }
    }

    /** Faza zakodowana w jednej wartości: {napięcie V, prąd A, moc W}. */
    static double[] phase(Map<String, Object> dev, Map<String, Object> dps, String code) {
        String dp = dp(dev, code);
        Object raw = dp == null ? null : dps.get(dp);
        if (!(raw instanceof String) || ((String) raw).isEmpty()) return null;
        String s = (String) raw;
        if (s.charAt(0) == '{') {
            Map<String, Object> m = Json.tryParseObject(s);
            if (m == null || !(m.get("power") instanceof Number)) return null;
            return new double[]{number(m.get("voltage")), number(m.get("electricCurrent")), number(m.get("power")) * 1000};
        }
        byte[] b;
        try { b = Base64.getDecoder().decode(s); } catch (IllegalArgumentException e) { return null; }
        if (b.length < 8) return null;
        return new double[]{u(b, 0, 2) / 10.0, u(b, 2, 3) / 1000.0, u(b, 5, 3)};
    }

    private static int u(byte[] b, int from, int len) {
        int v = 0;
        for (int i = 0; i < len; i++) v = (v << 8) | (b[from + i] & 0xff);
        return v;
    }

    private static double number(Object o) { return o instanceof Number ? ((Number) o).doubleValue() : 0; }
    private static Double first(Double a, Double b) { return a != null ? a : b; }
}
