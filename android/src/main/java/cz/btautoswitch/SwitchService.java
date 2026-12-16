package cz.btautoswitch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;

import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Runs in the background: polls audio every second, talks to the other devices over BLE,
 *  connects / releases the headphones. */
public class SwitchService extends Service {
    static final ArrayDeque<String> LOG = new ArrayDeque<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Policy policy = new Policy();
    private final int me = new SecureRandom().nextInt(0x10000);
    private AudioManager audio;
    private BluetoothAdapter adapter;
    private BluetoothA2dp a2dp;
    private BluetoothDevice headphones;
    private byte[] key;
    private Protocol.Inbox inbox;
    private Double lastAdvertised;
    private String running; // address + code the service runs with
    private final AdvertiseCallback advertised = new AdvertiseCallback() {
        @Override public void onStartFailure(int code) { log("Vysílání selhalo (" + code + ")"); }
    };
    private final ScanCallback heard = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            ScanRecord rec = r.getScanRecord();
            if (rec == null) return;
            long wall = System.currentTimeMillis() / 1000;
            inbox.add(rec.getManufacturerSpecificData(Protocol.COMPANY), wall); // from Windows
            if (rec.getServiceUuids() != null)
                for (ParcelUuid u : rec.getServiceUuids()) inbox.add(Protocol.fromUuid(u.getUuid()), wall);
        }
        @Override public void onScanFailed(int code) { log("Skenování selhalo (" + code + ")"); }
    };

    static synchronized void log(String s) {
        LOG.addFirst(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()) + "  " + s);
        while (LOG.size() > 100) LOG.removeLast();
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("settings", MODE_PRIVATE); }

    static void start(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getString("address", null) != null && p.getString("code", null) != null)
            c.startForegroundService(new Intent(c, SwitchService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("run", "Běží", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "run")
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle("Sluchátka následují zvuk")
            .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        SharedPreferences p = prefs(this);
        String wanted = p.getString("address", "") + " " + p.getString("code", "");
        if (wanted.equals(running)) return START_STICKY; // the app was just opened: nothing changed
        running = wanted;
        ui.removeCallbacksAndMessages(null);
        stopRadio();
        audio = getSystemService(AudioManager.class);
        adapter = getSystemService(BluetoothManager.class).getAdapter();
        try {
            headphones = adapter.getRemoteDevice(p.getString("address", ""));
            key = Protocol.key(p.getString("code", ""));
        } catch (IllegalArgumentException e) {
            log("Chybí sluchátka nebo kód");
            stopSelf();
            return START_NOT_STICKY;
        }
        inbox = new Protocol.Inbox(key, me);
        if (a2dp == null) adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
            public void onServiceConnected(int profile, BluetoothProfile proxy) { a2dp = (BluetoothA2dp) proxy; }
            public void onServiceDisconnected(int profile) { a2dp = null; }
        }, BluetoothProfile.A2DP);
        try {
            ScanFilter uuid = new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(Protocol.UUID_PREFIX), new ParcelUuid(Protocol.UUID_MASK)).build();
            ScanFilter windows = new ScanFilter.Builder()
                .setManufacturerData(Protocol.COMPANY, new byte[]{Protocol.MAGIC}, new byte[]{(byte) 0xFF}).build();
            // with filters Android keeps scanning while the screen is off
            adapter.getBluetoothLeScanner().startScan(List.of(uuid, windows),
                new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), heard);
            log("Běží: " + headphones.getName());
        } catch (RuntimeException e) { // Bluetooth off or permission missing
            log("Nejde skenovat: " + e.getMessage());
        }
        ui.post(this::tick);
        return START_STICKY;
    }

    private void tick() {
        ui.postDelayed(this::tick, 1000);
        try {
            boolean active = audio.isMusicActive();
            int mode = audio.getMode();
            boolean inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
            boolean connected = a2dp != null && a2dp.getConnectionState(headphones) == BluetoothProfile.STATE_CONNECTED;
            double now = SystemClock.elapsedRealtime() / 1000.0, wall = System.currentTimeMillis() / 1000.0;
            String action = policy.step(active, connected, now, wall, inbox.pop(), inCall);
            if (policy.wants(active, connected, now)) {
                if (lastAdvertised == null || now - lastAdvertised >= 5) {
                    advertise(Protocol.packWant(key, me, (long) wall, (long) (double) policy.playWall()));
                    lastAdvertised = now;
                }
            } else if (lastAdvertised != null) {
                adapter.getBluetoothLeAdvertiser().stopAdvertising(advertised);
                lastAdvertised = null;
            }
            if (action != null) call(action);
        } catch (RuntimeException e) { // Bluetooth turned off, permission revoked
            log("Chyba: " + e);
        }
    }

    private void advertise(byte[] payload) {
        android.bluetooth.le.BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
        if (adv == null) return; // Bluetooth off
        adv.stopAdvertising(advertised);
        adv.startAdvertising(
            new AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(false).setTimeout(0).build(),
            new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(Protocol.toUuid(payload))).build(),
            advertised);
    }

    /** The hidden BluetoothDevice.connect() / disconnect(); allowed after the companion association. */
    private void call(String action) {
        try {
            Object r = BluetoothDevice.class.getMethod(action).invoke(headphones);
            log((action.equals("connect") ? "Připojuji" : "Pouštím") + " sluchátka (" + r + ")");
        } catch (ReflectiveOperationException e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            log(action + " selhalo: " + c);
        }
    }

    private void stopRadio() {
        if (adapter == null) return;
        try {
            if (adapter.getBluetoothLeScanner() != null) adapter.getBluetoothLeScanner().stopScan(heard);
            if (adapter.getBluetoothLeAdvertiser() != null) adapter.getBluetoothLeAdvertiser().stopAdvertising(advertised);
        } catch (RuntimeException ignored) { }
        lastAdvertised = null;
    }

    @Override public void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        stopRadio();
        if (a2dp != null) adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
