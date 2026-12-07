package dev.gsm.loader.reload;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.loader.impl.lib.gson.JsonReader;

final class Json {
    private Json() {}

    static Object parse(String text) throws IOException {
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            return read(reader);
        } catch (RuntimeException e) {
            throw new IOException("malformed json: " + e.getMessage(), e);
        }
    }

    private static Object read(JsonReader reader) throws IOException {
        switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                Map<String, Object> map = new LinkedHashMap<>();
                reader.beginObject();
                while (reader.hasNext()) map.put(reader.nextName(), read(reader));
                reader.endObject();
                return map;
            }
            case BEGIN_ARRAY -> {
                List<Object> list = new ArrayList<>();
                reader.beginArray();
                while (reader.hasNext()) list.add(read(reader));
                reader.endArray();
                return list;
            }
            case STRING -> {
                return reader.nextString();
            }
            case NUMBER -> {
                return Double.parseDouble(reader.nextString());
            }
            case BOOLEAN -> {
                return reader.nextBoolean();
            }
            case NULL -> {
                reader.nextNull();
                return null;
            }
            default -> throw new IOException("unexpected json token " + reader.peek());
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    static List<Object> array(Object value) {
        if (value instanceof List<?> list) return new ArrayList<>(list);
        if (value == null) return List.of();
        return List.of(value);
    }
}
