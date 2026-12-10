package com.mcal.nativekit.launcher;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** The SDK owns runtime permission dialogs; camera/audio I/O stay in the native driver. */
final class NativeKitCapturePermissions {
    interface Result { void complete(long token, int granted, int blocked, int error); }
    private static final String[] NAMES = { Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS" };
    // Never reuse a result code within this process, including after Activity recreation.
    private static final AtomicInteger NEXT_CODE = new AtomicInteger(0x4c00);
    private final Activity activity;
    private final Result result;
    private final NativeKitPermissionQueue queue = new NativeKitPermissionQueue();
    private boolean active, closed;

    NativeKitCapturePermissions(Activity activity, Result result) { this.activity = activity; this.result = result; }
    int declared() {
        try {
            PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), PackageManager.GET_PERMISSIONS);
            int mask = 0;
            if (info.requestedPermissions != null) for (String name : info.requestedPermissions)
                for (int i = 0; i < NAMES.length; i++) if (NAMES[i].equals(name)) mask |= 1 << i;
            return mask;
        } catch (PackageManager.NameNotFoundException impossible) { throw new IllegalStateException(impossible); }
    }
    int features() {
        PackageManager manager = activity.getPackageManager();
        int value = manager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ? 1 : 0;
        if (manager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)) value |= 2;
        if (manager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) value |= 4;
        if (manager.hasSystemFeature(PackageManager.FEATURE_CAMERA)) value |= 8;
        return value | declared() << 16;
    }
    int granted(int mask) {
        int granted = 0;
        for (int i = 0; i < NAMES.length; i++) if ((mask & 1 << i) != 0 &&
                activity.checkSelfPermission(NAMES[i]) == PackageManager.PERMISSION_GRANTED) granted |= 1 << i;
        return granted;
    }
    void request(long token, int mask) {
        if (!active || closed) { result.complete(token, 0, 0, 1); return; }
        if ((declared() & mask) != mask) { result.complete(token, 0, 0, 2); return; }
        queue.add(token, mask); pump();
    }
    private void pump() {
        NativeKitPermissionQueue.Request request;
        while ((request = queue.next()) != null) {
            int granted = granted(request.mask);
            if (granted == request.mask) {
                queue.complete(0); result.complete(request.token, granted, 0, 0); continue;
            }
            int code = NEXT_CODE.getAndIncrement();
            if (code > 0x7fff) { queue.complete(0); result.complete(request.token, 0, 0, 3); continue; }
            request.code = code;
            List<String> names = new ArrayList<>();
            for (int i = 0; i < NAMES.length; i++) if (((request.mask & ~granted) & 1 << i) != 0) names.add(NAMES[i]);
            try { activity.requestPermissions(names.toArray(new String[0]), code); }
            catch (RuntimeException error) { queue.complete(code); result.complete(request.token, 0, 0, 3); continue; }
            return;
        }
    }
    boolean result(int code, String[] names, int[] grants) {
        NativeKitPermissionQueue.Request request = queue.complete(code);
        if (request == null) return false;
        if (!request.cancelled && !closed) {
            int granted = granted(request.mask), blocked = 0;
            if (grants.length != 0) for (int i = 0; i < NAMES.length; i++)
                if (((request.mask & ~granted) & 1 << i) != 0 && !activity.shouldShowRequestPermissionRationale(NAMES[i])) blocked |= 1 << i;
            result.complete(request.token, granted, blocked, grants.length == 0 ? 1 : 0);
        }
        pump(); return true;
    }
    void cancel(long token) { queue.cancel(token); pump(); }
    void active(boolean value) {
        active = value && !closed;
        for (NativeKitPermissionQueue.Request request : queue.active(active)) result.complete(request.token, 0, 0, 1);
        if (active) pump();
    }
    void close() {
        closed = true; active = false;
        for (NativeKitPermissionQueue.Request request : queue.close()) result.complete(request.token, 0, 0, 1);
    }
}
