package ee.kodu.seinapaneel;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import android.graphics.Rect;
import android.graphics.YuvImage;
import android.net.wifi.WifiManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;

/**
 * Taustateenus: esikaamera liikumisandur, valgusandur ja aku.
 * Töötab ka siis, kui ekraan on väljas.
 */
@SuppressWarnings("deprecation")
public class PanelService extends Service implements Camera.PreviewCallback, SensorEventListener {
    private static final String TAG = "Seinapaneel";
    private static final long MOTION_HOLD_MS = 30000;
    private static final long FRAME_INTERVAL_MS = 400;

    public static PanelService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Camera camera;
    private SurfaceTexture texture;
    private int frameW, frameH;
    private int[] previous;
    private long lastFrame = 0;
    private long lastMotion = 0;
    private boolean motion = false;
    private float lux = -1;
    private float reportedLux = -1;
    private long luxReportedAt = 0;
    private SensorManager sensors;

    // Kaamera viimane kaader kohalikus võrgus vaatamiseks.
    private static final int HTTP_PORT = 2324;
    private final Object snapshotLock = new Object();
    private byte[] snapshot;
    private int snapshotW, snapshotH;
    private ServerSocket server;
    private Thread serverThread;

    private final BroadcastReceiver battery = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            if (level >= 0 && scale > 0) {
                report("battery", String.valueOf(Math.round(level * 100f / scale)));
            }
            report("charging", charging ? "on" : "off");
        }
    };

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            report("screen", Intent.ACTION_SCREEN_ON.equals(intent.getAction()) ? "on" : "off");
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            if (motion && now - lastMotion > MOTION_HOLD_MS) {
                motion = false;
                report("motion", "off");
            }
            if (camera == null && motionEnabled() && hasCameraPermission()) {
                openCamera();
            } else if (camera != null && !motionEnabled()) {
                closeCamera();
            }
            handler.postDelayed(this, 5000);
        }
    };

    private final Runnable periodic = new Runnable() {
        @Override
        public void run() {
            reportAll();
            handler.postDelayed(this, 60000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        startInForeground();
        registerReceiver(battery, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        IntentFilter sf = new IntentFilter(Intent.ACTION_SCREEN_ON);
        sf.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screen, sf);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (sensors != null) {
            Sensor light = sensors.getDefaultSensor(Sensor.TYPE_LIGHT);
            if (light != null) {
                sensors.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL);
            }
        }
        handler.postDelayed(tick, 2000);
        handler.postDelayed(periodic, 10000);
        startServer();
    }

    /** Juhuslik võti, ilma milleta kaamera pilti ei anta. */
    private String key() {
        SharedPreferences p = prefs();
        String k = p.getString("camera_key", null);
        if (k == null) {
            String chars = "abcdefghijkmnpqrstuvwxyz23456789";
            SecureRandom r = new SecureRandom();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                b.append(chars.charAt(r.nextInt(chars.length())));
            }
            k = b.toString();
            p.edit().putString("camera_key", k).apply();
        }
        return k;
    }

    @SuppressWarnings("deprecation")
    private String ip() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            int a = wm.getConnectionInfo().getIpAddress();
            if (a == 0) {
                return null;
            }
            return String.format(Locale.ROOT, "%d.%d.%d.%d", a & 0xff, (a >> 8) & 0xff, (a >> 16) & 0xff, (a >> 24) & 0xff);
        } catch (Exception e) {
            return null;
        }
    }

    private String cameraUrl() {
        String ip = ip();
        return ip == null ? null : "http://" + ip + ":" + HTTP_PORT + "/snapshot.jpg?key=" + key();
    }

    /** Väike veebiserver: /snapshot.jpg?key=… annab kaamera viimase kaadri. */
    private void startServer() {
        final String k = key();
        serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    server = new ServerSocket(HTTP_PORT);
                    while (!server.isClosed()) {
                        Socket s = server.accept();
                        try {
                            s.setSoTimeout(5000);
                            serve(s, k);
                        } catch (Exception ignored) {
                        } finally {
                            try {
                                s.close();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Veebiserver peatus", e);
                }
            }
        }, "seinapaneel-http");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void serve(Socket s, String k) throws Exception {
        InputStream in = s.getInputStream();
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n' && line.length() < 2048) {
            line.append((char) c);
        }
        String req = line.toString().trim();
        String path = "";
        String[] parts = req.split(" ");
        if (parts.length >= 2) {
            path = parts[1];
        }
        OutputStream out = s.getOutputStream();
        if (!path.startsWith("/snapshot.jpg") || !path.contains("key=" + k)) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes("US-ASCII"));
            out.flush();
            return;
        }
        byte[] jpeg = null;
        synchronized (snapshotLock) {
            if (snapshot != null && snapshotW > 0) {
                YuvImage img = new YuvImage(snapshot, ImageFormat.NV21, snapshotW, snapshotH, null);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                img.compressToJpeg(new Rect(0, 0, snapshotW, snapshotH), 85, bos);
                jpeg = bos.toByteArray();
            }
        }
        if (jpeg == null) {
            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\nKaamera pilt puudub (liikumisandur v\u00e4ljas?)".getBytes("UTF-8"));
            out.flush();
            return;
        }
        String head = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nCache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: "
                + jpeg.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes("US-ASCII"));
        out.write(jpeg);
        out.flush();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        closeCamera();
        try {
            if (server != null) {
                server.close();
            }
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(battery);
            unregisterReceiver(screen);
        } catch (Exception ignored) {
        }
        if (sensors != null) {
            sensors.unregisterListener(this);
        }
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startInForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("panel", "Seinapaneel", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            if (nm != null) {
                nm.createNotificationChannel(ch);
            }
            b = new Notification.Builder(this, "panel");
        } else {
            b = new Notification.Builder(this);
        }
        Notification n = b.setContentTitle("Seinapaneel töötab")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29 && hasCameraPermission()) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(1, n);
        }
    }

    private SharedPreferences prefs() {
        return Panel.prefs(this);
    }

    private boolean motionEnabled() {
        return prefs().getBoolean(Panel.KEY_MOTION, true);
    }

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    /** Avab esikaamera väikese eraldusvõimega ainult liikumise tuvastamiseks. */
    private void openCamera() {
        try {
            int id = 0;
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                    id = i;
                    break;
                }
            }
            if (Camera.getNumberOfCameras() == 0) {
                return;
            }
            camera = Camera.open(id);
            Camera.Parameters p = camera.getParameters();
            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            Camera.Size best = null;
            for (Camera.Size s : sizes) {
                if (s.width >= 160 && (best == null || s.width * s.height < best.width * best.height)) {
                    best = s;
                }
            }
            if (best == null) {
                best = sizes.get(0);
            }
            p.setPreviewSize(best.width, best.height);
            p.setPreviewFormat(ImageFormat.NV21);
            camera.setParameters(p);
            frameW = best.width;
            frameH = best.height;
            texture = new SurfaceTexture(42);
            camera.setPreviewTexture(texture);
            int bufSize = frameW * frameH * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
            camera.addCallbackBuffer(new byte[bufSize]);
            camera.addCallbackBuffer(new byte[bufSize]);
            camera.setPreviewCallbackWithBuffer(this);
            camera.startPreview();
            previous = null;
            Log.i(TAG, "Kaamera avatud " + frameW + "x" + frameH);
        } catch (Exception e) {
            Log.w(TAG, "Kaamerat ei saanud avada", e);
            closeCamera();
        }
    }

    private void closeCamera() {
        if (camera != null) {
            try {
                camera.setPreviewCallbackWithBuffer(null);
                camera.stopPreview();
                camera.release();
            } catch (Exception ignored) {
            }
            camera = null;
        }
        if (texture != null) {
            texture.release();
            texture = null;
        }
    }

    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        long now = SystemClock.elapsedRealtime();
        if (data != null && now - lastFrame >= FRAME_INTERVAL_MS) {
            lastFrame = now;
            analyse(data);
            synchronized (snapshotLock) {
                if (snapshot == null || snapshot.length != data.length) {
                    snapshot = new byte[data.length];
                }
                System.arraycopy(data, 0, snapshot, 0, data.length);
                snapshotW = frameW;
                snapshotH = frameH;
            }
        }
        if (cam != null && data != null) {
            cam.addCallbackBuffer(data);
        }
    }

    /** Võrdleb heledust 8x8 pikslise ruudustikuga eelmise kaadriga. */
    private void analyse(byte[] data) {
        int step = 8;
        int cols = frameW / step;
        int rows = frameH / step;
        int[] cur = new int[cols * rows];
        long sum = 0;
        for (int y = 0; y < rows; y++) {
            int rowOff = y * step * frameW;
            for (int x = 0; x < cols; x++) {
                int v = data[rowOff + x * step] & 0xff;
                cur[y * cols + x] = v;
                sum += v;
            }
        }
        int[] prev = previous;
        previous = cur;
        if (prev == null || prev.length != cur.length || cur.length == 0) {
            return;
        }
        // Liiga pime kaader: ei hinda (müra).
        if (sum / cur.length < 8) {
            return;
        }
        int sensitivity = prefs().getInt(Panel.KEY_SENSITIVITY, 50);
        int pixelDiff = 15 + (100 - sensitivity) / 2;
        float share = 0.01f + (100 - sensitivity) * 0.0008f;
        int changed = 0;
        for (int i = 0; i < cur.length; i++) {
            if (Math.abs(cur[i] - prev[i]) > pixelDiff) {
                changed++;
            }
        }
        if (changed > cur.length * share) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    onMotion();
                }
            });
        }
    }

    private void onMotion() {
        lastMotion = SystemClock.elapsedRealtime();
        if (!motion) {
            motion = true;
            report("motion", "on");
        }
        if (prefs().getBoolean(Panel.KEY_WAKE_ON_MOTION, true) && !Panel.screenOn(this)) {
            Panel.wake(this);
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_LIGHT) {
            return;
        }
        lux = event.values[0];
        long now = SystemClock.elapsedRealtime();
        boolean big = reportedLux < 0 || Math.abs(lux - reportedLux) > Math.max(5f, reportedLux * 0.2f);
        if (big && now - luxReportedAt > 10000) {
            reportedLux = lux;
            luxReportedAt = now;
            report("light", String.valueOf(Math.round(lux)));
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    public void reportAll() {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            battery.onReceive(this, b);
        }
        report("screen", Panel.screenOn(this) ? "on" : "off");
        report("motion", motion ? "on" : "off");
        if (lux >= 0) {
            report("light", String.valueOf(Math.round(lux)));
        }
        String url = cameraUrl();
        if (url != null) {
            report("camera_url", url);
        }
    }

    private void report(String key, String value) {
        MainActivity a = MainActivity.instance;
        if (a != null) {
            a.report(key, value);
        }
    }
}
