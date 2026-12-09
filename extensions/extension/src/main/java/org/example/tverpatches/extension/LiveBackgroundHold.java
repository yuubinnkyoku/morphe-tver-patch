package org.example.tverpatches.extension;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Decides whether a live player's toBackground() should be skipped so the
 * stream keeps running. Holds only when the app itself leaves the
 * foreground; in-app navigation (fragment switches inside a resumed
 * Activity) keeps TVer's stock pause-and-release behavior.
 *
 * Uses reflection sparingly: the extension is compiled independently from
 * the proprietary TVer APK, while the patch injects it into that APK.
 */
public final class LiveBackgroundHold {
    private static final String TAG = "MorpheLiveHold";
    /** How long after a PiP request the entry pause is treated as "leaving". */
    private static final long PIP_REQUEST_WINDOW_MS = 3000L;
    private static volatile boolean tracked;
    private static volatile long pipRequestedAt; // SystemClock.elapsedRealtime
    private static final Set<Activity> RESUMED =
            Collections.newSetFromMap(Collections.synchronizedMap(new WeakHashMap<Activity, Boolean>()));

    private LiveBackgroundHold() {}

    /**
     * Patch-injected entry point of MainActivity/Hilt_MainActivity.
     * onPictureInPictureRequested(), which TVerPipPatch synthesizes. The
     * system calls it before onPause of the PiP transition, and
     * isInPictureInPictureMode() only flips after onPause, so this
     * timestamp covers the entry pause itself.
     */
    public static void notePipRequested() {
        pipRequestedAt = SystemClock.elapsedRealtime();
        Log.i(TAG, "notePipRequested");
    }

    /**
     * Patch-injected entry point of LivePlaybackControllerView.toBackground().
     * Returns true only when the whole app is going to the background
     * (Home gesture, recents, or entering picture-in-picture).
     */
    public static boolean shouldHold(Object view) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            // Background-thread calls fall back to stock behavior.
            return false;
        }
        Activity activity = findActivity(view);
        if (activity == null) {
            Log.i(TAG, "shouldHold=false (no activity)");
            return false;
        }
        ensureTracked(activity);
        boolean pip = activity.isInPictureInPictureMode();
        long now = SystemClock.elapsedRealtime();
        boolean pipEntering = pipRequestedAt > 0 && now - pipRequestedAt < PIP_REQUEST_WINDOW_MS;
        boolean resumedEmpty = RESUMED.isEmpty();
        boolean hold = pip || pipEntering || resumedEmpty;
        Log.i(TAG, "shouldHold=" + hold + " pip=" + pip + " pipEntering=" + pipEntering
                + " resumedEmpty=" + resumedEmpty
                + " activity=" + activity.getClass().getSimpleName());
        return hold;
    }

    private static Activity findActivity(Object view) {
        try {
            Context context;
            if (view instanceof Context) {
                context = (Context) view;
            } else {
                // A View is NOT a Context (View extends Object); reach the
                // host through getContext(). Casting the view directly
                // always threw ClassCastException, which silently disabled
                // the whole hold feature.
                context = (Context) view.getClass().getMethod("getContext").invoke(view);
            }
            while (!(context instanceof Activity)) {
                if (!(context instanceof ContextWrapper)) {
                    return null;
                }
                context = ((ContextWrapper) context).getBaseContext();
            }
            return (Activity) context;
        } catch (Exception error) {
            Log.w(TAG, "findActivity failed: " + error);
            return null;
        }
    }

    private static void ensureTracked(Activity activity) {
        if (tracked) {
            return;
        }
        synchronized (LiveBackgroundHold.class) {
            if (tracked) {
                return;
            }
            Application app = activity.getApplication();
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity a, Bundle savedInstanceState) {}

                @Override
                public void onActivityStarted(Activity a) {}

                @Override
                public void onActivityResumed(Activity a) {
                    RESUMED.add(a);
                }

                @Override
                public void onActivityPaused(Activity a) {}

                @Override
                public void onActivityStopped(Activity a) {
                    RESUMED.remove(a);
                }

                @Override
                public void onActivitySaveInstanceState(Activity a, Bundle outState) {}

                @Override
                public void onActivityDestroyed(Activity a) {
                    RESUMED.remove(a);
                }

                @Override
                public void onActivityPrePaused(Activity a) {
                    // Fires before onPause dispatch, so it precedes the
                    // live view's onPause observer that calls toBackground().
                    RESUMED.remove(a);
                }
            });
            tracked = true;
        }
    }
}
