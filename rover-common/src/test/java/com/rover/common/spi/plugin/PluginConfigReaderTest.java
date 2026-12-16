package com.rover.common.spi.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 覆盖 {@link PluginConfigReader} 的类型安全提取、边界校验与不可变集合保证。 */
class PluginConfigReaderTest {

    @Test
    void returnsDefaultsWhenConfigOrKeyMissing() {
        assertNull(PluginConfigReader.string(null, "k"));
        assertEquals("fallback", PluginConfigReader.string(null, "k", "fallback"));
        assertEquals("fallback", PluginConfigReader.string(Map.of(), "k", "fallback"));
        assertEquals(42, PluginConfigReader.intValue(null, "n", 42));
        assertEquals(99L, PluginConfigReader.longValue(Map.of(), "n", 99L));
        assertEquals(1.5d, PluginConfigReader.doubleValue(Map.of(), "d", 1.5d));
        assertTrue(PluginConfigReader.boolValue(Map.of(), "b", true));
        assertTrue(PluginConfigReader.stringList(null, "list").isEmpty());
        assertTrue(PluginConfigReader.stringMap(null, "map").isEmpty());
    }

    @Test
    void readsStringAndRequiredStringStrictly() {
        Map<String, Object> config = Map.of("name", "  rover  ", "empty", "", "blank", "   ", "num", 123);

        assertEquals("  rover  ", PluginConfigReader.string(config, "name", "default"));
        assertEquals("", PluginConfigReader.string(config, "empty", "default"));
        assertEquals("rover", PluginConfigReader.requiredString(config, "name"));

        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.string(config, "num", "default"));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.requiredString(config, "blank"));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.requiredString(config, "missing"));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.string(config, " ", "default"));
    }

    @Test
    void readsIntLongDoubleAndRejectsInvalidOrNonFiniteValues() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("intVal", 10);
        config.put("shortVal", (short) 7);
        config.put("longFitsInt", 20L);
        config.put("bigIntFitsInt", BigInteger.valueOf(30));
        config.put("bigDecExact", new BigDecimal("40.00"));
        config.put("doubleExact", 50.0d);
        config.put("strInt", " 60 ");
        config.put("overflowInt", (long) Integer.MAX_VALUE + 1L);
        config.put("fraction", 1.5d);
        config.put("nan", Double.NaN);
        config.put("inf", Double.POSITIVE_INFINITY);
        config.put("badStr", "abc");
        config.put("boolVal", true);
        config.put("bigLong", 9_000_000_000L);
        config.put("strLong", " 8000000000 ");
        config.put("strDouble", " 3.25 ");

        assertEquals(10, PluginConfigReader.intValue(config, "intVal", 0));
        assertEquals(7, PluginConfigReader.intValue(config, "shortVal", 0));
        assertEquals(20, PluginConfigReader.intValue(config, "longFitsInt", 0));
        assertEquals(30, PluginConfigReader.intValue(config, "bigIntFitsInt", 0));
        assertEquals(40, PluginConfigReader.intValue(config, "bigDecExact", 0));
        assertEquals(50, PluginConfigReader.intValue(config, "doubleExact", 0));
        assertEquals(60, PluginConfigReader.intValue(config, "strInt", 0));

        assertEquals(9_000_000_000L, PluginConfigReader.longValue(config, "bigLong", 0L));
        assertEquals(8_000_000_000L, PluginConfigReader.longValue(config, "strLong", 0L));
        assertEquals(40L, PluginConfigReader.longValue(config, "bigDecExact", 0L));
        assertEquals(3.25d, PluginConfigReader.doubleValue(config, "strDouble", 0.0d));
        assertEquals(1.5d, PluginConfigReader.doubleValue(config, "fraction", 0.0d));

        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.intValue(config, "overflowInt", 0));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.intValue(config, "fraction", 0));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.intValue(config, "nan", 0));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.intValue(config, "badStr", 0));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.intValue(config, "boolVal", 0));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.longValue(config, "fraction", 0L));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.longValue(config, "inf", 0L));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.doubleValue(config, "nan", 0.0d));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.doubleValue(config, "inf", 0.0d));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.doubleValue(config, "boolVal", 0.0d));
    }

    @Test
    void readsBooleanStrictly() {
        Map<String, Object> config = Map.of(
                "t", true,
                "f", false,
                "strTrue", " TRUE ",
                "strFalse", "false",
                "invalidStr", "yes",
                "invalidNum", 1);

        assertTrue(PluginConfigReader.boolValue(config, "t", false));
        assertFalse(PluginConfigReader.boolValue(config, "f", true));
        assertTrue(PluginConfigReader.boolValue(config, "strTrue", false));
        assertFalse(PluginConfigReader.boolValue(config, "strFalse", true));

        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.boolValue(config, "invalidStr", false));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.boolValue(config, "invalidNum", false));
    }

    @Test
    void readsImmutableStringListAndStringMap() {
        List<Object> badList = new ArrayList<>();
        badList.add("ok");
        badList.add(null);

        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put("X-First", "1");
        headers.put("X-Second", "2");

        Map<String, Object> badMap = new LinkedHashMap<>();
        badMap.put("X-Count", 123);

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("tags", List.of("a", "b"));
        config.put("badList", badList);
        config.put("notList", "plain");
        config.put("headers", headers);
        config.put("badMap", badMap);
        config.put("notMap", List.of("x"));

        List<String> tags = PluginConfigReader.stringList(config, "tags");
        assertEquals(List.of("a", "b"), tags);
        assertThrows(UnsupportedOperationException.class, () -> tags.add("c"));

        Map<String, String> parsedHeaders = PluginConfigReader.stringMap(config, "headers");
        assertEquals(List.of("X-First", "X-Second"), new ArrayList<>(parsedHeaders.keySet()));
        assertEquals("1", parsedHeaders.get("X-First"));
        assertThrows(UnsupportedOperationException.class, () -> parsedHeaders.put("X-Third", "3"));

        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.stringList(config, "badList"));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.stringList(config, "notList"));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.stringMap(config, "badMap"));
        assertThrows(IllegalArgumentException.class, () -> PluginConfigReader.stringMap(config, "notMap"));
    }
}
