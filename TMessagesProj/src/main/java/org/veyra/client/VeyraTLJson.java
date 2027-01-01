package org.veyra.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Veyra: JSON dump of TL objects for "View Raw".
//
// Gson can't serialize TL classes: some subclasses redeclare a field of their parent (for example
// TL_iv.textPlain#text shadows RichText#text) and Gson rejects any class with two fields of the same name.
// This walks the fields itself: the most specific declaration wins, every object gets a "_" entry with its
// class name, cycles and runaway depth are cut, and only TL / plain Java values are expanded.
public final class VeyraTLJson {

    private static final int MAX_DEPTH = 48;
    private static final int MAX_BYTES = 256;
    private static final ConcurrentHashMap<Class<?>, Field[]> FIELDS = new ConcurrentHashMap<>();

    private VeyraTLJson() {
    }

    public static JsonElement toJsonTree(Object value) {
        return convert(value, new IdentityHashMap<>(), 0);
    }

    private static JsonElement convert(Object value, IdentityHashMap<Object, Boolean> path, int depth) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof String) {
            return new JsonPrimitive((String) value);
        }
        if (value instanceof Boolean) {
            return new JsonPrimitive((Boolean) value);
        }
        if (value instanceof Number) {
            return new JsonPrimitive((Number) value);
        }
        if (value instanceof Character) {
            return new JsonPrimitive((Character) value);
        }
        if (value instanceof Enum) {
            return new JsonPrimitive(((Enum<?>) value).name());
        }
        if (value instanceof byte[]) {
            return new JsonPrimitive(bytes((byte[]) value));
        }
        if (depth >= MAX_DEPTH) {
            return new JsonPrimitive("[" + value.getClass().getSimpleName() + ": too deep]");
        }
        if (path.containsKey(value)) {
            return new JsonPrimitive("[" + value.getClass().getSimpleName() + ": cycle]");
        }
        path.put(value, Boolean.TRUE);
        try {
            if (value.getClass().isArray()) {
                JsonArray arr = new JsonArray();
                int n = Array.getLength(value);
                for (int i = 0; i < n; i++) {
                    arr.add(convert(Array.get(value, i), path, depth + 1));
                }
                return arr;
            }
            if (value instanceof Collection) {
                JsonArray arr = new JsonArray();
                for (Object item : (Collection<?>) value) {
                    arr.add(convert(item, path, depth + 1));
                }
                return arr;
            }
            if (value instanceof Map) {
                JsonObject obj = new JsonObject();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                    obj.add(String.valueOf(e.getKey()), convert(e.getValue(), path, depth + 1));
                }
                return obj;
            }
            if (!isExpandable(value.getClass())) {
                // Views, bitmaps, buffers and other runtime objects aren't part of the message data.
                return new JsonPrimitive("[" + value.getClass().getSimpleName() + "]");
            }
            JsonObject obj = new JsonObject();
            obj.addProperty("_", value instanceof org.telegram.tgnet.TLObject ? ((org.telegram.tgnet.TLObject) value).getName() : value.getClass().getSimpleName());
            Field[] fields = fieldsOf(value.getClass());
            for (Field f : fields) {
                Object v;
                try {
                    v = f.get(value);
                } catch (Throwable e) {
                    continue;
                }
                obj.add(f.getName(), convert(v, path, depth + 1));
            }
            return obj;
        } finally {
            path.remove(value);
        }
    }

    private static boolean isExpandable(Class<?> cls) {
        if (org.telegram.tgnet.TLObject.class.isAssignableFrom(cls)) {
            return true;
        }
        String name = cls.getName();
        return (name.startsWith("org.telegram.tgnet.") || name.startsWith("org.telegram.tlgen.")) && !name.equals("org.telegram.tgnet.NativeByteBuffer");
    }

    // Instance fields of the class and its parents, parents first; a name declared again in a subclass
    // keeps only the subclass's field, which is the one the TL code reads and writes.
    private static Field[] fieldsOf(Class<?> cls) {
        Field[] cached = FIELDS.get(cls);
        if (cached != null) {
            return cached;
        }
        ArrayList<Class<?>> chain = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            chain.add(0, c);
        }
        LinkedHashMap<String, Field> byName = new LinkedHashMap<>();
        for (Class<?> c : chain) {
            Field[] declared;
            try {
                declared = c.getDeclaredFields();
            } catch (Throwable e) {
                continue;
            }
            for (Field f : declared) {
                int mod = f.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isTransient(mod) || f.isSynthetic()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                } catch (Throwable e) {
                    continue;
                }
                byName.put(f.getName(), f); // later (more specific) classes replace the parent's field
            }
        }
        Field[] result = byName.values().toArray(new Field[0]);
        FIELDS.put(cls, result);
        return result;
    }

    private static String bytes(byte[] b) {
        int n = Math.min(b.length, MAX_BYTES);
        StringBuilder sb = new StringBuilder(n * 2 + 32);
        sb.append("bytes[").append(b.length).append("] ");
        for (int i = 0; i < n; i++) {
            int v = b[i] & 0xff;
            sb.append(Character.forDigit(v >> 4, 16)).append(Character.forDigit(v & 0xf, 16));
        }
        if (b.length > n) {
            sb.append("…");
        }
        return sb.toString();
    }
}
