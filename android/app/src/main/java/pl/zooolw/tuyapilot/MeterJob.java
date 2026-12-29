package pl.zooolw.tuyapilot;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;

/** Odświeżanie widgetu w tle: co 15 minut (najczęściej, jak pozwala Android) i na żądanie. */
public class MeterJob extends JobService {

    private static final int PERIODIC = 101;
    private static final int NOW = 102;

    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null || js.getPendingJob(PERIODIC) != null) return;
        js.schedule(new JobInfo.Builder(PERIODIC, new ComponentName(c, MeterJob.class))
                .setPeriodic(15 * 60_000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build());
    }

    static void cancel(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js != null) { js.cancel(PERIODIC); js.cancel(NOW); }
    }

    static boolean runNow(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return false;
        JobInfo.Builder b = new JobInfo.Builder(NOW, new ComponentName(c, MeterJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) b.setExpedited(true);
        return js.schedule(b.build()) == JobScheduler.RESULT_SUCCESS;
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            try {
                MeterReader.refresh(this);
            } catch (Throwable ignored) {
                // następny odczyt za 15 minut
            } finally {
                MeterWidget.renderAll(this, false);
                jobFinished(params, false);
            }
        }, "licznik").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) { return false; }
}
