package pl.zooolw.tuyapilot.core;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Zużycie dzień po dniu: {days: {data → kWh}, est: {data → true}, last, lastAt}.
 * „calc” oznacza urządzenie bez stanu kWh: zużycie jest liczone z mocy, a „last” to suma tych obliczeń.
 * „est” oznacza dzień niepełny albo przybliżony (przy przerwie w odczytach zużycie jest dzielone proporcjonalnie do czasu).
 */
public final class EnergyHistory {

    private EnergyHistory() { }

    /** Najdłuższa przerwa między odczytami mocy, za którą liczymy zużycie; o dłuższej nic nie wiadomo. */
    static final long HOLD = 6 * 3600_000L;

    /** Odczyt urządzenia, które podaje tylko moc (zwykłe gniazdo z pomiarem): energia to średnia moc razy czas. */
    public static void addPower(Map<String, Object> h, double watts, long now, ZoneId zone) {
        double w = Math.max(0, watts), sum = 0;
        if (Json.bool(h, "calc", false) && h.get("last") instanceof Number) {
            long dt = now - Json.num(h, "lastAt", now);
            if (dt <= 0) return;
            sum = num(h.get("last"));
            if (dt <= HOLD) sum += (num(h.get("w")) + w) / 2 * dt / 3.6e9;
            else sub(h, "est").put(day(now, zone).toString(), true);
        } else {
            h.remove("last");
            h.remove("lastAt");
        }
        h.put("calc", true);
        h.put("w", w);
        add(h, sum, now, zone);
    }

    public static void add(Map<String, Object> h, double kwh, long now, ZoneId zone) {
        Map<String, Object> days = sub(h, "days");
        Map<String, Object> est = sub(h, "est");
        if (!(h.get("last") instanceof Number)) {
            String today = day(now, zone).toString();
            days.putIfAbsent(today, 0.0);
            est.put(today, true);
        } else {
            long from = Json.num(h, "lastAt", now);
            if (now < from) return;
            double used = Math.max(0, kwh - num(h.get("last")));
            LocalDate a = day(from, zone);
            LocalDate b = day(Math.max(from, now - 1), zone); // odczyt równo o północy zamyka poprzedni dzień
            boolean rough = !a.equals(b) && now - from > EnergyLog.GAP;
            for (LocalDate d = a; !d.isAfter(b); d = d.plusDays(1)) {
                long s = Math.max(from, start(d, zone));
                long e = Math.min(now, start(d.plusDays(1), zone));
                double part = now == from ? 1 : (e - s) / (double) (now - from);
                days.put(d.toString(), num(days.get(d.toString())) + used * part);
                if (rough) est.put(d.toString(), true);
            }
        }
        h.put("last", kwh);
        h.put("lastAt", now);
    }

    /** Przejmuje bieżący dzień z licznika widgetu, gdy historia dopiero powstaje. */
    public static void seed(Map<String, Object> h, Map<String, Object> log) {
        if (h.get("last") instanceof Number || log == null || !(log.get("last") instanceof Number)) return;
        String d = Json.str(log, "day");
        sub(h, "days").put(d, EnergyLog.today(log));
        if (Json.num(log, "daySince", 0) > 0 || Json.bool(log, "dayApprox", false)) sub(h, "est").put(d, true);
        h.put("last", log.get("last"));
        h.put("lastAt", log.get("lastAt"));
    }

    /**
     * Uzupełnia historię stanami licznika z dziennika chmury (chwila → kWh).
     * Zwraca liczbę dodanych lub poprawionych dni.
     */
    public static int backfill(Map<String, Object> h, TreeMap<Long, Double> points, ZoneId zone) {
        if (points.isEmpty()) return 0;
        TreeMap<Long, Double> all = new TreeMap<>(points);
        if (h.get("last") instanceof Number) all.put(Json.num(h, "lastAt", 0), num(h.get("last")));
        Map<String, Object> t = new LinkedHashMap<>();
        for (Map.Entry<Long, Double> e : all.entrySet()) add(t, e.getValue(), e.getKey(), zone);
        LocalDate first = day(all.firstKey(), zone);
        // dzień pierwszego odczytu jest pełny tylko wtedy, gdy odczyt był tuż po północy
        if (all.firstKey() - start(first, zone) > 3600_000L) sub(t, "days").remove(first.toString());
        else sub(t, "est").remove(first.toString());
        return take(h, t);
    }

    /** Łączy z historią tego samego licznika prowadzoną gdzie indziej (np. w telefonie). */
    public static int merge(Map<String, Object> h, Map<String, Object> other, ZoneId zone) {
        Map<String, Object> t = Json.parseObject(Json.write(other)); // kopia: niżej dopisujemy do niej odczyt
        if (Json.obj(t, "days") == null) return 0;
        sub(t, "days").entrySet().removeIf(e -> !e.getKey().matches("\\d{4}-\\d\\d-\\d\\d") || !(e.getValue() instanceof Number) || num(e.getValue()) < 0);
        // suma policzona z mocy nie jest stanem licznika, więc nie da się jej porównać z drugim programem
        if (Json.bool(h, "calc", false) || Json.bool(t, "calc", false)) return take(h, t);
        boolean mine = h.get("last") instanceof Number, theirs = t.get("last") instanceof Number;
        long a = Json.num(h, "lastAt", 0), b = Json.num(t, "lastAt", 0);
        // starsza historia dostaje najnowszy stan licznika, więc zużycie z przerwy między nimi nie przepada
        if (mine && theirs && a > b) add(t, num(h.get("last")), a, zone);
        else if (mine && theirs && b > a) add(h, num(t.get("last")), b, zone);
        else if (!mine && theirs) { h.put("last", t.get("last")); h.put("lastAt", b); }
        return take(h, t);
    }

    /** Przejmuje z „t” dni, których brakuje albo które są tam dokładniejsze. */
    private static int take(Map<String, Object> h, Map<String, Object> t) {
        Map<String, Object> days = sub(h, "days");
        Map<String, Object> est = sub(h, "est");
        int n = 0;
        for (Map.Entry<String, Object> e : sub(t, "days").entrySet()) {
            boolean had = days.containsKey(e.getKey());
            boolean rough = sub(t, "est").containsKey(e.getKey());
            if (had && !est.containsKey(e.getKey())) continue;
            if (had && num(e.getValue()) < num(days.get(e.getKey())) - 0.001) continue;
            days.put(e.getKey(), e.getValue());
            if (rough) est.put(e.getKey(), true); else est.remove(e.getKey());
            n++;
        }
        h.put("days", new LinkedHashMap<>(new TreeMap<>(days)));
        return n;
    }

    /** Północe z ostatnich dni, przy których warto odczytać stan z dziennika (dziennik sięga 7 dni). */
    public static List<Long> midnights(long now, ZoneId zone) {
        List<Long> out = new ArrayList<>();
        for (int i = 6; i >= 0; i--) out.add(start(day(now, zone).minusDays(i), zone));
        return out;
    }

    private static LocalDate day(long t, ZoneId z) { return Instant.ofEpochMilli(t).atZone(z).toLocalDate(); }
    private static long start(LocalDate d, ZoneId z) { return d.atStartOfDay(z).toInstant().toEpochMilli(); }
    private static double num(Object o) { return o instanceof Number ? ((Number) o).doubleValue() : 0; }

    private static Map<String, Object> sub(Map<String, Object> h, String k) {
        Map<String, Object> m = Json.obj(h, k);
        if (m == null) { m = new LinkedHashMap<>(); h.put(k, m); }
        return m;
    }
}
