package com.whispertflite;

import static android.speech.SpeechRecognizer.ERROR_CLIENT;
import static android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS;
import static android.speech.SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE;
import static android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT;
import static com.whispertflite.MainActivity.ENGLISH_ONLY_MODEL_EXTENSION;
import static com.whispertflite.MainActivity.ENGLISH_ONLY_VOCAB_FILE;
import static com.whispertflite.MainActivity.MULTILINGUAL_VOCAB_FILE;
import static com.whispertflite.MainActivity.MULTI_LINGUAL_TOP_WORLD_SLOW;

import android.content.Intent;
import android.content.Context;
import android.content.ContextParams;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import com.github.houbb.opencc4j.util.ZhConverterUtil;
import com.whispertflite.asr.Recorder;
import com.whispertflite.asr.Whisper;
import com.whispertflite.asr.WhisperResult;
import com.whispertflite.utils.HapticFeedback;
import com.whispertflite.utils.InputLang;

import java.io.File;
import java.util.ArrayList;

public class WhisperRecognitionService extends RecognitionService {
    private static final String TAG = "WhisperRecognitionService";
    private final Handler handler = new Handler(Looper.getMainLooper());
    // All session transitions happen on the main thread; workers post events
    // tied to their original session rather than referencing mutable model fields.
    private Session current;

    private static final class Session {
        final Callback callback;
        final Whisper model;
        final Recorder recorder;
        final boolean simpleChinese;
        boolean speechStarted;
        boolean processing;

        Session(Callback callback, Whisper model, Recorder recorder, boolean simpleChinese) {
            this.callback = callback;
            this.model = model;
            this.recorder = recorder;
            this.simpleChinese = simpleChinese;
        }
    }

    @Override
    protected void onStartListening(Intent intent, Callback callback) {
        if (current != null) {
            reportError(callback, SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
            return;
        }
        if (intent.getParcelableExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE) != null) {
            reportError(callback, ERROR_CLIENT);
            return;
        }
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            reportError(callback, ERROR_INSUFFICIENT_PERMISSIONS);
            return;
        }
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
        String langCode = sp.getString("recognitionServiceLanguage", "auto");
        String requested = intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE);
        if (requested != null) langCode = requested.split("[-_]")[0].toLowerCase(java.util.Locale.ROOT);
        int langToken = InputLang.getIdForLanguage(InputLang.getLangList(), langCode);

        File folder = getExternalFilesDir(null);
        File modelFile = new File(folder, sp.getString("recognitionServiceModelName", MULTI_LINGUAL_TOP_WORLD_SLOW));
        if (!modelFile.exists()) {
            reportError(callback, Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? ERROR_LANGUAGE_UNAVAILABLE : ERROR_CLIENT);
            return;
        }

        Context recordingContext = this;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            recordingContext = createContext(new ContextParams.Builder()
                    .setNextAttributionSource(callback.getCallingAttributionSource()).build());
        }
        boolean multilingual = !modelFile.getName().endsWith(ENGLISH_ONLY_MODEL_EXTENSION);
        File vocab = new File(folder, multilingual ? MULTILINGUAL_VOCAB_FILE : ENGLISH_ONLY_VOCAB_FILE);

        Whisper whisper = new Whisper(this);
        Recorder recorder = new Recorder(recordingContext);
        Session session = new Session(callback, whisper, recorder,
                sp.getBoolean("RecognitionServiceSimpleChinese", false));
        current = session;
        try {
            whisper.loadModel(modelFile, vocab, multilingual);
            if (!whisper.isModelLoaded()) {
                fail(session, ERROR_CLIENT);
                return;
            }
            whisper.setLanguage(langToken);
            whisper.setListener(new Whisper.WhisperListener() {
                @Override
                public void onUpdateReceived(String message) {
                    if (message.startsWith("Transcription failed"))
                        handler.post(() -> fail(session, SpeechRecognizer.ERROR_SERVER));
                }

                @Override
                public void onResultReceived(WhisperResult result) {
                    handler.post(() -> finish(session, result));
                }
            });
            recorder.setLevelListener(level -> handler.post(() -> {
                if (current != session || session.processing) return;
                try { callback.rmsChanged(level); }
                catch (RemoteException e) { release(session); }
            }));
            recorder.setListener(message -> handler.post(() -> recordingEvent(session, message)));
            recorder.initVad();
            HapticFeedback.vibrate(this);
            callback.readyForSpeech(new Bundle());
            recorder.start();
        } catch (SecurityException e) {
            Log.w(TAG, "Speech permission error", e);
            fail(session, ERROR_INSUFFICIENT_PERMISSIONS);
        } catch (Exception e) {
            Log.w(TAG, "Speech initialization failed", e);
            fail(session, ERROR_CLIENT);
        }
    }

    private void recordingEvent(Session session, String message) {
        if (current != session || session.processing) return;
        try {
            if (message.equals(Recorder.MSG_RECORDING)) {
                session.speechStarted = true;
                session.callback.beginningOfSpeech();
            } else if (message.equals(Recorder.MSG_RECORDING_DONE)) {
                session.processing = true;
                session.recorder.close();
                HapticFeedback.vibrate(this);
                if (!session.speechStarted) {
                    fail(session, ERROR_SPEECH_TIMEOUT);
                    return;
                }
                session.callback.rmsChanged(-20f);
                session.callback.endOfSpeech();
                session.model.setAction(Whisper.ACTION_TRANSCRIBE);
                session.model.start(session.recorder.getRecordedAudio());
            } else if (message.equals(Recorder.MSG_RECORDING_ERROR)) {
                fail(session, SpeechRecognizer.ERROR_AUDIO);
            }
        } catch (RemoteException e) {
            release(session);
        }
    }

    private void finish(Session session, WhisperResult result) {
        if (current != session) return;
        if (result == null || result.getResult().trim().isEmpty()) {
            fail(session, SpeechRecognizer.ERROR_NO_MATCH);
            return;
        }
        String text = result.getResult();
        if ("zh".equals(result.getLanguage()) && session.simpleChinese)
            text = ZhConverterUtil.toSimple(text);
        Bundle results = new Bundle();
        ArrayList<String> list = new ArrayList<>();
        list.add(text.trim());
        results.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, list);

        // Detach before notifying the client (which may immediately cancel/destroy).
        release(session);
        try { session.callback.results(results); }
        catch (RemoteException e) { Log.w(TAG, "Result callback disconnected", e); }
    }

    private void fail(Session session, int code) {
        if (current != session) return;
        release(session);
        reportError(session.callback, code);
    }

    private void reportError(Callback callback, int code) {
        try { callback.error(code); }
        catch (RemoteException e) { Log.w(TAG, "Error callback disconnected", e); }
    }

    private void release(Session session) {
        if (current != session) return;
        current = null;
        session.recorder.close();
        session.model.dispose();
    }

    @Override
    protected void onCancel(Callback callback) {
        if (current != null && current.callback == callback) release(current);
    }

    @Override
    protected void onStopListening(Callback callback) {
        if (current != null && current.callback == callback && !current.processing)
            current.recorder.requestStop();
    }

    @Override
    public void onDestroy() {
        if (current != null) release(current);
        super.onDestroy();
    }
}
