package cz.btautoswitch.spike;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.net.Uri;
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
            Button allow = new Button(this);
            allow.setText("Povolit Bluetooth");
            allow.setOnClickListener(v -> startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));
            col.addView(allow);
            line("Klepni na Povolit, nebo tam: Oprávnění → Zařízení v okolí → Povolit. Pak se vrať zpět.");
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
        hint.setTextSize(20);
        hint.setText("1) Klepni na svoje sluchátka:");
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
        TextView hint2 = new TextView(this);
        hint2.setTextSize(20);
        hint2.setText("2) Propojit aplikaci, pak Připojit / Odpojit a pošli screenshot:");
        col.addView(hint2);
        Button link = new Button(this);
        link.setText("Propojit aplikaci se sluchátky");
        link.setOnClickListener(v -> associate());
        col.addView(link);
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

    private boolean asked;

    @Override
    protected void onResume() {
        super.onResume();
        // returning from Settings with the permission now granted: rebuild the screen
        if (asked && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) recreate();
        asked = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) recreate();
        else line("Oprávnění zamítnuto. Klepni na Povolit Bluetooth.");
    }

    /** BluetoothDevice.connect() demanded a CDM association: ask the user to approve one. */
    private void associate() {
        if (selected == null) { line("Nejdřív vyber sluchátka."); return; }
        CompanionDeviceManager cdm = getSystemService(CompanionDeviceManager.class);
        for (AssociationInfo a : cdm.getMyAssociations())
            if (a.getDeviceMacAddress() != null && a.getDeviceMacAddress().toString().equalsIgnoreCase(selected.getAddress())) {
                line("Propojení už existuje (id " + a.getId() + ").");
                return;
            }
        AssociationRequest req = new AssociationRequest.Builder()
            .addDeviceFilter(new BluetoothDeviceFilter.Builder().setAddress(selected.getAddress()).build())
            .setSingleDevice(true)
            .build();
        line("--- propojuji, hledám sluchátka (mají být zapnutá)...");
        cdm.associate(req, Runnable::run, new CompanionDeviceManager.Callback() {
            @Override public void onAssociationPending(IntentSender s) {
                try { startIntentSenderForResult(s, 2, null, 0, 0, 0); }
                catch (IntentSender.SendIntentException e) { line("Okno nejde otevřít: " + e); }
            }
            @Override public void onAssociationCreated(AssociationInfo a) { line("Propojeno (id " + a.getId() + "). Teď zkus Připojit."); }
            @Override public void onFailure(CharSequence err) { line("Propojení selhalo: " + err); }
        });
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
