package com.rgrcommunity.radio;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothProfile;
import android.net.Uri;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {
    private static final int REQUEST_RECORD_AUDIO = 10;
    private static final int NATIVE_RECORD_AUDIO_RATE = 16000;
    private static final int NATIVE_RECORD_AUDIO_CHUNK_SAMPLES = 2048;
    private static final String APP_ORIGIN = "https://appassets.androidplatform.net";

    private WebView webView;
    private PermissionRequest pendingWebPermission;
    private MediaSession mediaSession;
    private long lastHandledMediaKeyDownTime = -1;
    private AudioManager audioManager;
    private final AudioManager.OnAudioFocusChangeListener audioFocusListener =
            focusChange -> { };
    private volatile boolean scanningPttKey;
    private volatile int mappedPttKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private final AtomicInteger micCaptureGeneration = new AtomicInteger();
    private volatile AudioRecord nativeMicRecorder;
    private volatile Thread nativeMicThread;
    private volatile boolean nativeMicCapturing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        mappedPttKeyCode = getPreferences(MODE_PRIVATE)
                .getInt("side_ptt_key_code", KeyEvent.KEYCODE_UNKNOWN);

        webView = new WebView(this);
        webView.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        webView.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setMediaPlaybackRequiresUserGesture(false);
        webView.addJavascriptInterface(new RadioBridge(), "AndroidRadio");

        WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                android.webkit.WebResourceResponse response =
                        assetLoader.shouldInterceptRequest(request.getUrl());
                return response != null ? response : super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                return !"https".equals(url.getScheme())
                        || !"appassets.androidplatform.net".equals(url.getAuthority());
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handleWebPermissionRequest(request));
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                if (pendingWebPermission == request) pendingWebPermission = null;
            }
        });

        setContentView(webView);
        webView.loadUrl(APP_ORIGIN + "/assets/index.html");
        activateHeadsetButtonSession();
    }

    private void activateHeadsetButtonSession() {
        mediaSession = new MediaSession(this, "RGR-PTT");
        mediaSession.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                        | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public boolean onMediaButtonEvent(Intent intent) {
                KeyEvent event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event != null && isPttKey(event.getKeyCode())) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN
                            && event.getRepeatCount() == 0) {
                        handleHeadsetPttKey(event);
                    }
                    return true;
                }
                return super.onMediaButtonEvent(intent);
            }
        });
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PAUSED, 0, 0)
                .build());
        mediaSession.setActive(true);
    }

    private boolean isPttKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_HEADSETHOOK
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE;
    }

    private void handleHeadsetPttKey(KeyEvent event) {
        if (event.getDownTime() == lastHandledMediaKeyDownTime) return;
        lastHandledMediaKeyDownTime = event.getDownTime();
        if (webView == null) return;
        webView.post(() -> webView.evaluateJavascript(
                "if (typeof window.togglePttFromHeadset === 'function') "
                        + "window.togglePttFromHeadset();",
                null));
    }

    private void handleSidePttKey(KeyEvent event) {
        if (event.getDownTime() == lastHandledMediaKeyDownTime) return;
        lastHandledMediaKeyDownTime = event.getDownTime();
        if (webView == null) return;
        webView.post(() -> webView.evaluateJavascript(
                "if (typeof window.togglePttFromHeadset === 'function') "
                        + "window.togglePttFromHeadset();",
                null));
    }

    private boolean isScannableKey(int keyCode) {
        return keyCode != KeyEvent.KEYCODE_UNKNOWN
                && keyCode != KeyEvent.KEYCODE_BACK
                && keyCode != KeyEvent.KEYCODE_HOME
                && keyCode != KeyEvent.KEYCODE_MENU
                && keyCode != KeyEvent.KEYCODE_POWER;
    }

    private void setAudioCommunicationMode(boolean enabled) {
        if (audioManager == null) return;
        if (enabled) {
            audioManager.requestAudioFocus(audioFocusListener, AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN);
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);

            boolean wiredHeadset = audioManager.isWiredHeadsetOn();
            boolean bluetoothHeadset = isBluetoothHeadsetConnected();
            if (wiredHeadset) {
                audioManager.setBluetoothScoOn(false);
                audioManager.setSpeakerphoneOn(false);
            } else if (bluetoothHeadset && audioManager.isBluetoothScoAvailableOffCall()) {
                audioManager.setSpeakerphoneOn(false);
                audioManager.startBluetoothSco();
                audioManager.setBluetoothScoOn(true);
            } else {
                audioManager.setBluetoothScoOn(false);
                audioManager.setSpeakerphoneOn(true);
            }
        } else {
            audioManager.stopBluetoothSco();
            audioManager.setBluetoothScoOn(false);
            audioManager.setSpeakerphoneOn(false);
            audioManager.setMode(AudioManager.MODE_NORMAL);
            audioManager.abandonAudioFocus(audioFocusListener);
        }
    }

    private boolean isBluetoothHeadsetConnected() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            return adapter != null
                    && adapter.getProfileConnectionState(BluetoothProfile.HEADSET)
                    == BluetoothProfile.STATE_CONNECTED;
        } catch (SecurityException exception) {
            return false;
        }
    }

    private void onPttKeyScanned(int keyCode) {
        scanningPttKey = false;
        mappedPttKeyCode = keyCode;
        getPreferences(MODE_PRIVATE).edit()
                .putInt("side_ptt_key_code", keyCode)
                .apply();
        String label = KeyEvent.keyCodeToString(keyCode);
        if (webView != null) {
            webView.post(() -> webView.evaluateJavascript(
                    "if (typeof window.onNativePttKeyScanned === 'function') "
                            + "window.onNativePttKeyScanned("
                            + keyCode + ", " + org.json.JSONObject.quote(label) + ");",
                    null));
        }
    }

    private boolean hasRecordAudioPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private synchronized boolean startNativeMicCapture() {
        if (nativeMicCapturing && nativeMicRecorder != null
                && nativeMicRecorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            return true;
        }
        if (!hasRecordAudioPermission()) {
            postNativeMicError("Izin mikrofon Android belum diberikan.");
            return false;
        }

        stopNativeMicCapture();
        int minBufferBytes = AudioRecord.getMinBufferSize(
                NATIVE_RECORD_AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBufferBytes <= 0) {
            postNativeMicError("Perangkat tidak mendukung input audio 16 kHz.");
            return false;
        }

        int bufferBytes = Math.max(minBufferBytes, NATIVE_RECORD_AUDIO_CHUNK_SAMPLES * 4);
        AudioRecord recorder = createAudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, bufferBytes);
        if (recorder == null) {
            recorder = createAudioRecord(MediaRecorder.AudioSource.MIC, bufferBytes);
        }
        if (recorder == null) {
            postNativeMicError("Android gagal membuka mikrofon. Tutup aplikasi lain yang memakai mic.");
            return false;
        }

        try {
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                recorder.release();
                postNativeMicError("Android tidak memulai perekaman mikrofon.");
                return false;
            }
        } catch (IllegalStateException exception) {
            recorder.release();
            postNativeMicError("Mikrofon tidak dapat dimulai: " + exception.getMessage());
            return false;
        }

        final AudioRecord activeRecorder = recorder;
        final int generation = micCaptureGeneration.incrementAndGet();
        nativeMicRecorder = activeRecorder;
        nativeMicCapturing = true;
        nativeMicThread = new Thread(() -> captureMicrophone(activeRecorder, generation),
                "RGR-Native-Microphone");
        nativeMicThread.start();
        return true;
    }

    private AudioRecord createAudioRecord(int source, int bufferBytes) {
        AudioRecord recorder = null;
        try {
            recorder = new AudioRecord(
                    source,
                    NATIVE_RECORD_AUDIO_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes);
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                recorder.release();
                return null;
            }
            return recorder;
        } catch (IllegalArgumentException | SecurityException exception) {
            if (recorder != null) recorder.release();
            return null;
        }
    }

    private void captureMicrophone(AudioRecord recorder, int generation) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        short[] samples = new short[NATIVE_RECORD_AUDIO_CHUNK_SAMPLES];
        try {
            while (nativeMicCapturing && generation == micCaptureGeneration.get()) {
                int count = recorder.read(samples, 0, samples.length);
                if (count > 0) {
                    byte[] pcm = new byte[count * 2];
                    for (int i = 0; i < count; i++) {
                        pcm[i * 2] = (byte) (samples[i] & 0xff);
                        pcm[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xff);
                    }
                    postNativeMicSamples(Base64.encodeToString(pcm, Base64.NO_WRAP));
                } else if (count < 0 && nativeMicCapturing) {
                    postNativeMicError("Android gagal membaca audio mikrofon (" + count + ").");
                    break;
                }
            }
        } finally {
            if (generation == micCaptureGeneration.get()) nativeMicCapturing = false;
        }
    }

    private void postNativeMicSamples(String base64Pcm) {
        WebView view = webView;
        if (view == null) return;
        view.post(() -> {
            if (webView != view) return;
            view.evaluateJavascript(
                    "if (typeof window.onNativeMicSamples === 'function') "
                            + "window.onNativeMicSamples("
                            + org.json.JSONObject.quote(base64Pcm) + ", "
                            + NATIVE_RECORD_AUDIO_RATE + ");",
                    null);
        });
    }

    private void postNativeMicError(String message) {
        WebView view = webView;
        if (view == null) return;
        view.post(() -> {
            if (webView != view) return;
            view.evaluateJavascript(
                    "if (typeof window.onNativeMicError === 'function') "
                            + "window.onNativeMicError("
                            + org.json.JSONObject.quote(message) + ");",
                    null);
        });
    }

    private synchronized void stopNativeMicCapture() {
        nativeMicCapturing = false;
        micCaptureGeneration.incrementAndGet();
        AudioRecord recorder = nativeMicRecorder;
        nativeMicRecorder = null;
        Thread captureThread = nativeMicThread;
        nativeMicThread = null;

        if (recorder != null) {
            try {
                if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop();
                }
            } catch (IllegalStateException ignored) {
                // The recorder can already be stopped if Android revoked the input.
            }
        }
        if (captureThread != null && captureThread != Thread.currentThread()) {
            try {
                captureThread.join(250);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
        if (recorder != null) recorder.release();
    }

    private final class RadioBridge {
        @JavascriptInterface
        public void setAudioCommunicationMode(boolean enabled) {
            runOnUiThread(() -> MainActivity.this.setAudioCommunicationMode(enabled));
        }

        @JavascriptInterface
        public boolean hasRecordAudioPermission() {
            return MainActivity.this.hasRecordAudioPermission();
        }

        @JavascriptInterface
        public boolean startNativeMicCapture() {
            return MainActivity.this.startNativeMicCapture();
        }

        @JavascriptInterface
        public void stopNativeMicCapture() {
            MainActivity.this.stopNativeMicCapture();
        }

        @JavascriptInterface
        public boolean beginPttKeyScan() {
            scanningPttKey = true;
            return true;
        }

        @JavascriptInterface
        public void cancelPttKeyScan() {
            scanningPttKey = false;
        }

        @JavascriptInterface
        public int getPttKeyCode() {
            return mappedPttKeyCode;
        }

        @JavascriptInterface
        public void clearPttKeyCode() {
            scanningPttKey = false;
            mappedPttKeyCode = KeyEvent.KEYCODE_UNKNOWN;
            getPreferences(MODE_PRIVATE).edit().remove("side_ptt_key_code").apply();
        }
    }

    private void handleWebPermissionRequest(PermissionRequest request) {
        boolean requestsAudio = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) {
                requestsAudio = true;
            } else {
                request.deny();
                return;
            }
        }

        if (!requestsAudio || !APP_ORIGIN.equals(request.getOrigin().toString())) {
            request.deny();
            return;
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            request.grant(new String[] { PermissionRequest.RESOURCE_AUDIO_CAPTURE });
            return;
        }

        pendingWebPermission = request;
        requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO },
                REQUEST_RECORD_AUDIO);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (scanningPttKey && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0 && isScannableKey(keyCode)) {
            onPttKeyScanned(keyCode);
            return true;
        }
        if (mappedPttKeyCode != KeyEvent.KEYCODE_UNKNOWN && keyCode == mappedPttKeyCode) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                handleSidePttKey(event);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isPttKey(keyCode)) {
            if (event.getRepeatCount() == 0) handleHeadsetPttKey(event);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (isPttKey(keyCode)) return true;
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_RECORD_AUDIO || pendingWebPermission == null) return;

        if (grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            pendingWebPermission.grant(
                    new String[] { PermissionRequest.RESOURCE_AUDIO_CAPTURE });
        } else {
            pendingWebPermission.deny();
        }
        pendingWebPermission = null;
    }

    @Override
    public void onBackPressed() {
        if (webView != null) {
            webView.evaluateJavascript(
                    "if (typeof stopTx === 'function') stopTx();", null);
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        stopNativeMicCapture();
        setAudioCommunicationMode(false);
        if (pendingWebPermission != null) {
            pendingWebPermission.deny();
            pendingWebPermission = null;
        }
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
