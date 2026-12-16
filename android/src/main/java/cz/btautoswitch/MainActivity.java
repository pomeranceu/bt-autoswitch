package cz.btautoswitch;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Setup: permissions, which headphones, the code from the computer. Then the service runs. */
public class MainActivity extends Activity {
    private static final String[] PERMS = {Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.POST_NOTIFICATIONS};
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout col;
    private TextView log;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(40, 40, 40, 40);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(col);
        setContentView(scroll);
        requestPermissions(PERMS, 1);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) { build(); }

    @Override protected void onResume() {
        super.onResume();
        build(); // back from Settings: permissions may have changed
        ui.post(new Runnable() {
            public void run() {
                if (log != null) log.setText(String.join("\n", SwitchService.LOG));
                ui.postDelayed(this, 1000);
            }
        });
    }

    @Override protected void onPause() { ui.removeCallbacksAndMessages(null); super.onPause(); }

    private boolean btAllowed() {
        for (int i = 0; i < 3; i++)
            if (checkSelfPermission(PERMS[i]) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    private TextView heading(String s) {
        TextView t = new TextView(this);
        t.setTextSize(20);
        t.setPadding(0, 32, 0, 8);
        t.setText(s);
        col.addView(t);
        return t;
    }

    private Button button(String s, Runnable onClick) {
        Button b = new Button(this);
        b.setText(s);
        b.setOnClickListener(v -> onClick.run());
        col.addView(b);
        return b;
    }

    private void build() {
        col.removeAllViews();
        SharedPreferences prefs = SwitchService.prefs(this);
        try { // so a screenshot shows which build is installed
            setTitle("bt-autoswitch " + getPackageManager().getPackageInfo(getPackageName(), 0).versionName);
        } catch (PackageManager.NameNotFoundException ignored) { }
        if (!btAllowed()) {
            heading("Aplikace potřebuje přístup k zařízením v okolí.");
            button("Povolit", () -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))));
            heading("Tam: Oprávnění → Zařízení v okolí → Povolit. Pak se vrať zpět.");
            return;
        }
        String chosen = prefs.getString("address", null);
        heading("1) Klepni na svoje sluchátka:");
        for (BluetoothDevice d : getSystemService(BluetoothManager.class).getAdapter().getBondedDevices()) {
            boolean on = d.getAddress().equals(chosen);
            button((on ? "✓ " : "") + d.getName(), () -> choose(d));
        }

        heading("2) Kód z počítače:");
        EditText code = new EditText(this);
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        code.setHint("ABCD-EFGH-JKLM-NPQR");
        code.setText(prefs.getString("code", ""));
        col.addView(code);
        button("Uložit kód", () -> {
            prefs.edit().putString("code", code.getText().toString().trim()).apply();
            SwitchService.start(this);
            build();
        });

        heading("3) Aby to běželo i se zhasnutým displejem:");
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) heading("✓ Hotovo");
        else button("Nevypínat na pozadí", () -> startActivity(new Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()))));

        boolean ready = chosen != null && !prefs.getString("code", "").isEmpty();
        heading(ready ? "Běží. Záznam:" : "Dokonči kroky 1 a 2.");
        log = new TextView(this);
        col.addView(log);
        if (ready) SwitchService.start(this);
    }

    /** Remember the headphones; BluetoothDevice.connect() needs a companion association with them. */
    private void choose(BluetoothDevice d) {
        SwitchService.prefs(this).edit().putString("address", d.getAddress()).apply();
        CompanionDeviceManager cdm = getSystemService(CompanionDeviceManager.class);
        for (AssociationInfo a : cdm.getMyAssociations())
            if (a.getDeviceMacAddress() != null && a.getDeviceMacAddress().toString().equalsIgnoreCase(d.getAddress())) {
                SwitchService.start(this);
                build();
                return;
            }
        AssociationRequest req = new AssociationRequest.Builder()
            .addDeviceFilter(new BluetoothDeviceFilter.Builder().setAddress(d.getAddress()).build())
            .setSingleDevice(true).build();
        SwitchService.log("Hledám " + d.getName() + " (musí být zapnutá)…");
        cdm.associate(req, Runnable::run, new CompanionDeviceManager.Callback() {
            @Override public void onAssociationPending(IntentSender s) {
                try { startIntentSenderForResult(s, 2, null, 0, 0, 0); }
                catch (IntentSender.SendIntentException e) { SwitchService.log("Okno nejde otevřít: " + e); }
            }
            @Override public void onAssociationCreated(AssociationInfo a) {
                SwitchService.log("Sluchátka propojena s aplikací");
                ui.post(() -> { SwitchService.start(MainActivity.this); build(); });
            }
            @Override public void onFailure(CharSequence err) { SwitchService.log("Propojení selhalo: " + err); }
        });
        build();
    }
}
