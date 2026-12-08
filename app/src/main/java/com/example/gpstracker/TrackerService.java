package com.example.gpstracker;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.telephony.PhoneNumberUtils;
import android.telephony.SmsManager;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TrackerService extends Service implements LocationListener {
    private static final String CHANNEL = "tracking";
    private static final String ALERT_CHANNEL = "geofence";
    private static final long MIN_TIME_MS = 60_000;
    private static final float MIN_DISTANCE_M = 15f;

    private LocationManager locationManager;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Boolean insideFence = null;

    @Override
    public void onCreate() {
        super.onCreate();
        channel(CHANNEL, "Tracking", NotificationManager.IMPORTANCE_LOW);
        channel(ALERT_CHANNEL, "Geofence alerts", NotificationManager.IMPORTANCE_HIGH);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setContentTitle("GpsTracker active")
                .setContentText("Checking geofence for SMS alerts — no uploads")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class),
                        PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(1, notification);
        }
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            Store.log(this, "Tracking started without location permission - stopping");
            stopSelf();
            return;
        }
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, MIN_TIME_MS, MIN_DISTANCE_M, this);
            locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, MIN_TIME_MS, MIN_DISTANCE_M, this);
        } catch (RuntimeException exception) {
            Store.log(this, "Location updates failed: " + exception.getClass().getSimpleName());
            stopSelf();
            return;
        }
        Location last = bestKnown();
        if (last != null) onLocationChanged(last);
        Store.log(this, "Tracking started");
    }

    private Location bestKnown() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        Location best = null;
        for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            try {
                Location candidate = locationManager.getLastKnownLocation(provider);
                if (candidate != null && (best == null || candidate.getTime() > best.getTime())) best = candidate;
            } catch (RuntimeException ignored) {
            }
        }
        return best;
    }

    @Override
    public void onLocationChanged(Location location) {
        SharedPreferences prefs = Store.prefs(this);
        String text = String.format(Locale.US, "%.6f, %.6f (%.0f m)", location.getLatitude(),
                location.getLongitude(), location.getAccuracy());
        prefs.edit().putString("lastFix", text).putLong("lastFixTime", location.getTime()).apply();
        checkFence(location, prefs);
    }

    private void checkFence(Location location, SharedPreferences prefs) {
        if (!prefs.getBoolean("fenceEnabled", false)) return;
        Location center = new Location("fence");
        center.setLatitude(Double.longBitsToDouble(prefs.getLong("fenceLat", 0)));
        center.setLongitude(Double.longBitsToDouble(prefs.getLong("fenceLon", 0)));
        float radius = prefs.getFloat("fenceRadius", 200f);
        boolean inside = location.distanceTo(center) <= radius;
        if (insideFence == null) {
            insideFence = inside;
            Store.log(this, "Geofence initial state: " + (inside ? "inside" : "outside"));
            return;
        }
        if (inside == insideFence) return;
        insideFence = inside;
        String event = inside ? "ENTERED" : "EXITED";
        Store.log(this, "Geofence " + event + " at " + location.getLatitude() + "," + location.getLongitude());
        Notification alert = new Notification.Builder(this, ALERT_CHANNEL)
                .setContentTitle("Geofence " + event.toLowerCase(Locale.ROOT))
                .setContentText("Device " + event + " the defined zone")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setAutoCancel(true)
                .build();
        getSystemService(NotificationManager.class).notify(2, alert);
        sendAlertSms(event, location, prefs);
    }

    private void sendAlertSms(String event, Location location, SharedPreferences prefs) {
        String number = prefs.getString("alertNumber", "");
        if (number.isEmpty()) return;
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            Store.log(this, "SMS alert skipped: SEND_SMS permission missing");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - prefs.getLong("lastAlertSms", 0) < 300_000) {
            Store.log(this, "SMS alert rate-limited");
            return;
        }
        String message = "GpsTracker: device " + event + " geofence at "
                + String.format(Locale.US, "%.5f,%.5f", location.getLatitude(), location.getLongitude())
                + " https://www.openstreetmap.org/?mlat=" + location.getLatitude()
                + "&mlon=" + location.getLongitude() + "&zoom=16";
        try {
            SmsManager sms = SmsManager.getDefault();
            sms.sendMultipartTextMessage(PhoneNumberUtils.normalizeNumber(number), null,
                    sms.divideMessage(message), null, null);
            prefs.edit().putLong("lastAlertSms", now).apply();
            Store.log(this, "Alert SMS submitted (delivery not confirmed)");
        } catch (RuntimeException exception) {
            Store.log(this, "Alert SMS failed: " + exception.getClass().getSimpleName());
        }
    }

    private void upload(Location location) {
        SharedPreferences prefs = Store.prefs(this);
        io.execute(() -> post(positionJson(location)));
    }

    private String positionJson(Location location) {
        SharedPreferences prefs = Store.prefs(this);
        return "{\"type\":\"position\",\"device\":\"" + deviceId(prefs)
                + "\",\"lat\":" + location.getLatitude() + ",\"lon\":" + location.getLongitude()
                + ",\"acc\":" + location.getAccuracy() + ",\"time\":" + location.getTime()
                + ",\"battery\":" + Store.battery(this)
                + ",\"inside\":" + (insideFence == null ? "null" : insideFence) + "}";
    }

    private String eventJson(Location location, String event) {
        return "{\"type\":\"geofence\",\"device\":\"" + deviceId(Store.prefs(this))
                + "\",\"event\":\"" + event + "\",\"lat\":" + location.getLatitude()
                + ",\"lon\":" + location.getLongitude() + ",\"time\":" + location.getTime() + "}";
    }

    private static String deviceId(SharedPreferences prefs) {
        String id = prefs.getString("deviceId", "");
        if (id.isEmpty()) {
            id = "nokia-" + Long.toHexString(System.currentTimeMillis());
            prefs.edit().putString("deviceId", id).apply();
        }
        return id;
    }

    private void post(String json) {
        SharedPreferences prefs = Store.prefs(this);
        String base = prefs.getString("serverUrl", "").trim();
        if (base.isEmpty()) return;
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(base + "/api/location").openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(10_000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            String token = prefs.getString("token", "");
            if (!token.isEmpty()) connection.setRequestProperty("X-Token", token);
            OutputStream out = connection.getOutputStream();
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.close();
            int code = connection.getResponseCode();
            connection.disconnect();
            if (code < 200 || code >= 300) Store.log(this, "Server replied HTTP " + code);
            else prefs.edit().putLong("lastUploadOk", System.currentTimeMillis()).apply();
        } catch (Exception exception) {
            Store.log(this, "Upload failed: " + exception.getClass().getSimpleName());
        }
    }

    private void channel(String id, String name, int importance) {
        NotificationChannel channel = new NotificationChannel(id, name, importance);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onDestroy() {
        if (locationManager != null) locationManager.removeUpdates(this);
        io.shutdown();
        Store.log(this, "Tracking stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
