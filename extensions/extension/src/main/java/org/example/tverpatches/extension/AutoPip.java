package org.example.tverpatches.extension;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Context;
import android.os.Build;
import android.widget.Toast;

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
 * uses: FragmentManager n1.c (FragmentStore y1) -> y1.d() (ArrayList) ->
 * androidx.fragment.app.x1.c (Fragment). Child fragment managers are
 * visited recursively via Fragment.getChildFragmentManager(), which kept
 * its name.
 *
 * All diagnostics go to MorpheLog (logcat + in-app copyable file) so
 * failures can be triaged on-device without adb: diagnose() dumps every
 * fragment it visits.
 *
 * Uses reflection deliberately: the extension is compiled independently
 * from the proprietary TVer APK, while the patch injects it into that APK.
 */
public final class AutoPip {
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
                MorpheLog.event(activity, "AUTO_ENTER78: skipped, SDK<26");
                return;
            }
            if (activity.isInPictureInPictureMode()) {
                MorpheLog.event(activity, "AUTO_ENTER78: already in PiP");
                return;
            }
            boolean playing = isPlayerActive(activity);
            MorpheLog.event(activity, "AUTO_ENTER78: playing=" + playing
                    + " activity=" + activity.getClass().getSimpleName());
            if (!playing) {
                return;
            }
            PictureInPictureParams params =
                    new PictureInPictureParams.Builder().build();
            boolean entered = activity.enterPictureInPictureMode(params);
            MorpheLog.event(activity, "AUTO_ENTER78: result=" + entered);
        } catch (Throwable error) {
            MorpheLog.event(activity, "AUTO_ENTER78: failed: " + error);
        }
    }

    /**
     * Manual diagnosis from the Morphe settings dialog or the PiP TEST
     * button: run the same walk with verbose logging, show a toast, and
     * never enter PiP. The log lines let us see exactly which fragments
     * the walk reaches and what PlayerViewModel.l() reports.
     */
    public static void diagnose(Activity activity) {
        try {
            if (activity == null) {
                return;
            }
            MorpheLog.event(activity, "DIAG: start walk");
            boolean playing = isPlayerActive(activity);
            MorpheLog.event(activity, "DIAG: done, playing=" + playing);
            Toast.makeText(activity,
                    "PiP診断: playing=" + playing + "\n(ログをコピーして貼り付けください)",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable error) {
            MorpheLog.event(activity, "DIAG: failed: " + error);
            try {
                Toast.makeText(activity, "PiP診断失敗: " + error, Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isPlayerActive(Activity activity) {
        Object fm = invoke(activity, "getSupportFragmentManager");
        if (fm == null) {
            MorpheLog.event(activity, "DIAG: getSupportFragmentManager=null");
            return false;
        }
        return findPlayingFragment(activity, fm, 0);
    }

    private static boolean findPlayingFragment(Context context, Object fm, int depth) {
        if (fm == null || depth > MAX_WALK_DEPTH) {
            return false;
        }
        Class<?> entryClass = classFor(X1_CLASS);
        if (entryClass == null) {
            MorpheLog.event(context, "DIAG: androidx.fragment.app.x1 not found");
            return false;
        }
        Object records = field(fm, "c");
        if (records == null) {
            MorpheLog.event(context, "DIAG: FragmentStore(n1.c)=null at depth " + depth);
            return false;
        }
        Object entries = invoke(records, "d");
        if (!(entries instanceof List)) {
            MorpheLog.event(context, "DIAG: y1.d() not a List: "
                    + (entries == null ? "null" : entries.getClass().getName()));
            return false;
        }
        List<?> list = (List<?>) entries;
        MorpheLog.event(context, "DIAG: depth=" + depth + " records=" + list.size());
        for (Object entry : list) {
            if (entry == null || !entryClass.isInstance(entry)) {
                MorpheLog.event(context, "DIAG: entry skipped: "
                        + (entry == null ? "null" : entry.getClass().getName()));
                continue;
            }
            Object fragment = field(entry, "c");
            if (fragment == null) {
                MorpheLog.event(context, "DIAG: x1.c fragment=null");
                continue;
            }
            if (isPlayerFragmentPlaying(context, fragment)) {
                return true;
            }
            Object childFm = invoke(fragment, "getChildFragmentManager");
            if (findPlayingFragment(context, childFm, depth + 1)) {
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
    private static boolean isPlayerFragmentPlaying(Context context, Object fragment) {
        Class<?> playerClass = classFor(PLAYER_FRAGMENT_CLASS);
        if (playerClass == null) {
            return false;
        }
        String cls = fragment.getClass().getName();
        boolean resumed = booleanResult(invoke(fragment, "isResumed"));
        boolean isPlayer = playerClass.isInstance(fragment);
        MorpheLog.event(context, "DIAG: frag=" + cls + " resumed=" + resumed
                + " player=" + isPlayer);
        if (!isPlayer) {
            return false;
        }
        Object viewModel = invoke(fragment, "o0");
        if (viewModel == null) {
            MorpheLog.event(context, "DIAG: PlayerFragment found, o0()=null");
            return false;
        }
        Object playing = invoke(viewModel, "l");
        MorpheLog.event(context, "DIAG: PlayerFragment l()=" + playing);
        return Boolean.TRUE.equals(playing);
    }

    private static boolean booleanResult(Object value) {
        return Boolean.TRUE.equals(value);
    }

    private static Class<?> classFor(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable error) {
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
                MorpheLog.event(null, "DIAG: invoke " + methodName + " on "
                        + target.getClass().getSimpleName() + " failed: " + error);
                return null;
            }
        }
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
                MorpheLog.event(null, "DIAG: field " + fieldName + " on "
                        + target.getClass().getSimpleName() + " failed: " + error);
                return null;
            }
        }
        return null;
    }
}
