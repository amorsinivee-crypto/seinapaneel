package ee.kodu.seinapaneel;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;

/** Ühised abifunktsioonid: seaded, ekraani äratamine ja väljalülitamine. */
public final class Panel {
    public static final String DEFAULT_URL = "http://192.168.1.242:8123/dashboard-tesla/tesla";

    public static final String KEY_URL = "url";
    public static final String KEY_MOTION = "motion_enabled";
    public static final String KEY_WAKE_ON_MOTION = "wake_on_motion";
    public static final String KEY_SENSITIVITY = "sensitivity";
    public static final String KEY_BRIGHTNESS = "brightness";

    private Panel() {}

    public static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("seinapaneel", Context.MODE_PRIVATE);
    }

    public static String url(Context c) {
        String u = prefs(c).getString(KEY_URL, DEFAULT_URL);
        return (u == null || u.trim().isEmpty()) ? DEFAULT_URL : u.trim();
    }

    /** Kas ekraan on praegu sees. */
    public static boolean screenOn(Context c) {
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isInteractive();
    }

    /** Äratab ekraani (ka siis, kui see on lukustatud). */
    @SuppressWarnings("deprecation")
    public static void wake(Context c) {
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "seinapaneel:wake");
            wl.acquire(5000);
        }
        MainActivity a = MainActivity.instance;
        if (a != null) {
            a.onWoken();
        } else {
            Intent i = new Intent(c, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                c.startActivity(i);
            } catch (Exception ignored) {
            }
        }
    }

    public static ComponentName admin(Context c) {
        return new ComponentName(c, AdminReceiver.class);
    }

    public static boolean adminActive(Context c) {
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        return dpm != null && dpm.isAdminActive(admin(c));
    }

    /** Lülitab ekraani päriselt välja (vajab seadme administraatori luba). */
    public static boolean lockNow(Context c) {
        DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm != null && dpm.isAdminActive(admin(c))) {
            dpm.lockNow();
            return true;
        }
        return false;
    }

    public static void startService(Context c) {
        Intent s = new Intent(c, PanelService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(s);
            } else {
                c.startService(s);
            }
        } catch (Exception ignored) {
        }
    }
}
