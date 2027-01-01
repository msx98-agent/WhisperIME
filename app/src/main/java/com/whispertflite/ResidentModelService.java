package com.whispertflite;

import android.app.*;
import android.content.*;
import android.os.IBinder;
import androidx.preference.PreferenceManager;
import com.whispertflite.engine.CachedWhisperModel;
import java.io.File;

public class ResidentModelService extends Service {
    static final String CHANNEL = "resident_whisper";
    static final String STOP = "stop";
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && STOP.equals(intent.getAction())) {
            PreferenceManager.getDefaultSharedPreferences(this).edit().putBoolean("keepModelReady", false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!PreferenceManager.getDefaultSharedPreferences(this).getBoolean("keepModelReady", false)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Whisper ready", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ResidentModelService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        startForeground(91, new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Whisper ready")
            .setContentText("Keeping the offline speech model loaded").setOngoing(true)
            .addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build());
        File folder = getExternalFilesDir(null);
        File model = new File(folder, PreferenceManager.getDefaultSharedPreferences(this).getString("recognitionServiceModelName", MainActivity.MULTI_LINGUAL_TOP_WORLD_SLOW));
        boolean multi = !model.getName().endsWith(MainActivity.ENGLISH_ONLY_MODEL_EXTENSION);
        File vocab = new File(folder, multi ? MainActivity.MULTILINGUAL_VOCAB_FILE : MainActivity.ENGLISH_ONLY_VOCAB_FILE);
        CachedWhisperModel.prepare(this, model, vocab, multi, () -> false, () -> android.util.Log.w(CHANNEL, "Preload failed"));
        return START_STICKY;
    }
}
