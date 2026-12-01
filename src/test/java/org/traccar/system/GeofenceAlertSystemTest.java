package org.traccar.system;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.traccar.Main;

import java.io.IOException;
import java.net.CookieManager;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Teste de sistema (caixa-preta, ponta a ponta) da jornada "alerta de cerca eletronica com horario de vigencia".
 * Sobe o servidor Traccar completo (Guice + H2 + Liquibase + Jetty + Netty), interage apenas pelas interfaces
 * externas: API REST (como o gestor de frota faz pelo navegador) e protocolo OsmAnd via HTTP (como o rastreador
 * faz), e verifica o resultado no relatorio de eventos.
 */
@Tag("system")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class GeofenceAlertSystemTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String EMAIL = "gestor@frota.test";
    private static final String PASSWORD = "Senha#123";

    private static final double DEPOT_LAT = -30.0346;
    private static final double DEPOT_LON = -51.2177;
    private static final double OUTSIDE_LAT = -30.0600;
    private static final double OUTSIDE_LON = -51.2177;

    private static final String BUSINESS_HOURS = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//VVS//Trabalho3//PT
            BEGIN:VEVENT
            UID:horario-comercial@vvs
            DTSTART:20261101T080000Z
            DTEND:20261101T180000Z
            RRULE:FREQ=DAILY
            SUMMARY:Horario comercial
            END:VEVENT
            END:VCALENDAR""";

    @TempDir
    private static Path tempDir;

    private static int webPort;
    private static int osmandPort;
    private static HttpClient http;

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @BeforeAll
    public static void startServer() throws Exception {
        webPort = freePort();
        osmandPort = freePort();
        Path web = Files.createDirectories(tempDir.resolve("web"));
        Path config = tempDir.resolve("traccar.xml");
        Files.writeString(config, """
                <?xml version='1.0' encoding='UTF-8'?>
                <!DOCTYPE properties SYSTEM 'http://java.sun.com/dtd/properties.dtd'>
                <properties>
                    <entry key='database.driver'>org.h2.Driver</entry>
                    <entry key='database.url'>jdbc:h2:%s</entry>
                    <entry key='database.user'>sa</entry>
                    <entry key='database.password'></entry>
                    <entry key='web.port'>%d</entry>
                    <entry key='web.path'>%s</entry>
                    <entry key='web.override'>%s</entry>
                    <entry key='protocols.enable'>osmand</entry>
                    <entry key='osmand.port'>%d</entry>
                    <entry key='logger.console'>true</entry>
                </properties>
                """.formatted(
                        tempDir.resolve("database").toAbsolutePath().toString().replace('\\', '/'),
                        webPort, web.toAbsolutePath(), tempDir.resolve("override").toAbsolutePath(), osmandPort));

        Main.run(config.toString());

        http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        waitForServer();
    }

    private static void waitForServer() throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> response = http.send(
                        HttpRequest.newBuilder(api("server")).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (IOException ignored) {
                // servidor ainda subindo
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("Servidor nao iniciou");
    }

    private static URI api(String path) {
        return URI.create("http://localhost:" + webPort + "/api/" + path);
    }

    private static JsonNode postJson(String path, Object body, int expectedStatus) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(api(path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, response.statusCode(), response.body());
        return response.body().isEmpty() ? null : MAPPER.readTree(response.body());
    }

    private static JsonNode getJson(String pathAndQuery) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(api(pathAndQuery))
                .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    private static void login() throws Exception {
        String form = "email=" + URLEncoder.encode(EMAIL, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(api("session"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
    }

    /** Simula o rastreador enviando uma posicao pelo protocolo OsmAnd. */
    private static void sendPosition(String uniqueId, String time, double latitude, double longitude)
            throws Exception {
        String query = "id=" + uniqueId + "&lat=" + latitude + "&lon=" + longitude
                + "&timestamp=" + Instant.parse(time).getEpochSecond() + "&speed=10&valid=true";
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + osmandPort + "/?" + query))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "rastreador deveria ser aceito");
        Thread.sleep(300); // garante ordem de processamento entre posicoes consecutivas
    }

    private static List<String> geofenceEvents(long deviceId, int expectedCount) throws Exception {
        String query = "reports/events?deviceId=" + deviceId
                + "&type=geofenceEnter&type=geofenceExit"
                + "&from=2026-11-01T00:00:00Z&to=2026-11-03T00:00:00Z";
        List<String> result = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            result.clear();
            for (JsonNode event : getJson(query)) {
                result.add(event.get("type").asText() + "@" + event.get("geofenceId").asLong());
            }
            if (result.size() >= expectedCount) {
                break;
            }
            Thread.sleep(250);
        }
        return result;
    }

    private static long createDevice(String name, String uniqueId) throws Exception {
        ObjectNode device = MAPPER.createObjectNode().put("name", name).put("uniqueId", uniqueId);
        return postJson("devices", device, 200).get("id").asLong();
    }

    private static long createGeofence(String name, long calendarId) throws Exception {
        ObjectNode geofence = MAPPER.createObjectNode()
                .put("name", name)
                .put("area", "CIRCLE (" + DEPOT_LAT + " " + DEPOT_LON + ", 300)")
                .put("calendarId", calendarId);
        return postJson("geofences", geofence, 200).get("id").asLong();
    }

    private static void link(long deviceId, long geofenceId) throws Exception {
        ObjectNode permission = MAPPER.createObjectNode().put("deviceId", deviceId).put("geofenceId", geofenceId);
        postJson("permissions", permission, 204);
    }

    @Test
    @Order(1)
    @DisplayName("ST01 - gestor se cadastra (primeiro usuario vira administrador) e autentica")
    public void testRegisterAndLogin() throws Exception {
        ObjectNode user = MAPPER.createObjectNode().put("name", "Gestor").put("email", EMAIL).put("password", PASSWORD);
        JsonNode created = postJson("users", user, 200);
        assertTrue(created.get("administrator").asBoolean());
        login();
        assertEquals(EMAIL, getJson("session").get("email").asText());
    }

    @Test
    @Order(2)
    @DisplayName("ST02 - cerca sem calendario: entrada e saida aparecem no relatorio de eventos")
    public void testGeofenceAlertsWithoutCalendar() throws Exception {
        long deviceId = createDevice("Caminhao 01", "truck01");
        long geofenceId = createGeofence("Deposito Central", 0);
        link(deviceId, geofenceId);

        sendPosition("truck01", "2026-11-02T10:00:00Z", OUTSIDE_LAT, OUTSIDE_LON);
        sendPosition("truck01", "2026-11-02T10:05:00Z", DEPOT_LAT, DEPOT_LON);
        sendPosition("truck01", "2026-11-02T10:10:00Z", DEPOT_LAT + 0.0005, DEPOT_LON);
        sendPosition("truck01", "2026-11-02T10:15:00Z", OUTSIDE_LAT, OUTSIDE_LON);

        assertEquals(
                List.of("geofenceEnter@" + geofenceId, "geofenceExit@" + geofenceId),
                geofenceEvents(deviceId, 2));
    }

    @Test
    @Order(3)
    @DisplayName("ST03 - cerca com horario comercial: movimentacao fora do horario nao gera alerta")
    public void testGeofenceAlertsWithCalendar() throws Exception {
        ObjectNode calendar = MAPPER.createObjectNode()
                .put("name", "Horario comercial")
                .put("data", Base64.getEncoder().encodeToString(BUSINESS_HOURS.getBytes(StandardCharsets.UTF_8)));
        long calendarId = postJson("calendars", calendar, 200).get("id").asLong();

        long deviceId = createDevice("Caminhao 02", "truck02");
        long geofenceId = createGeofence("Deposito Noturno", calendarId);
        link(deviceId, geofenceId);

        sendPosition("truck02", "2026-11-02T05:50:00Z", OUTSIDE_LAT, OUTSIDE_LON);
        sendPosition("truck02", "2026-11-02T06:00:00Z", DEPOT_LAT, DEPOT_LON);     // entra fora do horario
        sendPosition("truck02", "2026-11-02T10:00:00Z", OUTSIDE_LAT, OUTSIDE_LON); // sai no horario -> alerta
        sendPosition("truck02", "2026-11-02T11:00:00Z", DEPOT_LAT, DEPOT_LON);     // entra no horario -> alerta
        sendPosition("truck02", "2026-11-02T19:00:00Z", OUTSIDE_LAT, OUTSIDE_LON); // sai fora do horario

        assertEquals(
                List.of("geofenceExit@" + geofenceId, "geofenceEnter@" + geofenceId),
                geofenceEvents(deviceId, 2));
    }

    @Test
    @Order(4)
    @DisplayName("ST04 - veiculo nao vinculado a cerca nao gera alerta mesmo passando por ela")
    public void testUnlinkedDevice() throws Exception {
        long deviceId = createDevice("Caminhao 03", "truck03");
        createGeofence("Deposito Sul", 0);

        sendPosition("truck03", "2026-11-02T10:00:00Z", OUTSIDE_LAT, OUTSIDE_LON);
        sendPosition("truck03", "2026-11-02T10:05:00Z", DEPOT_LAT, DEPOT_LON);
        sendPosition("truck03", "2026-11-02T10:10:00Z", OUTSIDE_LAT, OUTSIDE_LON);

        Thread.sleep(1000);
        assertEquals(List.of(), geofenceEvents(deviceId, 0));
    }

    @Test
    @Order(5)
    @DisplayName("ST05 - acesso ao relatorio sem autenticacao e negado")
    public void testUnauthenticatedAccessDenied() throws Exception {
        HttpClient anonymous = HttpClient.newHttpClient();
        HttpResponse<String> response = anonymous.send(HttpRequest.newBuilder(
                api("reports/events?deviceId=1&from=2026-11-01T00:00:00Z&to=2026-11-03T00:00:00Z"))
                .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, response.statusCode());
    }

}
