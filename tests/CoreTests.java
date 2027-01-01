import pl.zooolw.tuyapilot.core.EnergyHistory;
import pl.zooolw.tuyapilot.core.EnergyLog;
import pl.zooolw.tuyapilot.core.EnergyMeter;
import pl.zooolw.tuyapilot.core.Json;
import pl.zooolw.tuyapilot.core.TuyaCloud;
import pl.zooolw.tuyapilot.core.TuyaCrypto;
import pl.zooolw.tuyapilot.core.TuyaDevice;
import pl.zooolw.tuyapilot.core.TuyaDiscovery;
import pl.zooolw.tuyapilot.core.TuyaException;
import pl.zooolw.tuyapilot.core.TuyaProtocol;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Testy rdzenia bez Androida: zgodność pakietów z tinytuya, rozmowa z udawanym urządzeniem
 * w każdej wersji protokołu, wykrywanie wersji, rozgłoszenia UDP i import z (udawanej) chmury.
 *
 * Uruchomienie: java -cp <klasy> CoreTests <katalog tests>
 */
public class CoreTests {

    static String testsDir;
    static String python = System.getenv().getOrDefault("PYTHON", "python3");
    static int passed = 0;
    static final List<String> failures = new ArrayList<>();
    static final List<Process> procs = new ArrayList<>();

    static final String DEV = "bf1234567890abcdefgh";
    static final String KEY = "0123456789abcdef";

    public static void main(String[] args) throws Exception {
        testsDir = args.length > 0 ? args[0] : "tests";
        try {
            run("JSON: zapis i odczyt", CoreTests::json);
            run("odczyt licznika energii", CoreTests::meterReading);
            run("zużycie dziś i w miesiącu", CoreTests::energyLog);
            run("historia dni", CoreTests::energyHistory);
            run("łączenie historii z telefonu", CoreTests::mergeHistory);
            run("zużycie liczone z mocy", CoreTests::powerHistory);
            run("historia kilku urządzeń", CoreTests::manyMeters);
            run("stan licznika z chmury", CoreTests::cloudStatus);
            run("Klucz UDP", CoreTests::udpKey);
            run("Pakiety zgodne z tinytuya (3.1–3.5)", CoreTests::vectors);
            for (String v : new String[]{"3.1", "3.3", "3.4", "3.5"}) {
                run("Urządzenie " + v + ": stan i sterowanie", () -> deviceRoundTrip(v, false));
            }
            run("Urządzenie 3.3 device22", () -> deviceRoundTrip("3.3", true));
            run("Zły klucz 3.3", () -> wrongKey("3.3"));
            run("Zły klucz 3.4", () -> wrongKey("3.4"));
            run("Zły klucz 3.5", () -> wrongKey("3.5"));
            run("Zła wersja (urządzenie 3.5, ustawione 3.3)", CoreTests::wrongVersion);
            for (String v : new String[]{"3.1", "3.3", "3.4", "3.5"}) {
                run("Rozpoznanie wersji " + v, () -> detect(v));
            }
            run("Brak urządzenia pod adresem", CoreTests::unreachable);
            for (String v : new String[]{"3.1", "3.3", "3.5"}) {
                run("Rozgłoszenie UDP " + v, () -> discovery(v));
            }
            run("Import z chmury (podpis jak w tinytuya)", CoreTests::cloud);
            run("Chmura: zły sekret", CoreTests::cloudBadSecret);
        } finally {
            for (Process p : procs) p.destroyForcibly();
        }
        System.out.println();
        System.out.println("Zaliczone: " + passed + ", niezaliczone: " + failures.size());
        for (String f : failures) System.out.println("  ✗ " + f);
        System.exit(failures.isEmpty() ? 0 : 1);
    }

    interface Body { void run() throws Exception; }

    static void run(String name, Body b) {
        long t0 = System.currentTimeMillis();
        try {
            b.run();
            passed++;
            System.out.println("✓ " + name + " (" + (System.currentTimeMillis() - t0) + " ms)");
        } catch (Throwable e) {
            failures.add(name + ": " + e);
            System.out.println("✗ " + name + ": " + e);
            e.printStackTrace(System.out);
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void eq(Object want, Object got, String what) {
        if (want == null ? got != null : !want.equals(got)) throw new AssertionError(what + ": oczekiwano " + want + ", jest " + got);
    }

    // ---------- testy ----------

    static void json() {
        String s = "{\"a\":1,\"b\":[true,false,null,\"x\\\"y\\u0105\"],\"c\":{\"d\":-2.5,\"e\":\"\"}}";
        Map<String, Object> m = Json.parseObject(s);
        eq(1L, m.get("a"), "liczba całkowita");
        eq(-2.5, Json.obj(m, "c").get("d"), "ułamek");
        eq("x\"yą", ((List<?>) m.get("b")).get(3), "tekst z ucieczkami");
        eq(s.replace("\\u0105", "ą"), Json.write(m), "zapis bez spacji");
        eq("{\"1\":true,\"22\":500}", Json.write(Json.map("1", true, "22", 500L)), "DP");
    }

    static void udpKey() {
        eq("6c1ec8e2bb9bb59ab50b0daf649b410a", TuyaCrypto.hex(TuyaCrypto.UDP_KEY), "MD5 klucza UDP");
    }

    @SuppressWarnings("unchecked")
    /** Historia z telefonu dołączona do komputera: pełne dni zostają, a zużycie między nimi nie ginie. */
    static void mergeHistory() {
        java.time.ZoneId z = java.time.ZoneId.of("Europe/Warsaw");
        long day = java.time.LocalDate.of(2026, 12, 30).atStartOfDay(z).toInstant().toEpochMilli(), h = 3600_000L;
        Map<String, Object> phone = new java.util.LinkedHashMap<>(), pc = new java.util.LinkedHashMap<>();
        for (int i = 0; i <= 30; i++) pl.zooolw.tuyapilot.core.EnergyHistory.add(phone, 100 + i, day + i * h, z); // do 31.12, 6:00
        pl.zooolw.tuyapilot.core.EnergyHistory.add(pc, 134, day + 34 * h, z);
        pl.zooolw.tuyapilot.core.EnergyHistory.add(pc, 135, day + 35 * h, z);
        check(pl.zooolw.tuyapilot.core.EnergyHistory.merge(pc, phone, z) == 2, "dwa dni");
        Map<String, Object> d = Json.obj(pc, "days");
        check(Math.abs(((Number) d.get("2026-12-30")).doubleValue() - 24) < 0.01, "pełny dzień z telefonu: " + d);
        check(Math.abs(((Number) d.get("2026-12-31")).doubleValue() - 11) < 0.01, "dziś od północy razem z przerwą: " + d);
        check(((Number) pc.get("last")).doubleValue() == 135, "ostatni stan");
        check(pl.zooolw.tuyapilot.core.EnergyHistory.merge(pc, phone, z) <= 1
                && Math.abs(((Number) d.get("2026-12-30")).doubleValue() - 24) < 0.01, "ponowne wczytanie nic nie psuje");
    }

    static void vectors() throws Exception {
        String out = runPython("vectors.py");
        List<Object> list = (List<Object>) Json.parse(out.trim());
        check(list.size() >= 9, "za mało wektorów");
        for (Object o : list) {
            Map<String, Object> v = (Map<String, Object>) o;
            String ver = (String) v.get("version");
            int cmd = (int) Json.num(v, "cmd", 0);
            long seq = Json.num(v, "seq", 0);
            byte[] key = TuyaCrypto.unhex((String) v.get("key"));
            byte[] payload = TuyaCrypto.unhex((String) v.get("payload"));
            byte[] got;
            if (ver.equals("3.5")) {
                byte[] plain = TuyaProtocol.noVersionHeader(cmd) ? payload
                        : TuyaCrypto.concat(TuyaProtocol.versionHeader(ver), payload);
                got = TuyaProtocol.pack6699(seq, cmd, plain, key, null, TuyaCrypto.unhex((String) v.get("iv")));
            } else {
                got = TuyaProtocol.buildPacket(seq, cmd, payload, ver, key);
            }
            eq(v.get("expected"), TuyaCrypto.hex(got), "pakiet " + ver + " cmd=0x" + Integer.toHexString(cmd));
        }
    }

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    static int startFake(String version, String key, boolean device22, int bcastPort) throws Exception {
        int port = freePort();
        List<String> cmd = new ArrayList<>(Arrays.asList(python, "-I", new File(testsDir, "fake_device.py").getPath(),
                "--version", version, "--port", String.valueOf(port), "--key", key, "--id", DEV));
        if (device22) cmd.add("--device22");
        if (bcastPort > 0) { cmd.add("--bcast-port"); cmd.add(String.valueOf(bcastPort)); }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectError(new File(System.getProperty("java.io.tmpdir"), "fake-" + version + "-" + port + ".log"));
        Process p = pb.start();
        procs.add(p);
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        String line = r.readLine();
        check("READY".equals(line), "udawane urządzenie nie wystartowało: " + line);
        return port;
    }

    static void deviceRoundTrip(String version, boolean device22) throws Exception {
        int port = startFake(version, KEY, device22, 0);
        TuyaDevice d = new TuyaDevice(DEV, "127.0.0.1", port, KEY, version);
        if (device22) d.setKnownDps(Arrays.asList("1", "9", "18", "19", "20"));
        try {
            Map<String, Object> st = d.status();
            eq(true, st.get("1"), "stan DP1");
            eq(2315L, st.get("20"), "stan DP20");
            if (device22) check(d.isDevice22(), "powinien przełączyć się na device22");
        } finally {
            d.close();
        }
        // osobne połączenie, jak w aplikacji
        TuyaDevice d2 = new TuyaDevice(DEV, "127.0.0.1", port, KEY, version).setDevice22(device22);
        try {
            Map<String, Object> st = d2.set(Json.map("1", false, "9", 60L));
            eq(false, st.get("1"), "DP1 po wyłączeniu");
            eq(60L, st.get("9"), "DP9 po ustawieniu");
        } finally {
            d2.close();
        }
        TuyaDevice d3 = new TuyaDevice(DEV, "127.0.0.1", port, KEY, version).setDevice22(device22);
        try {
            eq(false, d3.status().get("1"), "stan zapamiętany przez urządzenie");
        } finally {
            d3.close();
        }
    }

    static void wrongKey(String version) throws Exception {
        int port = startFake(version, KEY, false, 0);
        TuyaDevice d = new TuyaDevice(DEV, "127.0.0.1", port, "fedcba9876543210", version).setTimeouts(2000, 2000);
        try {
            d.status();
            throw new AssertionError("powinien być błąd klucza");
        } catch (TuyaException e) {
            check(e.kind == TuyaException.Kind.BAD_KEY || e.kind == TuyaException.Kind.KEY_OR_VERSION,
                    "rodzaj błędu " + e.kind + " (" + e.getMessage() + ")");
        } finally {
            d.close();
        }
        // przy rozpoznawaniu wersji zły klucz musi wyjść jako zły klucz
        try {
            TuyaDevice.detect(DEV, "127.0.0.1", port, "fedcba9876543210", null);
            throw new AssertionError("rozpoznanie powinno się nie udać");
        } catch (TuyaException e) {
            eq(TuyaException.Kind.BAD_KEY, e.kind, "rodzaj błędu przy rozpoznaniu");
        }
    }

    static void wrongVersion() throws Exception {
        int port = startFake("3.5", KEY, false, 0);
        TuyaDevice d = new TuyaDevice(DEV, "127.0.0.1", port, KEY, "3.3").setTimeouts(2000, 2000);
        try {
            d.status();
            throw new AssertionError("powinien być błąd");
        } catch (TuyaException e) {
            check(e.kind == TuyaException.Kind.BAD_VERSION || e.kind == TuyaException.Kind.KEY_OR_VERSION
                    || e.kind == TuyaException.Kind.TIMEOUT, "rodzaj błędu: " + e.kind);
        } finally {
            d.close();
        }
    }

    static void detect(String version) throws Exception {
        int port = startFake(version, KEY, false, 0);
        Object[] r = TuyaDevice.detect(DEV, "127.0.0.1", port, KEY, null);
        eq(version, r[0], "rozpoznana wersja");
        @SuppressWarnings("unchecked") Map<String, Object> st = (Map<String, Object>) r[1];
        eq(true, st.get("1"), "stan po rozpoznaniu");
    }

    static void unreachable() throws Exception {
        int port = freePort(); // nikt nie słucha
        TuyaDevice d = new TuyaDevice(DEV, "127.0.0.1", port, KEY, "3.3").setTimeouts(1000, 1000);
        try {
            d.status();
            throw new AssertionError("powinien być błąd połączenia");
        } catch (TuyaException e) {
            eq(TuyaException.Kind.UNREACHABLE, e.kind, "rodzaj błędu");
        }
    }

    static void discovery(String version) throws Exception {
        int bport = freePort();
        startFake(version, KEY, false, bport);
        TuyaDiscovery disc = new TuyaDiscovery();
        disc.ports = new int[]{bport};
        Map<String, TuyaDiscovery.Found> found = disc.scan(2500, null, null, null);
        TuyaDiscovery.Found f = found.get(DEV);
        check(f != null, "nie znaleziono urządzenia, znaleziono: " + found.keySet());
        eq("192.168.1.77", f.ip, "IP z rozgłoszenia");
        eq(version, f.version, "wersja z rozgłoszenia");
        // nasze własne zapytanie 3.5 nie może być wzięte za urządzenie
        check(TuyaDiscovery.decode(TuyaDiscovery.solicitation("192.168.1.10"), "192.168.1.10") == null, "zapytanie aplikacji uznane za urządzenie");
    }

    @SuppressWarnings("unchecked")
    static void cloud() throws Exception {
        int port = freePort();
        startCloud(port, "acc1d", "s3cr3t");
        TuyaCloud c = TuyaCloud.withBaseUrl("http://127.0.0.1:" + port, "acc1d", "s3cr3t");
        List<Map<String, Object>> devs = c.importAll();
        eq(3, devs.size(), "liczba urządzeń");
        Map<String, Object> sock = find(devs, "bf00000000000000sock");
        eq("sock&key=0000003", sock.get("key"), "klucz uzupełniony z listy konta");
        eq("cz", sock.get("category"), "kategoria");
        eq("SP-10", sock.get("model"), "model z drugiej listy");
        Map<String, Object> map = Json.obj(sock, "mapping");
        eq("cur_power", Json.str(Json.obj(map, "19"), "code"), "DP19");
        eq(false, Json.obj(map, "19").get("writable"), "DP19 tylko do odczytu");
        eq(true, Json.obj(map, "1").get("writable"), "DP1 do sterowania");
        eq("W", Json.str(Json.obj(Json.obj(map, "19"), "values"), "unit"), "jednostka");
        eq(Arrays.asList("1", "9", "19", "20"), new ArrayList<>(map.keySet()), "kolejność DP");
        Map<String, Object> light = find(devs, "bf0000000000000light");
        Map<String, Object> wm = Json.obj(Json.obj(light, "mapping"), "21");
        eq(Arrays.asList("white", "colour", "scene", "music"), Json.obj(wm, "values").get("range"), "zakres enum");
        Map<String, Object> garage = find(devs, "bf000000000000garage");
        eq("doorcontact_state", Json.str(Json.obj(Json.obj(garage, "mapping"), "3"), "code"), "czujnik bramy");
        eq("Brama garażowa", garage.get("name"), "polskie znaki w nazwie");
    }

    static Map<String, Object> meter(Object... codeUnitScale) {
        Map<String, Object> m = Json.map();
        for (int i = 0; i < codeUnitScale.length; i += 3) {
            m.put(String.valueOf(101 + i / 3), Json.map("code", codeUnitScale[i], "values",
                    Json.map("unit", codeUnitScale[i + 1], "scale", ((Number) codeUnitScale[i + 2]).longValue())));
        }
        return Json.map("id", DEV, "mapping", m);
    }

    static void near(double want, Double got, String what) {
        if (got == null || Math.abs(want - got) > 1e-6) throw new AssertionError(what + ": oczekiwano " + want + ", jest " + got);
    }

    static void meterReading() {
        Map<String, Object> one = meter("voltage_a", "V", 1, "current_a", "mA", 0, "power_a", "W", 0, "energy_forword_a", "kW·h", 2, "direction_a", "", 0);
        eq(3, EnergyMeter.score(one), "licznik ze stanem");
        EnergyMeter.Reading r = EnergyMeter.read(one, Json.map("101", 2415L, "102", 521L, "103", 240L, "104", 993654L, "105", "FORWARD"));
        near(241.5, r.voltage, "napięcie"); near(0.521, r.current, "prąd"); near(240, r.powerW, "moc"); near(9936.54, r.totalKwh, "stan");
        near(-240, EnergyMeter.read(one, Json.map("103", 240L, "105", "REVERSE")).powerW, "oddawanie");

        // KWS-302WF: prawdziwy odczyt z licznika, opis jak w index.html
        Map<String, Object> kws = meter("voltage_a", "V", 1, "current_a", "A", 3, "power_a", "W", 1, "-", "", 0, "energy_forword_a", "kWh", 3);
        r = EnergyMeter.read(kws, Json.map("16", true, "101", 2435L, "102", 522L, "103", 246L, "104", 59999L, "105", 1501852L, "106", 19L));
        near(243.5, r.voltage, "KWS napięcie"); near(0.522, r.current, "KWS prąd"); near(24.6, r.powerW, "KWS moc"); near(1501.852, r.totalKwh, "KWS stan");

        near(1530, EnergyMeter.read(meter("total_power", "kW", 3), Json.map("101", 1530L)).powerW, "kW na W");

        // 230,0 V; 5,000 A; 1150 W w każdej z trzech faz
        String raw = java.util.Base64.getEncoder().encodeToString(TuyaCrypto.unhex("08fc00138800047e"));
        Map<String, Object> din = meter("total_forward_energy", "kW·h", 2, "phase_a", "", 0, "phase_b", "", 0, "phase_c", "", 0);
        r = EnergyMeter.read(din, Json.map("101", 12345L, "102", raw, "103", raw, "104", raw));
        near(3450, r.powerW, "suma faz"); near(230, r.voltage, "napięcie fazy"); eq(null, r.current, "bez prądu jednej fazy"); near(123.45, r.totalKwh, "stan DIN");
        near(1150, EnergyMeter.read(din, Json.map("102", raw)).powerW, "jedna faza");
        near(5, EnergyMeter.read(din, Json.map("102", raw)).current, "prąd jednej fazy");

        Map<String, Object> plug = meter("cur_power", "W", 1, "add_ele", "kW·h", 3);
        eq(1, EnergyMeter.score(plug), "gniazdo");
        eq(null, EnergyMeter.read(plug, Json.map("101", 5320L, "102", 12L)).totalKwh, "add_ele to nie stan licznika");
        eq(0, EnergyMeter.score(meter("switch_1", "", 0)), "zwykły włącznik");
        check(EnergyMeter.read(one, Json.map("1", true)).isEmpty(), "brak pomiarów");
    }

    static long at(String t) { return java.time.LocalDateTime.parse(t).atZone(java.time.ZoneId.of("Europe/Warsaw")).toInstant().toEpochMilli(); }

    static void energyLog() {
        java.time.ZoneId z = java.time.ZoneId.of("Europe/Warsaw");
        Map<String, Object> s = Json.map();
        EnergyLog.add(s, 100, at("2026-12-30T20:00"), z);
        check(Json.num(s, "daySince", 0) > 0, "pierwszy dzień niepełny");
        EnergyLog.add(s, 102, at("2026-12-30T23:50"), z);
        near(2, EnergyLog.today(s), "pierwszy dzień");
        s = Json.parseObject(Json.write(s)); // tak jak po zapisie w telefonie
        EnergyLog.add(s, 102.4, at("2026-12-31T00:10"), z);
        near(0.2, EnergyLog.today(s), "podział o północy");
        near(2.4, EnergyLog.month(s), "miesiąc");
        eq(false, s.get("dayApprox"), "dokładnie");
        eq(0L, Json.num(s, "daySince", -1), "pełny dzień");
        // przerwa 24 h przez Nowy Rok: połowa zużycia na każdy dzień
        EnergyLog.add(s, 103, at("2026-12-31T12:00"), z);
        EnergyLog.add(s, 113, at("2027-01-01T12:00"), z);
        near(5, EnergyLog.today(s), "po przerwie");
        near(5, EnergyLog.month(s), "nowy miesiąc");
        eq(true, s.get("dayApprox"), "przybliżone po przerwie");
        // wyzerowany licznik nie kasuje tego, co już policzone
        EnergyLog.add(s, 1, at("2027-01-01T13:00"), z);
        near(5, EnergyLog.today(s), "po wyzerowaniu");
        EnergyLog.add(s, 2.5, at("2027-01-01T14:00"), z);
        near(6.5, EnergyLog.today(s), "dalej liczy");
    }

    static double dayOf(Map<String, Object> h, String d) { Object v = Json.obj(h, "days").get(d); return v == null ? -1 : ((Number) v).doubleValue(); }

    static void energyHistory() {
        java.time.ZoneId z = java.time.ZoneId.of("Europe/Warsaw");
        Map<String, Object> log = Json.map();
        EnergyLog.add(log, 100, at("2026-12-29T10:00"), z);
        EnergyLog.add(log, 103, at("2026-12-29T16:00"), z);
        Map<String, Object> h = Json.map();
        EnergyHistory.seed(h, log);
        EnergyHistory.add(h, 104, at("2026-12-29T17:00"), z);
        near(4, dayOf(h, "2026-12-29"), "przejęty dzień");
        // dziennik chmury: stany tuż przed północą i tuż po niej
        java.util.TreeMap<Long, Double> p = new java.util.TreeMap<>();
        p.put(at("2026-12-26T23:59"), 70.0); p.put(at("2026-12-27T00:01"), 70.0);
        p.put(at("2026-12-27T23:59"), 82.0); p.put(at("2026-12-28T00:01"), 82.0);
        p.put(at("2026-12-28T23:59"), 97.0); p.put(at("2026-12-29T00:01"), 97.0);
        h = Json.parseObject(Json.write(h));
        eq(3, EnergyHistory.backfill(h, p, z), "uzupełnione dni");
        near(12, dayOf(h, "2026-12-27"), "27.12"); near(15, dayOf(h, "2026-12-28"), "28.12"); near(7, dayOf(h, "2026-12-29"), "29.12 od północy");
        near(-1, dayOf(h, "2026-12-26"), "bez niepełnego dnia");
        check(Json.obj(h, "est").isEmpty(), "dni dokładne");
        eq(0, EnergyHistory.backfill(h, p, z), "powtórzenie nic nie zmienia");
        near(104, ((Number) h.get("last")).doubleValue(), "ostatni stan bez zmian");
        // stany dokładnie o północy, jak z dziennika chmury
        Map<String, Object> hm = Json.map();
        EnergyHistory.add(hm, 104, at("2026-12-29T17:00"), z);
        java.util.TreeMap<Long, Double> mid = new java.util.TreeMap<>();
        mid.put(at("2026-12-27T00:00"), 70.0); mid.put(at("2026-12-28T00:00"), 82.0); mid.put(at("2026-12-29T00:00"), 97.0);
        eq(3, EnergyHistory.backfill(hm, mid, z), "dni z północy");
        near(12, dayOf(hm, "2026-12-27"), "27.12 z północy"); near(15, dayOf(hm, "2026-12-28"), "28.12 z północy"); near(7, dayOf(hm, "2026-12-29"), "dziś z północy");
        check(Json.obj(hm, "est").isEmpty(), "z północy dokładne: " + hm);
        // przerwa przez północ, wyzerowanie licznika
        EnergyHistory.add(h, 114, at("2026-12-30T07:00"), z);
        near(12, dayOf(h, "2026-12-29"), "połowa przerwy"); near(5, dayOf(h, "2026-12-30"), "druga połowa");
        eq(true, Json.obj(h, "est").get("2026-12-30"), "przybliżone");
        EnergyHistory.add(h, 0, at("2026-12-30T08:00"), z); EnergyHistory.add(h, 2, at("2026-12-30T09:00"), z);
        near(7, dayOf(h, "2026-12-30"), "po wyzerowaniu");
        eq(7, EnergyHistory.midnights(at("2026-12-30T09:00"), z).size(), "północe");
    }

    static void powerHistory() {
        java.time.ZoneId z = java.time.ZoneId.of("Europe/Warsaw");
        Map<String, Object> h = Json.map();
        EnergyHistory.addPower(h, 100, at("2026-12-29T22:00"), z);
        near(0, dayOf(h, "2026-12-29"), "pierwszy odczyt nic nie dolicza");
        EnergyHistory.addPower(h, 100, at("2026-12-29T23:00"), z);
        near(0.1, dayOf(h, "2026-12-29"), "100 W przez godzinę");
        EnergyHistory.addPower(h, 300, at("2026-12-30T01:00"), z);
        near(0.3, dayOf(h, "2026-12-29"), "przed północą"); near(0.2, dayOf(h, "2026-12-30"), "po północy");
        check(!Json.obj(h, "est").containsKey("2026-12-30"), "dzień dokładny");
        EnergyHistory.addPower(h, 300, at("2026-12-30T09:00"), z);
        near(0.2, dayOf(h, "2026-12-30"), "za długą przerwę nic nie dolicza");
        eq(true, Json.obj(h, "est").get("2026-12-30"), "dzień niepełny");
        EnergyHistory.addPower(h, 300, at("2026-12-30T10:00"), z);
        near(0.5, dayOf(h, "2026-12-30"), "dalej liczy");
        // historia z drugiego programu: inna suma początkowa nie może dać fałszywego zużycia
        Map<String, Object> o = Json.map();
        for (int i = 0; i < 24; i++) EnergyHistory.addPower(o, 1000, at("2026-12-28T00:00") + i * 3600_000L, z);
        EnergyHistory.addPower(o, 1000, at("2026-12-29T00:00"), z);
        EnergyHistory.merge(h, o, z);
        near(24, dayOf(h, "2026-12-28"), "dzień z kopii"); near(0.5, dayOf(h, "2026-12-30"), "bez zmian po dołączeniu");
        near(0.8, ((Number) h.get("last")).doubleValue(), "własna suma zostaje");
    }

    static void manyMeters() {
        Map<String, String> mem = new java.util.HashMap<>();
        pl.zooolw.tuyapilot.core.MeterService m = new pl.zooolw.tuyapilot.core.MeterService(new pl.zooolw.tuyapilot.core.MeterService.Store() {
            @Override public String get(String k) { return mem.get(k); }
            @Override public void put(String k, String v) { mem.put(k, v); }
            @Override public boolean lanPossible() { return false; }
        });
        Map<String, Object> plug = meter("cur_power", "W", 1), kws = meter("energy_forword_a", "kWh", 3), lamp = meter("switch_led", "", 0);
        plug.put("id", "plug"); kws.put("id", "kws"); lamp.put("id", "lamp");
        mem.put("k_devices", Json.write(java.util.Arrays.asList(plug, lamp, kws)));
        check(m.feed(kws, Json.map("101", 1500000L)), "wybrany licznik");
        check(!m.feed(plug, Json.map("101", 500L)) && !m.feed(lamp, Json.map("101", 5L)), "pozostałe");
        List<Object> all = m.histories();
        eq(2, all.size(), "urządzenia z pomiarem");
        @SuppressWarnings("unchecked") Map<String, Object> a = (Map<String, Object>) all.get(0), b = (Map<String, Object>) all.get(1);
        eq("kws", a.get("id"), "licznik pierwszy"); near(1500, ((Number) a.get("last")).doubleValue(), "stan"); check(!a.containsKey("calc"), "ze stanu");
        eq("plug", b.get("id"), "gniazdo"); eq(true, b.get("calc"), "z mocy"); near(50, ((Number) b.get("w")).doubleValue(), "moc");
        m.refreshOthers(); // bez sieci i chmury nic nie robi
    }

    static void cloudStatus() throws Exception {
        int port = freePort();
        startCloud(port, "acc1d", "s3cr3t");
        TuyaCloud c = TuyaCloud.withBaseUrl("http://127.0.0.1:" + port, "acc1d", "s3cr3t");
        c.useToken("tok-123");
        Map<String, Object> sock = meter("cur_power", "W", 1, "cur_voltage", "V", 1);
        EnergyMeter.Reading r = EnergyMeter.read(sock, EnergyMeter.fromCloud(sock, c.status("bf00000000000000sock")));
        near(123.4, r.powerW, "moc z chmury"); near(231, r.voltage, "napięcie z chmury");
        Map<String, Object> kws = meter("-", "", 0, "-", "", 0, "power_a", "W", 1, "-", "", 0, "energy_forword_a", "kWh", 3);
        r = EnergyMeter.read(kws, EnergyMeter.fromCloud(kws, c.status("bf0000000000000meter")));
        near(24.6, r.powerW, "KWS moc z chmury"); near(1501.852, r.totalKwh, "KWS stan z chmury");
        long noon = 1200000L * 1000;
        eq(999.0, c.valueAt("bf0000000000000meter", java.util.Set.of("energy"), noon, v -> true), "stan z dziennika bez filtra, 10 minut wcześniej");
        eq(null, c.valueAt("bf0000000000000meter", java.util.Set.of("energy"), noon, v -> v < 5), "odrzucone wartości");
        check(c.seenCodes.contains("power"), "nazwy punktów");
        try { c.valueAt("bfbrak", java.util.Set.of("energy"), noon, v -> true); check(false, "powinien być błąd"); }
        catch (TuyaException e) { check(e.getMessage().contains("Go to Authorize"), "podpowiedź: " + e.getMessage()); }
        Map<String, Object> z = meter("voltage_a", "V", 1, "current_a", "A", 3, "power_a", "W", 1, "-", "", 0, "energy_forword_a", "kWh", 3);
        z.put("category", "zndb");
        r = EnergyMeter.read(z, EnergyMeter.fromCloud(z, List.of(Json.map("code", "power", "value", 246L), Json.map("code", "energy", "value", 1501852L))));
        near(24.6, r.powerW, "KWS po nazwach"); near(1501.852, r.totalKwh, "KWS stan po nazwach");
        eq("tok-123", c.token(), "token do ponownego użycia");
    }

    static void cloudBadSecret() throws Exception {
        int port = freePort();
        startCloud(port, "acc1d", "s3cr3t");
        TuyaCloud c = TuyaCloud.withBaseUrl("http://127.0.0.1:" + port, "acc1d", "zly-sekret");
        try {
            c.importAll();
            throw new AssertionError("powinien być błąd podpisu");
        } catch (TuyaException e) {
            check(e.getMessage().contains("podpis"), "komunikat: " + e.getMessage());
        }
    }

    static Map<String, Object> find(List<Map<String, Object>> devs, String id) {
        for (Map<String, Object> d : devs) if (id.equals(d.get("id"))) return d;
        throw new AssertionError("brak urządzenia " + id);
    }

    static void startCloud(int port, String id, String secret) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(python, "-I", new File(testsDir, "cloud_mock.py").getPath(),
                String.valueOf(port), id, secret);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process p = pb.start();
        procs.add(p);
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        check("READY".equals(r.readLine()), "serwer chmury nie wystartował");
    }

    static String runPython(String script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(python, "-I", new File(testsDir, script).getPath());
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        check(p.waitFor() == 0, script + " zakończył się błędem");
        return out;
    }
}
