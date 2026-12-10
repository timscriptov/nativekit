package com.mcal.nativekit.launcher;

import android.app.NativeActivity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.ActivityNotFoundException;
import android.net.Uri;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.text.TextUtils;
import android.text.method.PasswordTransformationMethod;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import java.util.Objects;

/** SDK-owned IME mirror. Rendering and application code run in Kotlin/Native. */
public final class NativeKitActivity extends NativeActivity {
    private final NativeKitEditSession session = new NativeKitEditSession();
    private MirrorEditor editor;
    private NativeKitCapturePermissions capturePermissions;
    private NativeKitDocumentPicker documentPicker;
    private NativeKitAudioFocus audioFocus;
    private NativeKitAccessibility accessibility;
    private long notificationOwner;
    private int notificationSequence;
    private static final long NOTIFICATION_TOKEN = 1L << 62;
    private Connection connection;
    private long owner;
    private boolean mutating, sensitive, singleLine, readOnly;
    private int operationDepth, batchDepth;

    private static native void nativeEdited(long owner, long epoch, long sequence, String text,
            int anchor, int caret, int from, int to);
    private static native void nativeSubmitted(long owner, long epoch);
    private static native void nativeCapturePermissionResult(long owner, long token, int granted, int blocked, int error);
    private static native void nativeKitPickerFile(long owner, long token, String path, String name, String mime);
    private static native void nativeKitPickerDone(long owner, long token, int result);
    private static native void nativeKitPickerClosed(long owner);
    private static native void nativeKitAudioFocusChanged(long owner, long token, int change);
    private static native void nativeKitNotificationResult(long owner, long token, int granted, int error);
    private static native boolean nativeKitAccessibilityAction(long owner, String key, String action, String text,
            int anchor, int caret, float value);

    public void nativeKitBindAccessibility(long owner) {
        mainThread();
        if (accessibility != null || owner == 0) throw new IllegalStateException("Accessibility already has an owner");
        View content = findViewById(android.R.id.content);
        accessibility = new NativeKitAccessibility(content, (key, action, text, anchor, caret, value) ->
                nativeKitAccessibilityAction(owner, key, action, text, anchor, caret, value));
    }
    public void nativeKitUpdateAccessibility(String snapshot, float density) {
        mainThread(); if (accessibility != null) accessibility.update(snapshot, density);
    }
    public void nativeKitDisposeAccessibility() {
        mainThread(); if (accessibility != null) { accessibility.close(); accessibility = null; }
    }

    public void nativeKitBindNotifications(long owner) { mainThread(); notificationOwner = owner; }
    public int nativeKitNotificationStatus() {
        mainThread();
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return 0;
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return 3;
        return manager.areNotificationsEnabled() ? 1 : 2;
    }
    public void nativeKitRequestNotifications(long token) {
        mainThread();
        if (token <= 0 || token >= NOTIFICATION_TOKEN || notificationOwner == 0) throw new IllegalArgumentException("Invalid notification request");
        if (Build.VERSION.SDK_INT < 33 || nativeKitNotificationStatus() == 1) {
            nativeKitNotificationResult(notificationOwner, token, nativeKitNotificationStatus() == 1 ? 1 : 0, 0); return;
        }
        capturePermissions.request(token | NOTIFICATION_TOKEN, 4);
    }
    public void nativeKitCancelNotifications(long token) { mainThread(); if (capturePermissions != null) capturePermissions.cancel(token | NOTIFICATION_TOKEN); }
    public void nativeKitDisposeNotifications() { mainThread(); notificationOwner = 0; }
    public void nativeKitShowNotification(String title, String body) {
        mainThread();
        if (nativeKitNotificationStatus() != 1) throw new SecurityException("Notification permission is not granted");
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        String channel = "nativekit.default";
        manager.createNotificationChannel(new NotificationChannel(channel, "Notifications", NotificationManager.IMPORTANCE_DEFAULT));
        int icon = getApplicationInfo().icon;
        if (icon == 0) icon = android.R.drawable.ic_dialog_info;
        Notification value = new Notification.Builder(this, channel).setSmallIcon(icon).setContentTitle(title)
                .setContentText(body).setStyle(new Notification.BigTextStyle().bigText(body)).setAutoCancel(true).build();
        manager.notify(++notificationSequence, value);
    }

    public void nativeKitBindAudioFocus(long owner) {
        mainThread();
        if (audioFocus != null || owner == 0) throw new IllegalStateException("Audio focus already has an owner");
        audioFocus = new NativeKitAudioFocus(this, (token, change) -> nativeKitAudioFocusChanged(owner, token, change));
    }
    public int nativeKitRequestAudioFocus(long token, boolean recording) { mainThread(); return audioFocus.request(token, recording); }
    public void nativeKitAbandonAudioFocus(long token) { mainThread(); if (audioFocus != null) audioFocus.abandon(token); }
    public void nativeKitDisposeAudioFocus() { mainThread(); if (audioFocus != null) { audioFocus.close(); audioFocus = null; } }

    public void nativeKitBindPicker(long owner) {
        mainThread();
        if (documentPicker != null || owner == 0) throw new IllegalStateException("Picker already has an owner");
        documentPicker = new NativeKitDocumentPicker(this, new NativeKitDocumentPicker.Result() {
            public void file(long token, String path, String name, String mime) { nativeKitPickerFile(owner, token, path, name, mime); }
            public void complete(long token, int result) { nativeKitPickerDone(owner, token, result); }
            public void closed() { nativeKitPickerClosed(owner); }
        });
    }
    public void nativeKitPickFiles(long token, boolean multiple, String types) {
        mainThread();
        documentPicker.request(token, multiple, types.isEmpty() ? new String[0] : types.split(","));
    }
    public void nativeKitCancelPicker(long token) { mainThread(); if (documentPicker != null) documentPicker.cancel(token); }
    public void nativeKitDisposePicker() { mainThread(); if (documentPicker != null) { documentPicker.close(); documentPicker = null; } }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (documentPicker == null || !documentPicker.result(requestCode, resultCode, data))
            super.onActivityResult(requestCode, resultCode, data);
    }

    public boolean nativeKitOpenUrl(String url) {
        mainThread();
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE));
            return true;
        } catch (ActivityNotFoundException | SecurityException error) { return false; }
    }

    public int nativeKitCaptureAbi() { return 1; }
    public void nativeKitBindCapture(long owner) {
        mainThread();
        if (capturePermissions != null || owner == 0) throw new IllegalStateException("Capture already has an owner");
        capturePermissions = new NativeKitCapturePermissions(this, (token, granted, blocked, error) -> {
            if ((token & NOTIFICATION_TOKEN) != 0) {
                if (notificationOwner != 0) nativeKitNotificationResult(notificationOwner, token & ~NOTIFICATION_TOKEN, (granted & 4) != 0 ? 1 : 0, error);
            } else nativeCapturePermissionResult(owner, token, granted, blocked, error);
        });
    }
    public int nativeKitCaptureFeatures() { mainThread(); return capturePermissions.features(); }
    public int nativeKitCaptureGranted(int mask) { mainThread(); return capturePermissions.granted(mask); }
    public int nativeKitCaptureRotation() { mainThread(); return getWindowManager().getDefaultDisplay().getRotation() * 90; }
    public void nativeKitRequestCapture(long token, int mask) { mainThread(); capturePermissions.request(token, mask); }
    public void nativeKitCancelCapture(long token) { mainThread(); if (capturePermissions != null) capturePermissions.cancel(token); }
    public void nativeKitCaptureActive(boolean active) { mainThread(); if (capturePermissions != null) capturePermissions.active(active); }
    public void nativeKitDisposeCapture() {
        mainThread();
        if (capturePermissions != null) { capturePermissions.close(); capturePermissions = null; }
    }
    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        if (capturePermissions == null || !capturePermissions.result(code, names, grants))
            super.onRequestPermissionsResult(code, names, grants);
    }

    public int nativeKitTextAbi() { return 1; }

    public void nativeKitBindText(long id) {
        mainThread();
        if (owner != 0 || id == 0) throw new IllegalStateException("Text input already has an owner");
        owner = id;
        editor = new MirrorEditor();
        editor.setAlpha(0f); editor.setBackground(null); editor.setPadding(0, 0, 0, 0);
        editor.setCursorVisible(false); editor.setShowSoftInputOnFocus(false);
        editor.setSaveEnabled(false); editor.setFreezesText(false);
        editor.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        editor.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        editor.setFocusableInTouchMode(true);
        editor.setCustomSelectionActionModeCallback(new android.view.ActionMode.Callback() {
            public boolean onCreateActionMode(android.view.ActionMode mode, android.view.Menu menu) { return false; }
            public boolean onPrepareActionMode(android.view.ActionMode mode, android.view.Menu menu) { return false; }
            public boolean onActionItemClicked(android.view.ActionMode mode, android.view.MenuItem item) { return false; }
            public void onDestroyActionMode(android.view.ActionMode mode) { }
        });
        ViewGroup content = findViewById(android.R.id.content);
        content.addView(editor, new FrameLayout.LayoutParams(1, 1));
    }

    public void nativeKitOpenText(String key, int x, int y, int width, int height,
            boolean secret, boolean line, boolean locked) {
        mainThread();
        if (owner == 0) return;
        boolean reset = session.open(key);
        boolean optionsChanged = sensitive != secret || singleLine != line || readOnly != locked;
        if (reset) clearEditor();
        sensitive = secret; singleLine = line; readOnly = locked;
        if (reset || optionsChanged) {
            session.generation++; batchDepth = 0;
            mutating = true;
            try {
                int type = InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD :
                        InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
                if (!line) type |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
                editor.setInputType(type);
                editor.setSingleLine(line);
                editor.setTransformationMethod(secret ? PasswordTransformationMethod.getInstance() : null);
                editor.setImeOptions((line ? EditorInfo.IME_ACTION_DONE : EditorInfo.IME_ACTION_NONE) |
                        EditorInfo.IME_FLAG_NO_EXTRACT_UI | (secret ? EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING : 0));
                if (locked) editor.setKeyListener(null);
            } finally { mutating = false; }
            restart();
        }
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) editor.getLayoutParams();
        params.width = Math.max(1, Math.min(width, getWindow().getDecorView().getWidth()));
        params.height = Math.max(1, Math.min(height, getWindow().getDecorView().getHeight()));
        params.leftMargin = x; params.topMargin = y; editor.setLayoutParams(params);
    }

    public void nativeKitUpdateText(String key, String text, int anchor, int caret, long epoch,
            long acknowledged, int from, int to) {
        mainThread();
        if (owner == 0) return;
        NativeKitEditSession.Snapshot snapshot = new NativeKitEditSession.Snapshot(text, anchor, caret, from, to);
        long previous = session.generation;
        if (!session.accept(key, epoch, acknowledged)) return;
        if (previous != session.generation) batchDepth = 0;
        long generation = session.generation;
        mutating = true;
        try {
            if (!TextUtils.equals(editor.getText(), text)) editor.setText(text);
            Editable value = editor.getText();
            Selection.setSelection(value, anchor, caret);
            BaseInputConnection.removeComposingSpans(value);
            if (from >= 0) {
                // A connection owns the same editable and applies the platform's composing flags.
                new BaseInputConnection(editor, true) {
                    @Override public Editable getEditable() { return value; }
                }.setComposingRegion(from, to);
            }
            session.last = snapshot;
        } finally { mutating = false; }
        if (generation != lastGeneration) { lastGeneration = generation; restart(); }
        updateSelection();
    }
    private long lastGeneration = -1;

    public void nativeKitRequestKeyboard() {
        mainThread();
        if (!usable() || readOnly) return;
        editor.requestFocus();
        long epoch = session.epoch, id = owner;
        String key = session.key;
        editor.post(() -> {
            // Connecting an IME replaces its generation; it must not cancel the user's request.
            if (owner != id || !usable() || session.epoch != epoch || !Objects.equals(key, session.key) || readOnly) return;
            InputMethodManager input = input();
            if (input != null) input.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    public void nativeKitTextActive(boolean active) {
        mainThread();
        if (owner == 0 || session.active == active) return;
        if (!active) {
            // Flush an unfinished IME batch before invalidating its connection on pause.
            batchDepth = 0;
            mutate(() -> { BaseInputConnection.removeComposingSpans(editor.getText()); return true; });
            hide(); editor.clearFocus(); session.generation++; batchDepth = 0;
        }
        session.active = active;
    }

    public void nativeKitCloseText() {
        mainThread();
        if (owner == 0) return;
        session.clear(); connection = null; batchDepth = 0; hide(); clearEditor();
        editor.clearFocus(); restart();
        ViewGroup content = findViewById(android.R.id.content);
        for (int i = 0; i < content.getChildCount(); i++) {
            View child = content.getChildAt(i);
            if (child != editor && child.isFocusable()) { child.requestFocus(); break; }
        }
    }

    public void nativeKitDisposeText() {
        mainThread();
        if (owner == 0) return;
        nativeKitCloseText(); owner = 0;
        if (editor.getParent() instanceof ViewGroup) ((ViewGroup) editor.getParent()).removeView(editor);
        editor = null;
    }

    public boolean nativeKitHandleKey(int action, int code, int repeat, int meta, int device, int scan, int flags, int source) {
        mainThread();
        if (!usable() || code == KeyEvent.KEYCODE_TAB || code == KeyEvent.KEYCODE_ESCAPE || code == KeyEvent.KEYCODE_BACK) return false;
        KeyEvent event = new KeyEvent(0, android.os.SystemClock.uptimeMillis(), action, code, repeat, meta, device, scan, flags, source);
        return mutate(() -> {
            if (action == KeyEvent.ACTION_DOWN && event.isCtrlPressed()) {
                int command = code == KeyEvent.KEYCODE_A ? android.R.id.selectAll : code == KeyEvent.KEYCODE_C ? android.R.id.copy :
                        code == KeyEvent.KEYCODE_X ? android.R.id.cut : code == KeyEvent.KEYCODE_V ? android.R.id.paste : 0;
                if (command != 0) { contextAction(command); return true; }
            }
            if (singleLine && code == KeyEvent.KEYCODE_ENTER && action == KeyEvent.ACTION_DOWN) { submit(); return true; }
            return editor.dispatchKeyEvent(event);
        });
    }

    public boolean nativeKitHasClipboard() {
        mainThread();
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        try { return clipboard != null && clipboard.hasPrimaryClip(); } catch (SecurityException denied) { return false; }
    }
    public String nativeKitReadClipboard() {
        mainThread();
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        try {
            ClipData value = clipboard == null ? null : clipboard.getPrimaryClip();
            CharSequence text = value == null || value.getItemCount() == 0 ? null : value.getItemAt(0).getText();
            return text == null ? null : text.toString();
        } catch (SecurityException denied) { return null; }
    }
    public boolean nativeKitWriteClipboard(String text) {
        mainThread();
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        try {
            if (clipboard == null) return false;
            clipboard.setPrimaryClip(ClipData.newPlainText("Text", text)); return true;
        } catch (SecurityException denied) { return false; }
    }

    private boolean contextAction(int id) {
        if (!usable()) return false;
        Editable value = editor.getText();
        int a = Math.max(0, Selection.getSelectionStart(value)), c = Math.max(0, Selection.getSelectionEnd(value));
        int start = Math.min(a, c), end = Math.max(a, c);
        if (id == android.R.id.selectAll) { Selection.setSelection(value, 0, value.length()); return true; }
        if (id == android.R.id.copy || id == android.R.id.cut) {
            if (sensitive || id == android.R.id.cut && readOnly) return false;
            if (start == end || !nativeKitWriteClipboard(value.subSequence(start, end).toString())) return false;
            if (id == android.R.id.cut) value.delete(start, end);
            return true;
        }
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            if (readOnly) return false;
            String text = nativeKitReadClipboard(); if (text == null) return false;
            if (singleLine) text = text.replace("\r", "").replace("\n", "");
            value.replace(start, end, text); Selection.setSelection(value, start + text.length()); return true;
        }
        return false;
    }
    private boolean usable() { return owner != 0 && session.key != null && session.active; }
    private InputMethodManager input() { return getSystemService(InputMethodManager.class); }
    private void hide() { InputMethodManager input = input(); if (input != null) input.hideSoftInputFromWindow(editor.getWindowToken(), 0); }
    private void restart() { InputMethodManager input = input(); if (input != null) input.restartInput(editor); }
    private void clearEditor() { mutating = true; try { editor.setText(""); } finally { mutating = false; } }
    private void updateSelection() {
        if (!usable() || !editor.isFocused() || operationDepth != 0 || batchDepth != 0) return;
        Editable value = editor.getText(); InputMethodManager input = input();
        if (input != null) {
            input.updateSelection(editor, Selection.getSelectionStart(value), Selection.getSelectionEnd(value),
                    BaseInputConnection.getComposingSpanStart(value), BaseInputConnection.getComposingSpanEnd(value));
            if (connection != null && connection.valid() && connection.monitored)
                input.updateExtractedText(editor, connection.extractedToken, connection.extracted());
        }
    }
    private void publish() {
        if (!usable() || mutating) return;
        Editable value = editor.getText();
        int from = BaseInputConnection.getComposingSpanStart(value), to = BaseInputConnection.getComposingSpanEnd(value);
        if (from < 0 || to <= from) { from = to = -1; }
        NativeKitEditSession.Snapshot snapshot = new NativeKitEditSession.Snapshot(value.toString(),
                Math.max(0, Selection.getSelectionStart(value)), Math.max(0, Selection.getSelectionEnd(value)), from, to);
        session.changed(snapshot);
        // Mark local changes before returning to the looper, even while a batch stays open.
        // Otherwise an older native frame could overwrite an IME commit before endBatchEdit.
        if (operationDepth != 0 || batchDepth != 0) return;
        if (session.sequence != session.delivered) {
            long sequence = session.sequence; session.delivered = sequence;
            nativeEdited(owner, session.epoch, sequence, snapshot.text, snapshot.anchor, snapshot.caret, from, to);
        }
        if (owner != 0) updateSelection();
        // Editor actions can arrive inside a batch or a hardware key operation.
        // Submit only after its final snapshot reached the shared field model.
        if (session.takeSubmit() && usable() && !readOnly) nativeSubmitted(owner, session.epoch);
    }
    private void submit() { if (usable() && !readOnly) { session.requestSubmit(); publish(); } }
    private interface EditOperation { boolean run(); }
    private boolean mutate(EditOperation action) {
        operationDepth++;
        try { return action.run(); } finally { operationDepth--; publish(); }
    }
    private static void mainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Text input belongs to the main looper");
    }

    private final class MirrorEditor extends EditText {
        MirrorEditor() { super(NativeKitActivity.this); }
        @Override public boolean onTouchEvent(MotionEvent event) { return false; }
        @Override public boolean onCheckIsTextEditor() { return usable() && !readOnly; }
        @Override protected void onSelectionChanged(int start, int end) { super.onSelectionChanged(start, end); if (session != null) publish(); }
        @Override public boolean onTextContextMenuItem(int id) { return mutate(() -> contextAction(id)); }
        @Override public InputConnection onCreateInputConnection(EditorInfo info) {
            if (!usable() || readOnly) return null;
            batchDepth = 0; publish();
            if (!usable() || readOnly) return null;
            session.generation++; lastGeneration = session.generation;
            info.inputType = getInputType(); info.imeOptions = getImeOptions();
            info.initialSelStart = getSelectionStart(); info.initialSelEnd = getSelectionEnd();
            connection = new Connection(); return connection;
        }
    }

    /** A stale IME connection never obtains the next field's editable. */
    private final class Connection extends BaseInputConnection {
        private final long epoch = session.epoch, generation = session.generation;
        private final Editable buffer = editor.getText();
        private int batches;
        private int extractedToken;
        private boolean monitored;
        private boolean closed;
        Connection() { super(editor, true); }
        private boolean valid() { return !closed && usable() && !readOnly && session.valid(epoch, generation) && editor.getText() == buffer; }
        @Override public Editable getEditable() { return valid() ? buffer : null; }
        @Override public Handler getHandler() { return new Handler(Looper.getMainLooper()); }
        @Override public boolean beginBatchEdit() { if (!valid()) return false; batches++; batchDepth++; return true; }
        @Override public boolean endBatchEdit() {
            if (!valid() || batches == 0) return false;
            batches--; batchDepth--; publish(); return valid() && batches > 0;
        }
        @Override public void closeConnection() {
            if (closed) return;
            if (valid()) { batchDepth -= batches; batches = 0; mutate(() -> super.finishComposingText()); }
            closed = true;
            if (connection == this) connection = null;
        }
        @Override public boolean commitText(CharSequence text, int position) { return valid() && mutate(() -> super.commitText(text, position)); }
        @Override public boolean setComposingText(CharSequence text, int position) { return valid() && mutate(() -> super.setComposingText(text, position)); }
        @Override public boolean setComposingRegion(int start, int end) { return valid() && mutate(() -> super.setComposingRegion(start, end)); }
        @Override public boolean finishComposingText() { return valid() && mutate(() -> super.finishComposingText()); }
        @Override public boolean setSelection(int start, int end) { return valid() && mutate(() -> super.setSelection(start, end)); }
        @Override public boolean deleteSurroundingText(int before, int after) { return valid() && mutate(() -> super.deleteSurroundingText(before, after)); }
        @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) { return valid() && mutate(() -> super.deleteSurroundingTextInCodePoints(before, after)); }
        @Override public boolean sendKeyEvent(KeyEvent event) { return valid() && mutate(() -> editor.dispatchKeyEvent(event)); }
        @Override public boolean performEditorAction(int action) {
            if (!valid()) return false;
            if (!singleLine && (action == EditorInfo.IME_ACTION_NONE || action == EditorInfo.IME_ACTION_UNSPECIFIED))
                return commitText("\n", 1);
            submit(); return true;
        }
        @Override public boolean performContextMenuAction(int id) { return valid() && mutate(() -> contextAction(id)); }
        @Override public boolean commitCompletion(CompletionInfo info) { return valid() && commitText(info.getText(), 1); }
        @Override public boolean commitCorrection(CorrectionInfo info) { return false; }
        // Selection updates are supported; geometric CursorAnchorInfo is not supplied yet.
        @Override public boolean requestCursorUpdates(int mode) { return false; }
        @Override public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
            if (!valid() || request == null) return null;
            if ((flags & InputConnection.GET_EXTRACTED_TEXT_MONITOR) != 0) {
                monitored = true; extractedToken = request.token;
            }
            return extracted();
        }
        private ExtractedText extracted() {
            ExtractedText result = new ExtractedText(); result.text = buffer.toString();
            result.selectionStart = Selection.getSelectionStart(buffer); result.selectionEnd = Selection.getSelectionEnd(buffer);
            result.partialStartOffset = result.partialEndOffset = -1;
            result.flags = singleLine ? ExtractedText.FLAG_SINGLE_LINE : 0; return result;
        }
    }
}
