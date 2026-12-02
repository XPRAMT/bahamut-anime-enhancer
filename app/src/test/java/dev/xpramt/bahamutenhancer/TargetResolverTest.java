package dev.xpramt.bahamutenhancer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Handler;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.SeekBar;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class TargetResolverTest {
    @Test
    public void resolvesUnobfuscatedControllerHierarchy() {
        Class<?> controller = TargetResolver.resolveController(UnobfVideoView.class);
        assertSame(UnobfAnimeController.class, controller);

        Class<?> listener = TargetResolver.resolveGestureListener(controller);
        assertSame(UnobfAnimeController.GestureListener.class, listener);

        Field ownerField = TargetResolver.findOwnerViewField(listener);
        assertNotNull(ownerField);
        assertEquals(UnobfAnimeController.class, ownerField.getType());

        List<Field> handlers = TargetResolver.findHandlerFields(controller);
        assertEquals(2, handlers.size());
    }

    @Test
    public void resolvesObfuscatedAndMergedControllersUniquely() {
        Class<?> c1 = TargetResolver.resolveController(ObfAnimadVideoView.class);
        Class<?> c2 = TargetResolver.resolveController(ObfPartyVideoView.class);
        Class<?> c3 = TargetResolver.resolveController(ObfPortraitVideoView.class);

        assertSame(ObfE00.class, c1);
        assertSame(ObfIy6.class, c2);
        assertSame(ObfJe7.class, c3);

        Class<?> l1 = TargetResolver.resolveGestureListener(c1);
        Class<?> l2 = TargetResolver.resolveGestureListener(c2);
        Class<?> l3 = TargetResolver.resolveGestureListener(c3);

        assertSame(MergedB00.class, l1);
        assertSame(PartyGy6.class, l2);
        assertSame(MergedB00.class, l3);

        Field mergedOwner = TargetResolver.findOwnerViewField(MergedB00.class);
        assertNotNull(mergedOwner);
        assertEquals(ObfTo0.class, mergedOwner.getType());

        Field partyOwner = TargetResolver.findOwnerViewField(PartyGy6.class);
        assertNotNull(partyOwner);
        assertEquals(ObfIy6.class, partyOwner.getType());

        assertEquals(2, TargetResolver.findHandlerFields(ObfE00.class).size());
        assertEquals(1, TargetResolver.findHandlerFields(ObfIy6.class).size());
        assertEquals(1, TargetResolver.findHandlerFields(ObfJe7.class).size());
    }

    @Test
    public void returnsNullWhenControllerOrListenerIsMissingOrAmbiguous() {
        assertNull(TargetResolver.resolveController(null));
        assertNull(TargetResolver.resolveController(EmptyVideoView.class));
        assertNull(TargetResolver.resolveController(AmbiguousVideoView.class));

        assertNull(TargetResolver.resolveGestureListener(null));
        assertNull(TargetResolver.resolveGestureListener(NoListenerController.class));
        assertNull(TargetResolver.resolveGestureListener(AmbiguousListenerController.class));

        assertNull(TargetResolver.findOwnerViewField(null));
        assertNull(TargetResolver.findOwnerViewField(AmbiguousOwnerListener.class));
        assertTrue(TargetResolver.findHandlerFields(null).isEmpty());
    }

    @Test
    public void matchesAnyFieldChecksIdentitySafely() throws Exception {
        PojoHolder holder = new PojoHolder();
        Field first = PojoHolder.class.getDeclaredField("first");
        Field second = PojoHolder.class.getDeclaredField("second");
        first.setAccessible(true);
        second.setAccessible(true);
        List<Field> fields = Arrays.asList(first, second);

        assertTrue(TargetResolver.matchesAnyField(holder, holder.first, fields));
        assertTrue(TargetResolver.matchesAnyField(holder, holder.second, fields));
        assertFalse(TargetResolver.matchesAnyField(holder, new Object(), fields));
        assertFalse(TargetResolver.matchesAnyField(holder, null, fields));
        assertFalse(TargetResolver.matchesAnyField(null, holder.first, fields));
        assertFalse(TargetResolver.isOwnedHandler(null, new Object()));
        assertFalse(TargetResolver.isOwnedHandler(holder, null));
    }

    @Test
    public void findsSingleArgMethodAndRejectsAmbiguousOverloads() throws Exception {
        Method setContent = TargetResolver.findSingleArgMethod(FakeComposeHost.class, "setContent");
        assertNotNull(setContent);
        assertEquals("setContent", setContent.getName());
        assertEquals(FakeObfFn2.class, setContent.getParameterTypes()[0]);

        Method overridden = TargetResolver.findSingleArgMethod(FakeComposeChild.class, "setContent");
        assertNotNull(overridden);
        assertEquals(FakeComposeChild.class, overridden.getDeclaringClass());

        assertNull(TargetResolver.findSingleArgMethod(FakeComposeHost.class, "overloaded"));
        assertNull(TargetResolver.findSingleArgMethod(FakeComposeHost.class, "missing"));
        assertNull(TargetResolver.findSingleArgMethod(null, "setContent"));
    }

    @Test
    public void findsUniqueTempSpeedMethodOnController() {
        Method m = TargetResolver.findTempSpeedMethod(ObfE00WithTempSpeed.class);
        assertNotNull(m);
        assertEquals("n0", m.getName());

        assertNull(TargetResolver.findTempSpeedMethod(ObfIy6.class));
        assertNull(TargetResolver.findTempSpeedMethod(AmbiguousTempSpeedController.class));
        assertNull(TargetResolver.findTempSpeedMethod(null));
    }

    @Test
    public void extractsSpeedDrawerPayloadStructurallyAndInvokesCallback() throws Exception {
        final FakeOption[] pickedHolder = new FakeOption[1];
        FakeObfFn1 callback = item -> {
            pickedHolder[0] = (FakeOption) item;
            return null;
        };
        ArrayList<FakeOption> options = new ArrayList<>(Arrays.asList(
                new FakeOption(2.0f, "2x", false),
                new FakeOption(1.5f, "1.5x", true),
                new FakeOption(1.0f, "1x", false)
        ));
        ArrayList<Object> unrelatedList = new ArrayList<>(Collections.singletonList("scope"));
        FakeInnerLambda inner = new FakeInnerLambda(options, callback, 24, 0);
        FakeComposableWrapper wrapper = new FakeComposableWrapper(inner, unrelatedList);

        TargetResolver.SpeedDrawerPayload payload = TargetResolver.extractSpeedDrawerPayload(wrapper);
        assertNotNull(payload);
        assertEquals(1.5f, payload.findSelectedSpeedOrNaN(), 0.0001f);

        payload.invokePicked(3.5f, "3.5x");
        assertNotNull(pickedHolder[0]);
        assertEquals(3.5f, pickedHolder[0].a, 0.0001f);
        assertEquals("3.5x", pickedHolder[0].b);
        assertTrue(pickedHolder[0].c);

        ArrayList<FakeOption> noneSelected = new ArrayList<>(Collections.singletonList(
                new FakeOption(1.0f, "1x", false)
        ));
        TargetResolver.SpeedDrawerPayload nonePayload = TargetResolver.extractSpeedDrawerPayload(
                new FakeInnerLambda(noneSelected, callback, 0, 0));
        assertNotNull(nonePayload);
        assertTrue(Float.isNaN(nonePayload.findSelectedSpeedOrNaN()));
        assertNull(TargetResolver.extractSpeedDrawerPayload(new Object()));
        assertNull(TargetResolver.extractSpeedDrawerPayload(null));
    }

    @Test
    public void findsFieldInstanceOfKnownControllerClasses() {
        ObfJe7 controller = new ObfJe7(null);
        FakePortraitListener listener = new FakePortraitListener(controller);
        Set<Class<?>> controllers = new HashSet<>(Collections.singletonList(ObfJe7.class));

        assertSame(controller, TargetResolver.findFieldInstanceOf(listener, controllers));
        assertNull(TargetResolver.findFieldInstanceOf(new PojoHolder(), controllers));
        assertNull(TargetResolver.findFieldInstanceOf(null, controllers));
    }

    private interface FakeObfFn2 { }

    private interface FakeObfFn1 {
        Object a(Object arg);
    }

    private static class FakeComposeHost {
        @SuppressWarnings("unused")
        void setContent(FakeObfFn2 fn) { }
        @SuppressWarnings("unused")
        void overloaded(String a) { }
        @SuppressWarnings("unused")
        void overloaded(Integer b) { }
    }

    private static final class FakeComposeChild extends FakeComposeHost {
        @Override
        void setContent(FakeObfFn2 fn) { }
    }

    private static final class FakeOption {
        final float a;
        final String b;
        final boolean c;

        FakeOption(float a, String b, boolean c) {
            this.a = a;
            this.b = b;
            this.c = c;
        }
    }

    private static final class FakeInnerLambda {
        @SuppressWarnings("unused") final ArrayList<FakeOption> e;
        @SuppressWarnings("unused") final FakeObfFn1 H;
        @SuppressWarnings("unused") final int I;
        @SuppressWarnings("unused") final int c;

        FakeInnerLambda(ArrayList<FakeOption> e, FakeObfFn1 H, int I, int c) {
            this.e = e;
            this.H = H;
            this.I = I;
            this.c = c;
        }
    }

    private static final class FakeComposableWrapper {
        @SuppressWarnings("unused") final Object H;
        @SuppressWarnings("unused") final ArrayList<Object> J;

        FakeComposableWrapper(Object H, ArrayList<Object> J) {
            this.H = H;
            this.J = J;
        }
    }

    private static final class FakePortraitListener implements View.OnClickListener {
        @SuppressWarnings("unused") final ObfJe7 owner;

        FakePortraitListener(ObfJe7 owner) {
            this.owner = owner;
        }

        @Override
        public void onClick(View v) { }
    }

    private static final class ObfE00WithTempSpeed extends ObfTo0 {
        ObfE00WithTempSpeed(Context context) { super(context); }
        @SuppressWarnings("unused")
        void n0(float speed, boolean persist) { }
    }

    private static final class AmbiguousTempSpeedController extends ObfTo0 {
        AmbiguousTempSpeedController(Context context) { super(context); }
        @SuppressWarnings("unused")
        void first(float a, boolean b) { }
        @SuppressWarnings("unused")
        void second(float a, boolean b) { }
    }

    private static final class PojoHolder {
        final Object first = new Object();
        final Object second = new Object();
    }

    private static class BaseStubController extends FrameLayout
            implements View.OnTouchListener, SeekBar.OnSeekBarChangeListener {
        BaseStubController(Context context) { super(context); }
        @Override public boolean onTouch(View v, MotionEvent event) { return false; }
        @Override public void onProgressChanged(SeekBar s, int p, boolean f) { }
        @Override public void onStartTrackingTouch(SeekBar s) { }
        @Override public void onStopTrackingTouch(SeekBar s) { }
    }

    private static final class UnobfAnimeController extends BaseStubController {
        @SuppressWarnings("unused") final GestureListener gestureListener = null;
        @SuppressWarnings("unused") final Handler handler = null;
        @SuppressWarnings("unused") final CustomHandler timer = null;
        UnobfAnimeController(Context context) { super(context); }

        final class GestureListener extends GestureDetector.SimpleOnGestureListener { }
    }

    private static final class CustomHandler extends Handler { }

    private static final class UnobfVideoView extends FrameLayout {
        @SuppressWarnings("unused") UnobfAnimeController animeController;
        @SuppressWarnings("unused") View unrelatedView;
        UnobfVideoView(Context context) { super(context); }
    }

    private static class ObfTo0 extends BaseStubController {
        ObfTo0(Context context) { super(context); }
    }

    private static final class ObfE00 extends ObfTo0 {
        @SuppressWarnings("unused") MergedB00 M;
        @SuppressWarnings("unused") ObfC00 P0;
        @SuppressWarnings("unused") ObfC00 Q0;
        @SuppressWarnings("unused") static Handler ignoredStatic;
        ObfE00(Context context) { super(context); }
    }

    private static final class ObfIy6 extends ObfTo0 {
        @SuppressWarnings("unused") PartyGy6 M;
        @SuppressWarnings("unused") ObfC00 H0;
        ObfIy6(Context context) { super(context); }
    }

    private static final class ObfJe7 extends ObfTo0 {
        @SuppressWarnings("unused") MergedB00 M;
        @SuppressWarnings("unused") ObfC00 P0;
        ObfJe7(Context context) { super(context); }
    }

    private static final class ObfC00 extends Handler { }

    private static final class MergedB00 extends GestureDetector.SimpleOnGestureListener {
        @SuppressWarnings("unused") final ObfTo0 J = null;
        @SuppressWarnings("unused") Handler H;
    }

    private static final class PartyGy6 extends GestureDetector.SimpleOnGestureListener {
        @SuppressWarnings("unused") final ObfIy6 e = null;
    }

    private static final class ObfAnimadVideoView extends FrameLayout {
        @SuppressWarnings("unused") ObfE00 O;
        ObfAnimadVideoView(Context context) { super(context); }
    }

    private static final class ObfPartyVideoView extends FrameLayout {
        @SuppressWarnings("unused") ObfIy6 O;
        ObfPartyVideoView(Context context) { super(context); }
    }

    private static final class ObfPortraitVideoView extends FrameLayout {
        @SuppressWarnings("unused") ObfJe7 O;
        ObfPortraitVideoView(Context context) { super(context); }
    }

    private static final class EmptyVideoView extends FrameLayout {
        @SuppressWarnings("unused") View justAView;
        EmptyVideoView(Context context) { super(context); }
    }

    private static final class AmbiguousVideoView extends FrameLayout {
        @SuppressWarnings("unused") ObfE00 first;
        @SuppressWarnings("unused") ObfIy6 second;
        AmbiguousVideoView(Context context) { super(context); }
    }

    private static final class NoListenerController extends BaseStubController {
        @SuppressWarnings("unused") GestureDetector.SimpleOnGestureListener frameworkBaseOnly;
        NoListenerController(Context context) { super(context); }
    }

    private static final class AmbiguousListenerController extends BaseStubController {
        @SuppressWarnings("unused") MergedB00 first;
        @SuppressWarnings("unused") PartyGy6 second;
        AmbiguousListenerController(Context context) { super(context); }
    }

    private static final class AmbiguousOwnerListener extends GestureDetector.SimpleOnGestureListener {
        @SuppressWarnings("unused") ObfE00 first;
        @SuppressWarnings("unused") ObfIy6 second;
    }
}
