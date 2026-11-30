package com.snowyghost.ovenlight;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

/**
 * The tests' own keyboard, in the test APK only, so text a keyboard composes reaches a page the
 * same way on every image, whichever keyboard it ships. Asked by broadcast, it composes the text
 * through the connection the system hands it, as a keyboard building a word in its suggestion
 * strip does, then commits it. It hands the keyboard back to the one before it by itself 20
 * seconds after it was last asked, so a run that dies while it is chosen leaves no test after it
 * on this keyboard.
 *
 * Java, and the platform's classes alone: it runs in the test APK's own process, which has none
 * of the app's libraries, Kotlin's included.
 */
public class TestKeyboard extends InputMethodService {
    static final String ID = "com.snowyghost.ovenlight.test/com.snowyghost.ovenlight.TestKeyboard";
    static final String ASK = "com.snowyghost.ovenlight.test.KEYBOARD";
    static final String TEXT = "text";
    static final int THERE = 1;
    static final int NOT_THERE = 0;
    private static final long LEASE_MILLIS = 20_000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable handBack = this::switchToPreviousInputMethod;

    private final BroadcastReceiver asked = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handler.removeCallbacks(handBack);
            handler.postDelayed(handBack, LEASE_MILLIS);
            // Only Ovenlight's own field: until the system has moved this keyboard there, the answer is no.
            EditorInfo editor = getCurrentInputEditorInfo();
            InputConnection connection = editor != null && "com.snowyghost.ovenlight".equals(editor.packageName) ? getCurrentInputConnection() : null;
            String text = intent.getStringExtra(TEXT);
            if (connection == null) {
                setResultCode(NOT_THERE);
            } else if (text == null) {
                setResultCode(THERE);
            } else {
                setResultCode(connection.setComposingText(text, 1) && connection.commitText(text, 1) ? THERE : NOT_THERE);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        IntentFilter filter = new IntentFilter(ASK);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(asked, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(asked, filter);
        }
        handler.postDelayed(handBack, LEASE_MILLIS);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(handBack);
        unregisterReceiver(asked);
        super.onDestroy();
    }
}
