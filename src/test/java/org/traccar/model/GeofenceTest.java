package org.traccar.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Testes unitarios da regra "posicao pertence a cerca" (Geofence.containsPosition),
 * com foco em analise de valor-limite do raio e das restricoes de altitude (floor/ceiling).
 */
public class GeofenceTest {

    private static Position position(double latitude, double longitude, double altitude) {
        Position position = new Position();
        position.setLatitude(latitude);
        position.setLongitude(longitude);
        position.setAltitude(altitude);
        return position;
    }

    @ParameterizedTest(name = "UT14 - deslocamento de {0} graus de latitude -> dentro={1}")
    @CsvSource({
            "0.0, true",       // centro
            "0.0044, true",    // ~489 m, logo abaixo do raio de 500 m
            "0.0046, false",   // ~511 m, logo acima do raio
            "0.0100, false",   // ~1,1 km, claramente fora
    })
    public void testCircleRadiusBoundary(double latitudeOffset, boolean expected) {
        Geofence geofence = new Geofence();
        geofence.setArea("CIRCLE (-30.0 -51.0, 500)");
        assertEquals(expected, geofence.containsPosition(position(-30.0 + latitudeOffset, -51.0, 0)));
    }

    @ParameterizedTest(name = "UT15 - altitude {0} m com piso 100 e teto 200 -> dentro={1}")
    @CsvSource({
            "99.9, false",
            "100, true",
            "150, true",
            "200, true",
            "200.1, false",
    })
    public void testAltitudeBoundaries(double altitude, boolean expected) {
        Geofence geofence = new Geofence();
        geofence.setArea("CIRCLE (-30.0 -51.0, 500)");
        geofence.set("floor", 100.0);
        geofence.set("ceiling", 200.0);
        assertEquals(expected, geofence.containsPosition(position(-30.0, -51.0, altitude)));
    }

    @Test
    @DisplayName("UT16 - poligono: ponto interno e externo")
    public void testPolygon() {
        Geofence geofence = new Geofence();
        geofence.setArea("POLYGON ((-30.0 -51.0, -30.0 -51.1, -30.1 -51.1, -30.1 -51.0, -30.0 -51.0))");
        assertEquals(true, geofence.containsPosition(position(-30.05, -51.05, 0)));
        assertEquals(false, geofence.containsPosition(position(-30.2, -51.05, 0)));
    }

    @Test
    @DisplayName("UT17 - area com geometria desconhecida e rejeitada")
    public void testUnknownGeometry() {
        Geofence geofence = new Geofence();
        geofence.setArea("SQUARE (1 2 3)");
        assertThrows(IllegalArgumentException.class, () -> geofence.containsPosition(position(0, 0, 0)));
    }

    @Test
    @DisplayName("UT18 - alterar a area invalida a geometria em cache")
    public void testAreaChangeResetsGeometry() {
        Geofence geofence = new Geofence();
        geofence.setArea("CIRCLE (-30.0 -51.0, 500)");
        assertEquals(true, geofence.containsPosition(position(-30.0, -51.0, 0)));
        geofence.setArea("CIRCLE (10.0 10.0, 500)");
        assertEquals(false, geofence.containsPosition(position(-30.0, -51.0, 0)));
    }

}
