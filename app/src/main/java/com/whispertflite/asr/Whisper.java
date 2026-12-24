package com.whispertflite.asr;

import android.content.Context;
import android.util.Log;

import com.whispertflite.engine.WhisperEngine;
import com.whispertflite.engine.WhisperEngineJava;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

public class Whisper {

    public interface WhisperListener {
        void onUpdateReceived(String message);
        void onResultReceived(WhisperResult result);
    }

    private static final String TAG = "Whisper";
    public static final String MSG_PROCESSING = "Processing...";
    public static final String MSG_PROCESSING_DONE = "Processing done...!";

    public static final Action ACTION_TRANSCRIBE = Action.TRANSCRIBE;
    public static final Action ACTION_TRANSLATE = Action.TRANSLATE;
    private String currentModelPath = "";

    public enum Action {
        TRANSLATE, TRANSCRIBE
    }

    private final AtomicBoolean mInProgress = new AtomicBoolean(false);

    private final WhisperEngine mWhisperEngine;
    private Action mAction;
    private int mLangToken = -1;
    private WhisperListener mUpdateListener;

    private final Lock taskLock = new ReentrantLock();
    private final Condition hasTask = taskLock.newCondition();
    private volatile boolean taskAvailable = false;
    private volatile boolean disposed = false;
    private byte[] taskAudio;

    public Whisper(Context context) {
        this.mWhisperEngine = new WhisperEngineJava(context);

        // Start thread for RecordBuffer transcription
        Thread threadProcessRecordBuffer = new Thread(this::processRecordBufferLoop);
        threadProcessRecordBuffer.start();

    }

    public void setListener(WhisperListener listener) {
        this.mUpdateListener = listener;
    }

    public void loadModel(File modelPath, File vocabPath, boolean isMultilingual) {
        loadModel(modelPath.getAbsolutePath(), vocabPath.getAbsolutePath(), isMultilingual);
        currentModelPath = modelPath.getAbsolutePath();
    }

    public void loadModel(String modelPath, String vocabPath, boolean isMultilingual) {
        try {
            mWhisperEngine.initialize(modelPath, vocabPath, isMultilingual);
        } catch (IOException e) {
            Log.e(TAG, "Error initializing model...", e);
            sendUpdate("Model initialization failed");
        }
    }

    public boolean isModelLoaded() { return mWhisperEngine.isInitialized(); }

    public String getCurrentModelPath(){
        return currentModelPath;
    }

    public void unloadModel() {
        mWhisperEngine.deinitialize();
        currentModelPath = "";
    }

    public void setAction(Action action) {
        this.mAction = action;
    }

    public void setLanguage(int language){
        this.mLangToken = language;
    }

    public void start() {
        start(RecordBuffer.getOutputBuffer());
    }

    public void start(byte[] audio) {
        if (disposed || !mInProgress.compareAndSet(false, true)) {
            Log.d(TAG, "Execution is already in progress...");
            return;
        }
        taskLock.lock();
        try {
            if (disposed) {
                mInProgress.set(false);
                return;
            }
            taskAudio = audio;
            taskAvailable = true;
            hasTask.signal();
        } finally {
            taskLock.unlock();
        }
    }

    public void stop() {
        mInProgress.set(false);
    }

    public boolean isInProgress() {
        return mInProgress.get();
    }

    // Permanent shutdown. The worker owns final model disposal, so a cancellation
    // never closes the native interpreter while inference is running.
    public void dispose() {
        taskLock.lock();
        try {
            disposed = true;
            taskAvailable = false;
            taskAudio = null;
            hasTask.signal();
        } finally {
            taskLock.unlock();
        }
    }

    private void processRecordBufferLoop() {
        try {
            while (true) {
                byte[] audio;
                taskLock.lock();
                try {
                    while (!taskAvailable && !disposed) hasTask.await();
                    if (disposed) return;
                    audio = taskAudio;
                    taskAudio = null;
                    taskAvailable = false;
                } finally {
                    taskLock.unlock();
                }
                processRecordBuffer(audio);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            mInProgress.set(false);
            unloadModel();
        }
    }

    private void processRecordBuffer(byte[] audio) {
        try {
            if (audio == null) throw new IllegalStateException("No recorded audio");
            long startTime = System.currentTimeMillis();
            sendUpdate(MSG_PROCESSING);
            WhisperResult whisperResult;
            synchronized (mWhisperEngine) {
                if (disposed) return;
                whisperResult = mWhisperEngine.processRecordBuffer(mAction, mLangToken, audio);
            }
            if (!disposed) sendResult(whisperResult);
            Log.d(TAG, "Time Taken for transcription: " + (System.currentTimeMillis() - startTime) + "ms");
            if (!disposed) sendUpdate(MSG_PROCESSING_DONE);
        } catch (Exception e) {
            Log.e(TAG, "Error during transcription", e);
            if (!disposed) sendUpdate("Transcription failed: " + e.getMessage());
        } finally {
            mInProgress.set(false);
        }
    }

    private void sendUpdate(String message) {
        if (mUpdateListener != null) {
            mUpdateListener.onUpdateReceived(message);
        }
    }

    private void sendResult(WhisperResult whisperResult) {
        if (mUpdateListener != null) {
            mUpdateListener.onResultReceived(whisperResult);
        }
    }

}
