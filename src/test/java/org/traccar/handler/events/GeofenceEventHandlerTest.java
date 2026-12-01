package org.traccar.handler.events;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.Calendar;
import org.traccar.model.Event;
import org.traccar.model.Geofence;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Testes unitarios da regra de negocio "alerta de entrada/saida de cerca eletronica" (GeofenceEventHandler).
 * O CacheManager e substituido por um dublê (mock) para isolar a regra.
 * Casos projetados por particao de equivalencia sobre (conjunto anterior x conjunto atual de cercas),
 * tabela de decisao para o calendario de vigencia e valores-limite para ordem temporal.
 */
public class GeofenceEventHandlerTest {

    private static final long DEVICE_ID = 1;
    private static final long GEOFENCE_A = 10;
    private static final long GEOFENCE_B = 20;

    private CacheManager cacheManager;
    private Geofence geofenceA;
    private Geofence geofenceB;
    private List<Event> events;

    private static Geofence geofence(long id, String area) {
        Geofence geofence = new Geofence();
        geofence.setId(id);
        geofence.setName("geofence-" + id);
        geofence.setArea(area);
        return geofence;
    }

    private static Position position(long time, double latitude, double longitude, Long... geofenceIds) {
        Position position = new Position();
        position.setDeviceId(DEVICE_ID);
        position.setTime(new Date(time));
        position.setLatitude(latitude);
        position.setLongitude(longitude);
        if (geofenceIds.length > 0) {
            position.setGeofenceIds(List.of(geofenceIds));
        }
        return position;
    }

    private GeofenceEventHandler handler(boolean segmentCrossing) {
        Config config = new Config();
        config.setString(Keys.EVENT_GEOFENCE_SEGMENT_CROSSING, String.valueOf(segmentCrossing));
        return new GeofenceEventHandler(config, cacheManager);
    }

    @BeforeEach
    public void setUp() {
        geofenceA = geofence(GEOFENCE_A, "CIRCLE (-30.0 -51.0, 500)");
        geofenceB = geofence(GEOFENCE_B, "CIRCLE (-30.1 -51.1, 500)");
        cacheManager = mock(CacheManager.class);
        when(cacheManager.getObject(Geofence.class, GEOFENCE_A)).thenReturn(geofenceA);
        when(cacheManager.getObject(Geofence.class, GEOFENCE_B)).thenReturn(geofenceB);
        when(cacheManager.getDeviceObjects(anyLong(), eq(Geofence.class))).thenReturn(Set.of(geofenceA, geofenceB));
        events = new ArrayList<>();
    }

    private void lastPosition(Position position) {
        when(cacheManager.getPosition(DEVICE_ID)).thenReturn(position);
    }

    private void assertEvent(Event event, String type, long geofenceId) {
        assertEquals(type, event.getType());
        assertEquals(geofenceId, event.getGeofenceId());
        assertEquals(DEVICE_ID, event.getDeviceId());
    }

    @Test
    @DisplayName("UT01 - fora -> dentro gera geofenceEnter")
    public void testEnter() {
        lastPosition(position(1000, 0, 0));
        handler(false).analyzePosition(position(2000, -30, -51, GEOFENCE_A), events::add);
        assertEquals(1, events.size());
        assertEvent(events.get(0), Event.TYPE_GEOFENCE_ENTER, GEOFENCE_A);
    }

    @Test
    @DisplayName("UT02 - dentro -> fora gera geofenceExit")
    public void testExit() {
        lastPosition(position(1000, -30, -51, GEOFENCE_A));
        handler(false).analyzePosition(position(2000, 0, 0), events::add);
        assertEquals(1, events.size());
        assertEvent(events.get(0), Event.TYPE_GEOFENCE_EXIT, GEOFENCE_A);
    }

    @Test
    @DisplayName("UT03 - permanece dentro nao gera evento duplicado")
    public void testStayInside() {
        lastPosition(position(1000, -30, -51, GEOFENCE_A));
        handler(false).analyzePosition(position(2000, -30, -51, GEOFENCE_A), events::add);
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("UT04 - permanece fora nao gera evento")
    public void testStayOutside() {
        lastPosition(position(1000, 0, 0));
        handler(false).analyzePosition(position(2000, 1, 1), events::add);
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("UT05 - troca de cerca A -> B gera saida de A e entrada em B")
    public void testTransferBetweenGeofences() {
        lastPosition(position(1000, -30, -51, GEOFENCE_A));
        handler(false).analyzePosition(position(2000, -30.1, -51.1, GEOFENCE_B), events::add);
        assertEquals(2, events.size());
        assertEvent(events.get(0), Event.TYPE_GEOFENCE_EXIT, GEOFENCE_A);
        assertEvent(events.get(1), Event.TYPE_GEOFENCE_ENTER, GEOFENCE_B);
    }

    @Test
    @DisplayName("UT06 - primeira posicao do dispositivo (sem historico) dentro da cerca gera entrada")
    public void testFirstPositionInside() {
        lastPosition(null);
        handler(false).analyzePosition(position(2000, -30, -51, GEOFENCE_A), events::add);
        assertEquals(1, events.size());
        assertEvent(events.get(0), Event.TYPE_GEOFENCE_ENTER, GEOFENCE_A);
    }

    @Test
    @DisplayName("UT07 - posicao fora de ordem (anterior a ultima conhecida) e ignorada")
    public void testOutOfOrderPositionIgnored() {
        lastPosition(position(2000, 0, 0));
        handler(false).analyzePosition(position(1999, -30, -51, GEOFENCE_A), events::add);
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("UT08 - posicao com mesmo horario da ultima (valor-limite) e processada")
    public void testSameTimePositionProcessed() {
        lastPosition(position(2000, 0, 0));
        handler(false).analyzePosition(position(2000, -30, -51, GEOFENCE_A), events::add);
        assertEquals(1, events.size());
    }

    @Test
    @DisplayName("UT09 - cerca removida do cache nao gera evento nem falha")
    public void testDeletedGeofence() {
        when(cacheManager.getObject(Geofence.class, GEOFENCE_A)).thenReturn(null);
        lastPosition(position(1000, 0, 0));
        handler(false).analyzePosition(position(2000, -30, -51, GEOFENCE_A), events::add);
        assertTrue(events.isEmpty());
    }

    /**
     * Tabela de decisao do calendario de vigencia:
     * | calendarId | calendario no cache | horario dentro do periodo | gera evento |
     * | 0          | -                   | -                         | sim         |
     * | != 0       | nao                 | -                         | sim         |
     * | != 0       | sim                 | sim                       | sim         |
     * | != 0       | sim                 | nao                       | nao         |
     */
    @ParameterizedTest(name = "UT10 - calendarId={0}, calendarioNoCache={1}, vigente={2} -> evento={3}")
    @CsvSource({
            "0, false, false, true",
            "5, false, false, true",
            "5, true, true, true",
            "5, true, false, false",
    })
    public void testCalendarDecisionTable(long calendarId, boolean inCache, boolean active, boolean expectEvent) {
        geofenceA.setCalendarId(calendarId);
        if (inCache) {
            Calendar calendar = mock(Calendar.class);
            when(calendar.checkMoment(any(Date.class))).thenReturn(active);
            when(cacheManager.getObject(Calendar.class, calendarId)).thenReturn(calendar);
        }
        lastPosition(position(1000, 0, 0));
        handler(false).analyzePosition(position(2000, -30, -51, GEOFENCE_A), events::add);
        assertEquals(expectEvent ? 1 : 0, events.size());
    }

    @Test
    @DisplayName("UT11 - cruzamento de segmento: duas posicoes fora mas trajeto corta a cerca")
    public void testSegmentCrossingEnabled() {
        // trajeto de -30.02 a -29.98 (mesma longitude) passa pelo centro da cerca A (raio 500 m)
        lastPosition(position(1000, -30.02, -51));
        handler(true).analyzePosition(position(2000, -29.98, -51), events::add);
        assertEquals(1, events.size());
        assertEvent(events.get(0), Event.TYPE_GEOFENCE_CROSSED, GEOFENCE_A);
    }

    @Test
    @DisplayName("UT12 - cruzamento de segmento desabilitado nao gera evento")
    public void testSegmentCrossingDisabled() {
        lastPosition(position(1000, -30.02, -51));
        handler(false).analyzePosition(position(2000, -29.98, -51), events::add);
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("UT13 - cruzamento habilitado mas trajeto longe da cerca nao gera evento")
    public void testSegmentCrossingMiss() {
        lastPosition(position(1000, 10, 10));
        handler(true).analyzePosition(position(2000, 10.01, 10), events::add);
        assertTrue(events.isEmpty());
    }

}
