package com.limelight.utils;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.os.Build;
import android.os.Bundle;
import android.util.SparseIntArray;
import android.view.ActionMode;
import android.view.KeyEvent;
import android.view.KeyboardShortcutGroup;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SearchEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentManager;

import com.limelight.LimeLog;

import java.util.List;

/**
 * Resolves gamepad button fallbacks (A -> DPAD_CENTER, B -> BACK, ...) inside the app instead of
 * leaving them to the system.
 * <p>
 * Up to Android 12L, fallback keys are produced by InputDispatcher: when a window reports a key
 * as unhandled, the dispatcher drops its lock and asks the window manager policy for a fallback.
 * If the window's input channel goes away during that call (B closed a dialog or an activity,
 * focus moved, ...), the dispatcher continues with a dispatch entry that was already freed and
 * system_server dies with SIGSEGV in InputDispatcher::doDispatchCycleFinishedLockedInterruptible.
 * On TVs that means a full reboot. AOSP fixed this in frameworks/native 7ac747cb ("Ensure objects
 * remain valid after calling policy"), but many TV firmwares ship without that fix.
 * <p>
 * The wrapper installed here reports every gamepad button as handled, so the dispatcher never has
 * to take that path for our windows. The fallback the system would have generated (per Generic.kcm)
 * is delivered to the same window instead, so navigating menus and dialogs
 * with a controller keeps working as before. Fallbacks that an app cannot deliver itself (HOME for
 * BUTTON_MODE) are left to the system.
 */
public final class GamepadKeyFallback {
    private static boolean loggedActive;

    private GamepadKeyFallback() {}

    public static boolean isNeeded() {
        // Android 13 reworked the dispatcher so the policy call no longer races with channel removal.
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU;
    }

    /** Installs the workaround on every activity window and every DialogFragment of the app. */
    public static void registerActivityHook(Application application) {
        if (!isNeeded()) {
            return;
        }
        application.registerActivityLifecycleCallbacks(new ActivityHook());
    }

    public static void install(@Nullable Dialog dialog) {
        if (dialog != null) {
            install(dialog.getWindow());
        }
    }

    public static void install(@Nullable Window window) {
        if (!isNeeded() || window == null) {
            return;
        }
        Window.Callback callback = window.getCallback();
        if (callback == null || callback instanceof CallbackWrapper) {
            return;
        }
        window.setCallback(new CallbackWrapper(window, callback));
        if (!loggedActive) {
            loggedActive = true;
            LimeLog.info("Gamepad key fallbacks are resolved in-app (InputDispatcher crash workaround)");
        }
    }

    private static boolean isSystemOnlyKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_APP_SWITCH:
            case KeyEvent.KEYCODE_ASSIST:
            case KeyEvent.KEYCODE_VOICE_ASSIST:
            case KeyEvent.KEYCODE_ALL_APPS:
            case KeyEvent.KEYCODE_SLEEP:
            case KeyEvent.KEYCODE_WAKEUP:
            case KeyEvent.KEYCODE_NOTIFICATION:
            case KeyEvent.KEYCODE_SETTINGS:
                return true;
            default:
                return false;
        }
    }

    /**
     * Fallbacks from the platform's Generic.kcm, which is what gamepads without their own key
     * character map use. KeyCharacterMap.getFallbackAction() would be exact, but it is hidden API.
     */
    private static int lookupFallback(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_B:
                return KeyEvent.KEYCODE_BACK;
            case KeyEvent.KEYCODE_BUTTON_X:
                return KeyEvent.KEYCODE_DEL;
            case KeyEvent.KEYCODE_BUTTON_Y:
                return KeyEvent.KEYCODE_SPACE;
            case KeyEvent.KEYCODE_BUTTON_SELECT:
                return KeyEvent.KEYCODE_MENU;
            case KeyEvent.KEYCODE_BUTTON_MODE:
                return KeyEvent.KEYCODE_HOME;
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BUTTON_C:
            case KeyEvent.KEYCODE_BUTTON_Z:
            case KeyEvent.KEYCODE_BUTTON_THUMBL:
            case KeyEvent.KEYCODE_BUTTON_THUMBR:
            case KeyEvent.KEYCODE_BUTTON_START:
                return KeyEvent.KEYCODE_DPAD_CENTER;
            default:
                if (keyCode >= KeyEvent.KEYCODE_BUTTON_1 && keyCode <= KeyEvent.KEYCODE_BUTTON_16) {
                    return KeyEvent.KEYCODE_DPAD_CENTER;
                }
                return KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    private static final class ActivityHook implements Application.ActivityLifecycleCallbacks {
        private final FragmentManager.FragmentLifecycleCallbacks dialogFragmentHook =
                new FragmentManager.FragmentLifecycleCallbacks() {
                    @Override
                    public void onFragmentStarted(@NonNull FragmentManager fm, @NonNull Fragment f) {
                        if (f instanceof DialogFragment) {
                            install(((DialogFragment) f).getDialog());
                        }
                    }
                };

        @Override
        public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
            install(activity.getWindow());
            if (activity instanceof FragmentActivity) {
                ((FragmentActivity) activity).getSupportFragmentManager()
                        .registerFragmentLifecycleCallbacks(dialogFragmentHook, true);
            }
        }

        @Override
        public void onActivityStarted(@NonNull Activity activity) {
            // The window callback can be replaced after onCreate (e.g. by AppCompat), so re-check.
            install(activity.getWindow());
        }

        @Override public void onActivityResumed(@NonNull Activity activity) {}
        @Override public void onActivityPaused(@NonNull Activity activity) {}
        @Override public void onActivityStopped(@NonNull Activity activity) {}
        @Override public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {}
        @Override public void onActivityDestroyed(@NonNull Activity activity) {}
    }

    private static final class CallbackWrapper implements Window.Callback {
        private final Window window;
        private final Window.Callback delegate;
        // Original gamepad key code -> fallback key code currently held down
        private final SparseIntArray activeFallbacks = new SparseIntArray();

        CallbackWrapper(Window window, Window.Callback delegate) {
            this.window = window;
            this.delegate = delegate;
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            int keyCode = event.getKeyCode();
            int action = event.getAction();
            if (!KeyEvent.isGamepadButton(keyCode) ||
                    (event.getFlags() & KeyEvent.FLAG_FALLBACK) != 0 ||
                    action == KeyEvent.ACTION_MULTIPLE) {
                return delegate.dispatchKeyEvent(event);
            }

            boolean handled = delegate.dispatchKeyEvent(event);

            int fallback = lookupFallback(keyCode);
            if (isSystemOnlyKey(fallback)) {
                // We can't deliver HOME and friends ourselves, keep the system behavior.
                return handled;
            }

            int active = activeFallbacks.get(keyCode, KeyEvent.KEYCODE_UNKNOWN);
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    if (active != KeyEvent.KEYCODE_UNKNOWN) {
                        // Missed the UP of the previous press, cancel the stale fallback.
                        activeFallbacks.delete(keyCode);
                        dispatchFallback(event, active, KeyEvent.ACTION_UP, KeyEvent.FLAG_CANCELED);
                    }
                    if (!handled && fallback != KeyEvent.KEYCODE_UNKNOWN) {
                        activeFallbacks.put(keyCode, fallback);
                        dispatchFallback(event, fallback, KeyEvent.ACTION_DOWN, 0);
                    }
                } else if (active != KeyEvent.KEYCODE_UNKNOWN) {
                    dispatchFallback(event, active, KeyEvent.ACTION_DOWN, 0);
                }
            } else if (action == KeyEvent.ACTION_UP && active != KeyEvent.KEYCODE_UNKNOWN) {
                activeFallbacks.delete(keyCode);
                // Like the system: if the app handled the UP itself, the fallback gets canceled.
                dispatchFallback(event, active, KeyEvent.ACTION_UP,
                        handled || event.isCanceled() ? KeyEvent.FLAG_CANCELED : 0);
            }

            // Never report a gamepad button as unhandled to InputDispatcher.
            return true;
        }

        private void dispatchFallback(KeyEvent original, int keyCode, int action, int extraFlags) {
            KeyEvent fallback = new KeyEvent(original.getDownTime(), original.getEventTime(), action, keyCode,
                    action == KeyEvent.ACTION_DOWN ? original.getRepeatCount() : 0,
                    original.getMetaState(), original.getDeviceId(), original.getScanCode(),
                    original.getFlags() | KeyEvent.FLAG_FALLBACK | extraFlags, original.getSource());
            // Go through the decor view so unhandled fallbacks still reach PhoneWindow (e.g. MENU).
            View decor = window.peekDecorView();
            if (decor != null) {
                decor.dispatchKeyEvent(fallback);
            } else {
                delegate.dispatchKeyEvent(fallback);
            }
        }

        // Everything below just forwards to the original callback.

        @Override
        public boolean dispatchKeyShortcutEvent(KeyEvent event) {
            return delegate.dispatchKeyShortcutEvent(event);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            return delegate.dispatchTouchEvent(event);
        }

        @Override
        public boolean dispatchTrackballEvent(MotionEvent event) {
            return delegate.dispatchTrackballEvent(event);
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent event) {
            return delegate.dispatchGenericMotionEvent(event);
        }

        @Override
        public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent event) {
            return delegate.dispatchPopulateAccessibilityEvent(event);
        }

        @Nullable
        @Override
        public View onCreatePanelView(int featureId) {
            return delegate.onCreatePanelView(featureId);
        }

        @Override
        public boolean onCreatePanelMenu(int featureId, @NonNull Menu menu) {
            return delegate.onCreatePanelMenu(featureId, menu);
        }

        @Override
        public boolean onPreparePanel(int featureId, @Nullable View view, @NonNull Menu menu) {
            return delegate.onPreparePanel(featureId, view, menu);
        }

        @Override
        public boolean onMenuOpened(int featureId, @NonNull Menu menu) {
            return delegate.onMenuOpened(featureId, menu);
        }

        @Override
        public boolean onMenuItemSelected(int featureId, @NonNull MenuItem item) {
            return delegate.onMenuItemSelected(featureId, item);
        }

        @Override
        public void onWindowAttributesChanged(WindowManager.LayoutParams attrs) {
            delegate.onWindowAttributesChanged(attrs);
        }

        @Override
        public void onContentChanged() {
            delegate.onContentChanged();
        }

        @Override
        public void onWindowFocusChanged(boolean hasFocus) {
            delegate.onWindowFocusChanged(hasFocus);
        }

        @Override
        public void onAttachedToWindow() {
            delegate.onAttachedToWindow();
        }

        @Override
        public void onDetachedFromWindow() {
            delegate.onDetachedFromWindow();
        }

        @Override
        public void onPanelClosed(int featureId, @NonNull Menu menu) {
            delegate.onPanelClosed(featureId, menu);
        }

        @Override
        public boolean onSearchRequested() {
            return delegate.onSearchRequested();
        }

        @TargetApi(Build.VERSION_CODES.M)
        @Override
        public boolean onSearchRequested(SearchEvent searchEvent) {
            return delegate.onSearchRequested(searchEvent);
        }

        @Nullable
        @Override
        public ActionMode onWindowStartingActionMode(ActionMode.Callback callback) {
            return delegate.onWindowStartingActionMode(callback);
        }

        @TargetApi(Build.VERSION_CODES.M)
        @Nullable
        @Override
        public ActionMode onWindowStartingActionMode(ActionMode.Callback callback, int type) {
            return delegate.onWindowStartingActionMode(callback, type);
        }

        @Override
        public void onActionModeStarted(ActionMode mode) {
            delegate.onActionModeStarted(mode);
        }

        @Override
        public void onActionModeFinished(ActionMode mode) {
            delegate.onActionModeFinished(mode);
        }

        @TargetApi(Build.VERSION_CODES.N)
        @Override
        public void onProvideKeyboardShortcuts(List<KeyboardShortcutGroup> data, @Nullable Menu menu, int deviceId) {
            delegate.onProvideKeyboardShortcuts(data, menu, deviceId);
        }

        @TargetApi(Build.VERSION_CODES.O)
        @Override
        public void onPointerCaptureChanged(boolean hasCapture) {
            delegate.onPointerCaptureChanged(hasCapture);
        }
    }
}
