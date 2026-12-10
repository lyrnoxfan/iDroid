// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * Hardware rendering, watched. Where the device's Vulkan driver has no
 * VK_EXT_attachment_feedback_loop_layout, metal2vulkan refuses a pipeline that reads the
 * attachment it draws into. Some of those are Core Animation's, built at run time rather
 * than taken from its pipeline manifest, so the switches Gpu gives ikernel do not reach
 * them: backboardd builds one ("luma boost"), is refused, and aborts on the nil pipeline --
 * SpringBoard dies with it and launchd starts both again, forever, on the boot screen.
 *
 * That pipeline is the first boot's: the same device draws with the GPU from the next start
 * on, once the system has been through its first setup (a device where this was seen drew
 * 489 render passes a second through the host afterwards). So the fallback here is for the
 * boot that cannot get through, not for the device: `no-gpu` -- what Gpu.start reads --
 * is written, the same system boots on the CPU, and when its Home Screen is up the file
 * goes again, so the next start asks for the GPU. A device that is refused every time
 * keeps the file after {@link #TRIES_WITH_GPU} boots.
 */
final class GpuWatch implements Runnable {
    private static final String TAG = "iDroid";
    /** backboardd's abort_with_payload, as ikernel writes it: `Metal failed to build render pipeline`. */
    private static final String ABORT = "Metal failed to build render pipeline";
    /** A system that has not said its Home Screen is up in this long is not going to. */
    private static final long PATIENCE = 120_000;
    /** How long the boot that fell back has to reach its Home Screen, before `no-gpu` stays. */
    private static final long PATIENCE_HOME = 600_000;
    /** Boots that may fall back and ask for the GPU again; after these the CPU stays. */
    private static final int TRIES_WITH_GPU = 2;
    private static final String PREFS = "gpu";
    private static final String FALLBACKS = "fallbacks";

    private final Context app;
    private final PanelView panel;

    private GpuWatch(Context app, PanelView panel) {
        this.app = app;
        this.panel = panel;
    }

    /** Starts watching a boot that draws with the GPU; nothing where it draws on the CPU. */
    static void start(Context c, PanelView panel) {
        if (!Kernel.drawsWithGpu()) return;
        Thread watch = new Thread(new GpuWatch(c.getApplicationContext(), panel), "gpu-watch");
        watch.setDaemon(true);
        watch.start();
    }

    @Override
    public void run() {
        File home = Kernel.home(app), log = new File(home, "ikernel.log");
        long deadline = System.currentTimeMillis() + PATIENCE;
        while (System.currentTimeMillis() < deadline) {
            if (homeReady(home)) {  // it got there with the GPU: this device keeps it
                fallbacks(0);
                return;
            }
            if (says(log, ABORT)) {
                fallback(home);
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
        Log.i(TAG, "the GPU's boot said nothing either way");
    }

    /** iOS's Home Screen is up (HomeReady, which the boot forgets before it starts). */
    private static boolean homeReady(File home) {
        return new File(home, "root/private/var/idroid/home-ready").exists();
    }

    /** The CPU for this boot, and the GPU asked for again once the system is up. */
    private void fallback(File home) {
        try {
            if (!new File(home, "no-gpu").createNewFile()) return;  // said already
        } catch (IOException e) {
            Log.w(TAG, "cannot write no-gpu: staying on the boot screen", e);
            return;
        }
        int tries = fallbacks() + 1;
        fallbacks(tries);
        Log.w(TAG, "the GPU cannot build this boot's pipelines: booting on the CPU (no-gpu), try " + tries);
        panel.setStatus(app.getString(R.string.status_no_gpu), app.getString(R.string.status_no_gpu_detail));
        Kernel.reboot(app);  // boot() alone would find this one still running
        if (tries <= TRIES_WITH_GPU) askAgainWhenUp(home);
    }

    /**
     * The system this fallback booted, once its Home Screen is up, has been through the setup
     * whose pipelines the GPU could not build: `no-gpu` goes, and the next start draws with
     * the GPU again.
     */
    private void askAgainWhenUp(File home) {
        Thread again = new Thread(() -> {
            long deadline = System.currentTimeMillis() + PATIENCE_HOME;
            while (System.currentTimeMillis() < deadline) {
                if (homeReady(home)) {
                    if (new File(home, "no-gpu").delete()) Log.i(TAG, "the GPU is asked for again");
                    return;
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "gpu-again");
        again.setDaemon(true);
        again.start();
    }

    private int fallbacks() {
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(FALLBACKS, 0);
    }

    private void fallbacks(int n) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(FALLBACKS, n).apply();
    }

    /** Says `what` in the first 64 KiB of the log (it grows: the boot's own messages are there). */
    private static boolean says(File log, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            byte[] b = new byte[(int) Math.min(r.length(), 65536)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;  // not written yet
        }
    }
}
