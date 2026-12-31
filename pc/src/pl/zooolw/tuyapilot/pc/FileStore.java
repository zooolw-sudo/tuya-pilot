package pl.zooolw.tuyapilot.pc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

import pl.zooolw.tuyapilot.core.Json;
import pl.zooolw.tuyapilot.core.MeterService;

/** Pamięć programu w jednym pliku JSON w profilu użytkownika. Zawiera klucze urządzeń, więc nie opuszcza komputera. */
final class FileStore implements MeterService.Store {

    /** Ustawienia zmieniane przez stronę mają ten przedrostek, tak jak w telefonie. */
    static final String PAGE = "k_";

    private final Path file;
    private final Map<String, Object> data;
    /** Rośnie przy każdej zmianie ustawień strony; po nim druga otwarta karta poznaje, że ma stare dane. */
    private long rev = System.currentTimeMillis();

    FileStore(Path file) throws IOException {
        this.file = file;
        Files.createDirectories(file.getParent());
        Map<String, Object> d = new LinkedHashMap<>();
        if (Files.exists(file)) {
            try {
                d = Json.parseObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                // uszkodzony plik zostaje do wglądu, zamiast zniknąć pod nowym zapisem
                Files.move(file, file.resolveSibling("dane-uszkodzone-" + System.currentTimeMillis() + ".json"));
            }
        }
        data = d;
    }

    @Override public synchronized String get(String key) {
        Object v = data.get(key);
        return v == null ? null : v.toString();
    }

    @Override public synchronized void put(String key, String value) {
        if (value == null) data.remove(key); else data.put(key, value);
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, Json.write(data).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Nie można zapisać danych w " + file, e);
        }
    }

    @Override public boolean lanPossible() {
        Map<String, Object> n = Net.info();
        return Json.bool(n, "wifi", false) || Json.bool(n, "vpn", false);
    }

    synchronized long rev() { return rev; }

    /** Zapis ze strony. Zwraca false, gdy strona nie widziała ostatniej zmiany. */
    synchronized boolean savePage(String key, String value, long seenRev) {
        if (seenRev != rev) return false;
        put(PAGE + key, value);
        rev++;
        return true;
    }

    synchronized Map<String, Object> page() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : data.entrySet()) {
            if (e.getKey().startsWith(PAGE)) out.put(e.getKey().substring(PAGE.length()), e.getValue());
        }
        return out;
    }
}
