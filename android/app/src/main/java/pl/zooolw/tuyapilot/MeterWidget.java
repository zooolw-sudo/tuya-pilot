package pl.zooolw.tuyapilot;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.RemoteViews;

import java.text.NumberFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

import pl.zooolw.tuyapilot.core.EnergyLog;
import pl.zooolw.tuyapilot.core.Json;

/** Widget licznika energii na ekran główny. Węższy pokazuje moc i zużycie dziś, szerszy także miesiąc i stan licznika. */
public class MeterWidget extends AppWidgetProvider {

    static final String ACTION_REFRESH = "pl.zooolw.tuyapilot.METER_REFRESH";
    private static final Locale PL = new Locale("pl", "PL");

    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        MeterJob.schedule(c);
        requestRefresh(c);
    }

    @Override
    public void onDisabled(Context c) { } // odczyt w tle zostaje, bo zapisuje historię zużycia

    @Override
    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager m, int id, Bundle options) { render(c, m, id, false); }

    @Override
    public void onReceive(Context c, Intent i) {
        if (ACTION_REFRESH.equals(i.getAction())) requestRefresh(c);
        else super.onReceive(c, i);
    }

    static void requestRefresh(Context c) {
        renderAll(c, MeterReader.online(c) && MeterJob.runNow(c));
    }

    static void renderAll(Context c, boolean busy) {
        AppWidgetManager m = AppWidgetManager.getInstance(c);
        if (m == null) return;
        for (int id : m.getAppWidgetIds(new ComponentName(c, MeterWidget.class))) render(c, m, id, busy);
    }

    private static void render(Context c, AppWidgetManager m, int id, boolean busy) {
        boolean wide = m.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250) >= 230;
        Map<String, Object> s = MeterReader.state(c);
        Map<String, Object> log = Json.obj(s, "log");
        double price = num(MeterReader.config(c), "price", 0);
        RemoteViews v = new RemoteViews(c.getPackageName(), wide ? R.layout.widget_meter_wide : R.layout.widget_meter);

        v.setTextViewText(R.id.w_name, Json.str(s, "name", "Licznik energii"));
        if (s.get("power") instanceof Number) {
            double w = num(s, "power", 0);
            boolean kw = Math.abs(w) >= 10000;
            v.setTextViewText(R.id.w_power, kw ? fmt(w / 1000, 2) : fmt(w, 0));
            v.setTextViewText(R.id.w_unit, kw ? "kW" : "W");
        } else {
            v.setTextViewText(R.id.w_power, "—");
            v.setTextViewText(R.id.w_unit, "W");
        }

        ZonedDateTime now = ZonedDateTime.now();
        String day = now.toLocalDate().toString();
        // po północy, zanim przyjdzie pierwszy odczyt, zapisane „dziś” dotyczy jeszcze wczoraj
        boolean dayOk = log != null && day.equals(Json.str(log, "day"));
        boolean monthOk = log != null && day.substring(0, 7).equals(Json.str(log, "month"));
        v.setTextViewText(R.id.w_today_label, label("DZIŚ", log, dayOk, "day", "HH:mm"));
        v.setTextViewText(R.id.w_today, dayOk ? kwh(log, "day", EnergyLog.today(log)) : "—");
        cost(v, R.id.w_today_cost, dayOk && price > 0, dayOk ? EnergyLog.today(log) * price : 0);
        if (wide) {
            v.setTextViewText(R.id.w_month_label, label("MIESIĄC", log, monthOk, "month", "d.MM"));
            v.setTextViewText(R.id.w_month, monthOk ? kwh(log, "month", EnergyLog.month(log)) : "—");
            cost(v, R.id.w_month_cost, monthOk && price > 0, monthOk ? EnergyLog.month(log) * price : 0);
            StringBuilder b = new StringBuilder();
            if (log != null) b.append("Stan ").append(fmt(num(log, "last", 0), 1)).append(" kWh");
            if (s.get("voltage") instanceof Number) sep(b).append(fmt(num(s, "voltage", 0), 0)).append(" V");
            if (s.get("current") instanceof Number) sep(b).append(fmt(num(s, "current", 0), 1)).append(" A");
            v.setTextViewText(R.id.w_details, b.toString());
        }

        String error = Json.str(s, "error");
        long at = Json.num(s, "at", 0);
        boolean offline = !busy && !MeterReader.online(c);
        String status;
        if (busy) status = "odświeżam…";
        else if (at == 0) status = offline ? "brak sieci" : (error != null ? error : "stuknij ↻");
        else status = (offline ? "brak sieci · " : (error != null ? "brak połączenia · " : "")) + when(at, now);
        v.setTextViewText(R.id.w_status, status);
        v.setTextColor(R.id.w_status, c.getColor(!busy && (error != null || offline) ? R.color.w_bad : R.color.w_muted));

        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(c, 1, new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags));
        v.setOnClickPendingIntent(R.id.w_refresh, PendingIntent.getBroadcast(c, 2, new Intent(c, MeterWidget.class).setAction(ACTION_REFRESH), flags));
        m.updateAppWidget(id, v);
    }

    private static StringBuilder sep(StringBuilder b) { return b.length() > 0 ? b.append(" · ") : b; }

    private static String label(String text, Map<String, Object> log, boolean ok, String p, String pattern) {
        long since = ok ? Json.num(log, p + "Since", 0) : 0;
        return since > 0 ? text + " OD " + Instant.ofEpochMilli(since).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(pattern, PL)) : text;
    }

    private static String kwh(Map<String, Object> log, String p, double v) {
        return (Json.bool(log, p + "Approx", false) ? "≈ " : "") + fmt(v, v < 100 ? 2 : 1) + " kWh";
    }

    private static void cost(RemoteViews v, int id, boolean show, double zl) {
        v.setViewVisibility(id, show ? View.VISIBLE : View.GONE);
        if (show) v.setTextViewText(id, fmt2(zl) + " zł");
    }

    private static String when(long at, ZonedDateTime now) {
        ZonedDateTime t = Instant.ofEpochMilli(at).atZone(now.getZone());
        LocalDate d = t.toLocalDate();
        String h = t.format(DateTimeFormatter.ofPattern("HH:mm", PL));
        if (d.equals(now.toLocalDate())) return h;
        if (d.equals(now.toLocalDate().minusDays(1))) return "wczoraj " + h;
        return t.format(DateTimeFormatter.ofPattern("d.MM HH:mm", PL));
    }

    private static double num(Map<String, Object> m, String k, double def) { return m.get(k) instanceof Number ? ((Number) m.get(k)).doubleValue() : def; }

    private static String fmt(double x, int digits) {
        NumberFormat f = NumberFormat.getInstance(PL);
        f.setMaximumFractionDigits(digits);
        return f.format(x);
    }

    private static String fmt2(double x) { return String.format(PL, "%,.2f", x); }
}
