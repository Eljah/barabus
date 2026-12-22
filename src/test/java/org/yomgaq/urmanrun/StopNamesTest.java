package org.yomgaq.urmanrun;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class StopNamesTest {
    private static Map<String, List<StopNames.Feature>> index() { return new HashMap<>(); }
    private static void add(Map<String, List<StopNames.Feature>> i, long id, double lon, String ru, String tt) {
        StopNames.add(i, "node", id, lon, 55.8, Map.of("highway","bus_stop","name",ru,"name:tt",tt));
    }
    @Test void matchedNamesPreservePositionSuffix() {
        var i = index();
        add(i, 1, 49.1, "улица Серова", "Серов урамы");
        var direct = StopNames.match(i, "ул. Серова", 49.1, 55.8);
        assertEquals("exact", direct.status());
        assertEquals("Серов урамы", direct.display());
        assertEquals(1, direct.selected().feature().id());
        var reverse = StopNames.match(i, "ул. Серова-1", 49.1, 55.8);
        assertEquals("base-name", reverse.status());
        assertEquals("Серов урамы-1", reverse.display());
        assertEquals("Серов урамы", reverse.selected().feature().tt());
    }
    @Test void conflictsAndDifferentStreetKindsAreNotSilentlyMatched() {
        var i = index();
        add(i, 1, 49.1, "площадь Восстания", "Фетнә мәйданы");
        assertEquals("unmatched", StopNames.match(i, "ул. Восстания", 49.1, 55.8).status());
        add(i, 2, 49.1, "улица Восстания", "Восстание урамы");
        assertEquals("Восстание урамы", StopNames.match(i, "ул. Восстания", 49.1, 55.8).display());
        add(i, 3, 49.1001, "улица Восстания", "Башка исем");
        var m = StopNames.match(i, "ул. Восстания", 49.1, 55.8);
        assertEquals("ambiguous", m.status());
        assertNull(m.display());
        assertEquals(2, m.conflicts().size());
    }
    @Test void matchingNormalizesQualifierWithoutChangingName() {
        var i = index();
        add(i, 1, 49.1, "Магазин (Песочная)", "Кибет");
        assertEquals("Кибет-1", StopNames.match(i, "Магазин (ул. Песочная)-1", 49.1, 55.8).display());
    }
    @Test void distantOrNonStopObjectsRejected() {
        var i = index();
        add(i, 1, 49.12, "улица Серова", "Серов урамы");
        StopNames.add(i, "way", 2, 49.1, 55.8, Map.of("highway","residential","name","улица Серова","name:tt","Серов урамы"));
        assertEquals("unmatched", StopNames.match(i, "ул. Серова", 49.1, 55.8).status());
    }
}
