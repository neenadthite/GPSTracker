package com.example.gpstracker;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import java.text.DateFormat;
import java.util.Date;

final class Store {
    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("tracker", Context.MODE_PRIVATE);
    }

    static int battery(Context context) {
        Intent state = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (state == null) return -1;
        int level = state.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = state.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        return level >= 0 && scale > 0 ? Math.round(level * 100f / scale) : -1;
    }

    static synchronized void log(Context context, String message) {
        String history = DateFormat.getDateTimeInstance().format(new Date()) + " - " + message
                + "\n" + prefs(context).getString("history", "");
        prefs(context).edit().putString("history", history.substring(0, Math.min(history.length(), 8000))).apply();
    }
}
