package pl.zooolw.tuyapilot.pc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Uruchamianie razem z Windows: wpis w rejestrze bieżącego użytkownika, bez uprawnień administratora. */
final class Autostart {

    private Autostart() { }

    static final String BACKGROUND = "--w-tle";
    private static final String KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    private static final String NAME = "Tuya Pilot";

    /** Ścieżka do „Tuya Pilot.exe”; null, gdy program nie działa z paczki dla Windows. */
    private static String exe() {
        String p = System.getProperty("jpackage.app-path");
        return p != null && p.toLowerCase().endsWith(".exe") ? p : null;
    }

    static boolean available() { return exe() != null; }

    static boolean enabled() { return available() && reg("query", KEY, "/v", NAME); }

    static boolean set(boolean on) {
        if (!available()) return false;
        if (!on) return !enabled() || reg("delete", KEY, "/v", NAME, "/f");
        Path f = null;
        try {
            // plik .reg zamiast „reg add”, bo cudzysłowy w wartości gubią się w wierszu poleceń
            f = Files.createTempFile("tuya-pilot", ".reg");
            String text = "Windows Registry Editor Version 5.00\r\n\r\n[HKEY_CURRENT_USER" + KEY.substring(4) + "]\r\n\"" + NAME + "\"=\"\\\""
                    + exe().replace("\\", "\\\\") + "\\\" " + BACKGROUND + "\"\r\n";
            Files.write(f, ("\uFEFF" + text).getBytes(StandardCharsets.UTF_16LE));
            return reg("import", f.toString());
        } catch (Exception e) {
            return false;
        } finally {
            try { if (f != null) Files.deleteIfExists(f); } catch (Exception ignored) { }
        }
    }

    private static boolean reg(String... args) {
        try {
            String[] cmd = new String[args.length + 1];
            cmd[0] = "reg";
            System.arraycopy(args, 0, cmd, 1, args.length);
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
