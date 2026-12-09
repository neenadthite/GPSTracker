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
    private FirebaseUploader uploader;
    private Boolean insideFence = null;

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            channel(CHANNEL, "Tracking", NotificationManager.IMPORTANCE_LOW);
            channel(ALERT_CHANNEL, "Geofence alerts", NotificationManager.IMPORTANCE_HIGH);
        }
        Notification notification = notificationBuilder(CHANNEL)
                .setContentTitle("GpsTracker active")
                .setContentText("Tracking location for geofence alerts")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class),
                        Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0))
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(1, notification);
        }
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        uploader = new FirebaseUploader(this);
        if (checkCallingOrSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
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
        if (checkCallingOrSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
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
        io.execute(() -> uploader.uploadPosition(positionJson(location)));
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
        Notification alert = notificationBuilder(ALERT_CHANNEL)
                .setContentTitle("Geofence " + event.toLowerCase(Locale.ROOT))
                .setContentText("Device " + event + " the defined zone")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setAutoCancel(true)
                .build();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(2, alert);
        sendAlertSms(event, location, prefs);
        io.execute(() -> uploader.uploadEvent(eventJson(location, event)));
    }

    private void sendAlertSms(String event, Location location, SharedPreferences prefs) {
        String number = prefs.getString("alertNumber", "");
        if (number.isEmpty()) return;
        if (checkCallingOrSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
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

    private String positionJson(Location location) {
        return "{\"type\":\"position\",\"device\":\"" + uploader.deviceId()
                + "\",\"lat\":" + location.getLatitude() + ",\"lon\":" + location.getLongitude()
                + ",\"acc\":" + location.getAccuracy() + ",\"time\":" + location.getTime()
                + ",\"battery\":" + Store.battery(this)
                + ",\"inside\":" + (insideFence == null ? "null" : insideFence) + "}";
    }

    private String eventJson(Location location, String event) {
        return "{\"type\":\"geofence\",\"device\":\"" + uploader.deviceId()
                + "\",\"event\":\"" + event + "\",\"lat\":" + location.getLatitude()
                + ",\"lon\":" + location.getLongitude() + ",\"time\":" + location.getTime() + "}";
    }

    private Notification.Builder notificationBuilder(String id) {
        if (Build.VERSION.SDK_INT >= 26) return new Notification.Builder(this, id);
        Notification.Builder builder = new Notification.Builder(this);
        if (ALERT_CHANNEL.equals(id)) {
            builder.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
        } else {
            builder.setPriority(Notification.PRIORITY_LOW);
        }
        return builder;
    }

    private void channel(String id, String name, int importance) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(id, name, importance);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(channel);
        }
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
