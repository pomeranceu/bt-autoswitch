package cz.btautoswitch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Start again after a reboot or an update. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { SwitchService.start(c); }
}
