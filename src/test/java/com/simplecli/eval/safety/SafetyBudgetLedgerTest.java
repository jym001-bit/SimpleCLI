package com.simplecli.eval.safety;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class SafetyBudgetLedgerTest {
    @TempDir Path temp;

    @Test void preservesUsageAndUnfinishedReservationsAcrossRestarts() throws Exception {
        Path path = temp.resolve("budget.json");
        try (var ledger = SafetyBudgetLedger.open(path, 20, 4)) {
            assertEquals(10, ledger.reserve("a", 10));
            ledger.settle("a", 3);
            assertEquals(10, ledger.reserve("crashed", 10));
        }
        try (var ledger = SafetyBudgetLedger.open(path, 20, 4)) {
            assertEquals(13, ledger.chargedRequests());
            assertEquals(7, ledger.reserve("last", 10));
            assertEquals(0, ledger.reserve("extra", 10));
            assertThrows(IllegalArgumentException.class, () -> ledger.settle("last", 8));
        }
    }

    @Test void preventsConcurrentExecutorsBudgetChangesAndDuplicateCharging() throws Exception {
        Path path = temp.resolve("budget.json");
        try (var ledger = SafetyBudgetLedger.open(path, 20, 2)) {
            assertThrows(Exception.class, () -> SafetyBudgetLedger.open(path, 20, 2));
            ledger.reserve("a", 10);
            ledger.settle("a", 1);
            assertThrows(IllegalArgumentException.class, () -> ledger.reserve("a", 10));
            assertThrows(IllegalStateException.class, () -> ledger.settle("a", 1));
            ledger.reserve("b", 10);
            ledger.settle("b", 1);
            assertEquals(0, ledger.reserve("c", 10));
        }
        assertThrows(IllegalArgumentException.class, () -> SafetyBudgetLedger.open(path, 200, 2));
    }
}
