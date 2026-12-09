package com.example.gpstracker;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.text.DateFormat;
import java.util.Date;

public class MainActivity extends Activity {
    private TextView status;
    private TextView history;
    private EditText firebaseDbUrl;
    private EditText firebaseKey;
    private EditText alertNumber;
    private EditText fenceLat;
    private EditText fenceLon;
    private EditText fenceRadius;
    private Switch fenceSwitch;
    private SharedPreferences prefs;
    private boolean tracking;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener =
            (preferences, key) -> runOnUiThread(this::refresh);

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = Store.prefs(this);
        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        scroll.addView(layout);
        setContentView(scroll);

        TextView title = text(layout, "GpsTracker", 26);
        if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        text(layout, "SMS geofence alerts — no server required", 16);
        status = text(layout, "", 18);

        text(layout, "SMS alerts", 20);
        alertNumber = input(layout, prefs.getString("alertNumber", ""), "Alert SMS number (+ country code)", InputType.TYPE_CLASS_PHONE);

        text(layout, "Firebase live tracking (optional)", 20);
        firebaseDbUrl = input(layout, prefs.getString("firebaseDbUrl", ""), "https://xxx-default-rtdb.xxx.firebasedatabase.app", InputType.TYPE_TEXT_VARIATION_URI);
        firebaseKey = input(layout, prefs.getString("firebaseKey", ""), "Firebase Web API key", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        Switch firebaseSwitch = new Switch(this);
        firebaseSwitch.setText("Upload location to Firebase");
        firebaseSwitch.setChecked(prefs.getBoolean("firebaseEnabled", false));
        layout.addView(firebaseSwitch);
        firebaseSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (checked && (firebaseDbUrl.getText().toString().trim().isEmpty()
                    || firebaseKey.getText().toString().trim().isEmpty())) {
                toast("Enter the database URL and API key first");
                firebaseSwitch.setChecked(false);
                return;
            }
            prefs.edit().putBoolean("firebaseEnabled", checked).apply();
            refresh();
        });
        text(layout, "Device ID (enter in viewer): " + prefs.getString("firebaseUid", "assigned after first upload"), 14);

        button(layout, "Save settings", view -> {
            prefs.edit()
                    .putString("alertNumber", alertNumber.getText().toString().trim())
                    .putString("firebaseDbUrl", firebaseDbUrl.getText().toString().trim().replaceAll("/+$", ""))
                    .putString("firebaseKey", firebaseKey.getText().toString().trim())
                    .apply();
            toast("Saved");
        });

        text(layout, "Permissions", 20);
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            button(layout, "Grant location permission", view ->
                    requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION}, 1));
            button(layout, "Grant SMS permission", view ->
                    requestPermissions(new String[]{Manifest.permission.SEND_SMS}, 3));
        } else {
            text(layout, "Location and SMS permissions are granted during installation. Allow them in the phone's app permission settings if prompted.", 14);
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            button(layout, "Allow location all the time", view -> {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:" + getPackageName())));
                } else {
                    requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, 2);
                }
            });
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            button(layout, "Grant notifications", view ->
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 4));
        }

        text(layout, "Tracking", 20);
        button(layout, "Start tracking", view -> startTracking());
        button(layout, "Stop tracking", view -> {
            stopService(new Intent(this, TrackerService.class));
            tracking = false;
            refresh();
        });

        text(layout, "Geofence (alert on enter/exit)", 20);
        fenceLat = input(layout, prefs.contains("fenceLat") ? String.valueOf(Double.longBitsToDouble(prefs.getLong("fenceLat", 0))) : "",
                "Center latitude", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
        fenceLon = input(layout, prefs.contains("fenceLon") ? String.valueOf(Double.longBitsToDouble(prefs.getLong("fenceLon", 0))) : "",
                "Center longitude", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
        fenceRadius = input(layout, String.valueOf(prefs.getFloat("fenceRadius", 200f)),
                "Radius in meters", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        button(layout, "Use last GPS fix as center", view -> useLastFix());
        fenceSwitch = new Switch(this);
        fenceSwitch.setText("Enable geofence");
        fenceSwitch.setChecked(prefs.getBoolean("fenceEnabled", false));
        layout.addView(fenceSwitch);
        fenceSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (checked && !saveFence()) {
                fenceSwitch.setChecked(false);
                return;
            }
            prefs.edit().putBoolean("fenceEnabled", checked).apply();
            refresh();
        });

        text(layout, "A visible foreground service checks location about every 60 seconds. No location is uploaded. Enable the geofence to receive enter/exit SMS alerts (carrier charges apply), limited to one per 5 minutes. The first fix establishes the initial state without sending an SMS.", 14);
        button(layout, "Refresh", view -> refresh());
        text(layout, "Event history", 20);
        history = text(layout, "", 14);
        button(layout, "Clear history", view -> prefs.edit().remove("history").apply());
        refresh();
    }

    private void startTracking() {
        if (checkCallingOrSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            toast("Grant location permission first");
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 29
                && checkCallingOrSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            toast("Allow location all the time (step 2) for background tracking");
            return;
        }
        boolean smsConfigured = !prefs.getString("alertNumber", "").trim().isEmpty();
        boolean firebaseEnabled = prefs.getBoolean("firebaseEnabled", false);
        if (!smsConfigured && !firebaseEnabled) {
            toast("Save an alert SMS number or enable Firebase first");
            return;
        }
        if (smsConfigured && checkCallingOrSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            toast("Grant SMS permission for SMS alerts");
            return;
        }
        Intent service = new Intent(this, TrackerService.class);
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(service);
        else startService(service);
        tracking = true;
        refresh();
    }

    private boolean saveFence() {
        try {
            double lat = Double.parseDouble(fenceLat.getText().toString().trim());
            double lon = Double.parseDouble(fenceLon.getText().toString().trim());
            float radius = Float.parseFloat(fenceRadius.getText().toString().trim());
            if (radius < 20) {
                toast("Radius must be at least 20 m");
                return false;
            }
            prefs.edit()
                    .putLong("fenceLat", Double.doubleToRawLongBits(lat))
                    .putLong("fenceLon", Double.doubleToRawLongBits(lon))
                    .putFloat("fenceRadius", radius)
                    .apply();
            return true;
        } catch (NumberFormatException exception) {
            toast("Enter valid latitude, longitude and radius");
            return false;
        }
    }

    private void useLastFix() {
        if (checkCallingOrSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            toast("Grant location permission first");
            return;
        }
        if (checkCallingOrSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        android.location.LocationManager manager =
                (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
        android.location.Location fix = manager.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER);
        if (fix == null) fix = manager.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER);
        if (fix == null) {
            toast("No GPS fix yet - go outdoors or start tracking first");
            return;
        }
        fenceLat.setText(String.valueOf(fix.getLatitude()));
        fenceLon.setText(String.valueOf(fix.getLongitude()));
    }

    private void refresh() {
        if (status == null) return;
        String last = prefs.getString("lastFix", "None yet");
        long fixTime = prefs.getLong("lastFixTime", 0);
        String age = fixTime == 0 ? "" : " (" + ((System.currentTimeMillis() - fixTime) / 1000) + " s ago)";
        long uploaded = prefs.getLong("lastUploadOk", 0);
        status.setText("Last fix: " + last + age
                + "\nTracking: " + (tracking ? "Running" : "Stopped")
                + "\nGeofence: " + (prefs.getBoolean("fenceEnabled", false) ? "Enabled" : "Disabled")
                + "\nFirebase: " + (prefs.getBoolean("firebaseEnabled", false)
                    ? "On, last upload " + (uploaded == 0 ? "never" : DateFormat.getTimeInstance().format(new Date(uploaded)))
                    : "Off (SMS only)"));
        history.setText(prefs.getString("history", "No events yet."));
    }

    @Override
    protected void onResume() {
        super.onResume();
        prefs.registerOnSharedPreferenceChangeListener(listener);
        refresh();
    }

    @Override
    protected void onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refresh();
    }

    private EditText input(LinearLayout layout, String value, String hint, int inputType) {
        EditText field = new EditText(this);
        field.setInputType(inputType);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setText(value);
        layout.addView(field);
        return field;
    }

    private TextView text(LinearLayout layout, String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setPadding(0, 12, 0, 12);
        layout.addView(view);
        return view;
    }

    private void button(LinearLayout layout, String label, View.OnClickListener action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(action);
        layout.addView(button);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
