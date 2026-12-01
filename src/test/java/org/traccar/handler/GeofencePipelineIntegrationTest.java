package org.traccar.handler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.traccar.config.Config;
import org.traccar.handler.events.GeofenceEventHandler;
import org.traccar.model.Calendar;
import org.traccar.model.Event;
import org.traccar.model.Geofence;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Teste de integracao do pipeline de processamento de posicoes para a jornada de cerca eletronica:
 * GeofenceHandler (calcula em quais cercas a posicao esta, usando a geometria real)
 * -> GeofenceEventHandler (compara com a posicao anterior e gera eventos)
 * -> Calendar (iCalendar real, decide se a cerca esta vigente).
 * Apenas o CacheManager e simulado, fazendo o papel do estado do dispositivo (ultima posicao).
 */
public class GeofencePipelineIntegrationTest {

    private static final long DEVICE_ID = 1;
    private static final long OTHER_DEVICE_ID = 2;
    private static final long GEOFENCE_ID = 100;
    private static final long CALENDAR_ID = 7;

    // Horario comercial: todos os dias, 08:00-18:00 UTC
    private static final String BUSINESS_HOURS = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//VVS//Trabalho3//PT
            BEGIN:VEVENT
            UID:horario-comercial@vvs
            DTSTART:20261201T080000Z
            DTEND:20261201T180000Z
            RRULE:FREQ=DAILY
            SUMMARY:Horario comercial
            END:VEVENT
            END:VCALENDAR""";

    private static final double INSIDE_LAT = -30.0;
    private static final double INSIDE_LON = -51.0;
    private static final double OUTSIDE_LAT = -30.05;
    private static final double OUTSIDE_LON = -51.0;

    private CacheManager cacheManager;
    private Geofence depot;
    private GeofenceHandler geofenceHandler;
    private GeofenceEventHandler geofenceEventHandler;
    private Position lastPosition;

    @BeforeEach
    public void setUp() throws Exception {
        depot = new Geofence();
        depot.setId(GEOFENCE_ID);
        depot.setName("Deposito Central");
        depot.setArea("CIRCLE (" + INSIDE_LAT + " " + INSIDE_LON + ", 300)");

        Calendar calendar = new Calendar();
        calendar.setId(CALENDAR_ID);
        calendar.setName("Horario comercial");
        calendar.setData(BUSINESS_HOURS.getBytes());

        cacheManager = mock(CacheManager.class);
        when(cacheManager.getDeviceObjects(eq(DEVICE_ID), eq(Geofence.class))).thenReturn(Set.of(depot));
        when(cacheManager.getDeviceObjects(eq(OTHER_DEVICE_ID), eq(Geofence.class))).thenReturn(Set.of());
        when(cacheManager.getObject(Geofence.class, GEOFENCE_ID)).thenReturn(depot);
        when(cacheManager.getObject(Calendar.class, CALENDAR_ID)).thenReturn(calendar);
        when(cacheManager.getPosition(anyLong())).thenAnswer(invocation -> lastPosition);

        geofenceHandler = new GeofenceHandler(cacheManager);
        geofenceEventHandler = new GeofenceEventHandler(new Config(), cacheManager);
        lastPosition = null;
    }

    /** Executa o pipeline real para uma posicao e atualiza o estado do dispositivo, como o servidor faz. */
    private List<Event> process(long deviceId, String time, double latitude, double longitude) {
        Position position = new Position();
        position.setDeviceId(deviceId);
        position.setTime(Date.from(Instant.parse(time)));
        position.setLatitude(latitude);
        position.setLongitude(longitude);

        List<Boolean> filtered = new ArrayList<>();
        geofenceHandler.handlePosition(position, filtered::add);
        assertEquals(List.of(false), filtered, "GeofenceHandler nunca deve filtrar posicoes");

        List<Event> events = new ArrayList<>();
        geofenceEventHandler.analyzePosition(position, events::add);
        lastPosition = position;
        return events;
    }

    @Test
    @DisplayName("IT01 - trajeto completo sem calendario: entrada e saida detectadas uma unica vez")
    public void testJourneyWithoutCalendar() {
        assertTrue(process(DEVICE_ID, "2026-12-01T10:00:00Z", OUTSIDE_LAT, OUTSIDE_LON).isEmpty());

        List<Event> enter = process(DEVICE_ID, "2026-12-01T10:05:00Z", INSIDE_LAT, INSIDE_LON);
        assertEquals(1, enter.size());
        assertEquals(Event.TYPE_GEOFENCE_ENTER, enter.get(0).getType());
        assertEquals(GEOFENCE_ID, enter.get(0).getGeofenceId());
        assertEquals(List.of(GEOFENCE_ID), lastPosition.getGeofenceIds());

        assertTrue(process(DEVICE_ID, "2026-12-01T10:10:00Z", INSIDE_LAT + 0.001, INSIDE_LON).isEmpty());

        List<Event> exit = process(DEVICE_ID, "2026-12-01T10:15:00Z", OUTSIDE_LAT, OUTSIDE_LON);
        assertEquals(1, exit.size());
        assertEquals(Event.TYPE_GEOFENCE_EXIT, exit.get(0).getType());
        assertNull(lastPosition.getGeofenceIds());
    }

    @Test
    @DisplayName("IT02 - cerca com calendario: eventos apenas dentro do horario comercial")
    public void testJourneyWithBusinessHoursCalendar() {
        depot.setCalendarId(CALENDAR_ID);

        // 06:00 entra fora do horario -> sem alerta
        assertTrue(process(DEVICE_ID, "2026-12-01T05:50:00Z", OUTSIDE_LAT, OUTSIDE_LON).isEmpty());
        assertTrue(process(DEVICE_ID, "2026-12-01T06:00:00Z", INSIDE_LAT, INSIDE_LON).isEmpty());

        // 10:00 sai dentro do horario -> alerta de saida
        List<Event> exit = process(DEVICE_ID, "2026-12-01T10:00:00Z", OUTSIDE_LAT, OUTSIDE_LON);
        assertEquals(1, exit.size());
        assertEquals(Event.TYPE_GEOFENCE_EXIT, exit.get(0).getType());

        // 11:00 entra dentro do horario -> alerta de entrada
        List<Event> enter = process(DEVICE_ID, "2026-12-01T11:00:00Z", INSIDE_LAT, INSIDE_LON);
        assertEquals(1, enter.size());
        assertEquals(Event.TYPE_GEOFENCE_ENTER, enter.get(0).getType());

        // 19:00 sai fora do horario -> sem alerta
        assertTrue(process(DEVICE_ID, "2026-12-01T19:00:00Z", OUTSIDE_LAT, OUTSIDE_LON).isEmpty());
    }

    @Test
    @DisplayName("IT03 - limites do calendario: 07:59:59 sem alerta, 08:00:00 com alerta")
    public void testCalendarBoundary() {
        depot.setCalendarId(CALENDAR_ID);

        process(DEVICE_ID, "2026-12-01T07:59:00Z", OUTSIDE_LAT, OUTSIDE_LON);
        assertTrue(process(DEVICE_ID, "2026-12-01T07:59:59Z", INSIDE_LAT, INSIDE_LON).isEmpty());
        process(DEVICE_ID, "2026-12-01T07:59:59Z", OUTSIDE_LAT, OUTSIDE_LON);
        assertEquals(1, process(DEVICE_ID, "2026-12-01T08:00:00Z", INSIDE_LAT, INSIDE_LON).size());
    }

    @Test
    @DisplayName("IT04 - dispositivo nao vinculado a cerca nunca recebe alerta")
    public void testDeviceNotLinked() {
        assertTrue(process(OTHER_DEVICE_ID, "2026-12-01T10:00:00Z", OUTSIDE_LAT, OUTSIDE_LON).isEmpty());
        assertTrue(process(OTHER_DEVICE_ID, "2026-12-01T10:05:00Z", INSIDE_LAT, INSIDE_LON).isEmpty());
        assertNull(lastPosition.getGeofenceIds());
    }

    @Test
    @DisplayName("IT05 - posicao atrasada (fora de ordem) nao gera alerta falso")
    public void testDelayedPosition() {
        process(DEVICE_ID, "2026-12-01T10:00:00Z", OUTSIDE_LAT, OUTSIDE_LON);
        Position current = lastPosition;
        // chega uma posicao antiga dentro da cerca
        assertTrue(process(DEVICE_ID, "2026-12-01T09:00:00Z", INSIDE_LAT, INSIDE_LON).isEmpty());
        lastPosition = current; // o servidor nao substitui a ultima posicao por uma mais antiga
        assertEquals(1, process(DEVICE_ID, "2026-12-01T10:05:00Z", INSIDE_LAT, INSIDE_LON).size());
    }

}
