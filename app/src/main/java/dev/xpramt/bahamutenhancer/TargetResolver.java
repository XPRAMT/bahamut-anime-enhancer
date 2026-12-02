package dev.xpramt.bahamutenhancer;

import android.os.Handler;
import android.view.GestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves obfuscated player controllers, gesture listeners, and their framework-typed fields
 * via type-graph relationships rather than R8-mangled names.
 */
final class TargetResolver {
    private static final ConcurrentHashMap<Class<?>, List<Field>> HANDLER_FIELDS =
            new ConcurrentHashMap<>();

    private TargetResolver() { }

    static boolean isFrameworkClass(Class<?> clazz) {
        if (clazz == null) {
            return true;
        }
        String name = clazz.getName();
        return name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("android.")
                || name.startsWith("androidx.");
    }

    /** Finds the unique player controller type held by an un-obfuscated VideoView class. */
    static Class<?> resolveController(Class<?> videoViewClass) {
        if (videoViewClass == null) {
            return null;
        }
        Set<Class<?>> candidates = new LinkedHashSet<>();
        for (Class<?> c = videoViewClass; c != null && !isFrameworkClass(c); c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Class<?> type = field.getType();
                if (ViewGroup.class.isAssignableFrom(type)
                        && View.OnTouchListener.class.isAssignableFrom(type)
                        && SeekBar.OnSeekBarChangeListener.class.isAssignableFrom(type)) {
                    candidates.add(type);
                }
            }
        }
        return candidates.size() == 1 ? candidates.iterator().next() : null;
    }

    /** Finds the unique GestureListener subclass held by a resolved controller class. */
    static Class<?> resolveGestureListener(Class<?> controllerClass) {
        if (controllerClass == null) {
            return null;
        }
        Set<Class<?>> candidates = new LinkedHashSet<>();
        for (Class<?> c = controllerClass; c != null && !isFrameworkClass(c); c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Class<?> type = field.getType();
                boolean isListener = GestureDetector.SimpleOnGestureListener.class.isAssignableFrom(type)
                        || GestureDetector.OnDoubleTapListener.class.isAssignableFrom(type);
                if (isListener
                        && type != GestureDetector.SimpleOnGestureListener.class
                        && type != GestureDetector.OnDoubleTapListener.class
                        && !Modifier.isAbstract(type.getModifiers())) {
                    candidates.add(type);
                }
            }
        }
        return candidates.size() == 1 ? candidates.iterator().next() : null;
    }

    /** Finds the unique View-typed owner field inside a GestureListener instance. */
    static Field findOwnerViewField(Class<?> gestureListenerClass) {
        if (gestureListenerClass == null) {
            return null;
        }
        List<Field> matches = new ArrayList<>();
        for (Class<?> c = gestureListenerClass; c != null && !isFrameworkClass(c); c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (View.class.isAssignableFrom(field.getType())) {
                    matches.add(field);
                }
            }
        }
        if (matches.size() != 1) {
            return null;
        }
        Field ownerField = matches.get(0);
        ownerField.setAccessible(true);
        return ownerField;
    }

    /** Lists and caches all non-static Handler-typed fields in a controller's app hierarchy. */
    static List<Field> findHandlerFields(Class<?> controllerClass) {
        if (controllerClass == null) {
            return Collections.emptyList();
        }
        List<Field> cached = HANDLER_FIELDS.get(controllerClass);
        if (cached != null) {
            return cached;
        }
        List<Field> fields = new ArrayList<>();
        for (Class<?> c = controllerClass; c != null && !isFrameworkClass(c); c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (Handler.class.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    fields.add(field);
                }
            }
        }
        List<Field> result = Collections.unmodifiableList(fields);
        List<Field> existing = HANDLER_FIELDS.putIfAbsent(controllerClass, result);
        return existing != null ? existing : result;
    }

    /** Reports whether {@code candidate} is stored in one of {@code controller}'s Handler fields. */
    static boolean isOwnedHandler(Object controller, Object candidate) {
        if (controller == null || candidate == null) {
            return false;
        }
        return matchesAnyField(controller, candidate, findHandlerFields(controller.getClass()));
    }

    static boolean matchesAnyField(Object target, Object candidate, List<Field> fields) {
        if (target == null || candidate == null || fields == null) {
            return false;
        }
        for (Field field : fields) {
            try {
                if (field.get(target) == candidate) {
                    return true;
                }
            } catch (IllegalAccessException ignored) {
                // Callers mark discovered fields accessible.
            }
        }
        return false;
    }
}
