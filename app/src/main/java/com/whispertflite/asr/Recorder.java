package com.whispertflite.asr;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;

import androidx.core.app.ActivityCompat;

import com.konovalov.vad.webrtc.Vad;
import com.konovalov.vad.webrtc.VadWebRTC;
import com.konovalov.vad.webrtc.config.FrameSize;
import com.konovalov.vad.webrtc.config.Mode;
import com.konovalov.vad.webrtc.config.SampleRate;

import java.io.ByteArrayOutputStream;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

public class Recorder {

    public interface RecorderListener {
        void onUpdateReceived(String message);
    }

    private static final String TAG = "Recorder";
    public static final String ACTION_STOP = "Stop";
    public static final String ACTION_RECORD = "Record";
    public static final String MSG_RECORDING = "Recording...";
    public static final String MSG_RECORDING_DONE = "Recording done...!";
    public static final String MSG_RECORDING_ERROR = "Recording error...";

    private final Context mContext;
    private final AtomicBoolean mInProgress = new AtomicBoolean(false);

    private RecorderListener mListener;
    private java.util.function.Consumer<Float> levelListener;

    public void setLevelListener(java.util.function.Consumer<Float> listener) {
        levelListener = listener;
    }
    private final Lock lock = new ReentrantLock();
    private final Condition hasTask = lock.newCondition();
    // Used by stop() to wait until recordAudio() finishes and notifies here
    private final Object fileSavedLock = new Object();

    private volatile boolean shouldStartRecording = false;
    private volatile boolean closed = false;
    private volatile byte[] recordedAudio;
    private boolean recordingPending;

    public byte[] getRecordedAudio() { return recordedAudio; }

    public void requestStop() { mInProgress.set(false); }

    public void close() {
        closed = true;
        requestStop();
        lock.lock();
        try { hasTask.signal(); } finally { lock.unlock(); }
    }
    private boolean useVAD = false;
    private VadWebRTC vad = null;
    private static final int VAD_FRAME_SIZE = 480;

    private final Thread workerThread;

    public Recorder(Context context) {
        this.mContext = context;

        // Initialize and start the worker thread
        workerThread = new Thread(this::recordLoop);
        workerThread.start();
    }

    public void setListener(RecorderListener listener) {
        this.mListener = listener;
    }


    public void start() {
        if (closed || !mInProgress.compareAndSet(false, true)) {
            Log.d(TAG, "Recording is already in progress...");
            return;
        }
        lock.lock();
        try {
            Log.d(TAG, "Recording starts now");
            synchronized (fileSavedLock) { recordingPending = true; }
            shouldStartRecording = true;
            hasTask.signal();
        } finally {
            lock.unlock();
        }
    }

    public void initVad(){
        vad = Vad.builder()
                .setSampleRate(SampleRate.SAMPLE_RATE_16K)
                .setFrameSize(FrameSize.FRAME_SIZE_480)
                .setMode(Mode.VERY_AGGRESSIVE)
                .setSilenceDurationMs(800)
                .setSpeechDurationMs(200)
                .build();
        useVAD = true;
        Log.d(TAG, "VAD initialized");
    }


    public void stop() {
        Log.d(TAG, "Recording stopped");
        mInProgress.set(false);

        // Wait for the recording thread to finish
        synchronized (fileSavedLock) {
            try {
                while (recordingPending) fileSavedLock.wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // Restore interrupted status
            }
        }
    }

    public boolean isInProgress() {
        return mInProgress.get();
    }

    private void sendUpdate(String message) {
        if (mListener != null)
            mListener.onUpdateReceived(message);
    }


    private void recordLoop() {
        while (true) {
            lock.lock();
            try {
                while (!shouldStartRecording && !closed) hasTask.await();
                if (!shouldStartRecording && closed) { closeVad(); return; }
                shouldStartRecording = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } finally {
                lock.unlock();
            }

            // Start recording process
            try {
                recordAudio();
            } catch (Exception e) {
                Log.e(TAG, "Recording error...", e);
                sendUpdate(MSG_RECORDING_ERROR);
            } finally {
                closeVad();
                mInProgress.set(false);
                synchronized (fileSavedLock) {
                    recordingPending = false;
                    fileSavedLock.notifyAll();
                }
            }
        }
    }

    private void closeVad() {
        if (vad != null) {
            useVAD = false;
            vad.close();
            vad = null;
        }
    }

    private void recordAudio() {
        if (ActivityCompat.checkSelfPermission(mContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.d(TAG, "AudioRecord permission is not granted");
            sendUpdate(MSG_RECORDING_ERROR);
            return;
        }

        int channels = 1;
        int bytesPerSample = 2;
        int sampleRateInHz = 16000;
        int channelConfig = AudioFormat.CHANNEL_IN_MONO;
        int audioFormat = AudioFormat.ENCODING_PCM_16BIT;
        int audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION;

        int bufferSize = AudioRecord.getMinBufferSize(sampleRateInHz, channelConfig, audioFormat);
        if (bufferSize < VAD_FRAME_SIZE * 2) bufferSize = VAD_FRAME_SIZE * 2;

        AudioManager audioManager = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
        AudioRecord.Builder builder = new AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(new AudioFormat.Builder()
                        .setChannelMask(channelConfig)
                        .setEncoding(audioFormat)
                        .setSampleRate(sampleRateInHz)
                        .build())
                .setBufferSizeInBytes(bufferSize);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setContext(mContext);
        }
        AudioRecord audioRecord = null;
        int bytesForThirtySeconds = sampleRateInHz * bytesPerSample * channels * 30;
        ByteArrayOutputStream outputBuffer = new ByteArrayOutputStream();
        int totalBytesRead = 0;
        try {
            audioManager.startBluetoothSco();
            audioManager.setBluetoothScoOn(true);
            audioRecord = builder.build();
            audioRecord.startRecording();

            byte[] audioData = new byte[bufferSize];
            boolean isSpeech;
            boolean isRecording = false;
            byte[] vadAudioBuffer = new byte[VAD_FRAME_SIZE * 2];  // One frame at 16-bit (480 samples × 2 bytes)

            while (mInProgress.get() && totalBytesRead < bytesForThirtySeconds) { // Save all bytes read up to 30 seconds
                int bytesRead = audioRecord.read(audioData, 0, VAD_FRAME_SIZE * 2);
                if (bytesRead > 0) {
                    outputBuffer.write(audioData, 0, bytesRead);
                    totalBytesRead += bytesRead;
                    if (levelListener != null && bytesRead >= 2) {
                        double sumSquares = 0;
                        for (int i = 0; i + 1 < bytesRead; i += 2) {
                            short sample = (short) ((audioData[i] & 0xff) | (audioData[i + 1] << 8));
                            double normalized = sample / 32768.0;
                            sumSquares += normalized * normalized;
                        }
                        double rms = Math.sqrt(sumSquares / (bytesRead / 2));
                        double dbFS = 20 * Math.log10(Math.max(rms, 1e-6));
                        // Conventional SpeechRecognizer meter range, derived from actual PCM.
                        levelListener.accept((float) Math.max(-2.0, Math.min(10.0, (dbFS + 60.0) / 5.0 - 2.0)));
                    }
                } else {
                    Log.d(TAG, "AudioRecord error, bytes read: " + bytesRead);
                    break;
                }

                if (useVAD){
                    byte[] outputBufferByteArray = outputBuffer.toByteArray();
                    if (outputBufferByteArray.length >= VAD_FRAME_SIZE * 2) {
                        // Always use the last VAD_FRAME_SIZE * 2 bytes (16 bit) from outputBuffer for VAD
                        System.arraycopy(outputBufferByteArray, outputBufferByteArray.length - VAD_FRAME_SIZE * 2, vadAudioBuffer, 0, VAD_FRAME_SIZE * 2);

                        isSpeech = vad.isSpeech(vadAudioBuffer);
                        if (isSpeech) {
                            if (!isRecording) {
                                Log.d(TAG, "VAD Speech detected: recording starts");
                                sendUpdate(MSG_RECORDING);
                            }
                            isRecording = true;
                        } else {
                            if (isRecording) {
                                isRecording = false;
                                mInProgress.set(false);
                            }
                        }
                    }
                } else {
                    if (!isRecording) sendUpdate(MSG_RECORDING);
                    isRecording = true;
                }
            }
            Log.d(TAG, "Total bytes recorded: " + totalBytesRead);

        } finally {
            if (audioRecord != null) {
                try { audioRecord.stop(); } catch (IllegalStateException ignored) { }
                audioRecord.release();
            }
            closeVad();
            audioManager.stopBluetoothSco();
            audioManager.setBluetoothScoOn(false);
        }

        // Save recorded audio data to BufferStore (up to 30 seconds)
        byte[] data = outputBuffer.toByteArray();
        recordedAudio = Arrays.copyOf(data, Math.min(data.length, bytesForThirtySeconds));
        if (!closed) RecordBuffer.setOutputBuffer(recordedAudio);

        if (totalBytesRead > 6400){  //min 0.2s
            sendUpdate(MSG_RECORDING_DONE);
        } else {
            sendUpdate(MSG_RECORDING_ERROR);
        }

    }

}
