package com.mcal.nativekit.launcher;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
import android.view.View;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Copies provider streams to private cache files before transferring ownership to native code. */
final class NativeKitDocumentPicker {
    interface Result {
        void file(long token, String path, String name, String mime);
        void complete(long token, int result);
        void closed();
    }
    private static final int REQUEST = 0x4b01;
    private static final int MAX_FILES = 16;
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private final Activity activity;
    private final Result result;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    // Provider close may block. It must not block either the UI or the copy worker it unblocks.
    private final ExecutorService canceller = Executors.newSingleThreadExecutor();
    private Request current;
    private int cancellationCloses;
    private boolean closed;
    private static final class Request {
        final long token;
        volatile boolean cancelled;
        boolean copying;
        volatile InputStream stream;
        DragAndDropPermissions dragPermissions;
        Request(long token) { this.token = token; }
        boolean cancel(ExecutorService canceller, Handler main, Runnable finished) {
            if (cancelled) return false;
            cancelled = true;
            InputStream value = stream;
            if (value == null) return false;
            canceller.execute(() -> {
                try { value.close(); } catch (Exception ignored) { }
                finally { main.post(finished); }
            });
            return true;
        }
    }
    private static final class Item {
        final File file;
        final String name, mime;
        Item(File file, String name, String mime) { this.file = file; this.name = name; this.mime = mime; }
    }
    NativeKitDocumentPicker(Activity activity, Result result) {
        this.activity = activity; this.result = result;
        activity.getWindow().getDecorView().setOnDragListener(this::drag);
    }
    private boolean drag(View view, DragEvent event) {
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED:
                return event.getClipDescription() != null;
            case DragEvent.ACTION_DROP:
                if (closed || current != null || cancellationCloses != 0 || event.getClipData() == null) return false;
                List<Uri> uris = new ArrayList<>();
                ClipData clip = event.getClipData();
                if (clip.getItemCount() > MAX_FILES) return false;
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri uri = clip.getItemAt(i).getUri();
                    if (uri == null) return false;
                    uris.add(uri);
                }
                if (uris.isEmpty()) return false;
                Request request = new Request(0); request.copying = true;
                try { request.dragPermissions = activity.requestDragAndDropPermissions(event); }
                catch (RuntimeException error) { return false; }
                current = request; worker.execute(() -> copy(request, uris)); return true;
            default: return true;
        }
    }
    void request(long token, boolean multiple, String[] types) {
        if (closed || current != null || cancellationCloses != 0 || token <= 0) throw new IllegalStateException("Picker is unavailable or busy");
        Request request = new Request(token); current = request;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(types.length == 1 ? types[0] : "*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
        if (types.length > 1) intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
        try { activity.startActivityForResult(intent, REQUEST); }
        catch (RuntimeException error) { current = null; throw error; }
    }
    boolean result(int code, int outcome, Intent data) {
        if (code != REQUEST) return false;
        Request request = current;
        if (request == null || closed) return true;
        if (request.cancelled) { current = null; return true; }
        if (outcome != Activity.RESULT_OK || data == null) { current = null; result.complete(request.token, 0); return true; }
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        if (uris.isEmpty() || uris.size() > MAX_FILES || uris.contains(null)) {
            current = null; result.complete(request.token, 2); return true;
        }
        request.copying = true;
        worker.execute(() -> copy(request, uris));
        return true;
    }
    private void copy(Request request, List<Uri> uris) {
        List<Item> items = new ArrayList<>();
        int status = 0;
        long total = 0;
        try {
            byte[] buffer = new byte[64 * 1024];
            for (Uri uri : uris) {
                if (request.cancelled) throw new InterruptedException();
                String name = "file", mime = activity.getContentResolver().getType(uri);
                try (Cursor cursor = activity.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
                }
                File file = File.createTempFile("nativekit-picker-", ".tmp", activity.getCacheDir());
                items.add(new Item(file, name, mime));
                try (InputStream input = activity.getContentResolver().openInputStream(uri);
                     FileOutputStream output = new FileOutputStream(file)) {
                    if (input == null) throw new IllegalStateException("Provider did not open the document");
                    request.stream = input;
                    if (request.cancelled) throw new InterruptedException();
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (request.cancelled) throw new InterruptedException();
                        total += count;
                        if (total > MAX_BYTES) throw new IllegalStateException("Selected documents exceed their byte limit");
                        output.write(buffer, 0, count);
                    }
                } finally { request.stream = null; }
            }
        } catch (Exception error) { status = 2; }
        final int outcome = status;
        main.post(() -> {
            if (request.dragPermissions != null) request.dragPermissions.release();
            if (closed || current != request || request.cancelled || outcome != 0) {
                for (Item item : items) item.file.delete();
                if (!closed && current == request) {
                    current = null;
                    if (!request.cancelled) result.complete(request.token, outcome);
                }
                return;
            }
            current = null;
            for (Item item : items) result.file(request.token, item.file.getAbsolutePath(), item.name, item.mime);
            result.complete(request.token, 0);
        });
    }
    void cancel(long token) {
        if (current != null && current.token == token) {
            cancelRequest(current);
        }
    }
    private void cancelRequest(Request request) {
        if (request.cancel(canceller, main, () -> cancellationCloses--)) cancellationCloses++;
    }
    void close() {
        if (closed) return;
        closed = true;
        activity.getWindow().getDecorView().setOnDragListener(null);
        if (current != null) cancelRequest(current);
        current = null;
        // The copy sentinel runs after copy/cleanup was posted. The cancellation sentinel
        // runs after every potentially blocking provider close before reporting joined.
        worker.execute(() -> {
            canceller.execute(() -> main.post(result::closed));
            canceller.shutdown();
        });
        worker.shutdown();
    }
}
