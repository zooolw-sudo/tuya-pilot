package pl.zooolw.tuyapilot.core;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

/**
 * Zużycie dziś i w tym miesiącu liczone ze stanu licznika. Stan o północy jest wyznaczany
 * z odczytów sprzed i po północy, więc przerwa w odczytach nie dolicza się w całości do dzisiaj.
 */
public final class EnergyLog {

    private EnergyLog() { }

    /** Przerwa w odczytach, po której zużycie jest oznaczane jako przybliżone. */
    static final long GAP = 3 * 3600_000L;

    /** Dopisuje odczyt do stanu (mapa trzymana w pamięci aplikacji jako JSON). */
    public static void add(Map<String, Object> s, double kwh, long now, ZoneId zone) {
        LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        if (!(s.get("last") instanceof Number)) {
            for (String p : new String[]{"day", "month"}) start(s, p, key(p, today), kwh, now, false);
        } else {
            double last = d(s, "last");
            long lastAt = Json.num(s, "lastAt", now);
            if (kwh < last - 0.0001) {
                // licznik wyzerowany albo wymieniony: zachowaj to, co już policzone
                s.put("dayBase", d(s, "dayBase") + kwh - last);
                s.put("monthBase", d(s, "monthBase") + kwh - last);
                last = kwh;
            }
            for (String p : new String[]{"day", "month"}) {
                if (key(p, today).equals(Json.str(s, p))) continue;
                LocalDate first = p.equals("day") ? today : today.withDayOfMonth(1);
                long edge = first.atStartOfDay(zone).toInstant().toEpochMilli();
                double part = now <= lastAt ? 1 : Math.max(0, Math.min(1, (edge - lastAt) / (double) (now - lastAt)));
                start(s, p, key(p, today), last + (kwh - last) * part, 0, now - lastAt > GAP);
            }
        }
        s.put("last", kwh);
        s.put("lastAt", now);
    }

    public static double today(Map<String, Object> s) { return Math.max(0, d(s, "last") - d(s, "dayBase")); }
    public static double month(Map<String, Object> s) { return Math.max(0, d(s, "last") - d(s, "monthBase")); }

    private static String key(String p, LocalDate d) { return p.equals("day") ? d.toString() : d.toString().substring(0, 7); }

    /** since: chwila pierwszego odczytu, gdy pomiar zaczął się w trakcie dnia lub miesiąca (0 – od początku). */
    private static void start(Map<String, Object> s, String p, String key, double base, long since, boolean approx) {
        s.put(p, key);
        s.put(p + "Base", base);
        s.put(p + "Since", since);
        s.put(p + "Approx", approx);
    }

    private static double d(Map<String, Object> s, String k) { return s.get(k) instanceof Number ? ((Number) s.get(k)).doubleValue() : 0; }
}
