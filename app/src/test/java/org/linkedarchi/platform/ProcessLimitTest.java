package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class ProcessLimitTest {
    @Test void allProcessLimitsAreInclusive() {
        Duration timeout = Duration.ofSeconds(120);
        assertDoesNotThrow(() -> ImportService.checkProcessLimits(timeout.toNanos(), timeout,
                ImportService.MAX_PROCESS_LOG_BYTES, 1024, 1024, false));
    }

    @Test void conversionAndValidationHaveIndependentTimeBudgets() {
        long elapsed = Duration.ofSeconds(121).toNanos();
        var failure = assertThrows(ImportService.ProcessLimitException.class,
                () -> ImportService.checkProcessLimits(elapsed, Duration.ofSeconds(120), 0, 0, 1024, false));
        assertEquals("Conversion exceeded the local time limit (120 seconds). "
                + "The source and available artifacts have been retained.", failure.getMessage());
        assertDoesNotThrow(() -> ImportService.checkProcessLimits(elapsed, Duration.ofSeconds(300), 0, 0, 1024, true));
        var validation = assertThrows(ImportService.ProcessLimitException.class,
                () -> ImportService.checkProcessLimits(Duration.ofSeconds(300).toNanos() + 1,
                        Duration.ofSeconds(300), 0, 0, 1024, true));
        assertEquals("Validation exceeded the local time limit (300 seconds). "
                + "The source and available artifacts have been retained.", validation.getMessage());
    }

    @Test void oversizedProcessLogsHaveSafeStageSpecificMessages() {
        var failure = assertThrows(ImportService.ProcessLimitException.class,
                () -> ImportService.checkProcessLimits(0, Duration.ofSeconds(300),
                        ImportService.MAX_PROCESS_LOG_BYTES + 1, 0, 1024, true));
        assertEquals("Validation exceeded the local log limit (8388608 bytes). "
                + "The source and available artifacts have been retained.", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test void oversizedProcessOutputHasSafeStageSpecificMessage() {
        var failure = assertThrows(ImportService.ProcessLimitException.class,
                () -> ImportService.checkProcessLimits(0, Duration.ofSeconds(120), 0, 1025, 1024, false));
        assertEquals("Conversion exceeded the local output limit (1024 bytes). "
                + "The source and available artifacts have been retained.", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test void validationHeapBudgetDoesNotIncreaseConverterHeapBudget() {
        assertEquals(512, ImportService.CONVERSION_HEAP_MIB);
        assertEquals(1024, ImportService.VALIDATION_HEAP_MIB);
    }
}
