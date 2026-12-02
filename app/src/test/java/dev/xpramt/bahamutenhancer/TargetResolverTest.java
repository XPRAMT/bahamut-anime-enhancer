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
import java.util.Arrays;
import java.util.List;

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
