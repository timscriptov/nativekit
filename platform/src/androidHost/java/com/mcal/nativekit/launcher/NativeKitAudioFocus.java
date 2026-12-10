package com.mcal.nativekit.launcher;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import java.util.HashMap;
import java.util.Map;

final class NativeKitAudioFocus {
    interface Change { void changed(long token, int change); }
    private final AudioManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Change change;
    private final Map<Long, AudioFocusRequest> requests = new HashMap<>();
    NativeKitAudioFocus(Context context, Change change) {
        manager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        this.change = change;
    }
    int request(long token, boolean recording) {
        if (manager == null || token <= 0 || requests.containsKey(token)) return -1;
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(recording ? AudioAttributes.USAGE_VOICE_COMMUNICATION : AudioAttributes.USAGE_MEDIA)
                .setContentType(recording ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MUSIC).build();
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes).setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(value -> { if (requests.containsKey(token)) change.changed(token, value); }, main).build();
        requests.put(token, request);
        int result;
        try { result = manager.requestAudioFocus(request); }
        catch (RuntimeException error) { requests.remove(token); throw error; }
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return 1;
        if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) return 0;
        requests.remove(token); return -1;
    }
    void abandon(long token) {
        AudioFocusRequest request = requests.remove(token);
        if (request != null && manager != null) manager.abandonAudioFocusRequest(request);
    }
    void close() { for (Long token : requests.keySet().toArray(new Long[0])) abandon(token); }
}
