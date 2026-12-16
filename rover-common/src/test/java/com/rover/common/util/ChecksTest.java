package com.rover.common.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ChecksTest {

    @Test
    void isTruePassesAndThrowsOnFalse() {
        Checks.isTrue(true, () -> new IllegalArgumentException("should not throw"));
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> Checks.isTrue(false, () -> new IllegalArgumentException("bad condition")));
        assertEquals("bad condition", ex.getMessage());
    }

    @Test
    void isNotNullReturnsValueAndThrowsOnNull() {
        assertEquals("rover", Checks.isNotNull("rover", () -> new IllegalStateException("missing")));
        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> Checks.isNotNull(null, () -> new IllegalStateException("missing")));
        assertEquals("missing", ex.getMessage());
    }

    @Test
    void isNotBlankStripsAndRejectsBlank() {
        assertEquals("hello", Checks.isNotBlank("  hello  ", () -> new IllegalArgumentException("blank")));
        assertThrows(IllegalArgumentException.class,
                () -> Checks.isNotBlank(null, () -> new IllegalArgumentException("blank")));
        assertThrows(IllegalArgumentException.class,
                () -> Checks.isNotBlank("   ", () -> new IllegalArgumentException("blank")));
    }

    @Test
    void numericChecksValidateBounds() {
        assertEquals(5, Checks.isPositive(5, () -> new IllegalArgumentException("positive")));
        assertThrows(IllegalArgumentException.class,
                () -> Checks.isPositive(0, () -> new IllegalArgumentException("positive")));

        assertEquals(10, Checks.inRange(10, 0, 10, () -> new IllegalArgumentException("range")));
        assertThrows(IllegalArgumentException.class,
                () -> Checks.inRange(11, 0, 10, () -> new IllegalArgumentException("range")));
    }
}
