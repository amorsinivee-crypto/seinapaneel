package ee.kodu.seinapaneel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Käivitab paneeli pärast tahvli sisselülitamist või rakenduse uuendamist. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Panel.startService(context);
        Intent i = new Intent(context, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(i);
        } catch (Exception ignored) {
        }
    }
}
