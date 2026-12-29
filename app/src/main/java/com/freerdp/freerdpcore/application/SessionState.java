package com.freerdp.freerdpcore.application;

import com.freerdp.freerdpcore.services.LibFreeRDP.UIEventListener;

/** Minimal session state required by the official FreeRDP JNI callbacks. */
public class SessionState {
    private final UIEventListener uiEventListener;

    public SessionState(UIEventListener listener) {
        this.uiEventListener = listener;
    }

    public UIEventListener getUIEventListener() {
        return uiEventListener;
    }
}
