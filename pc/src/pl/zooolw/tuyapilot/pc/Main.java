package pl.zooolw.tuyapilot.pc;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.BindException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import pl.zooolw.tuyapilot.core.Json;
import pl.zooolw.tuyapilot.core.MeterService;

/**
 * Tuya Pilot na komputer: panel w przeglądarce i odczyt licznika w tle.
 * Opcje: --w-tle (bez otwierania przeglądarki), --port N, --dane FOLDER, --bez-ikony.
 */
public final class Main {

    static final int PORT = 47810;
    /** Co ile minut czytać licznik, gdy panel jest zamknięty. */
    private static final int METER_MINUTES = 5;

    private static Path dir;

    public static void main(String[] args) {
        List<String> a = Arrays.asList(args);
        dir = Paths.get(option(a, "--dane", defaultDir()));
        try {
            start(a);
        } catch (Throwable e) {
            log("Uruchamianie: " + e);
            if (!GraphicsEnvironment.isHeadless() && !a.contains("--bez-ikony")) {
                javax.swing.JOptionPane.showMessageDialog(null, "Tuya Pilot nie uruchomił się:\n" + e.getMessage() + "\n\nOpis jest w pliku " + dir.resolve("log.txt"),
                        "Tuya Pilot", javax.swing.JOptionPane.ERROR_MESSAGE);
            }
            System.exit(1);
        }
    }

    private static void start(List<String> a) throws Exception {
        boolean background = a.contains(Autostart.BACKGROUND);
        int first = Integer.parseInt(option(a, "--port", String.valueOf(PORT)));
        String version = Main.class.getPackage().getImplementationVersion();
        PanelServer server = null;
        for (int port = first; server == null; port++) {
            // program już działa: pokaż jego panel zamiast uruchamiać drugi
            if (running(port)) {
                if (!background) open("http://127.0.0.1:" + port + "/");
                return;
            }
            try {
                FileStore store = new FileStore(dir.resolve("dane.json"));
                MeterService meter = new MeterService(store);
                server = new PanelServer(port, store, meter, version == null ? "dev" : version, Main::quit);
                server.start();
                readMeter(meter);
            } catch (BindException e) {
                if (port >= first + 9) throw new IOException("Porty " + first + "–" + port + " są zajęte przez inne programy.");
            }
        }
        String url = server.url();
        System.out.println(url);
        if (Autostart.enabled()) Autostart.set(true); // folder programu mógł zostać przeniesiony
        if (!a.contains("--bez-ikony")) tray(url);
        if (!background) open(url);
        Thread.currentThread().join();
    }

    private static void readMeter(MeterService meter) {
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "licznik");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                // otwarty panel czyta licznik sam
                if (meter.device() == null || System.currentTimeMillis() - Json.num(meter.state(), "at", 0) < 60_000L) return;
                meter.refresh();
                meter.refreshOthers();
            } catch (Throwable e) {
                log("Licznik: " + e);
            }
        }, 1, METER_MINUTES, TimeUnit.MINUTES);
    }

    private static boolean running(int port) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/ping").openConnection(java.net.Proxy.NO_PROXY);
            c.setConnectTimeout(1000);
            c.setReadTimeout(2000);
            return c.getResponseCode() == 200 && PanelServer.PING.equals(new String(c.getInputStream().readNBytes(100), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return false;
        }
    }

    private static void quit() {
        Thread t = new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            System.exit(0);
        });
        t.start();
    }

    private static void open(String url) {
        try {
            if (!GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
                return;
            }
        } catch (Exception e) {
            log("Przeglądarka: " + e);
        }
        if (!windows()) return;
        try {
            new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
        } catch (IOException e) {
            log("Przeglądarka: " + e);
        }
    }

    private static void tray(String url) {
        try {
            if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return;
            PopupMenu menu = new PopupMenu();
            MenuItem show = new MenuItem("Otwórz panel");
            show.setFont(new Font(Font.DIALOG, Font.BOLD, 12));
            show.addActionListener(e -> open(url));
            MenuItem end = new MenuItem("Zakończ");
            end.addActionListener(e -> System.exit(0));
            menu.add(show);
            menu.addSeparator();
            menu.add(end);
            TrayIcon icon = new TrayIcon(picture(64), "Tuya Pilot", menu);
            icon.setImageAutoSize(true);
            icon.addActionListener(e -> open(url));
            SystemTray.getSystemTray().add(icon);
        } catch (Exception e) {
            log("Ikona w zasobniku: " + e);
        }
    }

    /** Znak aplikacji: błyskawica na cyjanowym polu. */
    static BufferedImage picture(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.scale(size / 24.0, size / 24.0);
        g.setColor(new Color(0x00F0FF));
        g.fill(new java.awt.geom.RoundRectangle2D.Double(0, 0, 24, 24, 5, 5));
        Path2D p = new Path2D.Double();
        double[][] pts = {{13.5, 2}, {5, 13.5}, {10.5, 13.5}, {9.5, 22}, {19, 9.5}, {13, 9.5}};
        p.moveTo(pts[0][0], pts[0][1]);
        for (int i = 1; i < pts.length; i++) p.lineTo(pts[i][0], pts[i][1]);
        p.closePath();
        g.setColor(new Color(0x0B1020));
        g.setStroke(new BasicStroke(0.5f));
        g.fill(p);
        g.dispose();
        return img;
    }

    private static boolean windows() { return System.getProperty("os.name", "").startsWith("Windows"); }

    private static String defaultDir() {
        String local = System.getenv("LOCALAPPDATA");
        return windows() && local != null ? local + "\\TuyaPilot" : System.getProperty("user.home") + "/.tuya-pilot";
    }

    private static String option(List<String> a, String name, String def) {
        int i = a.indexOf(name);
        return i >= 0 && i + 1 < a.size() ? a.get(i + 1) : def;
    }

    static synchronized void log(String s) {
        System.err.println(s);
        try {
            Files.createDirectories(dir);
            Path f = dir.resolve("log.txt");
            if (Files.exists(f) && Files.size(f) > 500_000) Files.delete(f);
            Files.write(f, (LocalDateTime.now().withNano(0) + " " + s + "\r\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) { }
    }
}
