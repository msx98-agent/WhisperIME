package com.whispertflite.engine;

import android.content.Context;
import android.util.Log;

import com.whispertflite.asr.Whisper;
import com.whispertflite.asr.WhisperResult;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** One process-local recognizer model. No Activity, service, microphone or session is retained. */
public final class CachedWhisperModel {
    private static final String TAG = "CachedWhisperModel";
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    // Both model access and disposal are exclusively owned by worker.
    private static WhisperEngineJava engine;
    private static String loadedKey;

    private CachedWhisperModel() {}

    private static String fileKey(File file) {
        return file.getAbsolutePath() + ":" + file.length() + ":" + file.lastModified();
    }

    private static void ensureLoaded(Context app, File model, File vocab, boolean multilingual)
            throws IOException {
        String key = fileKey(model) + "|" + fileKey(vocab) + "|" + multilingual;
        if (key.equals(loadedKey) && engine != null && engine.isInitialized()) {
            Log.d(TAG, "Reusing resident model " + model.getName());
            return;
        }
        unload();
        WhisperEngineJava next = new WhisperEngineJava(app);
        try {
            next.initialize(model.getAbsolutePath(), vocab.getAbsolutePath(), multilingual);
            if (!next.isInitialized()) throw new IOException("Model initialization failed");
            engine = next;
            loadedKey = key;
            Log.i(TAG, "Loaded resident model " + model.getName());
        } catch (IOException | RuntimeException e) {
            next.deinitialize();
            throw e;
        }
    }

    private static void unload() {
        WhisperEngineJava previous = engine;
        engine = null;
        loadedKey = null;
        if (previous != null) previous.deinitialize();
    }

    public static void prepare(Context context, File model, File vocab, boolean multilingual,
                               BooleanSupplier cancelled, Runnable onFailure) {
        Context app = context.getApplicationContext();
        worker.execute(() -> {
            if (cancelled.getAsBoolean()) return;
            try {
                ensureLoaded(app, model, vocab, multilingual);
            } catch (Exception e) {
                Log.w(TAG, "Could not load recognition model", e);
                if (!cancelled.getAsBoolean()) onFailure.run();
            }
        });
    }

    public static void transcribe(Context context, File model, File vocab, boolean multilingual,
                                  int language, byte[] audio, BooleanSupplier cancelled,
                                  Consumer<WhisperResult> onResult, Runnable onFailure) {
        Context app = context.getApplicationContext();
        worker.execute(() -> {
            if (cancelled.getAsBoolean()) return;
            try {
                ensureLoaded(app, model, vocab, multilingual);
                if (cancelled.getAsBoolean()) return;
                WhisperResult result = engine.processRecordBuffer(Whisper.ACTION_TRANSCRIBE, language, audio);
                if (!cancelled.getAsBoolean()) onResult.accept(result);
            } catch (Exception e) {
                Log.w(TAG, "Recognition failed; discarding resident model", e);
                unload();
                if (!cancelled.getAsBoolean()) onFailure.run();
            }
        });
    }
}
