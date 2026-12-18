package org.example.tverpatches.extension;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * TVer 7.8.0 auto-PiP. The patch synthesizes onUserLeaveHint() on the
 * minified MainActivity base (jp.hamitv.hamiand1.tver.ui.activities.c);
 * MainActivity subclasses it, so the override is inherited. When the user
 * swipes Home, this walks the fragment tree, finds the unified player
 * fragment (jp.play.tverplayer.ui.player.PlayerFragment), asks its
 * PlayerViewModel whether playback is active, and enters system PiP.
 *
 * 7.8.0 minified FragmentManager.getFragments() away, so fragments are
 * enumerated through the active-records chain the patch's settings walk
 * uses: FragmentManager n1.c (records) -> y1.d() (ArrayList) ->
 * androidx.fragment.app.x1.c (Fragment). Child fragment managers are
 * visited recursively via Fragment.getChildFragmentManager(), which kept
 * its name.
 *
 * Uses reflection deliberately: the extension is compiled independently
 * from the proprietary TVer APK, while the patch injects it into that APK.
 */
public final class AutoPip {
    private static final String TAG = "TVerPipDebug";
    private static final String X1_CLASS = "androidx.fragment.app.x1";
    private static final String PLAYER_FRAGMENT_CLASS =
            "jp.play.tverplayer.ui.player.PlayerFragment";
    private static final int MAX_WALK_DEPTH = 6;

    private AutoPip() {}

    /** Patch-injected entry point of onUserLeaveHint() on the 7.8.0 activity base. */
    public static void enterIfPlaying(Activity activity) {
        try {
            if (activity == null) {
                return;
            }
            if (Build.VERSION.SDK_INT < 26) {
                return;
            }
            if (activity.isInPictureInPictureMode()) {
                Log.i(TAG, "AUTO_ENTER78: already in PiP");
                return;
            }
            boolean playing = isPlayerActive(activity);
            Log.i(TAG, "AUTO_ENTER78: playing=" + playing
                    + " activity=" + activity.getClass().getSimpleName());
            if (!playing) {
                return;
            }
            PictureInPictureParams params =
                    new PictureInPictureParams.Builder().build();
            boolean entered = activity.enterPictureInPictureMode(params);
            Log.i(TAG, "AUTO_ENTER78: result=" + entered);
        } catch (Throwable error) {
            Log.w(TAG, "AUTO_ENTER78: failed: " + error);
        }
    }

    private static boolean isPlayerActive(Activity activity) {
        Object fm = invoke(activity, "getSupportFragmentManager");
        return fm != null && findPlayingFragment(fm, 0);
    }

    private static boolean findPlayingFragment(Object fm, int depth) {
        if (fm == null || depth > MAX_WALK_DEPTH) {
            return false;
        }
        Class<?> entryClass = classFor(X1_CLASS);
        if (entryClass == null) {
            Log.w(TAG, "AUTO_ENTER78: androidx.fragment.app.x1 not found");
            return false;
        }
        Object records = field(fm, "c");
        Object entries = records == null ? null : invoke(records, "d");
        if (!(entries instanceof List)) {
            return false;
        }
        for (Object entry : (List<?>) entries) {
            if (entry == null || !entryClass.isInstance(entry)) {
                continue;
            }
            Object fragment = field(entry, "c");
            if (fragment == null) {
                continue;
            }
            if (isPlayerFragmentPlaying(fragment)) {
                return true;
            }
            Object childFm = invoke(fragment, "getChildFragmentManager");
            if (findPlayingFragment(childFm, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the fragment is (a subclass of) the 7.8.0 unified player
     * fragment and its PlayerViewModel reports active playback:
     * PlayerFragment.o0() -> PlayerViewModel.l() == k-flow && player.isPlaying().
     */
    private static boolean isPlayerFragmentPlaying(Object fragment) {
        Class<?> playerClass = classFor(PLAYER_FRAGMENT_CLASS);
        if (playerClass == null || !playerClass.isInstance(fragment)) {
            return false;
        }
        Object viewModel = invoke(fragment, "o0");
        if (viewModel == null) {
            Log.i(TAG, "AUTO_ENTER78: playerFragment found, viewModel=null");
            return false;
        }
        Object playing = invoke(viewModel, "l");
        Log.i(TAG, "AUTO_ENTER78: playerFragment l()=" + playing);
        return Boolean.TRUE.equals(playing);
    }

    private static Class<?> classFor(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable error) {
            Log.w(TAG, "AUTO_ENTER78: class missing: " + name);
            return null;
        }
    }

    private static Object invoke(Object target, String methodName) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Method method = c.getDeclaredMethod(methodName);
                method.setAccessible(true);
                return method.invoke(target);
            } catch (NoSuchMethodException notHere) {
                c = c.getSuperclass();
            } catch (Exception error) {
                Log.w(TAG, "AUTO_ENTER78: invoke " + methodName + " failed: " + error);
                return null;
            }
        }
        Log.w(TAG, "AUTO_ENTER78: method not found: " + methodName
                + " on " + target.getClass().getName());
        return null;
    }

    private static Object field(Object target, String fieldName) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field field = c.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException notHere) {
                c = c.getSuperclass();
            } catch (Exception error) {
                Log.w(TAG, "AUTO_ENTER78: field " + fieldName + " failed: " + error);
                return null;
            }
        }
        return null;
    }
}
