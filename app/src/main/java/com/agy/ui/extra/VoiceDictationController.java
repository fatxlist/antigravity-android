package com.agy.ui.extra;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Pure Android SDK voice dictation controller backed by android.speech.SpeechRecognizer
 * with automatic RecognizerIntent activity fallback when on-device SpeechRecognizer
 * service binding is unavailable. Holds exclusive transient AudioFocus for the
 * lifetime of the dictation session so background music stays paused until recognition
 * finishes or is cancelled. Must be driven on the main thread.
 */
public final class VoiceDictationController {

    private static final String TAG = "VoiceDictation";

    public static final int REQUEST_VOICE_DICTATION = 2005;
    public static final int REQUEST_RECORD_AUDIO_DICTATION = 1004;

    private static final String PREFS_NAME = "agy_prefs";
    public static final String PREF_DICTATION_LANG = "voice_dictation_lang";
    public static final String PREF_DICTATION_OFFLINE = "voice_dictation_offline";

    public interface Listener {
        void onVoiceText(String text, boolean isFinal);
        void onDictationStateChanged(boolean listening, String error);
    }

    private final Activity activity;
    private final Listener listener;
    private final AudioManager audioManager;

    private SpeechRecognizer speechRecognizer;
    private AudioFocusRequest audioFocusRequest;
    private boolean hasAudioFocus = false;
    private boolean listening = false;
    private boolean pendingStartAfterPermission = false;
    private boolean readyForSpeech = false;
    private boolean fallbackAttemptedForSession = false;
    private int sessionSeq = 0;

    // Passive focus listener: transient focus grabs by RecognitionService or notifications
    // must not cancel dictation, and holding exclusive transient focus keeps music paused
    // on Android's MediaFocusControl stack until we explicitly abandon it.
    private final AudioManager.OnAudioFocusChangeListener focusChangeListener =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                    Log.d(TAG, "dictation audio focus change: " + focusChange);
                }
            };

    public VoiceDictationController(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        this.audioManager = activity != null
                ? (AudioManager) activity.getApplicationContext().getSystemService(Context.AUDIO_SERVICE)
                : null;
    }

    public boolean isListening() {
        return listening;
    }

    public static String getPreferredLanguage(Context context) {
        if (context == null) {
            return "";
        }
        try {
            String lang = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(PREF_DICTATION_LANG, "");
            return lang != null ? lang.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static void setPreferredLanguage(Context context, String langTag) {
        if (context == null) {
            return;
        }
        String clean = langTag != null ? langTag.trim() : "";
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(PREF_DICTATION_LANG, clean).apply();
    }

    public static boolean isPreferOffline(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(PREF_DICTATION_OFFLINE, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void setPreferOffline(Context context, boolean preferOffline) {
        if (context == null) {
            return;
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_DICTATION_OFFLINE, preferOffline).apply();
    }

    public boolean start() {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        if (!hasRecordAudioPermission()) {
            pendingStartAfterPermission = true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                activity.requestPermissions(
                        new String[]{Manifest.permission.RECORD_AUDIO},
                        REQUEST_RECORD_AUDIO_DICTATION);
                return true;
            }
            return false;
        }
        return startInternal();
    }

    public void onRecordAudioPermissionResult(boolean granted) {
        if (!pendingStartAfterPermission) {
            return;
        }
        pendingStartAfterPermission = false;
        if (granted) {
            startInternal();
        } else {
            listening = false;
            abandonDictationAudioFocus();
            notifyState(false, "permission_denied");
        }
    }

    public boolean stop() {
        pendingStartAfterPermission = false;
        sessionSeq++;
        boolean wasListening = listening;
        listening = false;
        if (speechRecognizer != null) {
            try {
                speechRecognizer.stopListening();
            } catch (Throwable t) {
                try {
                    speechRecognizer.cancel();
                } catch (Throwable ignored) {
                }
            }
            // Release recognizer immediately so rapid restart never hits ERROR_RECOGNIZER_BUSY.
            if (!readyForSpeech) {
                destroyRecognizerQuietly();
            }
        }
        abandonDictationAudioFocus();
        if (wasListening) {
            notifyState(false, null);
        }
        return true;
    }

    public boolean handleActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_VOICE_DICTATION) {
            return false;
        }
        sessionSeq++;
        listening = false;
        abandonDictationAudioFocus();
        if (resultCode == Activity.RESULT_OK && data != null) {
            ArrayList<String> matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            String best = firstNonEmpty(matches);
            if (best != null && listener != null) {
                listener.onVoiceText(best, true);
            }
            notifyState(false, null);
        } else {
            notifyState(false, "cancelled");
        }
        return true;
    }

    public void destroy() {
        pendingStartAfterPermission = false;
        sessionSeq++;
        listening = false;
        destroyRecognizerQuietly();
        abandonDictationAudioFocus();
    }

    private boolean startInternal() {
        if (listening) {
            stop();
        }
        final int currentSession = ++sessionSeq;
        readyForSpeech = false;
        fallbackAttemptedForSession = false;
        requestDictationAudioFocus();
        Intent intent = buildRecognizerIntent();
        if (SpeechRecognizer.isRecognitionAvailable(activity)) {
            try {
                ensureRecognizer();
                listening = true;
                notifyState(true, null);
                speechRecognizer.startListening(intent);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "SpeechRecognizer.startListening failed, trying intent fallback: " + t.getMessage());
                listening = false;
                destroyRecognizerQuietly();
            }
        }
        if (currentSession != sessionSeq) {
            return false;
        }
        fallbackAttemptedForSession = true;
        return startIntentFallback(intent);
    }

    private boolean startIntentFallback(Intent intent) {
        try {
            intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to Antigravity");
            requestDictationAudioFocus();
            listening = true;
            notifyState(true, null);
            activity.startActivityForResult(intent, REQUEST_VOICE_DICTATION);
            return true;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "No speech recognition activity installed");
            listening = false;
            abandonDictationAudioFocus();
            notifyState(false, "unavailable");
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "RecognizerIntent fallback failed: " + t.getMessage());
            listening = false;
            abandonDictationAudioFocus();
            notifyState(false, "unavailable");
            return false;
        }
    }

    private void ensureRecognizer() {
        if (speechRecognizer != null) {
            return;
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(activity);
        speechRecognizer.setRecognitionListener(new RecognitionListener() {
            private final int boundSession = sessionSeq;

            private boolean isStale() {
                return boundSession != sessionSeq;
            }

            @Override
            public void onReadyForSpeech(Bundle params) {
                if (isStale()) {
                    return;
                }
                readyForSpeech = true;
                listening = true;
                notifyState(true, null);
            }

            @Override
            public void onBeginningOfSpeech() {
            }

            @Override
            public void onRmsChanged(float rmsdB) {
            }

            @Override
            public void onBufferReceived(byte[] buffer) {
            }

            @Override
            public void onEndOfSpeech() {
            }

            @Override
            public void onError(int error) {
                if (isStale()) {
                    return;
                }
                listening = false;
                String code = mapError(error);
                Log.w(TAG, "SpeechRecognizer error=" + error + " (" + code + ")");
                boolean resetRecognizer = error == SpeechRecognizer.ERROR_CLIENT
                        || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        || error == SpeechRecognizer.ERROR_AUDIO
                        || error == SpeechRecognizer.ERROR_SERVER;
                if (resetRecognizer) {
                    destroyRecognizerQuietly();
                }
                boolean canFallback = !readyForSpeech && !fallbackAttemptedForSession
                        && (error == SpeechRecognizer.ERROR_CLIENT
                        || error == SpeechRecognizer.ERROR_SERVER
                        || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        || error == SpeechRecognizer.ERROR_AUDIO
                        || (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                        && hasRecordAudioPermission()));
                if (canFallback) {
                    fallbackAttemptedForSession = true;
                    destroyRecognizerQuietly();
                    Log.i(TAG, "SpeechRecognizer failed before ready (" + code + "), launching RecognizerIntent fallback");
                    // Keep AudioFocus held across fallback so music does not unpause in between.
                    startIntentFallback(buildRecognizerIntent());
                    return;
                }
                abandonDictationAudioFocus();
                notifyState(false, code);
            }

            @Override
            public void onResults(Bundle results) {
                if (isStale()) {
                    return;
                }
                listening = false;
                abandonDictationAudioFocus();
                String best = extractBest(results);
                if (best != null && listener != null) {
                    listener.onVoiceText(best, true);
                }
                notifyState(false, null);
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                if (isStale()) {
                    return;
                }
                String partial = extractBest(partialResults);
                if (partial != null && listener != null) {
                    listener.onVoiceText(partial, false);
                }
            }

            @Override
            public void onEvent(int eventType, Bundle params) {
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void requestDictationAudioFocus() {
        if (audioManager == null || hasAudioFocus) {
            return;
        }
        try {
            int res;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                audioFocusRequest = new AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(false)
                        .setWillPauseWhenDucked(true)
                        .setOnAudioFocusChangeListener(focusChangeListener)
                        .build();
                res = audioManager.requestAudioFocus(audioFocusRequest);
            } else {
                res = audioManager.requestAudioFocus(
                        focusChangeListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE);
            }
            hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
            if (!hasAudioFocus) {
                Log.w(TAG, "dictation audio focus not granted: result=" + res);
            }
        } catch (Throwable t) {
            Log.w(TAG, "requestDictationAudioFocus failed: " + t.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void abandonDictationAudioFocus() {
        if (audioManager == null || !hasAudioFocus) {
            audioFocusRequest = null;
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
                audioManager.abandonAudioFocusRequest(audioFocusRequest);
            } else {
                audioManager.abandonAudioFocus(focusChangeListener);
            }
        } catch (Throwable t) {
            Log.w(TAG, "abandonDictationAudioFocus failed: " + t.getMessage());
        } finally {
            hasAudioFocus = false;
            audioFocusRequest = null;
        }
    }

    private void destroyRecognizerQuietly() {
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
            } catch (Throwable ignored) {
            }
            try {
                speechRecognizer.destroy();
            } catch (Throwable ignored) {
            }
            speechRecognizer = null;
        }
    }

    private Intent buildRecognizerIntent() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.getPackageName());
        String preferredLang = getPreferredLanguage(activity);
        String langTag = preferredLang.isEmpty() ? Locale.getDefault().toLanguageTag() : preferredLang;
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag);
        if (isPreferOffline(activity) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        }
        return intent;
    }

    private boolean hasRecordAudioPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void notifyState(boolean isListening, String error) {
        if (listener != null) {
            listener.onDictationStateChanged(isListening, error);
        }
    }

    private static String extractBest(Bundle bundle) {
        if (bundle == null) {
            return null;
        }
        return firstNonEmpty(bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION));
    }

    private static String firstNonEmpty(ArrayList<String> list) {
        if (list == null) {
            return null;
        }
        for (String item : list) {
            if (item != null && !item.trim().isEmpty()) {
                return item.trim();
            }
        }
        return null;
    }

    private static String mapError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_AUDIO:
                return "audio";
            case SpeechRecognizer.ERROR_CLIENT:
                return "client";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "permission_denied";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "network";
            case SpeechRecognizer.ERROR_NO_MATCH:
                return "no_match";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "busy";
            case SpeechRecognizer.ERROR_SERVER:
                return "server";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "speech_timeout";
            default:
                return "error_" + error;
        }
    }
}
