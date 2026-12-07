package eu.wohlben.qits.stt.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.http.HttpMethod;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * qits-stt's callers through the gate (qits-3260), on 8080 and 443. No deployed component calls
 * this service today (qits-bootstrap's PlatformModel: "nothing calls it at runtime"); the last
 * caller, qits-projects-frontend's dictation, is not deployed. So the tests prove the forms any
 * caller of this API would send, against the one route ({@code POST /stt/api/transcriptions}):
 *
 * <ul>
 *   <li>A page under the domain, with a person's JWT and CORS (the frontend's form).
 *   <li>The {@code qits} CLI or an agent with a {@code qits_tok_}, introspected at idp.
 *   <li>A signed-in browser on swagger-ui and the API document, with the {@code qits-session}
 *       cookie alone (the deployment's {@code api-docs} link).
 *   <li>The deployer's probe: health, with no credential.
 * </ul>
 *
 * <p>A body that is not base64 makes the route answer 400 before any transcription runs, so a 400
 * means the gate and the role check let the request through and the route read its body.
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest extends IngressCallers {

  private static final String ROUTE = "/stt/api/transcriptions";

  private static final byte[] NOT_BASE64 =
      "{\"audioBase64\":\"!!!\"}".getBytes(StandardCharsets.UTF_8);

  private static Map<String, String> json(Map<String, String> headers) {
    return with(headers, "Content-Type", "application/json");
  }

  @Test
  void aPageUnderTheDomainTranscribesWithAPersonsJwt() throws Exception {
    for (boolean ssl : PORTS) {
      Answer preflight =
          send(
              ssl,
              HttpMethod.OPTIONS,
              ROUTE,
              headers(
                  "Origin", LANDING,
                  "Access-Control-Request-Method", "POST",
                  "Access-Control-Request-Headers", "authorization,content-type"));
      assertEquals(204, preflight.status(), port(ssl));
      assertEquals(LANDING, preflight.headers().get("Access-Control-Allow-Origin"), port(ssl));
      Answer answer =
          send(
              ssl,
              HttpMethod.POST,
              ROUTE,
              json(with(bearer(jwt("qits:admin")), "Origin", LANDING)),
              NOT_BASE64);
      assertEquals(400, answer.status(), port(ssl) + ": " + answer.text());
      assertEquals(LANDING, answer.headers().get("Access-Control-Allow-Origin"), port(ssl));
    }
  }

  @Test
  void aCommissionedTokenIsIntrospectedAndJudgedByItsRoles() throws Exception {
    stubIntrospection("qits:desk");
    for (boolean ssl : PORTS) {
      Answer answer =
          send(ssl, HttpMethod.POST, ROUTE, json(bearer("qits_tok_desk-0001")), NOT_BASE64);
      assertEquals(400, answer.status(), port(ssl) + ": " + answer.text());
    }
  }

  @Test
  void aServiceBearerPassesTheGateAndTheRouteJudgesItsRole() throws Exception {
    for (boolean ssl : PORTS) {
      Answer answer =
          send(ssl, HttpMethod.POST, ROUTE, json(bearer(jwt("qits:system"))), NOT_BASE64);
      assertEquals(403, answer.status(), port(ssl));
    }
  }

  @Test
  void aLargeBodyPassesTheGate() throws Exception {
    byte[] large = new byte[4 * 1024 * 1024];
    java.util.Arrays.fill(large, (byte) '!');
    byte[] body =
        ("{\"audioBase64\":\"" + new String(large, StandardCharsets.US_ASCII) + "\"}")
            .getBytes(StandardCharsets.US_ASCII);
    for (boolean ssl : PORTS) {
      Answer answer =
          send(ssl, HttpMethod.POST, ROUTE, json(bearer(jwt("qits:admin"))), body);
      assertEquals(400, answer.status(), port(ssl) + ": " + answer.text());
    }
  }

  @Test
  void aSignedInBrowserReadsSwaggerWithItsCookie() throws Exception {
    stubSession();
    for (boolean ssl : PORTS) {
      Map<String, String> cookie = headers("Cookie", SESSION);
      assertEquals(200, send(ssl, HttpMethod.GET, "/stt/q/openapi", cookie).status(), port(ssl));
      assertEquals(
          200, send(ssl, HttpMethod.GET, "/stt/q/swagger-ui/", cookie).status(), port(ssl));
      // The API is no session path: a page sends a bearer there.
      assertEquals(
          401,
          send(ssl, HttpMethod.POST, ROUTE, json(cookie), NOT_BASE64).status(),
          port(ssl));
    }
  }

  @Test
  void onlyHealthIsAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          200, send(ssl, HttpMethod.GET, "/stt/q/health/ready", Map.of()).status(), port(ssl));
      Answer refused = send(ssl, HttpMethod.POST, ROUTE, json(Map.of()), NOT_BASE64);
      assertEquals(401, refused.status(), port(ssl));
      assertTrue(
          refused.headers().get("WWW-Authenticate").startsWith("Bearer"),
          String.valueOf(refused.headers().getAll("WWW-Authenticate")));
      assertEquals(401, send(ssl, HttpMethod.GET, "/stt/q/openapi", Map.of()).status());
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(true, HttpMethod.GET, "/stt/q/health/ready", Map.of(), null, "mirror.qits.example.test")
            .status());
  }
}
