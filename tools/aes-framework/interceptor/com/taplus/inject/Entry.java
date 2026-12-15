package com.taplus.inject;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import miui.contentcatcher.IInterceptor;
import miui.security.IUIAgentCallback;

/** Preserves the system interceptor's behavior; media extensions belong here, not in touch handling. */
public final class Entry implements IInterceptor {
    private final IInterceptor nativeInterceptor;

    private Entry(IInterceptor nativeInterceptor) {
        this.nativeInterceptor = nativeInterceptor;
    }

    public static IInterceptor wrap(Activity activity, IInterceptor nativeInterceptor) {
        if (nativeInterceptor == null) return null;
        return new Entry(nativeInterceptor);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event, View view, Activity activity) {
        return nativeInterceptor.dispatchKeyEvent(event, view, activity);
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event, View view, Activity activity) {
        return nativeInterceptor.dispatchTouchEvent(event, view, activity);
    }
    @Override public void notifyActivityCreate() { nativeInterceptor.notifyActivityCreate(); }
    @Override public void notifyActivityDestroy() { nativeInterceptor.notifyActivityDestroy(); }
    @Override public void notifyActivityPause() { nativeInterceptor.notifyActivityPause(); }
    @Override public void notifyActivityResume() { nativeInterceptor.notifyActivityResume(); }
    @Override public void notifyActivityStart() { nativeInterceptor.notifyActivityStart(); }
    @Override public void notifyActivityStop() { nativeInterceptor.notifyActivityStop(); }
    @Override public void notifyWebView(View view, boolean loaded) { nativeInterceptor.notifyWebView(view, loaded); }
    @Override public void processRequest(Uri uri) { nativeInterceptor.processRequest(uri); }
    @Override public void onUiAgent(Bundle params, IUIAgentCallback callback) { nativeInterceptor.onUiAgent(params, callback); }
}
