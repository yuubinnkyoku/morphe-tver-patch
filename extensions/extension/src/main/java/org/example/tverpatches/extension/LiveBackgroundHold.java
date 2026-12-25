package org.example.tverpatches.extension;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/**
 * Decides whether a live player's toBackground() should be skipped so the
 * stream keeps running. Holds only when the app itself leaves the
 * foreground; in-app navigation (fragment switches inside a resumed
 * Activity) keeps TVer's stock pause-and-release behavior.
 *
 * The decision is based on the host Activity's androidx lifecycle state,
 * not on a tracked set of resumed activities: lazy tracker registration
 * missed the already-resumed host, so the set was permanently empty and
 * in-app navigation kept holding (the "matryoshka" double-playback bug).
 *
 * Uses reflection deliberately: the extension is compiled independently
 * from the proprietary TVer APK, while the patch injects it into that APK.
 */
public final class LiveBackgroundHold {
    private static final String TAG = "MorpheLiveHold";
    /** How long after a PiP request the entry pause is treated as "leaving". */
    private static final long PIP_REQUEST_WINDOW_MS = 3000L;
    private static volatile long pipRequestedAt; // SystemClock.elapsedRealtime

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
     *
     * On API 29+, androidx dispatches the Activity's ON_PAUSE from
     * onActivityPrePaused, which runs before any fragment's onPause
     * observer. So when this is called from a fragment pause:
     *  - in-app navigation: the host Activity never paused, its state is
     *    still RESUMED -> do not hold (stock stops the old stream);
     *  - Home/PiP/recents: ON_PAUSE was dispatched first, the state is
     *    STARTED or lower -> hold.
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
        boolean pip = activity.isInPictureInPictureMode();
        long now = SystemClock.elapsedRealtime();
        boolean pipEntering = pipRequestedAt > 0 && now - pipRequestedAt < PIP_REQUEST_WINDOW_MS;
        // Reflect the lifecycle once per decision; the log shows the raw
        // state (a reflection failure also logs a warning and reads RESUMED,
        // which keeps stock behavior as the fail-safe).
        String state = lifecycleStateName(activity);
        boolean activityResumed = "RESUMED".equals(state);
        boolean hold = pip || pipEntering || !activityResumed;
        Log.i(TAG, "shouldHold=" + hold + " pip=" + pip + " pipEntering=" + pipEntering
                + " activityResumed=" + activityResumed
                + " state=" + state
                + " activity=" + activity.getClass().getSimpleName());
        return hold;
    }

    /**
     * The Activity's androidx lifecycle state name. On any reflection
     * failure, report RESUMED (with a warning log): the caller then keeps
     * stock behavior (fail-safe, same as no patch).
     */
    private static String lifecycleStateName(Activity activity) {
        try {
            Object lifecycle = activity.getClass()
                    .getMethod("getLifecycle").invoke(activity);
            Object state = lifecycle.getClass()
                    .getMethod("getCurrentState").invoke(lifecycle);
            return String.valueOf(state);
        } catch (Exception error) {
            Log.w(TAG, "lifecycle state unavailable: " + error);
            return "RESUMED";
        }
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
}
