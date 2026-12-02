package dev.xpramt.bahamutenhancer;

import android.os.Handler;
import android.view.GestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Queue;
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

    /** Finds a unique single-argument method with {@code name} along {@code clazz}'s hierarchy. */
    static Method findSingleArgMethod(Class<?> clazz, String name) {
        if (clazz == null || name == null) {
            return null;
        }
        Method match = null;
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (!name.equals(method.getName()) || method.getParameterTypes().length != 1) {
                    continue;
                }
                if (match == null) {
                    match = method;
                } else if (!Arrays.equals(match.getParameterTypes(), method.getParameterTypes())) {
                    return null;
                }
            }
        }
        if (match != null) {
            match.setAccessible(true);
        }
        return match;
    }

    /**
     * Finds the unique non-static {@code void(float, boolean)} method in a controller's app
     * hierarchy, used to restore active episode speed when temporary 2x long-press finishes.
     */
    static Method findTempSpeedMethod(Class<?> controllerClass) {
        if (controllerClass == null) {
            return null;
        }
        Method match = null;
        for (Class<?> c = controllerClass; c != null && !isFrameworkClass(c); c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length != 2 || params[0] != float.class || params[1] != boolean.class) {
                    continue;
                }
                if (match == null) {
                    match = method;
                } else if (!method.getName().equals(match.getName())) {
                    return null;
                }
            }
        }
        if (match != null) {
            match.setAccessible(true);
        }
        return match;
    }

    /** Returns the first non-static field value inside {@code holder} whose class is in {@code types}. */
    static Object findFieldInstanceOf(Object holder, Set<Class<?>> types) {
        if (holder == null || types == null || types.isEmpty()) {
            return null;
        }
        for (Class<?> c = holder.getClass(); c != null && !isFrameworkClass(c); c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(holder);
                    if (value != null && types.contains(value.getClass())) {
                        return value;
                    }
                } catch (IllegalAccessException ignored) {
                    // Best-effort lookup.
                }
            }
        }
        return null;
    }

    /**
     * Structural handle to Animad's Compose speed-drawer payload: the native option constructor/fields
     * and the {@code Function1<PlaySpeedOption, Unit>} click callback passed into {@code ComposeView.setContent}.
     */
    static final class SpeedDrawerPayload {
        private final Constructor<?> optionCtor;
        private final Field speedField;
        private final Field selectedField;
        private final List<?> options;
        private final Object callbackObject;
        private final Method callbackMethod;

        SpeedDrawerPayload(Constructor<?> optionCtor, Field speedField, Field selectedField,
                           List<?> options, Object callbackObject, Method callbackMethod) {
            this.optionCtor = optionCtor;
            this.speedField = speedField;
            this.selectedField = selectedField;
            this.options = options;
            this.callbackObject = callbackObject;
            this.callbackMethod = callbackMethod;
        }

        float findSelectedSpeedOrNaN() {
            for (Object item : options) {
                if (item == null || !speedField.getDeclaringClass().isInstance(item)) {
                    continue;
                }
                try {
                    if (selectedField.getBoolean(item)) {
                        return speedField.getFloat(item);
                    }
                } catch (IllegalAccessException ignored) {
                    // Fields are already accessible.
                }
            }
            return Float.NaN;
        }

        void invokePicked(float speed, String label) throws ReflectiveOperationException {
            Object option = optionCtor.newInstance(Float.valueOf(speed), label, Boolean.TRUE);
            callbackMethod.invoke(callbackObject, option);
        }
    }

    /**
     * Extracts the option model and click callback structurally from the composable lambda passed
     * to {@code ComposeView.setContent} on {@code R.id.play_speed_list}, without relying on R8 names.
     */
    static SpeedDrawerPayload extractSpeedDrawerPayload(Object composableLambda) {
        if (composableLambda == null) {
            return null;
        }
        Queue<Object> queue = new ArrayDeque<>();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        queue.add(composableLambda);
        visited.add(composableLambda);

        int depthLimit = 2;
        int currentDepth = 0;
        while (!queue.isEmpty() && currentDepth <= depthLimit) {
            int levelSize = queue.size();
            for (int i = 0; i < levelSize; i++) {
                Object candidate = queue.poll();
                SpeedDrawerPayload payload = inspectPayloadHolder(candidate);
                if (payload != null) {
                    return payload;
                }
                if (currentDepth == depthLimit) {
                    continue;
                }
                for (Field field : collectAppFields(candidate.getClass())) {
                    Class<?> type = field.getType();
                    if (type.isPrimitive() || CharSequence.class.isAssignableFrom(type)
                            || Iterable.class.isAssignableFrom(type)) {
                        continue;
                    }
                    try {
                        field.setAccessible(true);
                        Object next = field.get(candidate);
                        if (next != null && !isFrameworkClass(next.getClass()) && visited.add(next)) {
                            queue.add(next);
                        }
                    } catch (IllegalAccessException ignored) {
                        // Skip inaccessible fields.
                    }
                }
            }
            currentDepth++;
        }
        return null;
    }

    private static SpeedDrawerPayload inspectPayloadHolder(Object holder) {
        if (holder == null || isFrameworkClass(holder.getClass())) {
            return null;
        }
        List<?> foundOptions = null;
        OptionDescriptor foundOptionDesc = null;
        Object callbackObject = null;
        Method callbackMethod = null;

        for (Field field : collectAppFields(holder.getClass())) {
            field.setAccessible(true);
            Object value;
            try {
                value = field.get(holder);
            } catch (IllegalAccessException ignored) {
                continue;
            }
            if (value == null) {
                continue;
            }
            if (foundOptions == null && value instanceof List<?>) {
                OptionDescriptor desc = inspectOptionList((List<?>) value);
                if (desc != null) {
                    foundOptions = (List<?>) value;
                    foundOptionDesc = desc;
                    continue;
                }
            }
            if (callbackObject == null) {
                Method sam = findSingleObjectArgSamMethod(field.getType(), value.getClass());
                if (sam != null) {
                    callbackObject = value;
                    callbackMethod = sam;
                }
            }
        }
        if (foundOptions == null || foundOptionDesc == null || callbackObject == null) {
            return null;
        }
        return new SpeedDrawerPayload(foundOptionDesc.ctor, foundOptionDesc.speedField,
                foundOptionDesc.selectedField, foundOptions, callbackObject, callbackMethod);
    }

    private static List<Field> collectAppFields(Class<?> clazz) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> c = clazz; c != null && !isFrameworkClass(c); c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    fields.add(field);
                }
            }
        }
        return fields;
    }

    private static OptionDescriptor inspectOptionList(List<?> list) {
        if (list.isEmpty()) {
            return null;
        }
        Object first = list.get(0);
        if (first == null || isFrameworkClass(first.getClass())) {
            return null;
        }
        Class<?> optionClass = first.getClass();
        Field floatField = null;
        int floatCount = 0;
        Field booleanField = null;
        int booleanCount = 0;
        for (Field field : collectAppFields(optionClass)) {
            if (field.getType() == float.class) {
                floatField = field;
                floatCount++;
            } else if (field.getType() == boolean.class) {
                booleanField = field;
                booleanCount++;
            }
        }
        if (floatCount != 1 || booleanCount != 1) {
            return null;
        }
        Constructor<?> ctor;
        try {
            ctor = optionClass.getDeclaredConstructor(float.class, String.class, boolean.class);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
        floatField.setAccessible(true);
        booleanField.setAccessible(true);
        ctor.setAccessible(true);
        return new OptionDescriptor(ctor, floatField, booleanField);
    }

    private static Method findSingleObjectArgSamMethod(Class<?> declaredType, Class<?> runtimeType) {
        if (declaredType != null && declaredType.isInterface() && !isFrameworkClass(declaredType)) {
            Method m = extractSamMethodFromInterface(declaredType);
            if (m != null) {
                return m;
            }
        }
        for (Class<?> c = runtimeType; c != null && !isFrameworkClass(c); c = c.getSuperclass()) {
            for (Class<?> iface : c.getInterfaces()) {
                if (isFrameworkClass(iface)) {
                    continue;
                }
                Method m = extractSamMethodFromInterface(iface);
                if (m != null) {
                    return m;
                }
            }
        }
        return null;
    }

    private static Method extractSamMethodFromInterface(Class<?> iface) {
        Method single = null;
        for (Method method : iface.getMethods()) {
            if (!Modifier.isAbstract(method.getModifiers()) || method.isBridge() || method.isSynthetic()) {
                continue;
            }
            if (single != null) {
                return null;
            }
            single = method;
        }
        if (single == null) {
            return null;
        }
        Class<?>[] params = single.getParameterTypes();
        if (params.length != 1 || params[0] != Object.class) {
            return null;
        }
        single.setAccessible(true);
        return single;
    }

    private static final class OptionDescriptor {
        final Constructor<?> ctor;
        final Field speedField;
        final Field selectedField;

        OptionDescriptor(Constructor<?> ctor, Field speedField, Field selectedField) {
            this.ctor = ctor;
            this.speedField = speedField;
            this.selectedField = selectedField;
        }
    }
}
