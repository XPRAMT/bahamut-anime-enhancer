package dev.xpramt.bahamutenhancer;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.SeekBar;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedModule;

/**
 * Replaces Anime1's event-count-dependent brightness/volume movement with an absolute
 * ACTION_DOWN-relative mapping anchored to Android framework boundaries and un-obfuscated VideoViews.
 */
public final class HookEntry extends XposedModule {
    private static final String TARGET_PACKAGE = "tw.com.gamer.android.animad";
    private static final String DEFAULT_PREFS_NAME = TARGET_PACKAGE + "_preferences";
    private static final String NATIVE_GESTURE_PREF_KEY = "prefs_enable_volume_brightness_gesture";
    private static final String PLAYBACK_SETTING_LAYOUT_NAME = "player_playback_setting_layout";
    private static final String CUSTOM_LIST_BOTTOM_SHEET_LAYOUT_NAME = "layout_custom_list_bottom_sheet";
    private static final String DANMAKU_VIEW_CLASS =
            "tw.com.gamer.android.animad.player.danmaku.AnimadDanmakuView";
    private static final String[] VIDEO_VIEWS = {
            "tw.com.gamer.android.animad.player.AnimadVideoView",
            "tw.com.gamer.android.animad.party.ui.PartyVideoView",
            "tw.com.gamer.android.animad.player.portrait.PortraitAnimadVideoView"
    };

    private static final int GESTURE_BRIGHTNESS = 2;
    private static final int GESTURE_VOLUME = 3;
    private static final long SYSTEM_WRITE_INTERVAL_MS = 50L;
    private static final long FAST_FORWARD_MIN_DELAY_MS = 300L;

    private static final Map<Object, GestureState> STATES =
            Collections.synchronizedMap(new WeakHashMap<Object, GestureState>());

    private static final ThreadLocal<TouchFrame> ACTIVE_TOUCH = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_MODULE_WRITE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_TEMPLATE_INFLATE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_SYNTHETIC_CANCEL = new ThreadLocal<>();
    private static final ThreadLocal<MotionEvent> CENTERED_DOUBLE_TAP = new ThreadLocal<>();

    /** Class loaders of the target hooked by this generation; handed to the next one on a hot reload. */
    private final List<ClassLoader> hooked = Collections.synchronizedList(new ArrayList<>());
    private final Set<Class<?>> hookedControllers = Collections.synchronizedSet(new HashSet<>());
    private final Set<Class<?>> hookedGestureListeners = Collections.synchronizedSet(new HashSet<>());
    private volatile boolean frameworkHooksInstalled;
    private volatile boolean danmakuProbeHooked;
    private volatile int playbackSettingLayoutId;
    private volatile int customListBottomSheetLayoutId;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        Xp.init(this);
        Xp.log("module loaded in " + param.getProcessName() + " api=" + getApiVersion()
                + " framework=" + getFrameworkName() + " " + getFrameworkVersion());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (TARGET_PACKAGE.equals(param.getPackageName())) {
            installHooks(param.getClassLoader());
        }
    }

    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        SpeedMenuHook.onHotReloading();
        List<ClassLoader> loaders;
        synchronized (hooked) {
            loaders = new ArrayList<>(hooked);
        }
        if (loaders.isEmpty()) {
            Xp.log("hot reload refused: nothing hooked yet");
            return false;
        }
        // Only the target's class loaders cross: nothing created under this module's class loader.
        param.setSavedInstanceState(loaders.toArray());
        Xp.log("hot reloading");
        return true;
    }

    @Override
    public void onHotReloaded(HotReloadedParam param) {
        super.onHotReloaded(param); // unhooks every hook of the old generation
        Xp.init(this);
        Xp.log("hot reloaded in " + param.getProcessName());
        Object saved = param.getSavedInstanceState();
        if (saved instanceof Object[]) {
            for (Object loader : (Object[]) saved) {
                installHooks((ClassLoader) loader);
            }
        }
    }

    private void installHooks(ClassLoader classLoader) {
        hooked.add(classLoader);
        installFrameworkHooks();
        SpeedMenuHook.installComposeHook(classLoader);
        hookDanmakuProbe(classLoader);
        for (String videoViewName : VIDEO_VIEWS) {
            hookViaVideoView(videoViewName, classLoader);
        }
    }

    private void installFrameworkHooks() {
        if (frameworkHooksInstalled) {
            return;
        }
        try {
            Xp.findAndHookMethod(LayoutInflater.class, "inflate",
                    int.class, ViewGroup.class, boolean.class, new Xp.MethodHook() {
                        @Override
                        protected void after(Xp.Param param) {
                            handleLayoutInflate(param);
                        }
                    });
            Xp.findAndHookMethod(View.class, "setOnClickListener",
                    View.OnClickListener.class, new Xp.MethodHook() {
                        @Override
                        protected void after(Xp.Param param) {
                            SpeedMenuHook.onViewClickListenerSet(param);
                        }
                    });
            Xp.findAndHookMethod(Handler.class, "postDelayed",
                    Runnable.class, long.class, new Xp.MethodHook() {
                        @Override
                        protected void before(Xp.Param param) {
                            handleHandlerPostDelayed(param);
                        }
                    });
            Xp.findAndHookMethod(AudioManager.class, "setStreamVolume",
                    int.class, int.class, int.class, new Xp.MethodHook() {
                        @Override
                        protected void before(Xp.Param param) {
                            if (Boolean.TRUE.equals(IN_MODULE_WRITE.get())) {
                                return;
                            }
                            TouchFrame frame = ACTIVE_TOUCH.get();
                            if (frame != null && frame.state != null
                                    && frame.state.nativeGestureEnabled && !frame.state.multiTouch) {
                                frame.nativeVolumeIntercepted = true;
                                param.setResult(null);
                            }
                        }
                    });
            Xp.findAndHookMethod(Window.class, "setAttributes",
                    WindowManager.LayoutParams.class, new Xp.MethodHook() {
                        @Override
                        protected void before(Xp.Param param) {
                            if (Boolean.TRUE.equals(IN_MODULE_WRITE.get())) {
                                return;
                            }
                            TouchFrame frame = ACTIVE_TOUCH.get();
                            if (frame != null && frame.state != null
                                    && frame.state.nativeGestureEnabled && !frame.state.multiTouch) {
                                // Native mutates Window.getAttributes() in place before calling setAttributes().
                                if (param.args.length > 0
                                        && param.args[0] instanceof WindowManager.LayoutParams) {
                                    ((WindowManager.LayoutParams) param.args[0]).screenBrightness =
                                            frame.savedScreenBrightness;
                                }
                                frame.nativeBrightnessIntercepted = true;
                                param.setResult(null);
                            }
                        }
                    });
            frameworkHooksInstalled = true;
            log("Hooked framework boundaries");
        } catch (Throwable throwable) {
            log("Framework hooks failed: " + throwable);
        }
    }

    private void handleLayoutInflate(Xp.Param param) {
        if (Boolean.TRUE.equals(IN_TEMPLATE_INFLATE.get())) {
            return;
        }
        if (param.args.length < 1 || !(param.args[0] instanceof Integer)
                || !(param.getResult() instanceof View)) {
            return;
        }
        int resId = (Integer) param.args[0];
        if (resId == 0) {
            return;
        }
        int targetSettingId = playbackSettingLayoutId;
        int targetSheetId = customListBottomSheetLayoutId;
        if ((targetSettingId == 0 || targetSheetId == 0)
                && param.thisObject instanceof LayoutInflater) {
            Context ctx = ((LayoutInflater) param.thisObject).getContext();
            if (ctx != null && TARGET_PACKAGE.equals(ctx.getPackageName())) {
                if (targetSettingId == 0) {
                    targetSettingId = ctx.getResources().getIdentifier(
                            PLAYBACK_SETTING_LAYOUT_NAME, "layout", TARGET_PACKAGE);
                    if (targetSettingId != 0) {
                        playbackSettingLayoutId = targetSettingId;
                    }
                }
                if (targetSheetId == 0) {
                    targetSheetId = ctx.getResources().getIdentifier(
                            CUSTOM_LIST_BOTTOM_SHEET_LAYOUT_NAME, "layout", TARGET_PACKAGE);
                    if (targetSheetId != 0) {
                        customListBottomSheetLayoutId = targetSheetId;
                    }
                }
            }
        }
        if (targetSettingId != 0 && resId == targetSettingId) {
            runInTemplateInflate(() -> PlaybackSettingUi.inject((View) param.getResult()));
        } else if (targetSheetId != 0 && resId == targetSheetId) {
            SpeedMenuHook.onBottomSheetInflated((View) param.getResult());
        }
    }

    static void runInTemplateInflate(Runnable action) {
        Boolean previous = IN_TEMPLATE_INFLATE.get();
        IN_TEMPLATE_INFLATE.set(Boolean.TRUE);
        try {
            action.run();
        } finally {
            if (previous == null) {
                IN_TEMPLATE_INFLATE.remove();
            } else {
                IN_TEMPLATE_INFLATE.set(previous);
            }
        }
    }

    private static void handleHandlerPostDelayed(Xp.Param param) {
        TouchFrame frame = ACTIVE_TOUCH.get();
        if (frame == null || !frame.suppressFastForward2x || param.args.length < 2) {
            return;
        }
        if (!(param.args[1] instanceof Long)) {
            return;
        }
        long delayMs = (Long) param.args[1];
        if (delayMs >= FAST_FORWARD_MIN_DELAY_MS
                && TargetResolver.isOwnedHandler(frame.controller, param.thisObject)) {
            param.setResult(Boolean.TRUE);
        }
    }

    /**
     * Native controllers only dispatch touch events to AnimadDanmakuView when playback UI is unlocked.
     * Observing that call on the un-obfuscated DanmakuView avoids probing obfuscated lock fields.
     */
    private void hookDanmakuProbe(ClassLoader classLoader) {
        if (danmakuProbeHooked) {
            return;
        }
        try {
            Class<?> danmakuView = Xp.findClass(DANMAKU_VIEW_CLASS, classLoader);
            Method onTouchEvent = Xp.findMethodInAppHierarchy(
                    danmakuView, "onTouchEvent", MotionEvent.class);
            if (onTouchEvent == null) {
                log("Skipped " + DANMAKU_VIEW_CLASS + ": missing onTouchEvent");
                return;
            }
            Xp.hookMethod(onTouchEvent, new Xp.MethodHook() {
                @Override
                protected void before(Xp.Param param) {
                    TouchFrame frame = ACTIVE_TOUCH.get();
                    if (frame != null && frame.state != null) {
                        frame.state.nativeTouchActive = true;
                    }
                }
            });
            danmakuProbeHooked = true;
            log("Hooked " + DANMAKU_VIEW_CLASS);
        } catch (Throwable throwable) {
            log("Skipped " + DANMAKU_VIEW_CLASS + ": " + throwable.getClass().getSimpleName());
        }
    }

    private void hookViaVideoView(String videoViewName, ClassLoader classLoader) {
        try {
            Class<?> videoViewClass = Xp.findClass(videoViewName, classLoader);
            Class<?> controller = TargetResolver.resolveController(videoViewClass);
            if (controller == null) {
                log("Skipped " + videoViewName + ": controller not resolved");
                return;
            }
            if (hookedControllers.add(controller)) {
                hookController(videoViewName, controller);
            }
            Class<?> gestureListener = TargetResolver.resolveGestureListener(controller);
            if (gestureListener == null) {
                log("Skipped gesture listener for " + controller.getName());
            } else if (hookedGestureListeners.add(gestureListener)) {
                hookGestureListener(gestureListener);
            }
        } catch (Throwable throwable) {
            log("Skipped " + videoViewName + ": " + throwable.getClass().getSimpleName());
        }
    }

    private void hookController(String videoViewName, Class<?> controller) {
        Method onTouch = Xp.findMethodInAppHierarchy(
                controller, "onTouch", View.class, MotionEvent.class);
        if (onTouch == null) {
            log("Skipped controller " + controller.getName() + ": missing onTouch");
            return;
        }
        Xp.hookMethod(onTouch, new Xp.MethodHook() {
            @Override
            protected void before(Xp.Param param) {
                onControllerTouchBefore(param, onTouch);
            }

            @Override
            protected void after(Xp.Param param) {
                onControllerTouchAfter(param, onTouch);
            }
        });

        Method onTouchEvent = Xp.findMethodInAppHierarchy(
                controller, "onTouchEvent", MotionEvent.class);
        if (onTouchEvent != null) {
            Xp.hookMethod(onTouchEvent, new Xp.MethodHook() {
                @Override
                protected void before(Xp.Param param) {
                    if (Boolean.TRUE.equals(IN_SYNTHETIC_CANCEL.get())) {
                        return;
                    }
                    GestureState state = STATES.get(param.thisObject);
                    boolean suppress2x = state != null ? state.precisionInitialTrigger
                            : ModulePreferences.loadHighPrecisionGesturesForHook();
                    TouchFrame frame = new TouchFrame(param.thisObject, null, null, suppress2x, Float.NaN);
                    frame.previous = ACTIVE_TOUCH.get();
                    ACTIVE_TOUCH.set(frame);
                }

                @Override
                protected void after(Xp.Param param) {
                    if (Boolean.TRUE.equals(IN_SYNTHETIC_CANCEL.get())) {
                        return;
                    }
                    TouchFrame frame = ACTIVE_TOUCH.get();
                    if (frame != null) {
                        ACTIVE_TOUCH.set(frame.previous);
                    }
                }
            });
        }
        log("Hooked controller " + controller.getName() + " via " + videoViewName);
        SpeedMenuHook.hookControllerSpeed(controller);
    }

    private void hookGestureListener(Class<?> gestureListener) {
        Method onDoubleTap = Xp.findMethodInAppHierarchy(
                gestureListener, "onDoubleTap", MotionEvent.class);
        if (onDoubleTap == null) {
            log("Skipped gesture listener " + gestureListener.getName() + ": missing onDoubleTap");
            return;
        }
        Field ownerViewField = TargetResolver.findOwnerViewField(gestureListener);
        Xp.hookMethod(onDoubleTap, new Xp.MethodHook() {
            @Override
            protected void before(Xp.Param param) {
                if (!ModulePreferences.loadDoubleTapPlayPauseForHook()
                        || param.args.length < 1 || !(param.args[0] instanceof MotionEvent)) {
                    return;
                }
                MotionEvent original = (MotionEvent) param.args[0];
                float widthPixels = resolveDisplayWidth(param.thisObject, ownerViewField);
                MotionEvent centered = MotionEvent.obtain(
                        original.getDownTime(),
                        original.getEventTime(),
                        original.getAction(),
                        widthPixels / 2.0f,
                        original.getRawY(),
                        original.getMetaState());
                CENTERED_DOUBLE_TAP.set(centered);
                param.args[0] = centered;
            }

            @Override
            protected void after(Xp.Param param) {
                MotionEvent centered = CENTERED_DOUBLE_TAP.get();
                if (centered != null) {
                    CENTERED_DOUBLE_TAP.remove();
                    centered.recycle();
                }
            }
        });
        log("Hooked gesture listener " + gestureListener.getName());
    }

    private static float resolveDisplayWidth(Object listener, Field ownerViewField) {
        if (ownerViewField != null && listener != null) {
            try {
                Object owner = ownerViewField.get(listener);
                if (owner instanceof View) {
                    return ((View) owner).getResources().getDisplayMetrics().widthPixels;
                }
            } catch (IllegalAccessException ignored) {
                // Fall back to system display metrics.
            }
        }
        return Resources.getSystem().getDisplayMetrics().widthPixels;
    }

    private void onControllerTouchBefore(Xp.Param param, Method onTouchMethod) {
        if (Boolean.TRUE.equals(IN_SYNTHETIC_CANCEL.get())) {
            return;
        }
        Object controller = param.thisObject;
        View view = param.args.length > 0 ? (View) param.args[0] : null;
        MotionEvent event = param.args.length > 1 ? (MotionEvent) param.args[1] : null;
        if (event == null) {
            return;
        }

        Activity activity = unwrapActivity(controller, view);
        int action = event.getActionMasked();
        GestureState state;
        if (action == MotionEvent.ACTION_DOWN) {
            state = createDownState(controller, view, activity, event);
            STATES.put(controller, state);
        } else {
            state = STATES.get(controller);
        }

        float savedBrightness = readWindowBrightness(activity);
        boolean suppress2x = state != null ? state.precisionInitialTrigger
                : ModulePreferences.loadHighPrecisionGesturesForHook();
        TouchFrame frame = new TouchFrame(controller, activity, state, suppress2x, savedBrightness);
        frame.previous = ACTIVE_TOUCH.get();
        ACTIVE_TOUCH.set(frame);

        if (state == null) {
            return;
        }

        if (action == MotionEvent.ACTION_POINTER_DOWN || event.getPointerCount() > 1) {
            if (!state.multiTouch) {
                state.multiTouch = true;
                if (state.activeGesture != 0) {
                    state.activeGesture = 0;
                    hideAllWidgets(activity);
                }
            }
            return;
        }

        if (action == MotionEvent.ACTION_MOVE) {
            if (state.multiTouch) {
                return;
            }
            state.moveCallbacks++;
            state.historicalSamples += event.getHistorySize();
            state.currentX = event.getX();
            state.currentY = event.getY();
            updateViewDimensions(state, controller, view);

            if (state.activeGesture == GESTURE_BRIGHTNESS) {
                applyBrightness(controller, activity);
                param.setResult(Boolean.TRUE);
                return;
            }
            if (state.activeGesture == GESTURE_VOLUME) {
                applyVolume(controller, activity);
                param.setResult(Boolean.TRUE);
                return;
            }
            if (state.enabled && state.nativeGestureEnabled && state.precisionInitialTrigger
                    && state.nativeTouchActive && !state.horizontalGesture) {
                float dx = Math.abs(state.currentX - state.downX);
                float dy = Math.abs(state.currentY - state.downY);
                if (dx > dy && dx >= state.touchSlop) {
                    state.horizontalGesture = true;
                    return;
                }
                if (dy > dx && isVerticalGesturePastOneStep(activity, state)) {
                    state.activeGesture = state.downX < state.width / 2.0f
                            ? GESTURE_BRIGHTNESS : GESTURE_VOLUME;
                    sendSyntheticCancel(onTouchMethod, controller, view, event);
                    if (state.activeGesture == GESTURE_BRIGHTNESS) {
                        applyBrightness(controller, activity);
                    } else {
                        applyVolume(controller, activity);
                    }
                    param.setResult(Boolean.TRUE);
                }
            }
        } else if (action == MotionEvent.ACTION_UP) {
            if (state.moveCallbacks > 0) {
                log("[DEBUG-motion64] moves=" + state.moveCallbacks
                        + " history=" + state.historicalSamples
                        + " action=up");
            }
            if (state.activeGesture == GESTURE_BRIGHTNESS || state.activeGesture == GESTURE_VOLUME) {
                state.currentY = event.getY();
                state.ended = true;
                if (state.activeGesture == GESTURE_BRIGHTNESS) {
                    applyBrightness(controller, activity);
                } else {
                    applyVolume(controller, activity);
                }
                finishEndedGesture(controller, activity, state);
                param.setResult(Boolean.TRUE);
            }
        } else if (action == MotionEvent.ACTION_CANCEL) {
            if (state.activeGesture != 0) {
                state.activeGesture = 0;
                hideAllWidgets(activity);
            }
            STATES.remove(controller);
        }
    }

    private void onControllerTouchAfter(Xp.Param param, Method onTouchMethod) {
        if (Boolean.TRUE.equals(IN_SYNTHETIC_CANCEL.get())) {
            return;
        }
        TouchFrame frame = ACTIVE_TOUCH.get();
        if (frame == null) {
            return;
        }
        ACTIVE_TOUCH.set(frame.previous);

        Object controller = frame.controller;
        Activity activity = frame.activity;
        GestureState state = frame.state;
        View view = param.args.length > 0 ? (View) param.args[0] : null;
        MotionEvent event = param.args.length > 1 ? (MotionEvent) param.args[1] : null;

        if ((frame.nativeBrightnessIntercepted || frame.nativeVolumeIntercepted) && state != null) {
            if (!state.enabled) {
                if (frame.nativeBrightnessIntercepted) {
                    hideWidget(activity, "brightness_widget_seekbar", "brightness_widget_icon");
                }
                if (frame.nativeVolumeIntercepted) {
                    hideWidget(activity, "volume_widget_seekbar", "volume_widget_icon");
                }
            } else if (state.nativeGestureEnabled && !state.multiTouch && state.activeGesture == 0) {
                state.activeGesture = frame.nativeBrightnessIntercepted
                        ? GESTURE_BRIGHTNESS : GESTURE_VOLUME;
                if (event != null) {
                    sendSyntheticCancel(onTouchMethod, controller, view, event);
                }
                if (state.activeGesture == GESTURE_BRIGHTNESS) {
                    applyBrightness(controller, activity);
                } else {
                    applyVolume(controller, activity);
                }
            }
        }

        if (event != null && event.getActionMasked() == MotionEvent.ACTION_UP
                && state != null && state.activeGesture == 0) {
            STATES.remove(controller);
        }
    }

    private GestureState createDownState(Object controller, View view, Activity activity, MotionEvent event) {
        GestureState state = new GestureState();
        state.downX = event.getX();
        state.currentX = state.downX;
        state.downY = event.getY();
        state.currentY = state.downY;
        state.height = 1;
        state.width = 1;
        updateViewDimensions(state, controller, view);
        state.sweepPercent = ModulePreferences.loadSweepPercentForHook();
        state.precisionInitialTrigger = ModulePreferences.loadHighPrecisionGesturesForHook();
        state.nativeGestureEnabled = isNativeBrightnessVolumeGestureEnabled(activity, view, controller);
        state.enabled = GestureMapper.isWithinSafeArea(state.downY, state.height);
        state.nativeTouchActive = !danmakuProbeHooked;
        Context ctx = activity != null ? activity : resolveContext(controller, view);
        state.touchSlop = ctx != null ? ViewConfiguration.get(ctx).getScaledTouchSlop() : 24;
        return state;
    }

    private static void updateViewDimensions(GestureState state, Object controller, View view) {
        View target = view != null && view.getHeight() > 0 && view.getWidth() > 0
                ? view
                : (controller instanceof View ? (View) controller : null);
        if (target != null) {
            if (target.getHeight() > 0) {
                state.height = target.getHeight();
            }
            if (target.getWidth() > 0) {
                state.width = target.getWidth();
            }
        }
    }

    private static void sendSyntheticCancel(Method onTouchMethod, Object controller, View view,
                                            MotionEvent source) {
        if (onTouchMethod == null || source == null) {
            return;
        }
        MotionEvent cancel = MotionEvent.obtain(source);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        IN_SYNTHETIC_CANCEL.set(Boolean.TRUE);
        try {
            onTouchMethod.invoke(controller, view, cancel);
        } catch (Throwable ignored) {
            // Best-effort cleanup of native gesture detector state.
        } finally {
            IN_SYNTHETIC_CANCEL.remove();
            cancel.recycle();
        }
    }

    private boolean isVerticalGesturePastOneStep(Activity activity, GestureState state) {
        if (activity == null) {
            return false;
        }
        float deltaX = Math.abs(state.currentX - state.downX);
        float deltaY = Math.abs(state.currentY - state.downY);
        if (deltaY <= deltaX) {
            return false;
        }
        if (state.downX < state.width / 2.0f) {
            float level = readBrightness(activity);
            return GestureMapper.crossesStep(level, state.downY, state.currentY, state.height,
                    state.sweepPercent, 100);
        }
        AudioManager audioManager = audioManager(activity);
        if (audioManager == null) {
            return false;
        }
        int maximum = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (maximum <= 0) {
            return false;
        }
        float level = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) maximum;
        return GestureMapper.crossesStep(level, state.downY, state.currentY, state.height,
                state.sweepPercent, maximum);
    }

    private boolean applyBrightness(Object controller, Activity activity) {
        GestureState state = STATES.get(controller);
        if (state == null || activity == null) {
            return false;
        }
        if (!state.enabled) {
            return true;
        }
        boolean firstApplication = !state.brightnessApplied;
        if (Float.isNaN(state.brightnessLevel)) {
            state.brightnessLevel = readBrightness(activity);
            state.lastBrightnessY = state.downY;
            state.lastBrightnessStep = GestureMapper.levelToStep(state.brightnessLevel, 100);
        }
        float level = GestureMapper.map(state.brightnessLevel, state.lastBrightnessY, state.currentY,
                state.height, state.sweepPercent);
        if (firstApplication) {
            state.brightnessApplied = true;
            log("[DEBUG-gesture80] brightness mapping active start=" + state.brightnessLevel
                    + " height=" + state.height + " sweep=" + state.sweepPercent);
        }
        int brightnessPercent = GestureMapper.levelToStep(level, 100);
        if (!firstApplication && brightnessPercent == state.lastBrightnessStep) {
            return true;
        }
        long now = SystemClock.uptimeMillis();
        if (isBrightnessWriteRateLimited(controller, activity, state, now)) {
            return true;
        }
        state.lastBrightnessStep = brightnessPercent;
        state.lastBrightnessWriteAt = now;
        state.brightnessLevel = level;
        state.lastBrightnessY = state.currentY;
        log("[DEBUG-gesture80] brightness step=" + brightnessPercent);
        Window window = activity.getWindow();
        if (window != null) {
            WindowManager.LayoutParams attributes = window.getAttributes();
            attributes.screenBrightness = brightnessPercent / 100.0f;
            IN_MODULE_WRITE.set(Boolean.TRUE);
            try {
                window.setAttributes(attributes);
            } finally {
                IN_MODULE_WRITE.remove();
            }
        }
        updateWidget(activity, "brightness_widget_seekbar", "brightness_widget_icon",
                brightnessPercent / 100.0f);
        return true;
    }

    private boolean applyVolume(Object controller, Activity activity) {
        GestureState state = STATES.get(controller);
        if (state == null || activity == null) {
            return false;
        }
        if (!state.enabled) {
            return true;
        }
        AudioManager audioManager = audioManager(activity);
        if (audioManager == null) {
            return false;
        }
        int maximum = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (maximum <= 0) {
            return false;
        }
        boolean firstApplication = !state.volumeApplied;
        if (Float.isNaN(state.volumeLevel)) {
            state.volumeLevel = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) maximum;
            state.lastVolumeY = state.downY;
            state.lastVolumeStep = GestureMapper.levelToStep(state.volumeLevel, maximum);
        }
        float level = GestureMapper.map(state.volumeLevel, state.lastVolumeY, state.currentY,
                state.height, state.sweepPercent);
        if (firstApplication) {
            state.volumeApplied = true;
            log("[DEBUG-gesture80] volume mapping active start=" + state.volumeLevel
                    + " height=" + state.height + " max=" + maximum
                    + " sweep=" + state.sweepPercent);
        }
        int volumeStep = GestureMapper.levelToStep(level, maximum);
        if (!firstApplication && volumeStep == state.lastVolumeStep) {
            return true;
        }
        long now = SystemClock.uptimeMillis();
        if (isVolumeWriteRateLimited(controller, activity, state, now)) {
            return true;
        }
        state.lastVolumeStep = volumeStep;
        state.lastVolumeWriteAt = now;
        state.volumeLevel = level;
        state.lastVolumeY = state.currentY;
        log("[DEBUG-gesture80] volume step=" + volumeStep + "/" + maximum);
        IN_MODULE_WRITE.set(Boolean.TRUE);
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volumeStep, 0);
        } finally {
            IN_MODULE_WRITE.remove();
        }
        updateWidget(activity, "volume_widget_seekbar", "volume_widget_icon", level);
        return true;
    }

    private boolean isBrightnessWriteRateLimited(Object controller, Activity activity,
                                                 GestureState state, long now) {
        long dueAt = state.lastBrightnessWriteAt + SYSTEM_WRITE_INTERVAL_MS;
        if (state.lastBrightnessWriteAt == Long.MIN_VALUE || now >= dueAt) {
            return false;
        }
        if (!state.brightnessFlushScheduled) {
            state.brightnessFlushScheduled = true;
            mainHandler().postAtTime(() -> {
                state.brightnessFlushScheduled = false;
                if (STATES.get(controller) == state && !state.multiTouch
                        && state.activeGesture == GESTURE_BRIGHTNESS) {
                    applyBrightness(controller, activity);
                    finishEndedGesture(controller, activity, state);
                }
            }, dueAt);
        }
        return true;
    }

    private boolean isVolumeWriteRateLimited(Object controller, Activity activity,
                                             GestureState state, long now) {
        long dueAt = state.lastVolumeWriteAt + SYSTEM_WRITE_INTERVAL_MS;
        if (state.lastVolumeWriteAt == Long.MIN_VALUE || now >= dueAt) {
            return false;
        }
        if (!state.volumeFlushScheduled) {
            state.volumeFlushScheduled = true;
            mainHandler().postAtTime(() -> {
                state.volumeFlushScheduled = false;
                if (STATES.get(controller) == state && !state.multiTouch
                        && state.activeGesture == GESTURE_VOLUME) {
                    applyVolume(controller, activity);
                    finishEndedGesture(controller, activity, state);
                }
            }, dueAt);
        }
        return true;
    }

    private static void finishEndedGesture(Object controller, Activity activity, GestureState state) {
        if (state.ended && !state.brightnessFlushScheduled && !state.volumeFlushScheduled) {
            if (state.activeGesture == GESTURE_BRIGHTNESS) {
                hideWidget(activity, "brightness_widget_seekbar", "brightness_widget_icon");
            } else if (state.activeGesture == GESTURE_VOLUME) {
                hideWidget(activity, "volume_widget_seekbar", "volume_widget_icon");
            }
            STATES.remove(controller);
        }
    }

    /** The module class is initialized during zygote specialization, before a main looper exists. */
    private static Handler mainHandler() {
        return new Handler(Looper.getMainLooper());
    }

    private static float readWindowBrightness(Activity activity) {
        if (activity == null) {
            return Float.NaN;
        }
        Window window = activity.getWindow();
        return window == null ? Float.NaN : window.getAttributes().screenBrightness;
    }

    private static float readBrightness(Activity activity) {
        float brightness = readWindowBrightness(activity);
        if (!Float.isNaN(brightness) && brightness >= 0.0f) {
            return GestureMapper.clamp(brightness);
        }
        if (activity != null) {
            try {
                int systemBrightness = Settings.System.getInt(
                        activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, -1);
                if (systemBrightness >= 0) {
                    return GestureMapper.clamp(systemBrightness / 255.0f);
                }
            } catch (Throwable ignored) {
                // Fall back to mid-level brightness if system setting cannot be read.
            }
        }
        return 0.5f;
    }

    private static boolean isNativeBrightnessVolumeGestureEnabled(Activity activity, View view,
                                                                  Object controller) {
        Context ctx = activity != null ? activity : resolveContext(controller, view);
        if (ctx == null) {
            return false;
        }
        try {
            SharedPreferences prefs = ctx.getApplicationContext()
                    .getSharedPreferences(DEFAULT_PREFS_NAME, Context.MODE_PRIVATE);
            return prefs.getBoolean(NATIVE_GESTURE_PREF_KEY, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static AudioManager audioManager(Activity activity) {
        if (activity == null) {
            return null;
        }
        Object service = activity.getSystemService(Context.AUDIO_SERVICE);
        return service instanceof AudioManager ? (AudioManager) service : null;
    }

    private static Context resolveContext(Object controller, View view) {
        if (view != null && view.getContext() != null) {
            return view.getContext();
        }
        if (controller instanceof View) {
            return ((View) controller).getContext();
        }
        return null;
    }

    private static Activity unwrapActivity(Object controller, View view) {
        Activity fromView = unwrapActivityFromContext(view != null ? view.getContext() : null);
        if (fromView != null) {
            return fromView;
        }
        if (controller instanceof View) {
            return unwrapActivityFromContext(((View) controller).getContext());
        }
        return null;
    }

    private static Activity unwrapActivityFromContext(Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return current instanceof Activity ? (Activity) current : null;
    }

    private static void updateWidget(Activity activity, String seekbarName, String iconName, float level) {
        if (activity == null) {
            return;
        }
        int seekbarId = activity.getResources().getIdentifier(seekbarName, "id", TARGET_PACKAGE);
        int iconId = activity.getResources().getIdentifier(iconName, "id", TARGET_PACKAGE);
        View seekbarView = seekbarId != 0 ? activity.findViewById(seekbarId) : null;
        View iconView = iconId != 0 ? activity.findViewById(iconId) : null;
        if (seekbarView instanceof SeekBar) {
            ((SeekBar) seekbarView).setProgress(Math.round(level * 100.0f));
            if (seekbarView.getVisibility() != View.VISIBLE) {
                seekbarView.setVisibility(View.VISIBLE);
            }
            if (iconView != null && iconView.getVisibility() != View.VISIBLE) {
                iconView.setVisibility(View.VISIBLE);
            }
        }
    }

    private static void hideWidget(Activity activity, String seekbarName, String iconName) {
        if (activity == null) {
            return;
        }
        int seekbarId = activity.getResources().getIdentifier(seekbarName, "id", TARGET_PACKAGE);
        int iconId = activity.getResources().getIdentifier(iconName, "id", TARGET_PACKAGE);
        View seekbarView = seekbarId != 0 ? activity.findViewById(seekbarId) : null;
        View iconView = iconId != 0 ? activity.findViewById(iconId) : null;
        if (seekbarView != null && seekbarView.getVisibility() != View.GONE) {
            seekbarView.setVisibility(View.GONE);
        }
        if (iconView != null && iconView.getVisibility() != View.GONE) {
            iconView.setVisibility(View.GONE);
        }
    }

    private static void hideAllWidgets(Activity activity) {
        hideWidget(activity, "brightness_widget_seekbar", "brightness_widget_icon");
        hideWidget(activity, "volume_widget_seekbar", "volume_widget_icon");
    }

    private static void log(String message) {
        Xp.log(message);
    }

    private static final class TouchFrame {
        final Object controller;
        final Activity activity;
        final GestureState state;
        final boolean suppressFastForward2x;
        final float savedScreenBrightness;
        TouchFrame previous;
        boolean nativeBrightnessIntercepted;
        boolean nativeVolumeIntercepted;

        TouchFrame(Object controller, Activity activity, GestureState state,
                   boolean suppressFastForward2x, float savedScreenBrightness) {
            this.controller = controller;
            this.activity = activity;
            this.state = state;
            this.suppressFastForward2x = suppressFastForward2x;
            this.savedScreenBrightness = savedScreenBrightness;
        }
    }

    private static final class GestureState {
        float downX;
        float currentX;
        float downY;
        float currentY;
        int height;
        int width;
        int sweepPercent;
        int touchSlop;
        boolean enabled;
        boolean nativeGestureEnabled;
        boolean precisionInitialTrigger;
        boolean nativeTouchActive;
        boolean horizontalGesture;
        boolean multiTouch;
        float brightnessLevel = Float.NaN;
        float volumeLevel = Float.NaN;
        float lastBrightnessY;
        float lastVolumeY;
        boolean brightnessApplied;
        boolean volumeApplied;
        int lastBrightnessStep = -1;
        int lastVolumeStep = -1;
        int moveCallbacks;
        int historicalSamples;
        long lastBrightnessWriteAt = Long.MIN_VALUE;
        long lastVolumeWriteAt = Long.MIN_VALUE;
        boolean brightnessFlushScheduled;
        boolean volumeFlushScheduled;
        boolean ended;
        int activeGesture;
    }
}
