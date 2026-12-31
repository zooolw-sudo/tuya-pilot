package pl.zooolw.tuyapilot;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.util.Map;

import pl.zooolw.tuyapilot.core.MeterService;

/** Licznik energii na telefonie: pamięć aplikacji i stan sieci dla wspólnego {@link MeterService}. */
final class MeterReader {

    private MeterReader() { }

    private static MeterService service;

    static synchronized MeterService of(Context context) {
        if (service == null) {
            final Context c = context.getApplicationContext();
            final SharedPreferences prefs = c.getSharedPreferences("tuya", Context.MODE_PRIVATE);
            service = new MeterService(new MeterService.Store() {
                @Override public String get(String key) { return prefs.getString(key, null); }
                @Override public void put(String key, String value) { prefs.edit().putString(key, value).apply(); }
                @Override public boolean lanPossible() { return MeterReader.lanPossible(c); }
            });
        }
        return service;
    }

    static Map<String, Object> config(Context c) { return of(c).config(); }

    static Map<String, Object> state(Context c) { return of(c).state(); }

    static Map<String, Object> refresh(Context c) { return of(c).refresh(); }

    static boolean online(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        return cm != null && cm.getActiveNetwork() != null;
    }

    private static boolean lanPossible(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc != null && (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return true;
        }
        return false;
    }
}
