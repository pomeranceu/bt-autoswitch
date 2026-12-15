package cz.btautoswitch.spike;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Throwaway spike: can an ordinary app connect / disconnect Bluetooth headphones on this phone? */
public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private BluetoothAdapter adapter;
    private BluetoothProfile a2dp, headset;
    private BluetoothDevice selected;
    private TextView log;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(32, 32, 32, 32);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(col);
        setContentView(scroll);

        log = new TextView(this);
        line("Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), " + Build.MANUFACTURER + " " + Build.MODEL);

        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            line("Povol aplikaci přístup k zařízením v okolí (okno nahoře).");
            col.addView(log);
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 1);
            return;
        }
        adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            line("Zapni Bluetooth a otevři aplikaci znovu.");
            col.addView(log);
            return;
        }
        BluetoothProfile.ServiceListener l = new BluetoothProfile.ServiceListener() {
            public void onServiceConnected(int p, BluetoothProfile proxy) {
                if (p == BluetoothProfile.A2DP) a2dp = proxy; else headset = proxy;
                line("Profil připraven: " + (p == BluetoothProfile.A2DP ? "A2DP" : "HEADSET"));
            }
            public void onServiceDisconnected(int p) {}
        };
        adapter.getProfileProxy(this, l, BluetoothProfile.A2DP);
        adapter.getProfileProxy(this, l, BluetoothProfile.HEADSET);

        TextView hint = new TextView(this);
        hint.setText("1) Klepni na svoje sluchátka v seznamu  2) Připojit / Odpojit  3) Pošli screenshot");
        col.addView(hint);
        try {
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                Button pick = new Button(this);
                pick.setText(d.getName() + "\n" + d.getAddress());
                pick.setOnClickListener(v -> { selected = d; line("Vybráno: " + d.getName()); });
                col.addView(pick);
            }
        } catch (SecurityException e) {
            line("Nemám oprávnění číst spárovaná zařízení: " + e.getMessage());
        }
        Button connect = new Button(this);
        connect.setText("Připojit");
        connect.setOnClickListener(v -> run("connect"));
        Button disconnect = new Button(this);
        disconnect.setText("Odpojit");
        disconnect.setOnClickListener(v -> run("disconnect"));
        col.addView(connect);
        col.addView(disconnect);
        col.addView(log);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) recreate();
        else line("Bez oprávnění to nejde. Nastavení → Aplikace → BT spike → Oprávnění → Zařízení v okolí → Povolit.");
    }

    private void run(String action) {
        if (selected == null) { line("Nejdřív vyber sluchátka."); return; }
        line("--- " + action + " " + selected.getName());
        if (a2dp != null) call("A2DP." + action, a2dp, action);
        if (headset != null) call("HEADSET." + action, headset, action);
        call("BluetoothDevice." + action + "()", selected, action);
        ui.postDelayed(this::state, 4000);
    }

    /** Try the hidden method directly, then via double reflection; log what happened. */
    private void call(String label, Object target, String name) {
        boolean onDevice = target instanceof BluetoothDevice;
        Class<?>[] sig = onDevice ? new Class<?>[0] : new Class<?>[]{BluetoothDevice.class};
        Object[] args = onDevice ? new Object[0] : new Object[]{selected};
        Method m = null;
        try {
            m = target.getClass().getMethod(name, sig);
        } catch (NoSuchMethodException e) {
            try {
                Method gdm = Class.class.getMethod("getDeclaredMethod", String.class, Class[].class);
                m = (Method) gdm.invoke(target.getClass(), name, sig);
            } catch (Throwable t) {
                line(label + ": skryté API zablokované (" + root(t) + ")");
                return;
            }
        }
        try {
            m.setAccessible(true);
            line(label + ": vrátilo " + m.invoke(target, args));
        } catch (Throwable t) {
            line(label + ": chyba " + root(t));
        }
    }

    private void state() {
        if (a2dp == null || selected == null) return;
        try {
            int s = a2dp.getConnectionState(selected);
            line("Stav A2DP po 4 s: " + (s == BluetoothProfile.STATE_CONNECTED ? "PŘIPOJENO" : s == BluetoothProfile.STATE_DISCONNECTED ? "ODPOJENO" : "stav " + s));
        } catch (SecurityException e) {
            line("Stav nelze přečíst: " + e.getMessage());
        }
    }

    private static String root(Throwable t) {
        while ((t instanceof InvocationTargetException || t.getCause() != null) && t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private void line(String s) {
        ui.post(() -> log.append(s + "\n"));
    }
}
