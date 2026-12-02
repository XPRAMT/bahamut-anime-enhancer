package dev.xpramt.bahamutenhancer;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Insets;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles the "增強倍速選單" feature across all 4 Animad speed selectors without relying on
 * obfuscated R8 symbol names:
 * <ul>
 *   <li>Right-side Compose drawer ({@code R.id.play_speed_list}) on Horizontal, Party, and Portrait
 *       fullscreen players -> replaced with {@link AnimadSpeedSliderView} (20 stops, 0.1x–10x).</li>
 *   <li>Portrait non-fullscreen BottomSheet ({@code layout_custom_list_bottom_sheet}) -> expanded to
 *       the same 20 stops inside a bounded scrollable container.</li>
 *   <li>No cross-episode persistence when enabled: switching episodes or reopening resets speed to
 *       {@code 1.0f}, while preserving picked speed within the same episode.</li>
 * </ul>
 */
final class SpeedMenuHook {
    private static final String TARGET_PACKAGE = "tw.com.gamer.android.animad";
    private static final String DEFAULT_PREFS_NAME = TARGET_PACKAGE + "_preferences";
    private static final String NATIVE_PLAY_SPEED_KEY = "play_speed";
    private static final String COMPOSE_VIEW_CLASS = "androidx.compose.ui.platform.ComposeView";
    private static final String SLIDER_TAG = "bahamutenhancer.speed_slider";
    private static final float DEFAULT_SPEED = 1.0f;
    private static final float SPEED_EPSILON = 0.001f;
    private static final float BOTTOM_SHEET_MAX_HEIGHT_RATIO = 0.58f;

    private static volatile boolean generationAlive = true;
    private static volatile boolean composeHookInstalled;
    private static volatile int playSpeedListId;
    private static volatile int itemListId;
    private static volatile int playSpeedTextId;
    private static volatile int checkboxId;
    private static volatile int portraitItemLayoutId;
    private static volatile boolean sliderShownLogged;
    private static volatile boolean sheetPopulatedLogged;

    private static final Set<Class<?>> CONTROLLER_CLASSES =
            Collections.synchronizedSet(new HashSet<Class<?>>());
    private static final Set<Method> HOOKED_CONTROLLER_METHODS =
            Collections.synchronizedSet(new HashSet<Method>());
    private static final Map<Class<?>, ControllerMethods> CONTROLLER_METHODS =
            new ConcurrentHashMap<>();
    private static final Map<Object, Float> EPISODE_SPEEDS =
            Collections.synchronizedMap(new WeakHashMap<Object, Float>());
    private static final Map<Object, String> LAST_TITLES =
            Collections.synchronizedMap(new WeakHashMap<Object, String>());
    private static final Map<Object, Boolean> IN_LONG_PRESS_2X =
            Collections.synchronizedMap(new WeakHashMap<Object, Boolean>());
    private static final Map<Object, AnimadSpeedSliderView> CONTROLLER_SLIDERS =
            Collections.synchronizedMap(new WeakHashMap<Object, AnimadSpeedSliderView>());
    private static final Map<View, DrawerBinding> DRAWER_BINDINGS =
            Collections.synchronizedMap(new WeakHashMap<View, DrawerBinding>());
    private static final Map<View, View.OnClickListener> PORTRAIT_ROW_LISTENERS =
            Collections.synchronizedMap(new WeakHashMap<View, View.OnClickListener>());
    private static final Map<LinearLayout, Boolean> PENDING_SHEETS =
            Collections.synchronizedMap(new WeakHashMap<LinearLayout, Boolean>());
    private static final ThreadLocal<Boolean> IN_INTERNAL_SPEED_SYNC = new ThreadLocal<>();

    private SpeedMenuHook() { }

    static void onHotReloading() {
        generationAlive = false;
    }

    static void installComposeHook(ClassLoader classLoader) {
        if (composeHookInstalled) {
            return;
        }
        try {
            Class<?> composeViewClass = Xp.findClass(COMPOSE_VIEW_CLASS, classLoader);
            Method setContent = TargetResolver.findSingleArgMethod(composeViewClass, "setContent");
            if (setContent == null) {
                Xp.log("Skipped ComposeView.setContent: unique single-arg method not found");
                return;
            }
            Xp.hookMethod(setContent, new Xp.MethodHook() {
                @Override
                protected void before(Xp.Param param) {
                    onComposeSetContentBefore(param);
                }
            });
            composeHookInstalled = true;
            Xp.log("Hooked ComposeView.setContent");
        } catch (Throwable throwable) {
            Xp.log("Skipped ComposeView.setContent: " + throwable.getClass().getSimpleName());
        }
    }

    static void hookControllerSpeed(Class<?> controller) {
        if (controller == null) {
            return;
        }
        CONTROLLER_CLASSES.add(controller);

        Method setPlaySpeed = Xp.findMethodInAppHierarchy(controller, "setPlaySpeed", float.class);
        Method getPlaySpeed = Xp.findMethodInAppHierarchy(controller, "getPlaySpeed");
        if (setPlaySpeed == null || getPlaySpeed == null) {
            Xp.log("Skipped speed controls on " + controller.getName()
                    + ": missing setPlaySpeed/getPlaySpeed");
            return;
        }
        CONTROLLER_METHODS.put(controller, new ControllerMethods(setPlaySpeed, getPlaySpeed));

        if (HOOKED_CONTROLLER_METHODS.add(setPlaySpeed)) {
            Xp.hookMethod(setPlaySpeed, new Xp.MethodHook() {
                @Override
                protected void after(Xp.Param param) {
                    onSetPlaySpeedAfter(param);
                }
            });
        }

        Method setTitle = Xp.findMethodInAppHierarchy(controller, "setTitle", String.class);
        if (setTitle != null && HOOKED_CONTROLLER_METHODS.add(setTitle)) {
            Xp.hookMethod(setTitle, new Xp.MethodHook() {
                @Override
                protected void after(Xp.Param param) {
                    onSetTitleAfter(param);
                }
            });
        }

        Method setLastPosition = Xp.findMethodInAppHierarchy(controller, "setLastPosition", long.class);
        if (setLastPosition != null && HOOKED_CONTROLLER_METHODS.add(setLastPosition)) {
            Xp.hookMethod(setLastPosition, new Xp.MethodHook() {
                @Override
                protected void after(Xp.Param param) {
                    onSetLastPositionAfter(param);
                }
            });
        }

        Method tempSpeed = TargetResolver.findTempSpeedMethod(controller);
        if (tempSpeed != null && HOOKED_CONTROLLER_METHODS.add(tempSpeed)) {
            Xp.hookMethod(tempSpeed, new Xp.MethodHook() {
                @Override
                protected void before(Xp.Param param) {
                    onTempSpeedBefore(param);
                }
            });
        }

        Xp.log("Hooked speed controls on " + controller.getName()
                + (tempSpeed != null ? " (+tempSpeed)" : ""));
    }

    static void onViewClickListenerSet(Xp.Param param) {
        if (!generationAlive || !(param.thisObject instanceof View)
                || param.args.length < 1 || !(param.args[0] instanceof View.OnClickListener)) {
            return;
        }
        View view = (View) param.thisObject;
        if (!(view.getTag() instanceof Float)) {
            return;
        }
        Context ctx = view.getContext();
        if (ctx != null && TARGET_PACKAGE.equals(ctx.getPackageName())) {
            ensureIds(ctx);
        }
        if (playSpeedTextId != 0 && view.findViewById(playSpeedTextId) != null) {
            PORTRAIT_ROW_LISTENERS.put(view, (View.OnClickListener) param.args[0]);
        }
    }

    static void onBottomSheetInflated(View root) {
        if (!generationAlive || root == null || !ModulePreferences.loadEnhancedSpeedMenuForHook()) {
            return;
        }
        ensureIds(root.getContext());
        if (itemListId == 0 || playSpeedTextId == 0 || checkboxId == 0 || portraitItemLayoutId == 0) {
            return;
        }
        View itemListView = root.findViewById(itemListId);
        if (!(itemListView instanceof LinearLayout)) {
            return;
        }
        final LinearLayout itemList = (LinearLayout) itemListView;
        itemList.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
            @Override
            public void onChildViewAdded(View parent, View child) {
                if (!generationAlive || !ModulePreferences.loadEnhancedSpeedMenuForHook()) {
                    return;
                }
                if (!(child.getTag() instanceof Float) || child.findViewById(playSpeedTextId) == null) {
                    return;
                }
                if (PENDING_SHEETS.containsKey(itemList)) {
                    return;
                }
                PENDING_SHEETS.put(itemList, Boolean.TRUE);
                itemList.post(() -> rebuildPortraitBottomSheet(itemList));
            }

            @Override
            public void onChildViewRemoved(View parent, View child) { }
        });
    }

    private static void onSetPlaySpeedAfter(Xp.Param param) {
        if (!generationAlive || param.thisObject == null
                || !ModulePreferences.loadEnhancedSpeedMenuForHook()) {
            return;
        }
        if (param.args.length < 1 || !(param.args[0] instanceof Float)) {
            return;
        }
        float speed = (Float) param.args[0];
        if (speed <= 0.0f) {
            return;
        }
        EPISODE_SPEEDS.put(param.thisObject, speed);
        resetNativePlaySpeedPref(param.thisObject);
        AnimadSpeedSliderView slider = CONTROLLER_SLIDERS.get(param.thisObject);
        if (slider != null) {
            slider.setCurrentSpeed(speed);
        }
    }

    private static void onSetTitleAfter(Xp.Param param) {
        if (!generationAlive || param.thisObject == null
                || !ModulePreferences.loadEnhancedSpeedMenuForHook()) {
            return;
        }
        if (param.args.length < 1 || !(param.args[0] instanceof String)) {
            return;
        }
        String newTitle = (String) param.args[0];
        if (newTitle.isEmpty()) {
            return;
        }
        Object controller = param.thisObject;
        String prevTitle = LAST_TITLES.put(controller, newTitle);
        boolean switchedEpisode = prevTitle != null && !prevTitle.equals(newTitle);
        boolean firstEpisode = prevTitle == null && EPISODE_SPEEDS.get(controller) == null;
        if (switchedEpisode || firstEpisode) {
            resetEpisodeToDefaultSpeed(controller);
        }
    }

    private static void onSetLastPositionAfter(Xp.Param param) {
        if (!generationAlive || param.thisObject == null
                || Boolean.TRUE.equals(IN_INTERNAL_SPEED_SYNC.get())
                || !ModulePreferences.loadEnhancedSpeedMenuForHook()) {
            return;
        }
        Object controller = param.thisObject;
        Float active = EPISODE_SPEEDS.get(controller);
        if (active == null) {
            resetEpisodeToDefaultSpeed(controller);
            return;
        }
        if (Math.abs(active - DEFAULT_SPEED) > SPEED_EPSILON) {
            applySpeedIfDifferent(controller, active);
        }
    }

    private static void onTempSpeedBefore(Xp.Param param) {
        if (!generationAlive || param.thisObject == null
                || !ModulePreferences.loadEnhancedSpeedMenuForHook()) {
            return;
        }
        if (param.args.length < 2
                || !(param.args[0] instanceof Float)
                || !(param.args[1] instanceof Boolean)) {
            return;
        }
        if (Boolean.TRUE.equals(param.args[1])) {
            return;
        }
        Object controller = param.thisObject;
        float requested = (Float) param.args[0];
        if (Math.abs(requested - 2.0f) < SPEED_EPSILON
                && !Boolean.TRUE.equals(IN_LONG_PRESS_2X.get(controller))) {
            IN_LONG_PRESS_2X.put(controller, Boolean.TRUE);
            return;
        }
        if (Boolean.TRUE.equals(IN_LONG_PRESS_2X.remove(controller))) {
            Float active = EPISODE_SPEEDS.get(controller);
            if (active != null && active > 0.0f) {
                param.args[0] = active;
            }
        }
    }

    private static void resetEpisodeToDefaultSpeed(Object controller) {
        EPISODE_SPEEDS.put(controller, DEFAULT_SPEED);
        IN_LONG_PRESS_2X.remove(controller);
        resetNativePlaySpeedPref(controller);
        applySpeedIfDifferent(controller, DEFAULT_SPEED);
    }

    private static void applySpeedIfDifferent(Object controller, float targetSpeed) {
        float current = readControllerSpeed(controller);
        if (!Float.isNaN(current) && Math.abs(current - targetSpeed) <= SPEED_EPSILON) {
            return;
        }
        ControllerMethods methods = CONTROLLER_METHODS.get(controller.getClass());
        if (methods == null) {
            return;
        }
        IN_INTERNAL_SPEED_SYNC.set(Boolean.TRUE);
        try {
            methods.setPlaySpeed.invoke(controller, Float.valueOf(targetSpeed));
        } catch (Throwable throwable) {
            Xp.log("failed to sync controller speed=" + targetSpeed + ": " + throwable);
        } finally {
            IN_INTERNAL_SPEED_SYNC.remove();
        }
    }

    private static float readControllerSpeed(Object controller) {
        if (controller == null) {
            return Float.NaN;
        }
        ControllerMethods methods = CONTROLLER_METHODS.get(controller.getClass());
        if (methods == null) {
            return Float.NaN;
        }
        try {
            Object value = methods.getPlaySpeed.invoke(controller);
            if (value instanceof Float) {
                return (Float) value;
            }
        } catch (Throwable ignored) {
            // Best-effort speed read.
        }
        return Float.NaN;
    }

    private static void resetNativePlaySpeedPref(Object controller) {
        if (!(controller instanceof View)) {
            return;
        }
        try {
            Context appCtx = ((View) controller).getContext().getApplicationContext();
            SharedPreferences prefs = appCtx.getSharedPreferences(DEFAULT_PREFS_NAME, Context.MODE_PRIVATE);
            if (Float.compare(prefs.getFloat(NATIVE_PLAY_SPEED_KEY, DEFAULT_SPEED), DEFAULT_SPEED) != 0) {
                prefs.edit().putFloat(NATIVE_PLAY_SPEED_KEY, DEFAULT_SPEED).apply();
            }
        } catch (Throwable ignored) {
            // Best-effort cleanup of Animad's persisted play speed.
        }
    }

    private static void onComposeSetContentBefore(Xp.Param param) {
        if (!generationAlive || !(param.thisObject instanceof ViewGroup) || param.args.length < 1) {
            return;
        }
        ViewGroup composeView = (ViewGroup) param.thisObject;
        ensureIds(composeView.getContext());
        if (playSpeedListId == 0 || composeView.getId() != playSpeedListId) {
            return;
        }
        if (!ModulePreferences.loadEnhancedSpeedMenuForHook()) {
            restoreNativeDrawer(composeView);
            return;
        }
        final TargetResolver.SpeedDrawerPayload payload =
                TargetResolver.extractSpeedDrawerPayload(param.args[0]);
        if (payload == null) {
            Xp.log("Enhanced speed drawer payload not resolved; keeping native drawer");
            restoreNativeDrawer(composeView);
            return;
        }
        param.setResult(null);
        hideComposeChildren(composeView);

        if (!(composeView.getParent() instanceof ViewGroup)) {
            return;
        }
        ViewGroup parent = (ViewGroup) composeView.getParent();
        Object controller = findControllerAncestor(composeView);
        float currentSpeed = resolveCurrentDrawerSpeed(controller, payload);

        DrawerBinding binding = getOrCreateDrawerBinding(composeView, parent);
        binding.active = true;
        updateSafeInsets(binding.slider, composeView, parent);
        binding.slider.setCurrentSpeed(currentSpeed);
        binding.slider.setOnSpeedPickedListener(picked -> {
            try {
                payload.invokePicked(picked, SpeedSliderScale.label(picked));
            } catch (Throwable throwable) {
                Xp.log("Enhanced speed slider pick failed: " + throwable);
            }
        });
        if (controller != null) {
            CONTROLLER_SLIDERS.put(controller, binding.slider);
        }
        syncSliderWithDrawer(binding);

        if (!sliderShownLogged) {
            sliderShownLogged = true;
            Xp.log("Enhanced speed slider attached (current=" + SpeedSliderScale.label(currentSpeed) + ")");
        }
    }

    private static DrawerBinding getOrCreateDrawerBinding(ViewGroup composeView, ViewGroup parent) {
        DrawerBinding binding = DRAWER_BINDINGS.get(composeView);
        if (binding != null && binding.slider.getParent() == parent) {
            ensurePreDrawListener(composeView, binding);
            return binding;
        }

        AnimadSpeedSliderView slider = null;
        for (int i = parent.getChildCount() - 1; i >= 0; i--) {
            View child = parent.getChildAt(i);
            if (!SLIDER_TAG.equals(child.getTag())) {
                continue;
            }
            if (child instanceof AnimadSpeedSliderView && slider == null) {
                slider = (AnimadSpeedSliderView) child;
            } else {
                // Remove stale views left behind by an earlier module generation after hot reload.
                parent.removeViewAt(i);
            }
        }

        if (slider == null) {
            slider = new AnimadSpeedSliderView(composeView.getContext());
            slider.setTag(SLIDER_TAG);
            slider.setVisibility(View.GONE);
            ViewGroup.LayoutParams lp = createDrawerLayoutParams(parent);
            int composeIndex = parent.indexOfChild(composeView);
            parent.addView(slider, composeIndex >= 0 ? composeIndex + 1 : parent.getChildCount(), lp);
        }

        if (binding == null) {
            binding = new DrawerBinding(composeView, parent, slider);
            DRAWER_BINDINGS.put(composeView, binding);
        } else {
            binding.parent = parent;
            binding.slider = slider;
        }
        ensurePreDrawListener(composeView, binding);
        return binding;
    }

    private static ViewGroup.LayoutParams createDrawerLayoutParams(ViewGroup parent) {
        if (parent instanceof RelativeLayout) {
            RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
            lp.addRule(RelativeLayout.ALIGN_PARENT_END);
            return lp;
        }
        if (parent instanceof FrameLayout) {
            return new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.END);
        }
        return new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private static void ensurePreDrawListener(ViewGroup composeView, DrawerBinding binding) {
        if (binding.listenerRegistered) {
            return;
        }
        binding.listenerRegistered = true;
        final ViewTreeObserver.OnPreDrawListener listener = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (!generationAlive) {
                    ViewTreeObserver observer = composeView.getViewTreeObserver();
                    if (observer.isAlive()) {
                        observer.removeOnPreDrawListener(this);
                    }
                    binding.listenerRegistered = false;
                    return true;
                }
                syncSliderWithDrawer(binding);
                return true;
            }
        };
        composeView.getViewTreeObserver().addOnPreDrawListener(listener);
    }

    private static void syncSliderWithDrawer(DrawerBinding binding) {
        ViewGroup composeView = binding.composeView;
        ViewGroup parent = binding.parent;
        AnimadSpeedSliderView slider = binding.slider;
        if (!binding.active || composeView.getVisibility() != View.VISIBLE) {
            if (slider.getVisibility() != View.GONE) {
                slider.setVisibility(View.GONE);
            }
            return;
        }

        int parentWidth = parent.getWidth();
        if (parentWidth <= 0) {
            return;
        }
        int panelWidth = composeView.getWidth();
        if (panelWidth <= 0) {
            ViewGroup.LayoutParams lp = composeView.getLayoutParams();
            if (lp != null && lp.width > 0) {
                panelWidth = lp.width;
            } else {
                float density = parent.getResources().getDisplayMetrics().density;
                panelWidth = Math.max(Math.round(200.0f * density), parentWidth / 3);
            }
        }
        float progress = panelWidth > 0
                ? Math.max(0.0f, Math.min(1.0f, (parentWidth - composeView.getX()) / (float) panelWidth))
                : 1.0f;

        updateSafeInsets(slider, composeView, parent);
        if (slider.getVisibility() != View.VISIBLE) {
            slider.setVisibility(View.VISIBLE);
        }
        int sliderWidth = slider.getWidth();
        if (sliderWidth <= 0) {
            slider.measure(
                    View.MeasureSpec.makeMeasureSpec(parentWidth, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(Math.max(1, parent.getHeight()), View.MeasureSpec.AT_MOST));
            sliderWidth = slider.getMeasuredWidth();
        }
        slider.setX(sliderWidth > 0 ? parentWidth - sliderWidth * progress : parentWidth);
    }

    private static void updateSafeInsets(AnimadSpeedSliderView slider, View anchor, ViewGroup parent) {
        WindowInsets insets = anchor.getRootWindowInsets();
        if (insets == null) {
            return;
        }
        Insets safe = insets.getInsets(
                WindowInsets.Type.displayCutout() | WindowInsets.Type.systemBars());
        int top = Math.max(0, safe.top - parent.getPaddingTop());
        int right = Math.max(0, safe.right - parent.getPaddingRight());
        int bottom = Math.max(0, safe.bottom - parent.getPaddingBottom());
        slider.setSafeInsets(top, right, bottom);
    }

    private static void hideComposeChildren(ViewGroup composeView) {
        composeView.setAlpha(0.0f);
        for (int i = 0; i < composeView.getChildCount(); i++) {
            View child = composeView.getChildAt(i);
            if (child.getVisibility() != View.GONE) {
                child.setVisibility(View.GONE);
            }
        }
    }

    private static void restoreNativeDrawer(ViewGroup composeView) {
        DrawerBinding binding = DRAWER_BINDINGS.get(composeView);
        if (binding != null) {
            binding.active = false;
            if (binding.slider.getVisibility() != View.GONE) {
                binding.slider.setVisibility(View.GONE);
            }
        }
        if (composeView.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) composeView.getParent();
            for (int i = parent.getChildCount() - 1; i >= 0; i--) {
                View child = parent.getChildAt(i);
                if (!SLIDER_TAG.equals(child.getTag())) {
                    continue;
                }
                if (child instanceof AnimadSpeedSliderView) {
                    if (child.getVisibility() != View.GONE) {
                        child.setVisibility(View.GONE);
                    }
                } else {
                    parent.removeViewAt(i);
                }
            }
        }
        composeView.setAlpha(1.0f);
        for (int i = 0; i < composeView.getChildCount(); i++) {
            View child = composeView.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) {
                child.setVisibility(View.VISIBLE);
            }
        }
    }

    private static Object findControllerAncestor(View view) {
        View current = view;
        while (current != null) {
            if (CONTROLLER_CLASSES.contains(current.getClass())) {
                return current;
            }
            if (!(current.getParent() instanceof View)) {
                break;
            }
            current = (View) current.getParent();
        }
        return null;
    }

    private static float resolveCurrentDrawerSpeed(Object controller, TargetResolver.SpeedDrawerPayload payload) {
        float active = readControllerSpeed(controller);
        if (!Float.isNaN(active) && active > 0.0f) {
            return active;
        }
        float selected = payload.findSelectedSpeedOrNaN();
        return !Float.isNaN(selected) && selected > 0.0f ? selected : DEFAULT_SPEED;
    }

    private static void rebuildPortraitBottomSheet(LinearLayout itemList) {
        PENDING_SHEETS.remove(itemList);
        itemList.setOnHierarchyChangeListener(null);
        if (!generationAlive || !ModulePreferences.loadEnhancedSpeedMenuForHook()
                || itemList.getChildCount() == 0) {
            return;
        }

        View.OnClickListener capturedListener = findCapturedPortraitListener(itemList);
        if (capturedListener == null) {
            Xp.log("Enhanced portrait bottom sheet skipped: click listener not captured");
            return;
        }

        float currentSpeed = resolvePortraitCurrentSpeed(itemList, capturedListener);
        final ScrollView scrollView = wrapItemListInScrollView(itemList);

        final LayoutInflater inflater = LayoutInflater.from(itemList.getContext());
        final float[] stops = SpeedSliderScale.topDownStops();
        final View[] selectedHolder = new View[1];
        final View[] defaultHolder = new View[1];

        itemList.removeAllViews();
        HookEntry.runInTemplateInflate(() -> {
            for (float stop : stops) {
                View row = inflater.inflate(portraitItemLayoutId, itemList, false);
                TextView speedText = row.findViewById(playSpeedTextId);
                View checkbox = row.findViewById(checkboxId);
                if (speedText != null) {
                    speedText.setText(SpeedSliderScale.label(stop));
                }
                boolean selected = Math.abs(stop - currentSpeed) < SPEED_EPSILON;
                if (checkbox != null) {
                    checkbox.setVisibility(selected ? View.VISIBLE : View.GONE);
                }
                row.setTag(Float.valueOf(stop));
                row.setOnClickListener(capturedListener);
                itemList.addView(row);
                if (selected) {
                    selectedHolder[0] = row;
                }
                if (Math.abs(stop - DEFAULT_SPEED) < SPEED_EPSILON) {
                    defaultHolder[0] = row;
                }
            }
        });

        if (scrollView != null) {
            final View focusTarget = selectedHolder[0] != null ? selectedHolder[0] : defaultHolder[0];
            if (focusTarget != null) {
                scrollView.post(() -> {
                    int center = focusTarget.getTop() + focusTarget.getHeight() / 2;
                    int scrollY = Math.max(0, center - scrollView.getHeight() / 2);
                    scrollView.scrollTo(0, scrollY);
                });
            }
        }

        if (!sheetPopulatedLogged) {
            sheetPopulatedLogged = true;
            Xp.log("Enhanced portrait speed bottom sheet populated (20 stops, current="
                    + SpeedSliderScale.label(currentSpeed) + ")");
        }
    }

    private static View.OnClickListener findCapturedPortraitListener(LinearLayout itemList) {
        for (int i = 0; i < itemList.getChildCount(); i++) {
            View.OnClickListener listener = PORTRAIT_ROW_LISTENERS.get(itemList.getChildAt(i));
            if (listener != null) {
                return listener;
            }
        }
        return null;
    }

    private static float resolvePortraitCurrentSpeed(LinearLayout itemList, View.OnClickListener listener) {
        Object controller = TargetResolver.findFieldInstanceOf(listener, CONTROLLER_CLASSES);
        float fromController = readControllerSpeed(controller);
        if (!Float.isNaN(fromController) && fromController > 0.0f) {
            return fromController;
        }
        for (int i = 0; i < itemList.getChildCount(); i++) {
            View child = itemList.getChildAt(i);
            View checkbox = child.findViewById(checkboxId);
            Object tag = child.getTag();
            if (checkbox != null && checkbox.getVisibility() == View.VISIBLE && tag instanceof Float) {
                return (Float) tag;
            }
        }
        return DEFAULT_SPEED;
    }

    private static ScrollView wrapItemListInScrollView(LinearLayout itemList) {
        if (itemList.getParent() instanceof ScrollView) {
            return (ScrollView) itemList.getParent();
        }
        if (!(itemList.getParent() instanceof ViewGroup)) {
            return null;
        }
        ViewGroup parent = (ViewGroup) itemList.getParent();
        int index = parent.indexOfChild(itemList);
        ViewGroup.LayoutParams lp = itemList.getLayoutParams();
        int originalId = itemList.getId();

        parent.removeViewAt(index);
        itemList.setId(View.NO_ID);

        MaxHeightScrollView scrollView = new MaxHeightScrollView(itemList.getContext());
        scrollView.setId(originalId);
        scrollView.setNestedScrollingEnabled(true);
        scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scrollView.setVerticalScrollBarEnabled(true);
        scrollView.addView(itemList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(scrollView, index, lp);
        return scrollView;
    }

    private static void ensureIds(Context context) {
        if (context == null) {
            return;
        }
        Resources res = context.getResources();
        if (playSpeedListId == 0) {
            playSpeedListId = res.getIdentifier("play_speed_list", "id", TARGET_PACKAGE);
        }
        if (itemListId == 0) {
            itemListId = res.getIdentifier("item_list", "id", TARGET_PACKAGE);
        }
        if (playSpeedTextId == 0) {
            playSpeedTextId = res.getIdentifier("play_speed_text", "id", TARGET_PACKAGE);
        }
        if (checkboxId == 0) {
            checkboxId = res.getIdentifier("checkbox", "id", TARGET_PACKAGE);
        }
        if (portraitItemLayoutId == 0) {
            portraitItemLayoutId = res.getIdentifier("play_speed_list_item_portrait", "layout", TARGET_PACKAGE);
        }
    }

    private static final class ControllerMethods {
        final Method setPlaySpeed;
        final Method getPlaySpeed;

        ControllerMethods(Method setPlaySpeed, Method getPlaySpeed) {
            this.setPlaySpeed = setPlaySpeed;
            this.getPlaySpeed = getPlaySpeed;
        }
    }

    private static final class DrawerBinding {
        final ViewGroup composeView;
        ViewGroup parent;
        AnimadSpeedSliderView slider;
        boolean active;
        boolean listenerRegistered;

        DrawerBinding(ViewGroup composeView, ViewGroup parent, AnimadSpeedSliderView slider) {
            this.composeView = composeView;
            this.parent = parent;
            this.slider = slider;
        }
    }

    private static final class MaxHeightScrollView extends ScrollView {
        MaxHeightScrollView(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            DisplayMetrics metrics = getResources().getDisplayMetrics();
            int maxPx = Math.max(
                    Math.round(240.0f * metrics.density),
                    Math.round(metrics.heightPixels * BOTTOM_SHEET_MAX_HEIGHT_RATIO));
            int boundedHeightSpec = MeasureSpec.makeMeasureSpec(maxPx, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, boundedHeightSpec);
        }
    }
}
