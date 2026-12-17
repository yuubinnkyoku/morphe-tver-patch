package org.example.tverpatches.extension;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Runtime bridge that turns the back gesture inside TVer's fullscreen
 * players into "leave fullscreen and keep playing" instead of stock's
 * "leave the player and stop playback".
 *
 * The patch hooks two funnels:
 *  - androidx.activity.OnBackPressedDispatcher.onBackPressed(), which every
 *    back gesture reaches: both the legacy Activity.onBackPressed() chain
 *    and the API 33+ predictive-back OnBackInvokedCallback bridge of
 *    ComponentActivity forward into it, before any enabled callback
 *    (fragment back stacks, Compose handlers) runs.
 *  - PlayerUiState.setVisibility() of the 7.4.1 Compose episode player, to
 *    capture its state holder (7.2.1 has no Compose player).
 *
 * When a back gesture arrives while the screen is landscape and a player is
 * showing, the bridge reflectively triggers TVer's own "exit fullscreen"
 * action (live/DVR: a method on LivePlaybackControllerView; VOD: the
 * captured state holder's screen-mode action) and consumes the gesture, so
 * the player screen and playback survive. Any other back gesture, any open
 * dialog or sheet, and every reflection miss keep stock behavior.
 *
 * Uses reflection deliberately: the extension is compiled independently
 * from the proprietary TVer APK, while the patch injects it into that APK.
 * Every decision is logged under MorpheBackGesture so a device run shows
 * exactly which names resolved and which did not.
 */
public final class BackGesture {
    private static final String TAG = "MorpheBackGesture";
    private static final String LIVE_CONTROLLER =
            "jp.hamitv.hamiand1.tver.legacy.player.live.LivePlaybackControllerView";
    private static final String VOD_HOST =
            "jp.hamitv.hamiand1.feature.episode.ui.screen.video.EpisodePersistentPlayerHostView";
    /** Hard stop for the decor scan so a pathological hierarchy cannot hang a back press. */
    private static final int MAX_SCAN_NODES = 2500;

    private static volatile WeakReference<Object> lastPlayerUiState = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastVisibilityState = new WeakReference<>(null);
    private static volatile Class<?> liveControllerClass;
    private static volatile Class<?> vodHostClass;
    private static volatile boolean liveControllerLookupDone;
    private static volatile boolean vodHostLookupDone;

    private BackGesture() {}

    /** Patch-injected entry of PlayerUiState.setVisibility (7.4.1 Compose player). */
    public static void notePlayerUiState(Object uiState, Object visibilityState) {
        lastPlayerUiState = new WeakReference<>(uiState);
        lastVisibilityState = new WeakReference<>(visibilityState);
    }

    /**
     * Patch-injected entry of OnBackPressedDispatcher.onBackPressed().
     * Returns true to consume the gesture (fullscreen was exited and the
     * stream keeps playing), false to run stock back handling.
     */
    public static boolean onBack(Object dispatcher) {
        try {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                return false;
            }
            Activity activity = findActivity(dispatcher);
            if (activity == null) {
                return false; // e.g. a dialog's own dispatcher
            }
            if (activity.isFinishing() || activity.isDestroyed()
                    || activity.isInPictureInPictureMode() || !activity.hasWindowFocus()) {
                // Leaving, in PiP, or a dialog/sheet window is on top.
                return false;
            }
            View decor = activity.getWindow() == null
                    ? null : activity.getWindow().getDecorView();
            if (decor == null) {
                return false;
            }
            boolean landscape = activity.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            if (!landscape) {
                // Stock behavior. Only note the rare "player visible while
                // portrait" case, which would mean fullscreen is portrait.
                if (findVisibleInstance(decor, liveControllerClass()) != null) {
                    Log.i(TAG, "back: portrait with live player visible, stock");
                } else if (findVisibleInstance(decor, vodHostClass()) != null) {
                    Log.i(TAG, "back: portrait with vod player visible, stock");
                }
                return false;
            }
            if (hasBlockingOverlay(decor)) {
                Log.i(TAG, "back: live menu/sheet open, stock");
                return false;
            }
            Log.i(TAG, "back: landscape on " + activity.getClass().getSimpleName());
            View live = findVisibleInstance(decor, liveControllerClass());
            if (live != null) {
                Log.i(TAG, "back: live controller " + live.getClass().getSimpleName());
                if (exitLiveFullScreen(live)) {
                    return true;
                }
            }
            View vodHost = findVisibleInstance(decor, vodHostClass());
            if (vodHost != null) {
                Object uiState = lastPlayerUiState.get();
                Log.i(TAG, "back: vod host visible, uiState=" + (uiState != null));
                if (uiState != null && exitVodFullScreen(uiState)) {
                    return true;
                }
            }
            Log.i(TAG, "back: no fullscreen exit applied, stock");
            return false;
        } catch (Throwable error) {
            Log.w(TAG, "back bridge failed, stock back: " + error);
            return false;
        }
    }

    //
    // Live / DVR (legacy LivePlaybackControllerView).
    //

    private static boolean exitLiveFullScreen(Object controller) {
        try {
            Field flag = null;
            int bestScore = 0;
            boolean anyFlag = false;
            for (Class<?> c = controller.getClass();
                    c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.getType() != boolean.class) continue;
                    String name = f.getName().toLowerCase();
                    if (!name.contains("full")) continue;
                    f.setAccessible(true);
                    anyFlag = true;
                    boolean value = f.getBoolean(controller);
                    int score = name.contains("screen") ? 2 : 1;
                    Log.i(TAG, "live flag candidate " + f.getName() + "=" + value);
                    if (value && score >= bestScore) {
                        bestScore = score;
                        flag = f;
                    }
                }
            }
            if (anyFlag && flag == null) {
                // A *full* flag exists and every one is false: the player
                // is rotated but not fullscreen. Keep stock behavior.
                Log.i(TAG, "live: fullscreen flags all false, not fullscreen");
                return false;
            }
            boolean heuristic = !anyFlag;
            if (heuristic) {
                Log.i(TAG, "live: no *full* boolean flag on "
                        + controller.getClass().getName() + ", heuristic mode");
            }
            Method action = pickLiveExitAction(controller.getClass(), heuristic);
            if (action == null) {
                Log.i(TAG, "live: no exit action found on "
                        + controller.getClass().getName() + ", stock");
                return false;
            }
            Class<?>[] params = action.getParameterTypes();
            if (params.length == 1 && params[0] == boolean.class) {
                action.invoke(controller, Boolean.FALSE);
            } else if (params.length == 1 && View.class.isAssignableFrom(params[0])) {
                action.invoke(controller, controller);
            } else if (params.length == 0) {
                action.invoke(controller);
            } else {
                Log.i(TAG, "live: action " + action.getName() + " has an unusable signature");
                return false;
            }
            if (flag != null) {
                boolean stillFullScreen = flag.getBoolean(controller);
                Log.i(TAG, "live: invoked " + action.getName() + ", "
                        + flag.getName() + " now " + stillFullScreen);
                return !stillFullScreen;
            }
            Log.i(TAG, "live: invoked " + action.getName() + " (unverified)");
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "live fullscreen exit failed: " + error);
            return false;
        }
    }

    /**
     * The controller's own click/toggle/set handler for the fullscreen
     * frame, e.g. onClickFullScreenFrame(View) after the pattern of the
     * verified onClickQualityFrame(View). Ranked by name and signature;
     * every candidate is logged for device-side diagnosis.
     */
    private static Method pickLiveExitAction(Class<?> type, boolean heuristic) {
        Method best = null;
        int bestScore = 0;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers())) continue;
                String name = m.getName().toLowerCase();
                if (!name.contains("full")) continue;
                if (name.startsWith("get") || name.startsWith("is")) continue;
                if (name.contains("enter") || name.contains("request")
                        || name.contains("open") || name.contains("show")
                        || name.contains("start") || name.contains("track")) continue;
                Class<?>[] params = m.getParameterTypes();
                int score;
                if (params.length == 1 && params[0] == boolean.class) {
                    // setFullScreen(false) is idempotent-safe in heuristic mode.
                    score = 3 + (heuristic ? 2 : 0);
                } else if (params.length == 1 && View.class.isAssignableFrom(params[0])) {
                    score = 4;
                } else if (params.length == 0) {
                    score = 3;
                } else {
                    continue;
                }
                if (name.contains("exit") || name.contains("leave") || name.contains("close")) {
                    score += 2;
                }
                if (name.contains("click") || name.contains("toggle")) {
                    score += 2;
                }
                if (name.contains("set") || name.contains("change")) {
                    score += 1;
                }
                m.setAccessible(true);
                Log.i(TAG, "live action candidate " + m.getName() + " score=" + score);
                if (score > bestScore) {
                    bestScore = score;
                    best = m;
                }
            }
        }
        return best;
    }

    //
    // VOD (7.4.1 Compose episode player).
    //

    private static boolean exitVodFullScreen(Object uiState) {
        try {
            Object mode = readScreenMode(uiState);
            String modeName = mode == null ? null : String.valueOf(mode);
            boolean knownFull;
            if (mode instanceof Boolean) {
                knownFull = (Boolean) mode;
                modeName = "fullscreen:" + mode;
            } else {
                knownFull = modeName != null && modeName.toLowerCase().contains("full");
            }
            Log.i(TAG, "vod: screenMode=" + modeName
                    + " visibility=" + String.valueOf(lastVisibilityState.get()));
            if (mode != null && !knownFull) {
                Log.i(TAG, "vod: not fullscreen, stock");
                return false;
            }
            Object[] action = findScreenModeAction(uiState);
            if (action == null) {
                Log.i(TAG, "vod: no screen-mode action found, stock");
                return false;
            }
            Method method = (Method) action[1];
            Object[] args = buildScreenModeArgs(method);
            if (args == null) {
                Log.i(TAG, "vod: no usable argument for " + method.getName() + ", stock");
                return false;
            }
            method.invoke(action[0], args);
            Object modeAfter = readScreenMode(uiState);
            String afterName = modeAfter == null ? null : String.valueOf(modeAfter);
            Log.i(TAG, "vod: invoked " + method.getName() + ", screenMode now " + afterName);
            if (mode instanceof Boolean) {
                return !Boolean.TRUE.equals(modeAfter);
            }
            if (modeName != null) {
                return afterName == null || !afterName.toLowerCase().contains("full");
            }
            return true; // No readable mode; the stock action ran.
        } catch (Throwable error) {
            Log.w(TAG, "vod fullscreen exit failed: " + error);
            return false;
        }
    }

    /** Current screen mode via a getter/field, or null when unreadable. */
    private static Object readScreenMode(Object uiState) {
        try {
            Method chosen = null;
            int chosenScore = 0;
            for (Class<?> c = uiState.getClass();
                    c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getParameterTypes().length != 0) continue;
                    if (m.getReturnType() == void.class) continue;
                    String name = m.getName().toLowerCase();
                    int score = 0;
                    if (name.contains("screenmode")) {
                        score = name.startsWith("get") ? 3 : 2;
                    } else if (name.equals("isfullscreen")) {
                        score = 2;
                    }
                    if (score == 0) continue;
                    m.setAccessible(true);
                    if (score > chosenScore) {
                        chosenScore = score;
                        chosen = m;
                    }
                }
            }
            if (chosen != null) {
                Log.i(TAG, "vod mode getter " + chosen.getName());
                return chosen.invoke(uiState);
            }
            for (Class<?> c = uiState.getClass();
                    c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    String name = f.getName().toLowerCase();
                    if (!name.contains("screenmode") && !name.contains("fullscreen")) continue;
                    if (f.getType() != boolean.class && !f.getType().isEnum()) continue;
                    f.setAccessible(true);
                    Log.i(TAG, "vod mode field " + f.getName());
                    return f.get(uiState);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "vod mode read failed: " + error);
        }
        return null;
    }

    /**
     * The screen-mode action (applyScreenModeAction was seen calling
     * PlayerUiState.setVisibility on 7.4.1). Searched on the state holder
     * itself and on its direct field values, in case it lives on a
     * neighboring handler object.
     */
    private static Object[] findScreenModeAction(Object uiState) {
        List<Object> targets = new ArrayList<>();
        targets.add(uiState);
        try {
            for (Field f : instanceFields(uiState.getClass())) {
                Object value = f.get(uiState);
                if (value != null && !isTrivial(value)) {
                    targets.add(value);
                }
            }
        } catch (Throwable ignored) {}
        for (Object target : targets) {
            for (Class<?> c = target.getClass();
                    c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    String name = m.getName().toLowerCase();
                    if (!name.contains("screenmodeaction")
                            && !name.equals("applyscreenmode")) continue;
                    if (m.getParameterTypes().length > 1) continue;
                    if (Modifier.isAbstract(m.getModifiers())) continue;
                    m.setAccessible(true);
                    Log.i(TAG, "vod action " + m.getName() + " on " + c.getName());
                    return new Object[]{target, m};
                }
            }
        }
        return null;
    }

    /** Argument for the action: none, false, or the best "normal" constant. */
    private static Object[] buildScreenModeArgs(Method method) {
        Class<?>[] params = method.getParameterTypes();
        if (params.length == 0) {
            return new Object[0];
        }
        if (params.length != 1) {
            return null;
        }
        Class<?> type = params[0];
        if (type == boolean.class) {
            return new Object[]{Boolean.FALSE};
        }
        Object[] constants = type.isEnum() ? type.getEnumConstants() : staticInstances(type);
        if (constants == null) {
            return null;
        }
        Object best = null;
        int bestScore = 0;
        for (Object constant : constants) {
            String name = String.valueOf(constant).toLowerCase();
            if (name.contains("full")) continue;
            int score = 0;
            if (name.contains("exit") || name.contains("leave")) {
                score = 5;
            } else if (name.contains("toggle")) {
                score = 4;
            } else if (name.contains("normal") || name.contains("default")
                    || name.contains("portrait") || name.contains("standard")
                    || name.contains("inline") || name.contains("small")
                    || name.contains("basic")) {
                score = 3;
            }
            Log.i(TAG, "vod constant candidate " + name + " score=" + score);
            if (score > bestScore) {
                bestScore = score;
                best = constant;
            }
        }
        return best != null ? new Object[]{best} : null;
    }

    private static Object[] staticInstances(Class<?> type) {
        List<Object> found = new ArrayList<>();
        try {
            for (Field f : type.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || f.getType() != type) continue;
                f.setAccessible(true);
                Object value = f.get(null);
                if (value != null) {
                    found.add(value);
                }
            }
        } catch (Throwable ignored) {}
        return found.isEmpty() ? null : found.toArray();
    }

    //
    // View-tree and reflection helpers.
    //

    private interface NodeCheck {
        boolean matches(View view);
    }

    private static View scan(View root, NodeCheck check) {
        if (root == null) {
            return null;
        }
        Deque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < MAX_SCAN_NODES) {
            View view = queue.poll();
            visited++;
            if (check.matches(view)) {
                return view;
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    queue.add(group.getChildAt(i));
                }
            }
        }
        return null;
    }

    private static View findVisibleInstance(View decor, Class<?> type) {
        if (type == null) {
            return null;
        }
        return scan(decor, view -> type.isInstance(view) && view.isShown() && view.getWidth() > 0);
    }

    /**
     * The live player's in-layout sheets (LiveVideoQualityMenu,
     * LiveVideoSpeedMenu, ...) own the back gesture while shown; a back
     * press must close them, not leave fullscreen.
     */
    private static boolean hasBlockingOverlay(View decor) {
        return scan(decor, view -> {
            if (!view.isShown() || view.getWidth() <= 0) {
                return false;
            }
            String name = view.getClass().getName();
            if (!name.startsWith("jp.hamitv.hamiand1.tver.legacy.player.live.")) {
                return false;
            }
            String simple = view.getClass().getSimpleName().toLowerCase();
            return simple.contains("menu") || simple.contains("sheet");
        }) != null;
    }

    /**
     * The host activity of a dispatcher: the activity's dispatcher holds it
     * through its fallback callback (an anonymous class or lambda capturing
     * the ComponentActivity), reachable within two field hops.
     */
    private static Activity findActivity(Object dispatcher) {
        if (dispatcher instanceof Activity) {
            return (Activity) dispatcher;
        }
        try {
            List<Field> fields = instanceFields(dispatcher.getClass());
            for (Field f : fields) {
                Object value = f.get(dispatcher);
                if (value instanceof Activity) {
                    return (Activity) value;
                }
            }
            for (Field f : fields) {
                Object value = f.get(dispatcher);
                if (value == null || value == dispatcher) {
                    continue;
                }
                String name = value.getClass().getName();
                if (name.startsWith("java.") || name.startsWith("android.")) {
                    continue;
                }
                for (Field g : instanceFields(value.getClass())) {
                    Object inner = g.get(value);
                    if (inner instanceof Activity) {
                        return (Activity) inner;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static List<Field> instanceFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                f.setAccessible(true);
                fields.add(f);
            }
        }
        return fields;
    }

    private static boolean isTrivial(Object value) {
        String name = value.getClass().getName();
        return name.startsWith("java.") || name.startsWith("android.")
                || name.startsWith("kotlin.") || name.startsWith("javax.");
    }

    private static Class<?> liveControllerClass() {
        if (!liveControllerLookupDone) {
            liveControllerClass = classFor(LIVE_CONTROLLER);
            liveControllerLookupDone = true;
            Log.i(TAG, "live controller class " + liveControllerClass);
        }
        return liveControllerClass;
    }

    private static Class<?> vodHostClass() {
        if (!vodHostLookupDone) {
            vodHostClass = classFor(VOD_HOST);
            vodHostLookupDone = true;
            Log.i(TAG, "vod host class " + vodHostClass);
        }
        return vodHostClass;
    }

    private static Class<?> classFor(String name) {
        try {
            return Class.forName(name, false, BackGesture.class.getClassLoader());
        } catch (Throwable error) {
            return null;
        }
    }
}
