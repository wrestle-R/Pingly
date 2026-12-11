package io.github.wrestle_r.pingly.qa;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

/** Instrumentation-only paste equivalent for the isolated CI emulator. */
public final class InputInstrumentation extends Instrumentation {
    private String text;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        text = arguments.getString("setupCode", "");
        start();
    }

    private AccessibilityNodeInfo input(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable() && node.isPassword()
                && "io.github.wrestle_r.pingora.debug".contentEquals(node.getPackageName())) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = input(node.getChild(i));
            if (found != null) return found;
        }
        return null;
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if (text.isEmpty() || text.length() > 8192) throw new IllegalArgumentException();
            UiAutomation automation = getUiAutomation();
            AccessibilityServiceInfo service = automation.getServiceInfo();
            service.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            automation.setServiceInfo(service);
            AccessibilityNodeInfo field = null;
            for (int attempt = 0; attempt < 100 && field == null; attempt++) {
                for (AccessibilityWindowInfo window : automation.getWindows()) {
                    field = input(window.getRoot());
                    if (field != null) break;
                }
                if (field == null) Thread.sleep(100);
            }
            if (field == null) throw new IllegalStateException();
            Bundle value = new Bundle();
            value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value)) throw new IllegalStateException();
            result.putString("status", "ok");
            result.putInt("length", text.length());
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("status", failure.getClass().getSimpleName());
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
